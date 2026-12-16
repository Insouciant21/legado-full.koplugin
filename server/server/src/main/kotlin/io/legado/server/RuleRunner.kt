package io.legado.server

import com.jayway.jsonpath.JsonPath
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context
import org.mozilla.javascript.Function
import org.mozilla.javascript.NativeArray
import org.mozilla.javascript.NativeJSON
import org.mozilla.javascript.NativeObject
import org.mozilla.javascript.ScriptRuntime
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import okhttp3.ConnectionSpec
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.URI
import java.nio.file.Path
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager


/**
 * A deliberately small, server-safe subset of Legado's declarative source protocol.
 * It keeps execution away from Android APIs and rejects private-network targets.
 */
class RuleRunner(
    internal var database: Database? = null,
    internal val browserRuntime: BrowserRuntime? = null,
    /**
     * 书源脚本的文件区（Android `appCtx.externalCache` 的等价物）。
     * null 表示未启用文件/压缩包能力，相关 `java.*` 函数会返回空值而不是抛错。
     */
    val sourceFileRoot: Path? = null,
) {
    internal val sourceFiles: SourceFileStore? = sourceFileRoot?.let(::SourceFileStore)
    internal val client = sourceHttpClient(SourceHostnamePolicy.ANDROID_OKHTTP)
    internal val jsoupClient = sourceHttpClient(SourceHostnamePolicy.ANDROID_JSOUP)
    internal val json = Json { ignoreUnknownKeys = true }
    internal val jsSandbox = JsSandbox(this)
    internal val responseLogin = SourceResponseLogin(jsSandbox)
    /** `jsLib` 原文 → 展开结果（Android `SharedJsScope.scopeMap` 的 LruCache 等价物）。 */
    private val expandedJsLibCache = ConcurrentHashMap<String, ResolvedJsLibrary>()
    /** `jsLib` JSON 里引用的 JS 文件下载缓存（Android `ACache` 的等价物）。 */
    private val jsLibFileCache = ConcurrentHashMap<String, CachedJsLibFile>()

    internal fun sourceId(source: JsonObject): String = source.string("bookSourceUrl") ?: throw RuleExecutionException("书源缺少 bookSourceUrl")
    internal fun sourceBaseUrl(source: JsonObject): String = sourceId(source).substringBefore("##").substringBefore("#")

    fun search(
        sourceJson: String,
        keyword: String,
        page: Int = 1,
        callTimeoutMillis: Long? = null,
    ): List<SearchResult> {
        val source = sourceJson.objectValue()
        source.string("mainJs")?.takeIf { it.isNotBlank() }?.let { return JsSourceRunner(this, source).search(keyword) }
        // Android WebBook.searchBookAwait：searchUrl 为空或全空白都直接抛「搜索url不能为空」。
        val rawSearchUrl = source.string("searchUrl")?.takeIf { it.isNotBlank() }
            ?: throw RuleExecutionException("搜索url不能为空")
        val sourceKey = sourceId(source)
        val sourceUrl = sourceBaseUrl(source)
        // 网络请求使用去掉变体注解的站点地址，JS/登录态仍使用带变体的稳定 sourceId。
        val execContext = sourceContext(source, sourceKey)
        try {
            return jsSandbox.withSourceContext(execContext) {
                val searchUrl = if (rawSearchUrl.trimStart().startsWith("@js:") || rawSearchUrl.trimStart().startsWith("js:") || rawSearchUrl.contains("<js>")) {
                    val jsCode = if (rawSearchUrl.contains("<js>")) rawSearchUrl.substringAfter("<js>").substringBefore("</js>") else rawSearchUrl.removePrefix("@js:").removePrefix("js:")
                    jsSandbox.eval(jsCode, mapOf("key" to keyword, "keyword" to keyword, "page" to page, "baseUrl" to sourceUrl, "sourceId" to sourceKey), execContext)
                        ?: throw RuleExecutionException("searchUrl JS 计算未返回有效地址：${execContext.lastError ?: "脚本无返回值"}")
                } else {
                    rawSearchUrl
                }
                // Android `AnalyzeUrl.initUrl`：先求值内嵌 `{{...}}`/`<js>`，**再**拆 URL 选项
                // （`,{...}`）。反过来会把模板里 JS 自己的逗号当成分隔符 —— 虫虫书屋的
                // `java.post(url, body, {})` 因此被拦腰截断，报「URL 解析失败: …q={{JSON.parse…」。
                val evaluatedSearchUrl = renderTemplateExpressions(searchUrl, keyword, page, sourceUrl, execContext)
                val (searchUrlTemplate, searchOptions) = splitUrlOptions(evaluatedSearchUrl)
                val rendered = renderTemplatePlaceholders(
                    searchUrlTemplate,
                    keyword = keyword,
                    page = page,
                    baseUrl = sourceUrl,
                    keywordCharset = searchOptions?.charset ?: Charsets.UTF_8,
                ).absolute(sourceUrl)
                val response = fetchResponse(
                    rendered,
                    keyword = keyword,
                    page = page,
                    sourceId = sourceKey,
                    source = source,
                    options = searchOptions,
                    callTimeoutMillis = callTimeoutMillis,
                )
                val rule = source.objectValue("ruleSearch") ?: throw RuleExecutionException("该书源未配置 ruleSearch")
                // Android BookList.kt:62 —— 详情页直出型书源：搜索地址命中 bookUrlPattern 时，
                // 这一份响应就是详情页，直接按 ruleBookInfo 解析成单本，不再走列表规则。
                val bookUrlPattern = source.string("bookUrlPattern")?.trim()?.takeIf { it.isNotBlank() }
                if (matchesBookUrlPattern(bookUrlPattern, response.url)) {
                    return@withSourceContext listOfNotNull(
                        detailPageSearchResult(source, response.body, response.url, book = null),
                    )
                }
                // Android BookList.analyzeBookList：列表规则为空时 `getElements("")` 得到空集合，
                // 再走「列表为空按详情页解析」的兜底，而不是报错。
                val listRule = rule.string("bookList").orEmpty()
                val items = if (listRule.isBlank()) emptyList()
                else if (isJsRule(listRule)) jsListNodes(response.body, listRule, response.body, response.url)
                else nodes(response.body, listRule, response.url)
                // 相对链接一律按**真实响应**的最终 URL（重定向后）补全，而不是书源 ID。
                val responseBase = resolutionBase(source, response.url)
                // Android `BookList.analyzeBookList`：整份响应共用同一个 AnalyzeRule 变量表。
                val resultVariables = mutableMapOf<String, String>()
                val results = items.mapNotNull { item ->
                    searchItemFromNode(
                        source = source,
                        sourceKey = sourceKey,
                        rule = rule,
                        item = item,
                        body = response.body,
                        responseBase = responseBase,
                        // Android `if (searchBook.bookUrl.isEmpty()) baseUrl`：兜底用**原始响应地址**。
                        fallbackBookUrl = response.url,
                        variables = resultVariables,
                    )
                }
                // Android BookList.kt:100 —— 列表为空且**没有** bookUrlPattern 时同样按详情页解析：
                // 部分书源的搜索地址直接返回一本书的详情页（没有列表节点）。
                if (results.isEmpty() && bookUrlPattern == null) {
                    listOfNotNull(detailPageSearchResult(source, response.body, response.url, book = null))
                } else {
                    results
                }
            }
        } catch (error: Throwable) {
            throw error
        }
    }

    /**
     * Android `BookList.getInfoItem`：把「响应其实是详情页」的搜索结果解析成单本。
     *
     * 字段全部取自 `ruleBookInfo`（而不是 `ruleSearch`），与 Android 调用
     * `BookInfo.analyzeBookInfo` 后 `toSearchBook()` 的行为一致：
     * - 书名/作者/简介/分类/字数/最新章节/封面 来自详情规则；
     * - `bookUrl` 取真实响应地址（Android 在重定向场景用 `baseUrl`），相对链接也以它为基准；
     * - `tocUrl` 取详情规则的 `tocUrl`，为空时回退到 `bookUrl`（Android `BookInfo` 同样回退 `baseUrl`）；
     * - 书名为空视为没有结果（Android `if (book.name.isNotBlank())`）。
     */
    internal fun detailPageSearchResult(
        source: JsonObject,
        body: String,
        responseUrl: String,
        book: BookContext?,
    ): SearchResult? {
        val details = detailsFromBody(
            source = source,
            bookUrl = responseUrl,
            responseBase = responseUrl,
            body = body,
            book = book,
            canReName = true,
            nameFallback = "",
        )
        if (details.name.isBlank()) return null
        return SearchResult(
            sourceId = details.sourceId,
            name = details.name,
            author = details.author,
            bookUrl = responseUrl,
            coverUrl = details.coverUrl,
            intro = details.intro,
            kind = details.kind,
            wordCount = details.wordCount,
            lastChapter = details.lastChapter,
            tocUrl = details.tocUrl,
            bookKind = details.bookKind,
            variables = book?.variables?.toMap().orEmpty(),
        )
    }

    /**
     * Android `BookList.kt:62` 的判定：响应地址**整串**匹配 `bookUrlPattern` 时，
     * 该响应按详情页解析。`String.matches` 是整串匹配，`Regex.matches` 语义一致；
     * 规则非法时 Android 直接抛 `PatternSyntaxException`，这里同样不吞错。
     */
    internal fun matchesBookUrlPattern(bookUrlPattern: String?, responseUrl: String): Boolean {
        if (bookUrlPattern.isNullOrBlank()) return false
        return bookUrlPattern.toRegex().matches(responseUrl)
    }

    /**
     * Android `BookList.getSearchItem`：把一条列表节点映射成搜索结果。
     *
     * **搜索与发现共用这一条路径**（Android 两个入口都调 `getSearchItem`），字段处理必须一致：
     * - 书名/作者过 `BookHelp.formatBookName` / `formatBookAuthor`；书名格式化后为空 ⇒ 整条丢弃；
     * - 简介过 `HtmlFormatter.format`（不是详情页那套 `<usehtml>` 前缀透传）；
     * - 字数过 `wordCountFormat`；分类是 `getStringList` 的逗号拼接结果；
     * - 书链：非空结果按 [responseBase] 补全，取不到时回退 [fallbackBookUrl]。
     *
     * @param body 该页原始响应体（规则求值的 content 上下文）
     * @param responseBase 相对链接与 JS `baseUrl` 的基准（`data:` 载荷退回书源地址）
     * @param fallbackBookUrl 规则取不到书链时的兜底地址（Android `if (isEmpty) baseUrl`）
     */
    private fun searchItemFromNode(
        source: JsonObject,
        sourceKey: String,
        rule: JsonObject,
        item: NodeValue,
        body: String,
        responseBase: String,
        fallbackBookUrl: String,
        /**
         * 该响应内所有条目/字段共享的变量表（Android `BookList.analyzeBookList` 里
         * 同一个 AnalyzeRule 实例贯穿所有行与字段，`@put` 写进去的值后面都能 `@get`）。
         */
        variables: MutableMap<String, String> = mutableMapOf(),
    ): SearchResult? {
        // 单字段失败只丢该字段：JS 中断/取消必须继续向上抛，其余异常吞掉（Android 同语义）。
        fun optionalField(extract: () -> String?): String? = try {
            extract()
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            if (Thread.currentThread().isInterrupted) {
                Thread.currentThread().interrupt()
                throw InterruptedException()
            }
            null
        }
        val extractedBookUrl = item.value(
            rule.string("bookUrl"),
            jsSandbox,
            body,
            responseBase,
            variables,
            urlExtractionMode = NodeValue.UrlExtractionMode.FIRST_HTML,
        )?.absolute(responseBase)
        val url = extractedBookUrl?.takeIf { it.isNotBlank() } ?: fallbackBookUrl
        val name = formatBookName(item.value(rule.string("name"), jsSandbox, body, responseBase, variables))
        if (name.isEmpty()) return null
        return SearchResult(
            sourceId = sourceKey,
            name = name,
            author = formatBookAuthor(item.value(rule.string("author"), jsSandbox, body, responseBase, variables))
                .takeIf { it.isNotBlank() },
            bookUrl = url,
            coverUrl = optionalField {
                item.value(rule.string("coverUrl"), jsSandbox, body, responseBase, variables)?.absolute(responseBase)
            },
            intro = optionalField {
                formatSearchIntro(item.value(rule.string("intro"), jsSandbox, body, responseBase, variables))
            },
            // Android `searchBook.kind = getStringList(ruleKind)?.joinToString(",")`。
            kind = optionalField {
                item.valueList(rule.string("kind"), jsSandbox, body, responseBase, variables)?.joinToString(",")
            },
            wordCount = optionalField {
                formatWordCount(item.value(rule.string("wordCount"), jsSandbox, body, responseBase, variables))
            },
            lastChapter = optionalField {
                item.value(rule.string("lastChapter"), jsSandbox, body, responseBase, variables)
            },
            // 服务端附加字段（Android `SearchBook.tocUrl` 由详情页回填，聚合源需要搜索结果直接带上）。
            tocUrl = item.value(
                rule.string("tocUrl"),
                jsSandbox,
                body,
                responseBase,
                variables,
                urlExtractionMode = NodeValue.UrlExtractionMode.FIRST_HTML,
            )?.absolute(responseBase),
            bookKind = resolveBookKind(source, url),
            // Android `SearchBook.variable`：同一响应内 `@put` 的变量随结果带出，
            // `reGetBook` 精确搜索后据此回填书籍变量。
            variables = variables.toMap(),
        )
    }

    /**
     * 解析书源的发现分类树结构。
     *
     * 支持三种生态形式：
     * 1. 包含 <js> 或 @js: 的沙箱脚本求值；
     * 2. JSON 数组/树形结构；
     * 3. 经典多行纯文本（以 :: 或 && 分隔标题与 URL，支持层级缩进或平铺）。
     */
    fun exploreCategories(sourceJson: String): List<ExploreCategory> {
        val source = sourceJson.objectValue()
        val rawExploreUrl = source.string("exploreUrl")?.trim() ?: return emptyList()
        if (rawExploreUrl.isBlank()) return emptyList()
        val sourceUrl = source.string("bookSourceUrl") ?: ""
        val execContext = sourceContext(source, sourceUrl)

        val evaluated = jsSandbox.withSourceContext(execContext) {
            if (rawExploreUrl.trimStart().startsWith("@js:") || rawExploreUrl.trimStart().startsWith("js:") || rawExploreUrl.contains("<js>")) {
                val jsCode = if (rawExploreUrl.contains("<js>")) {
                    rawExploreUrl.substringAfter("<js>").substringBefore("</js>")
                } else {
                    rawExploreUrl.trimStart().removePrefix("@js:").removePrefix("js:")
                }
                jsSandbox.eval(jsCode, mapOf("baseUrl" to sourceUrl, "sourceId" to sourceUrl), execContext) ?: ""
            } else {
                rawExploreUrl
            }
        }.trim()

        if (evaluated.isBlank()) return emptyList()
        return parseExploreCategoriesText(evaluated, sourceUrl)
    }

    private fun parseExploreCategoriesText(text: String, baseUrl: String): List<ExploreCategory> {
        val trimmed = text.trim()
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            val jsonCategories = runCatching {
                val element = json.parseToJsonElement(trimmed)
                if (element is JsonArray) {
                    parseJsonCategories(element, baseUrl)
                } else null
            }.getOrNull()
            if (!jsonCategories.isNullOrEmpty()) {
                return jsonCategories
            }
        }
        return parseLineBasedCategories(text, baseUrl)
    }

    private fun parseJsonCategories(array: JsonArray, baseUrl: String): List<ExploreCategory> {
        return array.mapNotNull { elem ->
            if (elem !is JsonObject) return@mapNotNull null
            val title = elem.string("title") ?: elem.string("name") ?: return@mapNotNull null
            val urlElem = elem["url"]
            if (urlElem is JsonArray) {
                val sub = parseJsonCategories(urlElem, baseUrl)
                ExploreCategory(title = title, url = null, subCategories = sub)
            } else {
                val rawUrl = (urlElem as? JsonPrimitive)?.contentOrNull
                val subArray = (elem["subCategories"] ?: elem["children"] ?: elem["list"] ?: elem["items"]) as? JsonArray
                val sub = if (subArray != null) parseJsonCategories(subArray, baseUrl) else emptyList()
                ExploreCategory(
                    title = title,
                    url = rawUrl?.takeIf { it.isNotBlank() },
                    subCategories = sub,
                )
            }
        }
    }

    private fun parseLineBasedCategories(text: String, baseUrl: String): List<ExploreCategory> {
        val lines = text.lines()
        val result = mutableListOf<ExploreCategory>()
        var currentGroup: String? = null
        val currentGroupItems = mutableListOf<ExploreCategory>()

        fun flushGroup() {
            if (currentGroup != null) {
                if (currentGroupItems.isNotEmpty()) {
                    result.add(ExploreCategory(title = currentGroup!!, url = null, subCategories = currentGroupItems.toList()))
                    currentGroupItems.clear()
                } else {
                    result.add(ExploreCategory(title = currentGroup!!, url = null))
                }
                currentGroup = null
            }
        }

        for (line in lines) {
            val trimmedLine = line.trim()
            if (trimmedLine.isBlank()) continue

            val separator = when {
                line.contains("::") -> "::"
                line.contains("&&") -> "&&"
                else -> null
            }

            if (separator != null) {
                val parts = line.split(separator)
                val title = parts[0].trim()
                val url = if (parts.size > 1) {
                    val rawUrlPart = parts[1].trim()
                    rawUrlPart.takeIf { it.isNotBlank() }
                } else null

                val hasIndent = line.startsWith(" ") || line.startsWith("\t") || line.startsWith("　")
                val item = ExploreCategory(title = title, url = url)

                if (hasIndent && currentGroup != null) {
                    currentGroupItems.add(item)
                } else if (currentGroup != null) {
                    currentGroupItems.add(item)
                } else {
                    result.add(item)
                }
            } else {
                flushGroup()
                currentGroup = trimmedLine
            }
        }
        flushGroup()
        return result
    }

    /**
     * 根据分类 URL 获取发现书籍列表。
     *
     * 遵循 Legado 生态规范：优先使用 ruleExplore，若为空自动回退至 ruleSearch。
     */
    fun exploreBooks(sourceJson: String, exploreUrl: String, page: Int = 1): List<SearchResult> {
        val source = sourceJson.objectValue()
        val sourceKey = sourceId(source)
        val sourceUrl = sourceBaseUrl(source)
        val execContext = sourceContext(source, sourceKey)

        return jsSandbox.withSourceContext(execContext) {
            val evaluatedUrl = if (exploreUrl.trimStart().startsWith("@js:") || exploreUrl.trimStart().startsWith("js:") || exploreUrl.contains("<js>")) {
                val jsCode = if (exploreUrl.contains("<js>")) {
                    exploreUrl.substringAfter("<js>").substringBefore("</js>")
                } else {
                    exploreUrl.trimStart().removePrefix("@js:").removePrefix("js:")
                }
                jsSandbox.eval(jsCode, mapOf("page" to page, "baseUrl" to sourceUrl, "sourceId" to sourceKey), execContext)
                    ?: throw RuleExecutionException("exploreUrl JS 计算未返回有效地址：${execContext.lastError ?: "脚本无返回值"}")
            } else {
                exploreUrl
            }

            // Android `AnalyzeUrl.replaceKeyPageJs`：发现地址与搜索/目录/正文一样，先按 JS
            // 求值所有 `{{...}}`（绑定 page/baseUrl/source…），再做 `<1,2,3>` 页数候选替换。
            // 旧实现只认 `{{page}}/{{page+1}}/{{page-1}}` 三个字面量，像
            // `index{{page - 1 == 0 ? '': '_'+page}}.html`（八叉书库）会整条残留下来，
            // 请求前直接报「URL 格式无效或包含未解析变量」。
            val renderedUrl = renderTemplate(
                evaluatedUrl,
                keyword = null,
                page = page,
                baseUrl = sourceUrl,
                execContext = execContext,
                encodeKeyword = false,
            )

            val (urlTemplate, options) = splitUrlOptions(renderedUrl)
            val mergedOptions = mergeOptions(parseSourceHeaders(source, sourceUrl), options)
            val rendered = urlTemplate.absolute(sourceUrl)
            // Android `BookList.analyzeBookList(baseUrl = res.url, ...)`：相对链接一律按**响应**
            // 的最终地址补全，重定向过的发现页才能取到正确的书链。
            val response = fetchResponse(rendered, sourceId = sourceKey, source = source, options = mergedOptions)
            val body = response.body

            val ruleExplore = source.objectValue("ruleExplore")
            val ruleSearch = source.objectValue("ruleSearch")
            // Android `BookList.analyzeBookList` 的规则选择：
            // ruleExplore.bookList 非空 → ruleExplore；否则一律落回 ruleSearch（即使它也为空）。
            val rule = ruleExplore?.takeIf { !it.string("bookList").isNullOrBlank() }
                ?: ruleSearch
                ?: JsonObject(emptyMap())
            val bookUrlPattern = source.string("bookUrlPattern")?.trim()?.takeIf { it.isNotBlank() }
            val listRule = rule.string("bookList").orEmpty()
            val responseBase = resolutionBase(source, response.url)
            val items = if (listRule.isBlank()) emptyList()
            else if (isJsRule(listRule)) jsListNodes(NodeValue.document(body), listRule, body, responseBase)
            else nodes(body, listRule)
            val resultVariables = mutableMapOf<String, String>()
            val results = items.mapNotNull { item ->
                searchItemFromNode(
                    source = source,
                    sourceKey = sourceKey,
                    rule = rule,
                    item = item,
                    body = body,
                    responseBase = responseBase,
                    // Android `BookList.getSearchItem`：书链为空时兜底用响应地址。
                    fallbackBookUrl = response.url,
                    variables = resultVariables,
                )
            }
            // Android 对搜索与发现一视同仁：列表为空且没有 bookUrlPattern 时按详情页解析单本。
            if (results.isEmpty() && bookUrlPattern == null) {
                listOfNotNull(detailPageSearchResult(source, body, response.url, book = null))
            } else {
                results
            }
        }
    }

    /**
     * 构造当前书源的 JS 执行上下文。与 Android getShareScope 一致，共享脚本库只来自
     * 书源 `jsLib`；`loginUrl` 是登录专用脚本，只在显式登录 UI/action 路径注入。
     */
    internal fun sourceContext(source: JsonObject, sourceUrl: String?, book: BookContext? = null): JsExecutionContext {
        val library = source.string("jsLib")?.takeIf { it.isNotBlank() }?.let(::resolveJsLibrary)
        // 书籍上下文一并注入：书源 JS 里的 `book.getVariable('custom')`（听书音色）就靠它。
        // 传 null 时保持原行为（各字段为空串），搜索等"还没有具体书"的场景走这条。
        return JsExecutionContext(
            sourceId = sourceUrl,
            // Android `java.getTag()` / `source.bookSourceName` 都取书源名；桥接层文件族还要用整份书源取 header。
            sourceName = source.string("bookSourceName"),
            sourceComment = source.string("bookSourceComment"),
            sourceJson = source,
            database = database,
            jsLib = library?.text,
            jsLibError = library?.error,
            bookUrl = book?.bookUrl,
            bookName = book?.name,
            bookAuthor = book?.author,
            bookTocUrl = book?.tocUrl,
            bookType = book?.numericType,
            bookKind = book?.kind,
            bookVariables = book?.variables ?: mutableMapOf(),
            useReplaceRule = book?.useReplaceRule ?: true,
        )
    }

    /** jsLib 展开结果：要么是可执行脚本文本，要么是失败原因（不会两者都为空）。 */
    private data class ResolvedJsLibrary(val text: String?, val error: String? = null)

    private class CachedJsLibFile(val text: String?, val expiresAt: Long)

    /**
     * 展开书源 `jsLib`。
     *
     * Android `SharedJsScope.getScope`：`jsLib` 是 JSON 对象时，**按值逐个下载**
     * 绝对地址里的 JS 文件并在同一作用域内求值（例：`{"utils":"https://host/utils.js"}`，
     * 规则里就能直接调用 utils.js 定义的函数）；非 URL 的值直接忽略。
     * 下载失败时 Android 抛 `下载jsLib-URL失败`，这里同样把整段 jsLib 判失败。
     *
     * 展开结果与文件内容都做进程内缓存：Android 用 `LruCache`（作用域）+ `ACache`（文件），
     * 否则每条规则都要重新下载一次工具库。
     */
    private fun resolveJsLibrary(jsLib: String): ResolvedJsLibrary {
        expandedJsLibCache[jsLib]?.let { return it }
        val trimmed = jsLib.trim()
        val parsed = if (trimmed.startsWith("{")) {
            runCatching { Json.parseToJsonElement(trimmed).jsonObject }.getOrNull()
        } else {
            null
        }
        // 非 JSON 对象：Android 直接把整段 jsLib 当脚本求值（含空对象 `{}` 之外的一切写法）。
        if (parsed == null) return ResolvedJsLibrary(jsLib).also { expandedJsLibCache[jsLib] = it }

        val parts = mutableListOf<String>()
        for ((_, value) in parsed) {
            val url = (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
            // Android `value.isAbsUrl()`：只下载绝对地址，其他值忽略。
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) continue
            val text = downloadJsLibFile(url)
                ?: return ResolvedJsLibrary(null, "下载jsLib-${url}失败").also {
                    expandedJsLibCache[jsLib] = it
                }
            parts += text
        }
        return ResolvedJsLibrary(parts.joinToString("\n")).also { expandedJsLibCache[jsLib] = it }
    }

    /** 下载 jsLib 里引用的 JS 文件（Android `okHttpClient.newCallStrResponse`），带 TTL 缓存。 */
    private fun downloadJsLibFile(url: String): String? {
        val now = System.currentTimeMillis()
        jsLibFileCache[url]?.let { cached -> if (cached.expiresAt > now) return cached.text }
        val text = runCatching {
            val uri = parseUri(url)
            val response = sendOnce(buildRequest(uri, "GET", emptyMap(), null, UrlOptions()))
            if (response.status !in 200..299) return@runCatching null
            val contentType = response.headers.entries
                .firstOrNull { it.key.equals("content-type", true) }?.value?.joinToString(", ").orEmpty()
            val contentEncoding = response.headers.entries
                .firstOrNull { it.key.equals("content-encoding", true) }?.value?.joinToString(", ").orEmpty()
            val bytes = decompressBody(response.bytes, contentEncoding)
            bytes.toString(sourceResponseCharset(resolveCharset(bytes, contentType)))
        }.getOrNull()
        val ttl = if (text == null) JS_LIB_FAILURE_TTL_MS else JS_LIB_CACHE_TTL_MS
        if (jsLibFileCache.size > JS_LIB_CACHE_MAX_ENTRIES) jsLibFileCache.clear()
        jsLibFileCache[url] = CachedJsLibFile(text, now + ttl)
        return text
    }

    /** Android BaseSource.getLoginJs：对原始非空文本做精确前缀剥离；不做网址/JS 形态猜测。 */
    internal fun getLoginJs(source: JsonObject): String? {
        val loginUrl = source.string("loginUrl")?.takeIf { it.isNotBlank() } ?: return null
        return when {
            loginUrl.startsWith("@js:") -> loginUrl.substring(4)
            loginUrl.startsWith("<js>") -> loginUrl.substring(4, loginUrl.lastIndexOf('<'))
            else -> loginUrl
        }
    }


    internal fun JsonObject.flag(key: String): Boolean? = (get(key) as? JsonPrimitive)?.let {
        if (it.isString) it.content.lowercase() != "false" else it.content == "true"
    }


    internal fun nodes(
        body: String,
        rule: String,
        baseUrl: String? = null,
        variables: MutableMap<String, String> = mutableMapOf(),
    ): List<NodeValue> =
        NodeValue.document(body).select(rule, jsSandbox, body, baseUrl, variables)

    /**
     * 把 Legado 的 `@` 链式选择器翻译成 CSS 选择器。
     *
     * 必须翻译的三类语法（缺一类就会**静默匹配 0 个元素**，表现为「目录 0 章」）：
     * 1. `id.xxx`   → `#xxx`      （旧实现直接透传，而 `id.list` 不是合法 CSS ⇒ 0 匹配）
     * 2. `tag.xxx`  → `xxx`       （旧实现只处理了后接 `.数字` 的形式，`tag.p` 会残留前缀）
     * 3. `xxx!0:1:2` → 排除多个下标（旧实现只认单个数字，多下标直接丢失排除语义）
     *
     * 兼容性示例：`id.list@dd!0:1:2:3:4:5:6:7:8` 若错误处理会产出 `id.list dd`，
     * Jsoup 匹配 **0** 个；正确应为 `#list dd`，匹配 **89** 个。
     */
    internal fun String.css(): String {
        val clean = removePrefix("@css:").trim()
        val parts = clean.split("@")
        val cssParts = mutableListOf<String>()
        for (part in parts) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed in setOf("text", "href", "src", "content", "html", "textNodes", "textNode")) break
            if (trimmed.startsWith("attr(") || trimmed.startsWith("text(") || trimmed.startsWith("all")) break
            if ("!" in trimmed) {
                val (rawTag, notIndex) = trimmed.split("!", limit = 2)
                val tag = translateLegadoSelector(rawTag.trim())
                // `!0:1:2` —— 排除多个下标（Legado 用冒号分隔）；单个 `!0` 也要支持
                val excluded = notIndex.split(":").mapNotNull { it.trim().toIntOrNull() }.distinct()
                cssParts.add(
                    if (excluded.isEmpty()) tag
                    else excluded.joinToString("") { "$tag:not(:nth-child(${it + 1}))" }
                )
            } else if (trimmed.startsWith("class.")) {
                val cls = trimmed.removePrefix("class.")
                if ("." in cls) {
                    val (cName, idxStr) = cls.split(".", limit = 2)
                    val idx = idxStr.toIntOrNull()
                    if (idx != null) cssParts.add(".$cName:nth-of-type(${idx + 1})") else cssParts.add(".$cls")
                } else {
                    cssParts.add(".$cls")
                }
            } else if (trimmed.matches(Regex("^[a-zA-Z0-9-]+\\.\\d+$"))) {
                val (tag, idxStr) = trimmed.split(".", limit = 2)
                val idx = idxStr.toIntOrNull()
                if (idx != null) cssParts.add("$tag:nth-of-type(${idx + 1})") else cssParts.add(trimmed)
            } else {
                cssParts.add(translateLegadoSelector(trimmed))
            }
        }
        return if (cssParts.isEmpty()) clean else cssParts.joinToString(" ")
    }

    internal fun translateLegadoSelector(selector: String): String = translateSelector(selector)
    /**
     * 正文清洗：先删除 script/style，再把 Android 的块级包装标签边界转成换行，
     * 保留其中的正文文本；随后剥离其余标签语法。不存在二次 fallback 路径。
     *
     * ## 正文插图（`<img>`）为什么必须先"摘走"再放回
     * 旧实现把所有标签一并剥掉 ⇒ **正文里的插图彻底消失**（用户报「添加书籍正文插图功能」）。
     * 但直接把 `<img …>` 留在待清洗文本里也不行：块级边界转换、`<[^>]+>` 剥离、
     * 实体反转义都会把它撕坏（属性里的 `onerror=…` 甚至会变成可见正文）。
     * 所以：先按 [IllustrationMarkup] 的判据把**安全的插图**换成独占一行的占位标记，
     * 文本清洗照旧跑，最后按行把占位标记换回**我们自己重建**的 `<img src="…" alt="…">`。
     *
     * 安全性由「重建」保证：只保留 `src`/`alt`（自转义），上游的 `on*`/`style`/`srcset`
     * 一个都进不来；`data:`/`javascript:` 之类非 http(s) 地址整条丢弃。
     *
     * @param baseUrl 章节页地址（相对/协议相对插图地址的补全基准）；聚合源 `data:` 载荷传 null
     */
    internal fun String.cleanContent(baseUrl: String? = null): String {
        val illustrations = mutableListOf<String>()
        val masked = IllustrationMarkup.IMG_TAG.replace(this) { match ->
            val safe = IllustrationMarkup.safeTag(match.value, baseUrl)
            if (safe == null) {
                ""
            } else {
                illustrations += safe
                "\n${IllustrationMarkup.slotMarker(illustrations.size - 1)}\n"
            }
        }
        // 占位行独占一行 ⇒ 清洗完成后按行换回插图标签（占位标记里没有任何标签字符，不会被清洗吃掉）
        fun String.restoreIllustrations(): String {
            if (illustrations.isEmpty()) return this
            return this.lines()
                .map { line -> IllustrationMarkup.slotIndex(line)?.let { illustrations.getOrNull(it) } ?: line.trim() }
                .filter { it.isNotBlank() }
                .joinToString("\n\n")
        }
        val structuralTagsRemoved = masked
            .replace(Regex("(?i)<script[\\s\\S]*?</script>"), "")
            .replace(Regex("(?i)<style[\\s\\S]*?</style>"), "")
            .replace(Regex("(&nbsp;)+"), " ")
            .replace(Regex("(&ensp;|&emsp;)"), " ")
            .replace(Regex("(&thinsp;|&zwnj;|&zwj;|\u2009|\u200C|\u200D)"), "")
            .replace(Regex("</?(?:div|p|br|hr|h\\d|article|dd|dl)[^>]*>"), "\n")
            .replace(Regex("<!--[^>]*-->"), "")
            .replace(Regex("</?(?!img)[a-zA-Z]+(?=[ >])[^<>]*>"), "")
            .replace(Regex("\\s*\\n+\\s*"), "\n　　")
            .replace(Regex("^[\\n\\s]+"), "　　")
            .replace(Regex("[\\n\\s]+$"), "")
            .let { org.jsoup.parser.Parser.unescapeEntities(it, false) }
            .lines().map { it.trim() }.filter { it.isNotBlank() }.joinToString("\n\n")
        return structuralTagsRemoved.restoreIllustrations()
    }
    internal fun String.absolute(base: String, normalizeAndroidOptionSeparator: Boolean = false): String = try {
        val cleanBase = base.substringBefore(",").substringBefore("##").substringBefore("#").trim()
        if (startsWith("data:", true)) {
            this
        } else if (startsWith("javascript")) {
            // Android `NetworkUtils.getAbsoluteURL`：`javascript:void(0)` 这类**伪链接返回空串**，
            // 让调用方走「链接缺失」的兜底（否则会把伪协议当成真实地址去请求/落库）。
            ""
        } else if (cleanBase.startsWith("http://", ignoreCase = true) || cleanBase.startsWith("https://", ignoreCase = true)) {
            val separator = androidOptionSeparator.find(this)
            if (normalizeAndroidOptionSeparator && separator != null) {
                URI(cleanBase).resolve(substring(0, separator.range.first).trim()).toString() + "," + substring(separator.range.last + 1)
            } else {
                val (url, options) = SourceUrlOptions.split(this)
                val resolved = URI(cleanBase).resolve(url).toString()
                if (options != null) "$resolved${substring(url.length)}" else resolved
            }
        } else {
            this
        }
    } catch (_: Exception) { this }
    internal fun String.objectValue(): JsonObject = json.parseToJsonElement(this).jsonObject
    internal fun JsonObject.objectValue(key: String): JsonObject? = get(key)?.jsonObject
    internal fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

}

