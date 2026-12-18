package io.legado.server

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

/**
 * 订阅源业务编排核心：分类计算与缓存、列表抓取与游标分页、正文抽取与安全清理、调试任务管理。
 */
class RssFeedService(
    private val database: Database,
    private val runner: RuleRunner,
    val imageCache: RssImageCache,
    private val log: (String) -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val sortMutexes = ConcurrentHashMap<String, Mutex>()
    private val cursors = ConcurrentHashMap<String, RssPaginationCursor>()
    private val debugRuns = ConcurrentHashMap<String, RssDebugSession>()
    private val fetchGate = Semaphore(MAX_CONCURRENT_FEEDS)

    private data class RssPaginationCursor(
        val token: String,
        val sourceId: String,
        val origin: String,
        val sortName: String,
        val sortUrl: String,
        val page: Int,
        val nextPageUrl: String,
        val isPageTemplate: Boolean,
        val searchKey: String?,
        val pinnedMinOrder: Long?,
        val nextStartOrder: Long,
        val expiresAt: Long,
    )

    class RssDebugSession(val runId: String) {
        val events = mutableListOf<RssDebugEvent>()
        val flow = MutableSharedFlow<RssDebugEvent>(
            replay = 64,
            extraBufferCapacity = 64,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        @Volatile var job: Job? = null
        @Volatile var finished: Boolean = false
    }

    fun stop() {
        debugRuns.values.forEach { it.job?.cancel() }
        debugRuns.clear()
        cursors.clear()
        scope.cancel()
    }

    private fun sortMutex(sourceUrl: String): Mutex =
        sortMutexes.computeIfAbsent(sourceUrl) { Mutex() }

    suspend fun resolveSorts(sourceId: String, refresh: Boolean = false): RssSortsResponse {
        val source = database.getRssSource(sourceId) ?: throw NoSuchElementException("订阅源不存在")
        val sourceObj = source.json.objectValue()

        if (source.singleUrl) {
            val resolved = resolveSingleUrl(source, sourceObj)
            return RssSortsResponse(
                sourceId = source.id,
                singleUrl = true,
                resolvedUrl = resolved,
                sorts = emptyList(),
                fromCache = false,
            )
        }

        val rawSortUrl = sourceObj.str("sortUrl")?.trim().orEmpty()
        if (rawSortUrl.isBlank()) {
            return RssSortsResponse(
                sourceId = source.id,
                singleUrl = false,
                sorts = listOf(RssSortItem(name = "", url = source.sourceUrl)),
                fromCache = false,
            )
        }

        val cacheKey = sha256Hex("${source.sourceUrl}\u0000$rawSortUrl\u0000${source.version}\u0000${source.updatedAt}")
        val mutex = sortMutex(source.sourceUrl)
        return mutex.withLock {
            if (!refresh) {
                database.getRssSortCache(source.sourceUrl, cacheKey)?.let { cachedJson ->
                    val parsed = runCatching { json.decodeFromString<List<RssSortItem>>(cachedJson) }.getOrNull()
                    if (parsed != null) {
                        return@withLock RssSortsResponse(
                            sourceId = source.id,
                            singleUrl = false,
                            sorts = parsed,
                            fromCache = true,
                        )
                    }
                }
            }

            val evaluated = evaluateSortExpression(source, sourceObj, rawSortUrl)
            val parsedSorts = parseSortPairs(evaluated, fallbackUrl = source.sourceUrl)
            database.saveRssSortCache(source.sourceUrl, cacheKey, json.encodeToString(parsedSorts))
            RssSortsResponse(
                sourceId = source.id,
                singleUrl = false,
                sorts = parsedSorts,
                fromCache = false,
            )
        }
    }

    private fun resolveSingleUrl(source: RssSourceDetail, sourceObj: JsonObject): String {
        val execContext = runner.sourceContext(sourceObj, source.sourceUrl, stateKind = SourceStateKind.RSS)
        return runner.jsSandbox.withSourceContext(execContext) {
            val rawSort = sourceObj.str("sortUrl")?.trim().orEmpty()
            val rawTarget = if (rawSort.isNotEmpty()) {
                val evaluated = evaluateSortExpression(source, sourceObj, rawSort)
                if ("::" in evaluated) evaluated.substringAfter("::").trim() else evaluated.trim()
            } else {
                source.sourceUrl.trim()
            }
            val unprefixedJs = when {
                rawTarget.startsWith("http@js:", ignoreCase = true) -> rawTarget.substring(4)
                else -> rawTarget
            }
            val scriptEvaluated = if (
                unprefixedJs.startsWith("@js:", ignoreCase = true) ||
                unprefixedJs.startsWith("js:", ignoreCase = true) ||
                unprefixedJs.contains("<js>")
            ) {
                evalJsBlock(unprefixedJs, source.sourceUrl, execContext) ?: source.sourceUrl
            } else {
                unprefixedJs
            }
            val rendered = runner.renderTemplateExpressions(scriptEvaluated, null, 1, source.sourceUrl, execContext)
            val (cleanTemplate, _) = runner.splitUrlOptions(rendered)
            runner.renderTemplatePlaceholders(cleanTemplate, keyword = null, page = 1, baseUrl = source.sourceUrl)
                .ifBlank { source.sourceUrl }
        }
    }

    private fun evaluateSortExpression(source: RssSourceDetail, sourceObj: JsonObject, rawSortUrl: String): String {
        val trimmed = rawSortUrl.trim()
        if (!trimmed.startsWith("@js:", ignoreCase = true) && !trimmed.contains("<js>")) {
            return trimmed
        }
        val execContext = runner.sourceContext(sourceObj, source.sourceUrl, stateKind = SourceStateKind.RSS)
        return runner.jsSandbox.withSourceContext(execContext) {
            evalJsBlock(trimmed, source.sourceUrl, execContext) ?: ""
        }
    }

    private fun parseSortPairs(raw: String, fallbackUrl: String): List<RssSortItem> {
        if (raw.isBlank()) return listOf(RssSortItem(name = "", url = fallbackUrl))
        val items = mutableListOf<RssSortItem>()
        raw.split(Regex("(&&|\\r?\\n)+")).forEach { token ->
            val part = token.trim()
            if (part.isEmpty()) return@forEach
            if ("::" in part) {
                val name = part.substringBefore("::").trim()
                val url = part.substringAfter("::").trim()
                if (url.isNotEmpty()) {
                    items += RssSortItem(name = name, url = url)
                }
            }
        }
        return if (items.isEmpty()) listOf(RssSortItem(name = "", url = fallbackUrl)) else items
    }

    fun listCachedArticles(sourceId: String, sortName: String): RssArticlesResponse {
        val source = database.getRssSource(sourceId) ?: throw NoSuchElementException("订阅源不存在")
        val hasRuleContent = !RssSourceCodec.extractStringField(source.json, "ruleContent").isNullOrBlank()
        val list = database.listRssArticles(source.sourceUrl, sortName).map {
            it.withImageProxy(source.id, source.sourceUrl, hasRuleContent)
        }
        return RssArticlesResponse(
            sourceId = source.id,
            sortName = sortName,
            articles = list,
            hasMore = false,
        )
    }

    fun refreshArticles(sourceId: String, req: RssArticlesRefreshRequest): RssArticlesResponse {
        val source = database.getRssSource(sourceId) ?: throw NoSuchElementException("订阅源不存在")
        val sourceObj = source.json.objectValue()
        val searchKey = req.searchKey?.trim()?.takeIf { it.isNotEmpty() }
        val baseUrl = if (searchKey != null) {
            sourceObj.str("searchUrl")?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw RuleExecutionException("该订阅源未配置 searchUrl")
        } else {
            req.sortUrl.trim().ifBlank { source.sourceUrl }
        }
        val sortKey = if (searchKey != null) "搜索:$searchKey" else req.sortName

        return fetchAndStorePage(
            source = source,
            sourceObj = sourceObj,
            sortName = sortKey,
            templateUrl = baseUrl,
            page = 1,
            searchKey = searchKey,
            pinnedMinOrder = null,
        ).first
    }

    fun loadMoreArticles(sourceId: String, cursorToken: String): RssArticlesResponse {
        purgeExpiredCursors()
        val cursor = cursors[cursorToken] ?: throw IllegalArgumentException("翻页游标已失效，请刷新列表")
        if (cursor.sourceId != sourceId) throw IllegalArgumentException("翻页游标与当前订阅源不匹配")
        if (cursor.page > MAX_PAGES_PER_SESSION) {
            cursors.remove(cursorToken)
            return RssArticlesResponse(
                sourceId = sourceId,
                sortName = cursor.sortName,
                sortUrl = cursor.sortUrl,
                articles = emptyList(),
                hasMore = false,
                capped = true,
            )
        }
        val source = database.getRssSource(sourceId) ?: throw NoSuchElementException("订阅源不存在")
        val sourceObj = source.json.objectValue()
        val template = if (cursor.isPageTemplate) cursor.sortUrl else cursor.nextPageUrl
        val (resp, _) = fetchAndStorePage(
            source = source,
            sourceObj = sourceObj,
            sortName = cursor.sortName,
            templateUrl = template,
            page = cursor.page,
            searchKey = cursor.searchKey,
            pinnedMinOrder = cursor.pinnedMinOrder,
            startingOrder = cursor.nextStartOrder,
        )
        cursors.remove(cursorToken)
        return resp
    }

    private fun fetchAndStorePage(
        source: RssSourceDetail,
        sourceObj: JsonObject,
        sortName: String,
        templateUrl: String,
        page: Int,
        searchKey: String?,
        pinnedMinOrder: Long?,
        startingOrder: Long = System.currentTimeMillis(),
    ): Pair<RssArticlesResponse, String> {
        fetchGate.acquire()
        try {
            val execContext = runner.sourceContext(sourceObj, source.sourceUrl, stateKind = SourceStateKind.RSS)
            val parsed = runner.jsSandbox.withSourceContext(execContext) {
                val requestUrl = buildPageUrl(templateUrl, searchKey, page, source.sourceUrl, execContext)
                val response = runner.fetchResponse(
                    url = requestUrl,
                    keyword = searchKey,
                    page = page,
                    sourceId = source.sourceUrl,
                    source = sourceObj,
                    stateKind = SourceStateKind.RSS,
                )
                val ruleArticles = sourceObj.str("ruleArticles")?.trim().orEmpty()
                val ruleNextPage = sourceObj.str("ruleNextPage")?.trim().orEmpty()

                val drafts: List<RssArticleDraft>
                var nextUrl: String? = null
                var isPageTemplate = false

                if (ruleArticles.isBlank()) {
                    drafts = RssParserDefault.parse(
                        origin = source.sourceUrl,
                        sort = sortName,
                        xml = response.body,
                        baseUrl = response.url,
                        articleType = source.type,
                    ).mapIndexed { idx, draft -> draft.copy(order = startingOrder - idx) }
                } else {
                    val result = parseArticlesByRule(
                        source = source,
                        sourceObj = sourceObj,
                        sortName = sortName,
                        body = response.body,
                        responseUrl = response.url,
                        page = page,
                        ruleArticles = ruleArticles,
                        ruleNextPage = ruleNextPage,
                        startingOrder = startingOrder,
                    )
                    drafts = result.first
                    nextUrl = result.second
                    isPageTemplate = ruleNextPage.equals("PAGE", ignoreCase = true)
                }
                Triple(response.body, drafts, nextUrl to isPageTemplate)
            }

            val rawBody = parsed.first
            val drafts = parsed.second
            val (nextUrl, isPageTemplate) = parsed.third
            val ruleNextPage = sourceObj.str("ruleNextPage")?.trim().orEmpty()
            val hasRuleContent = !sourceObj.str("ruleContent").isNullOrBlank()

            var hasMore = false
            var capped = false
            val nextPinnedMinOrder = drafts.lastOrNull()?.order?.let { lastOrder ->
                if (pinnedMinOrder == null) lastOrder else minOf(pinnedMinOrder, lastOrder)
            } ?: pinnedMinOrder
            val nextCursorOrder = (drafts.lastOrNull()?.order ?: startingOrder) - 1L

            if (page == 1) {
                database.replaceRssArticlesFirstPage(
                    origin = source.sourceUrl,
                    sort = sortName,
                    articles = drafts,
                    clearOld = ruleNextPage.isNotBlank(),
                )
                hasMore = !nextUrl.isNullOrBlank() && drafts.isNotEmpty()
            } else {
                val (added, wasCapped) = database.appendRssArticlesPage(
                    origin = source.sourceUrl,
                    sort = sortName,
                    articles = drafts,
                    activePinnedMinOrder = nextPinnedMinOrder,
                )
                capped = wasCapped
                hasMore = added && !nextUrl.isNullOrBlank() && !wasCapped
            }

            val nextCursor = if (hasMore && !nextUrl.isNullOrBlank()) {
                createCursor(
                    RssPaginationCursor(
                        token = UUID.randomUUID().toString(),
                        sourceId = source.id,
                        origin = source.sourceUrl,
                        sortName = sortName,
                        sortUrl = templateUrl,
                        page = page + 1,
                        nextPageUrl = nextUrl,
                        isPageTemplate = isPageTemplate,
                        searchKey = searchKey,
                        pinnedMinOrder = nextPinnedMinOrder,
                        nextStartOrder = nextCursorOrder,
                        expiresAt = System.currentTimeMillis() + CURSOR_TTL_MS,
                    ),
                )
            } else null

            val listWithProxy = if (page == 1) {
                database.listRssArticles(source.sourceUrl, sortName, limit = 500)
            } else {
                database.listRssArticlesByLinks(source.sourceUrl, sortName, drafts.map { it.link }.distinct())
            }.map { it.withImageProxy(source.id, source.sourceUrl, hasRuleContent) }

            return RssArticlesResponse(
                sourceId = source.id,
                sortName = sortName,
                sortUrl = templateUrl,
                articles = listWithProxy,
                cursor = nextCursor,
                hasMore = nextCursor != null,
                capped = capped,
            ) to rawBody
        } finally {
            fetchGate.release()
        }
    }

    private fun buildPageUrl(
        templateUrl: String,
        keyword: String?,
        page: Int,
        baseUrl: String,
        execContext: JsExecutionContext,
    ): String {
        val jsExpanded = if (
            templateUrl.trimStart().startsWith("@js:", ignoreCase = true) ||
            templateUrl.trimStart().startsWith("js:", ignoreCase = true) ||
            templateUrl.contains("<js>")
        ) {
            val code = extractJsCode(templateUrl)
            runner.jsSandbox.eval(
                code,
                mapOf("key" to (keyword ?: ""), "keyword" to (keyword ?: ""), "page" to page, "baseUrl" to baseUrl, "sourceId" to baseUrl),
                execContext,
            ) ?: throw RuleExecutionException("订阅地址 JS 求值返回为空")
        } else {
            templateUrl
        }
        val exprRendered = runner.renderTemplateExpressions(jsExpanded, keyword, page, baseUrl, execContext)
        val (cleanTemplate, options) = runner.splitUrlOptions(exprRendered)
        val finalUrl = runner.absoluteUrl(
            baseUrl,
            runner.renderTemplatePlaceholders(
                cleanTemplate,
                keyword = keyword,
                page = page,
                baseUrl = baseUrl,
                keywordCharset = options?.charset ?: Charsets.UTF_8,
            ),
        )
        return if (options != null && "," in exprRendered) {
            "$finalUrl,${exprRendered.substringAfter(",")}"
        } else {
            finalUrl
        }
    }

    private fun parseArticlesByRule(
        source: RssSourceDetail,
        sourceObj: JsonObject,
        sortName: String,
        body: String,
        responseUrl: String,
        page: Int,
        ruleArticles: String,
        ruleNextPage: String,
        startingOrder: Long,
    ): Pair<List<RssArticleDraft>, String?> {
        val reverse = ruleArticles.startsWith("-")
        val listRule = ruleArticles.removePrefix("-").trim()
        val sharedVariables = mutableMapOf<String, String>()
        val rawNodes = if (listRule.isBlank()) {
            emptyList()
        } else if (runner.isJsRule(listRule)) {
            runner.jsListNodes(body, listRule, body, responseUrl, sharedVariables)
        } else {
            runner.nodes(body, listRule, responseUrl, sharedVariables)
        }
        val orderedNodes = if (reverse) rawNodes.reversed() else rawNodes

        val ruleTitle = sourceObj.str("ruleTitle")
        val rulePubDate = sourceObj.str("rulePubDate")
        val ruleDescription = sourceObj.str("ruleDescription")
        val ruleImage = sourceObj.str("ruleImage")
        val ruleLink = sourceObj.str("ruleLink")

        val articles = orderedNodes.mapIndexedNotNull { index, node ->
            // 按 Android RssParserByRule.getItem 语义为每条独立克隆列表变量并最后求值链接
            val itemVariables = sharedVariables.toMutableMap()
            val title = safeRuleString(node, ruleTitle, body, responseUrl, itemVariables)?.trim().orEmpty()
            if (title.isBlank()) return@mapIndexedNotNull null
            val pubDate = safeRuleString(node, rulePubDate, body, responseUrl, itemVariables)?.trim()?.takeIf { it.isNotEmpty() }
            val desc = if (ruleDescription.isNullOrBlank()) null else safeRuleString(node, ruleDescription, body, responseUrl, itemVariables)
            val rawImg = safeRuleString(node, ruleImage, body, source.sourceUrl, itemVariables, urlMode = NodeValue.UrlExtractionMode.FIRST_HTML)?.trim()?.takeIf { it.isNotEmpty() }
            val img = rawImg?.let { runner.absoluteUrl(source.sourceUrl, it) }
            val rawLink = safeRuleString(node, ruleLink, body, responseUrl, itemVariables, urlMode = NodeValue.UrlExtractionMode.FIRST_HTML)?.trim().orEmpty()
            val link = if (rawLink.isNotBlank()) {
                runner.absoluteUrl(responseUrl, rawLink)
            } else {
                "urn:legado:item:${sha256Hex("${source.sourceUrl}\u0000$sortName\u0000$page\u0000$index\u0000$title")}"
            }
            val itemVarJson = if (itemVariables.isEmpty()) null else json.encodeToString(itemVariables)

            RssArticleDraft(
                origin = source.sourceUrl,
                link = link,
                sort = sortName,
                title = title,
                order = startingOrder - index,
                pubDate = pubDate,
                description = desc,
                image = img,
                variable = itemVarJson,
                type = source.type,
            )
        }

        val nextPageUrl = when {
            ruleNextPage.isBlank() -> null
            ruleNextPage.equals("PAGE", ignoreCase = true) -> responseUrl
            else -> {
                val rootNode = NodeValue.document(body)
                safeRuleString(rootNode, ruleNextPage, body, responseUrl, sharedVariables, urlMode = NodeValue.UrlExtractionMode.FIRST_HTML)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { runner.absoluteUrl(responseUrl, it) }
            }
        }
        return articles to nextPageUrl
    }

    fun fetchArticleContent(
        sourceId: String,
        articleId: String,
        forceRefresh: Boolean = false,
        markRead: Boolean = true,
    ): RssArticleContentResponse {
        val source = database.getRssSource(sourceId) ?: throw NoSuchElementException("订阅源不存在")
        val article = database.getRssArticleById(source.sourceUrl, articleId)
            ?: throw NoSuchElementException("文章不存在或已清理，请先刷新列表")
        val sourceObj = source.json.objectValue()
        val ruleContent = sourceObj.str("ruleContent")?.trim().orEmpty()
        val customStyle = sourceObj.str("style")
        val loadWithBaseUrl = sourceObj["loadWithBaseUrl"]?.let { elem ->
            (elem as? JsonPrimitive)?.contentOrNull?.lowercase() != "false"
        } ?: true
        val hasUnsupportedWebJs = !sourceObj.str("injectJs").isNullOrBlank() ||
            !sourceObj.str("preloadJs").isNullOrBlank() ||
            !sourceObj.str("startJs").isNullOrBlank() ||
            !sourceObj.str("shouldOverrideUrlLoading").isNullOrBlank()

        if (markRead) {
            database.upsertRssReadRecord(
                record = article.link,
                origin = source.sourceUrl,
                sort = article.sort,
                title = article.title,
                image = article.image,
                type = article.type,
                durPos = article.durPos,
                pubDate = article.pubDate,
            )
        }

        val existingStar = database.getRssStarByOriginLink(source.sourceUrl, article.link)

        // 媒体型（1=图片 / 2=视频）
        if (article.type == 1) {
            val mediaUrl = resolveMediaUrl(source, sourceObj, article, ruleContent)
            val proxyToken = imageCache.registerHandle(source.id, source.sourceUrl, mediaUrl, article.link)
            return RssArticleContentResponse(
                sourceId = source.id,
                articleId = article.id,
                origin = source.sourceUrl,
                link = article.link,
                sort = article.sort,
                title = article.title,
                pubDate = article.pubDate,
                type = article.type,
                renderMode = "media_image",
                mediaUrl = mediaUrl,
                mediaProxyUrl = proxyToken?.let { "/api/rss/images/$it" },
                isStarred = existingStar != null,
                starId = existingStar?.id,
                starGroup = existingStar?.group ?: "默认分组",
                durPos = article.durPos,
            )
        }
        if (article.type == 2) {
            val mediaUrl = resolveMediaUrl(source, sourceObj, article, ruleContent)
            return RssArticleContentResponse(
                sourceId = source.id,
                articleId = article.id,
                origin = source.sourceUrl,
                link = article.link,
                sort = article.sort,
                title = article.title,
                pubDate = article.pubDate,
                type = article.type,
                renderMode = "media_video",
                mediaUrl = mediaUrl,
                isStarred = existingStar != null,
                starId = existingStar?.id,
                starGroup = existingStar?.group ?: "默认分组",
                durPos = article.durPos,
            )
        }

        // 网页/阅读型（type == 0）
        val (storedDesc, storedContent) = database.getRssArticleRawBody(source.sourceUrl, article.id)
        var rawHtml: String? = if (!forceRefresh) {
            storedContent?.takeIf { it.isNotBlank() }
                ?: existingStar?.content?.takeIf { it.isNotBlank() }
                ?: storedDesc?.takeIf { it.isNotBlank() }
                ?: existingStar?.description?.takeIf { it.isNotBlank() }
        } else null
        var degradedReason: String? = null
        val isHttpLink = article.link.startsWith("http://", true) || article.link.startsWith("https://", true)

        if (rawHtml.isNullOrBlank() && ruleContent.isNotBlank() && isHttpLink) {
            fetchGate.acquire()
            try {
                val vars = parseVarMap(article.variable)
                val bookCtx = BookContext(sourceId = source.sourceUrl, bookUrl = article.link, name = article.title, variables = vars)
                val execContext = runner.sourceContext(sourceObj, source.sourceUrl, bookCtx, stateKind = SourceStateKind.RSS)
                val extracted = runner.jsSandbox.withSourceContext(execContext) {
                    val resp = runner.fetchResponse(
                        url = article.link,
                        sourceId = source.sourceUrl,
                        source = sourceObj,
                        book = bookCtx,
                        stateKind = SourceStateKind.RSS,
                    )
                    val root = NodeValue.document(resp.body)
                    safeRuleString(root, ruleContent, resp.body, resp.url, vars).orEmpty()
                }
                if (extracted.isNotBlank()) {
                    rawHtml = extracted
                    database.saveRssArticleContent(source.sourceUrl, article.link, article.sort, extracted)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                degradedReason = "抓取正文失败：${error.message ?: "请求异常"}"
            } finally {
                fetchGate.release()
            }
        }

        if (rawHtml.isNullOrBlank() && ruleContent.isBlank() && isHttpLink) {
            fetchGate.acquire()
            try {
                val execContext = runner.sourceContext(sourceObj, source.sourceUrl, stateKind = SourceStateKind.RSS)
                val fetched = runner.jsSandbox.withSourceContext(execContext) {
                    runner.fetchResponse(
                        url = article.link,
                        sourceId = source.sourceUrl,
                        source = sourceObj,
                        stateKind = SourceStateKind.RSS,
                    )
                }
                rawHtml = fetched.body
                degradedReason = "该订阅源未配置 ruleContent，当前展示静态净化后的原网页内容；若需完整页面脚本交互请在新标签打开原文。"
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                degradedReason = "读取原文失败（${error.message ?: "网络异常"}），请尝试在新标签页打开原网页。"
            } finally {
                fetchGate.release()
            }
        }

        if (rawHtml.isNullOrBlank()) {
            return RssArticleContentResponse(
                sourceId = source.id,
                articleId = article.id,
                origin = source.sourceUrl,
                link = article.link,
                sort = article.sort,
                title = article.title,
                pubDate = article.pubDate,
                type = article.type,
                renderMode = "external_only",
                degradedReason = degradedReason ?: "暂未提取到静态正文，请在新标签页打开原网页阅读。",
                isStarred = existingStar != null,
                starId = existingStar?.id,
                starGroup = existingStar?.group ?: "默认分组",
                durPos = article.durPos,
            )
        }

        if (degradedReason == null && hasUnsupportedWebJs) {
            degradedReason = "出于安全隔离策略，Phase 1 不执行第三方页面脚本；如页面依赖脚本交互请在新标签页打开原文。"
        }

        val sanitized = RssHtmlSanitizer.sanitizeAndWrap(
            rawHtml = rawHtml,
            articleUrl = article.link,
            loadWithBaseUrl = loadWithBaseUrl,
            customStyle = customStyle,
        ) { imgUrl ->
            imageCache.registerHandle(source.id, source.sourceUrl, imgUrl, article.link)?.let { "/api/rss/images/$it" }
        }

        return RssArticleContentResponse(
            sourceId = source.id,
            articleId = article.id,
            origin = source.sourceUrl,
            link = article.link,
            sort = article.sort,
            title = article.title,
            pubDate = article.pubDate,
            type = article.type,
            renderMode = "sanitized_html",
            sanitizedHtml = sanitized,
            degradedReason = degradedReason,
            isStarred = existingStar != null,
            starId = existingStar?.id,
            starGroup = existingStar?.group ?: "默认分组",
            durPos = article.durPos,
        )
    }

    /** 基于已收藏条目渲染正文（即使原源已被删除仍可读）。 */
    fun fetchStarContent(starId: String): RssArticleContentResponse {
        val star = database.getRssStarById(starId) ?: throw NoSuchElementException("收藏条目不存在")
        val source = database.findRssSourceIdByUrl(star.origin)?.let { database.getRssSource(it) }
        val rawHtml = star.content?.takeIf { it.isNotBlank() } ?: star.description?.takeIf { it.isNotBlank() }
        val srcId = source?.id ?: RssSourceCodec.stableSourceId(star.origin)

        if (rawHtml == null) {
            return RssArticleContentResponse(
                sourceId = srcId,
                articleId = star.id,
                origin = star.origin,
                link = star.link,
                sort = star.sort,
                title = star.title,
                pubDate = star.pubDate,
                type = star.type,
                renderMode = "external_only",
                degradedReason = "该收藏仅保存了链接与摘要信息，请点击在新标签页打开原文。",
                isStarred = true,
                starId = star.id,
                starGroup = star.group,
                durPos = star.durPos,
            )
        }
        val customStyle = source?.json?.let { RssSourceCodec.extractStringField(it, "style") }
        val loadWithBaseUrl = source?.json?.let { RssSourceCodec.extractBooleanField(it, "loadWithBaseUrl") } ?: true
        val sanitized = RssHtmlSanitizer.sanitizeAndWrap(
            rawHtml = rawHtml,
            articleUrl = star.link,
            loadWithBaseUrl = loadWithBaseUrl,
            customStyle = customStyle,
        ) { imgUrl ->
            if (source != null) {
                imageCache.registerHandle(source.id, source.sourceUrl, imgUrl, star.link)?.let { "/api/rss/images/$it" }
            } else {
                null
            }
        }
        return RssArticleContentResponse(
            sourceId = srcId,
            articleId = star.id,
            origin = star.origin,
            link = star.link,
            sort = star.sort,
            title = star.title,
            pubDate = star.pubDate,
            type = star.type,
            renderMode = "sanitized_html",
            sanitizedHtml = sanitized,
            isStarred = true,
            starId = star.id,
            starGroup = star.group,
            durPos = star.durPos,
        )
    }

    private fun resolveMediaUrl(
        source: RssSourceDetail,
        sourceObj: JsonObject,
        article: RssArticleSummary,
        ruleContent: String,
    ): String {
        if (ruleContent.isBlank()) return article.image?.takeIf { it.isNotBlank() } ?: article.link
        val resolved = runCatching {
            val vars = parseVarMap(article.variable)
            val bookCtx = BookContext(sourceId = source.sourceUrl, bookUrl = article.link, name = article.title, variables = vars)
            val execContext = runner.sourceContext(sourceObj, source.sourceUrl, bookCtx, stateKind = SourceStateKind.RSS)
            runner.jsSandbox.withSourceContext<String?>(execContext) {
                val resp = runner.fetchResponse(
                    url = article.link,
                    sourceId = source.sourceUrl,
                    source = sourceObj,
                    book = bookCtx,
                    stateKind = SourceStateKind.RSS,
                )
                val extracted = safeRuleString(
                    NodeValue.document(resp.body),
                    ruleContent,
                    resp.body,
                    resp.url,
                    vars,
                    urlMode = NodeValue.UrlExtractionMode.FIRST_HTML,
                )?.trim()
                extracted?.takeIf { it.isNotEmpty() }?.let { runner.absoluteUrl(resp.url, it) }
            }
        }.getOrNull()
        return resolved ?: article.image?.takeIf { it.isNotBlank() } ?: article.link
    }

    // ------------------------------------------------------------------
    // SSE 调试（对齐 Android `Debug.kt`：分类 → 列表 → 首条正文）
    // ------------------------------------------------------------------

    fun startDebug(sourceId: String, key: String = ""): RssDebugStartResponse {
        val source = database.getRssSource(sourceId) ?: throw NoSuchElementException("订阅源不存在")
        if (debugRuns.size > 32) {
            debugRuns.entries.removeIf { it.value.finished }
        }
        val runId = UUID.randomUUID().toString()
        val session = RssDebugSession(runId)
        debugRuns[runId] = session
        var seq = 0

        fun emit(stage: String, message: String, state: Int = 1, finished: Boolean = false, listSrc: String? = null, contentSrc: String? = null, preview: List<RssArticleSummary> = emptyList()) {
            val ev = RssDebugEvent(
                seq = ++seq,
                stage = stage,
                message = message,
                state = state,
                finished = finished,
                listSrc = listSrc,
                contentSrc = contentSrc,
                previewArticles = preview,
            )
            synchronized(session.events) { session.events += ev }
            session.flow.tryEmit(ev)
        }

        session.job = scope.launch {
            try {
                val sourceObj = source.json.objectValue()
                val trimmedKey = key.trim()
                emit("init", "开始调试订阅源：${source.sourceName}")

                when {
                    trimmedKey.startsWith("http://", true) || trimmedKey.startsWith("https://", true) -> {
                        emit("content", "直接调试文章正文：$trimmedKey", state = 20)
                        val resp = runner.fetchResponse(
                            url = trimmedKey,
                            sourceId = source.sourceUrl,
                            source = sourceObj,
                            stateKind = SourceStateKind.RSS,
                        )
                        val ruleContent = sourceObj.str("ruleContent").orEmpty()
                        val extracted = if (ruleContent.isBlank()) {
                            "(未配置 ruleContent，返回原网页长度 ${resp.body.length})"
                        } else {
                            safeRuleString(NodeValue.document(resp.body), ruleContent, resp.body, resp.url, mutableMapOf()).orEmpty()
                        }
                        emit("done", "正文提取完成（${extracted.length} 字符）", state = 1000, finished = true, contentSrc = resp.body.take(65_536))
                    }
                    else -> {
                        val sorts = resolveSorts(sourceId, refresh = true)
                        if (sorts.singleUrl) {
                            emit("done", "单页订阅源解析结果：${sorts.resolvedUrl}", state = 1000, finished = true)
                            return@launch
                        }
                        val targetSort = when {
                            "::" in trimmedKey -> RssSortItem(trimmedKey.substringBefore("::").trim(), trimmedKey.substringAfter("::").trim())
                            trimmedKey.isNotEmpty() && source.hasSearch -> RssSortItem("搜索:$trimmedKey", sourceObj.str("searchUrl").orEmpty())
                            else -> sorts.sorts.firstOrNull() ?: RssSortItem("", source.sourceUrl)
                        }
                        emit("sort", "使用分类：[${targetSort.name.ifBlank { "默认" }}] ${targetSort.url}")
                        val searchKey = trimmedKey.takeIf { it.isNotEmpty() && !it.contains("::") && source.hasSearch }
                        val (pageResp, rawListSrc) = fetchAndStorePage(
                            source = source,
                            sourceObj = sourceObj,
                            sortName = targetSort.name,
                            templateUrl = targetSort.url,
                            page = 1,
                            searchKey = searchKey,
                            pinnedMinOrder = null,
                        )
                        emit(
                            stage = "list",
                            message = "列表抓取成功，共 ${pageResp.articles.size} 条",
                            state = 10,
                            listSrc = rawListSrc.take(65_536),
                            preview = pageResp.articles.take(10),
                        )
                        val first = pageResp.articles.firstOrNull()
                        val ruleContent = sourceObj.str("ruleContent").orEmpty()
                        if (first != null && first.description.isNullOrBlank() && ruleContent.isNotBlank()) {
                            emit("content", "抓取首篇文章正文：${first.title}", state = 20)
                            val contentResp = fetchArticleContent(sourceId, first.id, forceRefresh = true, markRead = false)
                            emit("done", "正文提取完成（mode=${contentResp.renderMode}）", state = 1000, finished = true, contentSrc = contentResp.sanitizedHtml?.take(32_768))
                        } else {
                            emit("done", "调试完成", state = 1000, finished = true)
                        }
                    }
                }
            } catch (error: CancellationException) {
                emit("cancelled", "调试已取消", state = -1, finished = true)
            } catch (error: Exception) {
                emit("error", "调试失败：${error.message ?: error.javaClass.simpleName}", state = -1, finished = true)
            } finally {
                session.finished = true
            }
        }
        return RssDebugStartResponse(runId)
    }

    fun getDebugSession(runId: String): RssDebugSession? = debugRuns[runId]

    fun cancelDebug(runId: String): Boolean {
        val session = debugRuns[runId] ?: return false
        session.job?.cancel()
        session.finished = true
        return true
    }

    // ------------------------------------------------------------------
    // 内部工具函数
    // ------------------------------------------------------------------

    private fun RssArticleSummary.withImageProxy(sourceId: String, sourceUrl: String, hasRuleContent: Boolean): RssArticleSummary {
        val token = imageCache.registerHandle(sourceId, sourceUrl, image, link.ifBlank { sourceUrl })
        return copy(
            imageProxyUrl = token?.let { "/api/rss/images/$it" },
            hasRuleContent = hasRuleContent,
        )
    }

    fun attachImageProxy(star: RssStarRecord): RssStarRecord {
        val srcId = star.sourceId ?: RssSourceCodec.stableSourceId(star.origin)
        val token = imageCache.registerHandle(srcId, star.origin, star.image, star.link.ifBlank { star.origin })
        return star.copy(imageProxyUrl = token?.let { "/api/rss/images/$it" })
    }

    fun attachImageProxy(item: RssReadHistoryItem): RssReadHistoryItem {
        val srcId = item.sourceId ?: RssSourceCodec.stableSourceId(item.origin)
        val token = imageCache.registerHandle(srcId, item.origin, item.image, item.record.ifBlank { item.origin })
        return item.copy(imageProxyUrl = token?.let { "/api/rss/images/$it" })
    }

    private fun safeRuleString(
        node: NodeValue,
        rule: String?,
        body: String,
        baseUrl: String,
        variables: MutableMap<String, String>,
        urlMode: NodeValue.UrlExtractionMode = NodeValue.UrlExtractionMode.JOINED,
    ): String? {
        if (rule.isNullOrBlank()) return null
        return try {
            node.value(rule, runner.jsSandbox, body, baseUrl, variables, urlExtractionMode = urlMode)
        } catch (error: CancellationException) {
            throw error
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        } catch (_: Exception) {
            null
        }
    }

    private fun evalJsBlock(raw: String, baseUrl: String, execContext: JsExecutionContext): String? {
        val code = extractJsCode(raw)
        return runner.jsSandbox.eval(
            code,
            mapOf("baseUrl" to baseUrl, "sourceId" to baseUrl),
            execContext,
        )
    }

    private fun extractJsCode(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.contains("<js>") && trimmed.contains("</js>") -> trimmed.substringAfter("<js>").substringBefore("</js>")
            trimmed.startsWith("@js:", ignoreCase = true) -> trimmed.substring(4)
            trimmed.startsWith("js:", ignoreCase = true) -> trimmed.substring(3)
            else -> trimmed
        }
    }

    private fun parseVarMap(raw: String?): MutableMap<String, String> {
        if (raw.isNullOrBlank()) return mutableMapOf()
        return runCatching { Json.decodeFromString<Map<String, String>>(raw).toMutableMap() }.getOrElse { mutableMapOf() }
    }

    private fun createCursor(cursor: RssPaginationCursor): String {
        purgeExpiredCursors()
        if (cursors.size >= MAX_ACTIVE_CURSORS) cursors.clear()
        cursors[cursor.token] = cursor
        return cursor.token
    }

    private fun purgeExpiredCursors() {
        val now = System.currentTimeMillis()
        cursors.entries.removeIf { it.value.expiresAt < now }
    }

    private fun String.objectValue(): JsonObject =
        runCatching { json.parseToJsonElement(this) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    companion object {
        private const val MAX_CONCURRENT_FEEDS = 6
        private const val MAX_ACTIVE_CURSORS = 512
        private const val MAX_PAGES_PER_SESSION = 50
        private const val CURSOR_TTL_MS = 30 * 60 * 1000L
    }
}