/**
 * Android `NetworkUtils.notNeedEncodingQuery`：query 里无需编码的字符集，
 * 用于「整段 query 是否已经编码」的快速判定（`%` 由 `%xx` 规则单独放行）。
 */
internal val QUERY_ALREADY_ENCODED_CHARS = java.util.BitSet(256).also { bits ->
    for (code in 'a'.code..'z'.code) bits.set(code)
    for (code in 'A'.code..'Z'.code) bits.set(code)
    for (code in '0'.code..'9'.code) bits.set(code)
    for (char in "!$&()*+,-./:;=?@[\\]^_`{|}~") bits.set(char.code)
}

/**
 * Android `AnalyzeUrl.queryEncoder` 的安全集：
 * `RFC3986.UNRESERVED.orNew(PercentCodec.of("!$%&()*+,/:;=?@[\\]^`{|}"))`。
 * 比 [QUERY_ALREADY_ENCODED_CHARS] 多一个 `%`、少一个 `'`。
 */
internal val QUERY_ENCODE_SAFE_CHARS = java.util.BitSet(256).also { bits ->
    for (code in 'a'.code..'z'.code) bits.set(code)
    for (code in 'A'.code..'Z'.code) bits.set(code)
    for (code in '0'.code..'9'.code) bits.set(code)
    for (char in "-._~!$%&()*+,/:;=?@[\\]^`{|}") bits.set(char.code)
}

/**
 * 对照 Android `NetworkUtils.encodedQuery`：整段文本是否已经是合法 query
 * （字符都属于 `notNeedEncodingQuery`，或 `%` 后跟两个十六进制位）。
 */
internal fun isAlreadyQueryEncoded(value: String): Boolean {
    var index = 0
    while (index < value.length) {
        if (value[index].code < 256 && QUERY_ALREADY_ENCODED_CHARS.get(value[index].code)) {
            index++
            continue
        }
        if (value[index] == '%' && index + 2 < value.length &&
            value[index + 1].isHexDigit() && value[index + 2].isHexDigit()
        ) {
            index += 3
            continue
        }
        return false
    }
    return true
}

internal val HEX_DIGITS = "0123456789ABCDEF".toCharArray()

internal const val MAX_BODY_BYTES = 4 * 1024 * 1024

/**
 * 二进制抓取上限（压缩包/字体/图片）。
 *
 * 比文本上限宽：`getZipStringContent`、`queryTTF` 这类书源会整包下载十几 MB 的素材；
 * 但仍必须有界，避免单个书源把服务端内存吃穿。
 */
internal const val MAX_BINARY_BYTES = 32 * 1024 * 1024

/** jsLib 下载缓存有效期（Android ACache 默认 4 小时，这里取同一量级）。 */
internal const val JS_LIB_CACHE_TTL_MS = 4 * 60 * 60 * 1000L

/** jsLib 下载失败后的负缓存时间：避免坏源把每次规则求值都变成一次超时等待。 */
internal const val JS_LIB_FAILURE_TTL_MS = 60 * 1000L

/** jsLib 文件缓存条数上限（Android 作用域 LruCache 为 16，文件缓存另计）。 */
internal const val JS_LIB_CACHE_MAX_ENTRIES = 64

/**
 * 正文分页上限。
 *
 * Android `BookContent.analyzeContent` 只按「下一页地址为空或已访问过」终止，没有页数上限，
 * 因此这里只作为防环之外的最后一道兜底，且**命中上限时保留已抓到的正文**而不是报错：
 * 真实站点整章几十页很常见（实测 `新御宅屋②`/`肉肉屋⑥` 单章 23 页），
 * 直接抛错会把本来能用的正文整段丢掉。
 */
internal const val MAX_PAGED_URLS = 200
internal const val MAX_LIST_ITEMS = 20000
internal const val MAX_REDIRECTS = 10

/** Android `BookSourceType.file`：只提供下载服务的书源，详情只取 `ruleBookInfo.downloadUrls`。 */
internal const val WEB_FILE_SOURCE_TYPE = 3

/** Android `Book.imgStyleFull`：图片书源没声明 `ruleContent.imageStyle` 时的默认排版。 */
internal const val IMAGE_BOOK_DEFAULT_IMAGE_STYLE = "FULL"

/** Android 默认桌面 Chrome UA（严格对照 getHeaderMap 默认值）；源 header 可覆写，仅 set 单项。 */
internal const val DEFAULT_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"

internal const val FORM_CONTENT_TYPE = "application/x-www-form-urlencoded"
/** Android `AnalyzeUrl` POST 默认 media type（`postJson`）。 */
internal const val JSON_CONTENT_TYPE = "application/json"

/** 书源脚本在 startBrowserAwait 之后自报「读不到设置结果」的文案标记（无头端必然触发，属误报）。 */
internal const val NO_SETTINGS_RESULT_MARKER = "未读取到设置结果"

/** 替代误报的如实提示：改动由内置浏览器回传通道自动保存。 */
internal const val INLINE_BROWSER_SAVE_HINT = "设置中心已在内置浏览器中打开，改动会自动保存"
