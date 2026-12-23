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


internal class ContentTocIndex {
    class Snapshot(val revision: Long, val chapters: List<Chapter>) {
        private val byUrl = buildMap {
            chapters.forEach { chapter -> putIfAbsent(chapter.url, chapter) }
        }

        fun chapter(url: String): Chapter? = byUrl[url]
    }

    private val snapshots = mutableMapOf<Pair<String, String>, Snapshot>()

    @Synchronized
    fun load(database: Database, sourceId: String, url: String): Snapshot? {
        val key = sourceId to url
        val revision = database.tocRevision(sourceId, url) ?: return null
        snapshots[key]?.takeIf { it.revision == revision }?.let { return it }
        return Snapshot(revision, database.getTocCache(sourceId, url).orEmpty()).also {
            snapshots[key] = it
        }
    }
}

fun RuleRunner.content(
    sourceJson: String,
    chapterUrl: String,
    bookName: String? = null,
    book: BookContext? = null,
): ChapterContent = contentWithTocIndex(sourceJson, chapterUrl, bookName, book, null)

internal fun RuleRunner.contentWithTocIndex(
    sourceJson: String,
    chapterUrl: String,
    bookName: String?,
    book: BookContext?,
    tocIndex: ContentTocIndex?,
): ChapterContent {
    val source = sourceJson.objectValue()
    val sourceUrl = source.string("bookSourceUrl")
    val sourceKey = sourceId(source)
    val sourceName = source.string("bookSourceName")
    val replaceRules = database?.getEnabledReplaceRulesForScope(bookName, sourceUrl, sourceName).orEmpty()

    if (source.string("mainJs")?.isNotBlank() == true) {
        val result = JsSourceRunner(this, source).content(chapterUrl, book)
        val rawTitle = result.title
        val rawContent = result.content
        // mainJs 路径没有 book 桥接对象；开关取 BookContext 里已从库读出的值。
        if (replaceRules.isEmpty() || book?.useReplaceRule == false) return ChapterContent(rawTitle, rawContent, rawTitle, rawContent)
        val cleanedTitle = rawTitle?.let { ContentProcessor.processTitle(it, replaceRules, jsSandbox, bookName) }
        val cleanedText = ContentProcessor.processContent(rawContent, replaceRules, jsSandbox, bookName, rawTitle)
        return ChapterContent(cleanedTitle, cleanedText, rawTitle, rawContent)
    }

    val baseUrl = book?.tocUrl?.takeIf { it.isNotBlank() }
        ?: book?.bookUrl?.takeIf { it.isNotBlank() }
        ?: sourceBaseUrl(source)
    val normalizedChapterUrl = chapterUrl.absolute(baseUrl, normalizeAndroidOptionSeparator = true)
    val db = database
    val fallbackUrl = book?.tocUrl?.takeIf { it.isNotBlank() }
    val snapshot = if (tocIndex != null && db != null && book != null) {
        tocIndex.load(db, sourceKey, book.bookUrl)?.takeIf { it.chapters.isNotEmpty() }
            ?: fallbackUrl?.let { tocIndex.load(db, sourceKey, it) }
    } else {
        null
    }
    val cachedChapters = if (tocIndex == null && book != null) {
        db?.getTocCache(sourceKey, book.bookUrl)?.takeIf { it.isNotEmpty() }
            ?: fallbackUrl?.let { db?.getTocCache(sourceKey, it) }
    } else snapshot?.chapters
    val cachedChapter = if (snapshot != null) snapshot.chapter(normalizedChapterUrl)
        else cachedChapters?.firstOrNull { it.url == normalizedChapterUrl }
    val nextChapterUrl = cachedChapter?.let { current ->
        val chapters = cachedChapters.orEmpty()
        val nextChapter = chapters.getOrNull(current.index + 1)
            ?: chapters.firstOrNull()
        nextChapter?.url
    }
    val execContext = sourceContext(source, sourceKey, book).let {
        it.copy(
            chapterUrl = normalizedChapterUrl,
            chapterIndex = cachedChapter?.index,
            chapterTitle = cachedChapter?.title,
        )
    }
    return jsSandbox.withSourceContext(execContext) {
        val rule = source.objectValue("ruleContent") ?: throw RuleExecutionException("该书源未配置 ruleContent")
        val contentRule = rule.string("content")
        val nextRule = rule.string("nextContentUrl")?.trim().takeUnless { it.isNullOrBlank() }
        // Android WebBook.getContent：正文请求带着 ruleContent 的 webJs/sourceRegex
        // （`analyzeUrl.getStrResponseAwait(jsStr = contentRule.webJs, sourceRegex = contentRule.sourceRegex)`）。
        // 只有 URL 选项里带 webView 时才真正走浏览器通道，与 AnalyzeUrl.useWebView 的判定一致。
        val contentWebJs = rule.string("webJs")?.trim().takeUnless { it.isNullOrBlank() }
        val contentSourceRegex = rule.string("sourceRegex")?.trim().takeUnless { it.isNullOrBlank() }
        val dataPayload = dataUrlPayload(normalizedChapterUrl)
        val pages = mutableListOf<String>()
        // Android `BookContent.analyzeContent` 的 AnalyzeRule 变量表同样挂在 Book 上：
        // `@put`/`java.put` 写在正文规则里的变量要能被后续分页规则 `@get` 读到。
        val stepVariables = book?.variables ?: mutableMapOf()
        var titleBase: NodeValue? = null
        var titleBody = ""
        var titleBaseUrl = normalizedChapterUrl
        if (dataPayload != null) {
            // 聚合源的章节地址同样是 data: 参数载体，正文由内容规则自行取回；
            // 相对链接的基准退回书源地址（它没有可请求的最终 URL）。
            val dataBase = resolutionBase(source, normalizedChapterUrl)
            pages += NodeValue.document(dataPayload)
                .value(contentRule, jsSandbox, dataPayload, dataBase, stepVariables)?.cleanContent(dataBase).orEmpty()
            titleBase = NodeValue.document(dataPayload)
            titleBody = dataPayload
            // Android BookContent.analyzeContent 的 nextContentUrl 分页对**所有**地址一视同仁：
            // 在 data: 载荷上同样取下一页、按页求值。上一版只在 http(s) 分支里翻页，
            // 导致「正文分页」类书源的聚合实现只能拿到第一页。
            if (nextRule != null) {
                val firstPayload: String = dataPayload
                val visited = LinkedHashSet<String>()
                visited.add(normalizedChapterUrl.orEmpty())
                var currentPayload = firstPayload
                var currentBase = dataBase
                var currentUrl = normalizedChapterUrl.orEmpty()
                while (visited.size < MAX_PAGED_URLS) {
                    val pageRoot = NodeValue.document(currentPayload)
                    val nextRaw = pageRoot.value(nextRule, jsSandbox, currentPayload, currentBase, stepVariables).orEmpty()
                    val nextCandidates = nextRaw.lines().mapNotNull { line ->
                        val trimmed = line.trim()
                        if (trimmed.isBlank()) null else trimmed.absolute(currentBase, normalizeAndroidOptionSeparator = true).trim()
                    }
                    // Android BookContent：分页链回到下一章地址时停止（避免把下一章正文并入本章）。
                    if (nextChapterUrl != null && nextCandidates.size == 1 &&
                        nextCandidates.single() == nextChapterUrl
                    ) {
                        break
                    }
                    val nextValue = nextCandidates.firstOrNull { candidate ->
                        candidate.isFetchableSourceUrl() && candidate != currentUrl && candidate !in visited
                    } ?: break
                    val nextPayload = dataUrlPayload(nextValue)
                        ?: throw RuleExecutionException("正文分页地址不是 data: 载荷: ${nextValue.take(200)}")
                    visited.add(nextValue)
                    val nextBase = resolutionBase(source, nextValue)
                    val pageText = NodeValue.document(nextPayload)
                        .value(contentRule, jsSandbox, nextPayload, nextBase, stepVariables)
                        ?.cleanContent(nextBase).orEmpty()
                    if (pageText.isNotBlank()) pages += pageText
                    currentPayload = nextPayload
                    currentBase = nextBase
                    currentUrl = nextValue
                }
                // 命中兜底上限时保留已解析的页，不把整章正文判失败（Android 没有页数上限）。
            }
        } else {
            // Android AnalyzeUrl splits even unrecognized option-shaped suffixes before the
            // actual request; SourceUrlOptions remains authoritative for recognized options.
            val requestUrl = if (SourceUrlOptions.split(normalizedChapterUrl).second == null) {
                androidOptionSeparator.find(normalizedChapterUrl)?.let {
                    normalizedChapterUrl.substring(0, it.range.first).trim()
                } ?: normalizedChapterUrl
            } else {
                normalizedChapterUrl
            }
            require(requestUrl.startsWith("http://", true) || requestUrl.startsWith("https://", true)) {
                "URL 格式无效或包含未解析变量: $requestUrl"
            }
            val visited = LinkedHashSet<String>()
            val queue = ArrayDeque<String>()
            queue.add(requestUrl)
            while (queue.isNotEmpty() && visited.size < MAX_PAGED_URLS) {
                val currentUrl = queue.removeFirst()
                if (!visited.add(currentUrl)) continue
                val response = fetchResponse(
                    currentUrl,
                    sourceId = sourceKey,
                    source = source,
                    book = book,
                    webJsOverride = contentWebJs,
                    sourceRegexOverride = contentSourceRegex,
                )
                if (titleBase == null) {
                    titleBase = NodeValue.document(response.body)
                    titleBody = response.body
                    titleBaseUrl = response.url
                }
                val pageRoot = NodeValue.document(response.body)
                val pageText = pageRoot.value(contentRule, jsSandbox, response.body, response.url, stepVariables)
                    ?.cleanContent(response.url).orEmpty()
                if (pageText.isNotBlank()) pages += pageText
                if (nextRule == null) break
                val nextRaw = pageRoot.value(nextRule, jsSandbox, response.body, response.url, stepVariables).orEmpty()
                val nextCandidates = nextRaw.lines().mapNotNull { line ->
                    val trimmed = line.trim()
                    if (trimmed.isBlank()) null else trimmed.absolute(response.url).trim()
                }
                val stopsAtNextChapter = nextCandidates.size == 1 && nextCandidates.single() == nextChapterUrl
                for (absolute in nextCandidates) {
                    if (stopsAtNextChapter && absolute == nextChapterUrl) continue
                    if (!absolute.isFetchableSourceUrl()) continue
                    if (absolute == currentUrl || absolute == response.url || absolute in visited || queue.contains(absolute)) continue
                    queue.add(absolute)
                }
            }
            // 命中兜底上限时保留已抓取的页（Android 无页数上限，只有防环终止）。
        }
        // Android BookContent：各页 content join "\n" → 逐行 trim → replaceRegex 清洗。
        // <500 段落大兜底已移除：抓全站 <p> 不是规则成功，正文空必须如实失败。
        // 副文（ruleContent.subContent）在**首页文档**上求值，且先于 join/replaceRegex 追加，
        // 因此源自身的替换规则同样作用于副文 —— 与 Android BookContent 的顺序一致。
        // 说明：Android 在音频/视频书上把副文当歌词/弹幕存字段（服务端音频走 AudioFetcher，
        // 不经过这里），视频弹幕服务端不支持，故此处只覆盖在线文本的追加语义。
        rule.string("subContent")?.takeIf { it.isNotBlank() }?.let { subContentRule ->
            val firstPageDoc = titleBase
            if (firstPageDoc != null) {
                // Android 用 runCatching 包住副文求值：失败只记日志，不影响正文。
                val subContent = runCatching {
                    firstPageDoc.value(subContentRule, jsSandbox, titleBody, titleBaseUrl, stepVariables)
                }.getOrNull().orEmpty()
                if (subContent.isNotEmpty()) pages += subContent
            }
        }
        var text = pages.joinToString("\n").split('\n').joinToString("\n") { it.trim() }
        text = applyContentReplaceRegex(text, rule.string("replaceRegex"))
        if (text.isBlank()) {
            val detail = jsSandbox.lastError?.let { "，脚本异常：$it" } ?: ""
            throw RuleExecutionException("正文规则未提取到内容$detail")
        }

        val rawTitle = titleBase?.value(rule.string("title"), jsSandbox, titleBody, titleBaseUrl, stepVariables)
        val rawText = text
        var cleanedTitle = rawTitle
        var cleanedText = rawText
        // Legado ContentProcessor：`useReplace && book.getUseReplaceRule()` 双闸门。
        // 关掉时只跳过**全局**替换净化；源自身 `replaceRegex` 已在上面处理过，不受影响。
        if (execContext.useReplaceRule && replaceRules.isNotEmpty()) {
            cleanedText = ContentProcessor.processContent(rawText, replaceRules, jsSandbox, bookName, rawTitle)
            if (rawTitle != null) {
                cleanedTitle = ContentProcessor.processTitle(rawTitle, replaceRules, jsSandbox, bookName)
            }
        }
        if (book != null && book.useReplaceRule != execContext.useReplaceRule) {
            book.useReplaceRule = execContext.useReplaceRule
            book.sourceId.takeIf { it.isNotBlank() }?.let { sourceId ->
                database?.saveUseReplaceRule(sourceId, book.bookUrl, execContext.useReplaceRule)
            }
        }
        ChapterContent(cleanedTitle, cleanedText, rawTitle, rawText)
    }
}

/** Android BookContent.replaceRegex：`##regex##replacement##1`（replaceFirst）；无 `##` 时整条当删除正则（历史行为）。 */
private fun RuleRunner.applyContentReplaceRegex(text: String, replaceRegex: String?): String {
    if (replaceRegex.isNullOrBlank()) return text
    var result = text
    for (pattern in replaceRegex.split(Regex("[\r\n]+|&&")).map { it.trim() }.filter { it.isNotBlank() }) {
        result = if (pattern.contains("##")) {
            val parts = pattern.split("##")
            val regex = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: continue
            val replacement = parts.getOrNull(2) ?: ""
            val firstOnly = parts.getOrNull(3)?.trim() == "1"
            runCatching {
                if (firstOnly) result.replaceFirst(Regex(regex), replacement) else result.replace(Regex(regex), replacement)
            }.getOrDefault(result)
        } else {
            runCatching { result.replace(Regex(pattern), "") }.getOrDefault(result)
        }
    }
    return result
}

/**
 * 解析一章漫画的**有序图片 URL 清单**——方案 E · 方案 A 的解析层复用。
 *
 * 与 [content] 共享 fetch / 规则链 / JS 沙箱，**唯一差异是最后一步**：
 * `content()` 做文本净化 → 单行文本；
 * `mangaImages()` 做 URL 拆分 → 有序 URL 列表。
 *
 * @return 有序去重后的全量上游图片 URL（空列表意味着规则未提取到图片）。
 */
fun RuleRunner.mangaImages(sourceJson: String, chapterUrl: String, bookName: String? = null, book: BookContext? = null): List<String> {
    val source = sourceJson.objectValue()
    val sourceUrl = source.string("bookSourceUrl")

    // JS 书源（mainJs）：走 JsSourceRunner 取回文本，再尝试从文本中提取图片 URL
    if (source.string("mainJs")?.isNotBlank() == true) {
        val result = JsSourceRunner(this, source).content(chapterUrl)
        return splitImageUrls(result.content)
    }

    return jsSandbox.withSourceContext(
        sourceContext(source, sourceUrl, book).let { it.copy(chapterUrl = chapterUrl) },
    ) {
        val rule = source.objectValue("ruleContent") ?: throw RuleExecutionException("该书源未配置 ruleContent")
        val dataPayload = dataUrlPayload(chapterUrl)
        val body: String
        val root: NodeValue
        val chapterBase = resolutionBase(source, chapterUrl)
        if (dataPayload != null) {
            body = dataPayload
            root = NodeValue.document(dataPayload)
        } else {
            val (url, options) = splitUrlOptions(chapterUrl)
            val mergedOptions = mergeOptions(parseSourceHeaders(source, sourceUrl), options)
            body = fetchUrl(url, mergedOptions, null, sourceUrl, database)
            root = NodeValue.document(body)
        }
        val raw = root.value(rule.string("content"), jsSandbox, body, chapterBase)?.trim() ?: ""
        val urls = splitImageUrls(raw).map { it.absolute(chapterBase) }
        // 保序去重（同一张图重现时保留首次位置）
        val seen = mutableSetOf<String>()
        urls.filter { it.isNotBlank() && seen.add(it) }
    }
}

/**
 * 从规则求值所得的字符串中提取有序图片 URL。
 *
 * 三种来源（按优先级）：
 * 1. HTML 片段里的 `<img>` 标签：优先用 `data-src` / `data-original`（懒加载兼容），否则用 `src`；
 * 2. JSON 数组字符串：`["url1","url2"]`；
 * 3. 换行分隔的纯文本 URL 列表（Legado 多值选择器默认 `\n` 连接）。
 */
internal fun RuleRunner.splitImageUrls(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()

    fun cleanImageUrl(url: String): String =
        url.substringBefore(",{").substringBefore(",%7B").trim().trimEnd(',', ' ')

    // 1. 按 <img> 标签提取 src / data-src / data-original
    val doc = Jsoup.parse(raw)
    val imgs = doc.select("img")
    if (imgs.isNotEmpty()) {
        return imgs.mapNotNull { el ->
            (el.attr("data-src").takeIf { it.isNotBlank() }
                ?: el.attr("data-original").takeIf { it.isNotBlank() }
                ?: el.attr("src").takeIf { it.isNotBlank() })
                ?.let(::cleanImageUrl)
        }.filter { it.isNotBlank() }
    }

    // 2. JSON 数组字符串
    val trimmed = raw.trim()
    if (trimmed.startsWith("[")) {
        val parsed = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull() as? JsonArray
        if (parsed != null) {
            return parsed.mapNotNull { element -> (element as? JsonPrimitive)?.contentOrNull?.let(::cleanImageUrl) }.filter { it.isNotBlank() }
        }
    }

    // 3. 换行分隔（Legado 多元素 CSS / JSON 多值连接默认 "\n"）
    return raw.lines().map(::cleanImageUrl).filter { it.isNotBlank() }
}

/**
 * 抓取**媒体资源**（漫画图片 / 有声书音频）时该用的请求头：书源 `header` + 登录头 + Cookie。
 *
 * 为什么要开这个 public 口子：媒体抓取发生在 `RuleRunner` 之外（`MangaImageFetcher`），
 * 但它**必须与书源取数用同一份请求头**——漫画站/音频站的防盗链判的就是这套头，
 * 少一个 `Referer` 或 Cookie 就是整章裂图，而且不会有任何报错。
 *
 * 解析失败一律返回空表（静默降级），绝不让头解析把抓取流程打断。
 */
fun RuleRunner.mediaHeaders(sourceJson: String, sourceId: String? = null): Map<String, String> =
    runCatching { parseSourceHeaders(sourceJson.objectValue(), sourceId) }.getOrDefault(emptyMap())

/**
 * 书源的图片解密规则（Android `ImageUtils.getRuleJs`）：封面取 `coverDecodeJs`，
 * 正文图片取 `ruleContent.imageDecode`。规则为空返回 null（= 不做任何处理）。
 */
internal fun RuleRunner.imageDecodeRule(sourceJson: String, isCover: Boolean): String? = runCatching {
    val source = sourceJson.objectValue()
    val rule = if (isCover) {
        source.string("coverDecodeJs")
    } else {
        source.objectValue("ruleContent")?.string("imageDecode")
    }
    rule?.trim()?.takeIf { it.isNotBlank() }
}.getOrNull()

/** Android `NetworkUtils.getAbsoluteURL(base, url)`：给 WebJs 的 `getStringList(..., isUrl = true)` 用。 */
internal fun RuleRunner.absoluteUrl(base: String?, url: String): String =
    if (base.isNullOrBlank()) url else url.absolute(base)

/**
 * Android `SourceCallBack`：书源开了 `eventListener` 且写了 `ruleContent.callBackJs` 时，
 * 由**书架动作**触发脚本。
 *
 * 与 Android 逐条对齐：
 * - 未开 `eventListener` 或 `callBackJs` 为空 ⇒ 直接跳过（返回 false，调用方按"没拦"处理）；
 * - 绑定 `event` / `result` / `book` / `chapter`，`baseUrl` = 书源地址；
 * - 返回值按 Android `String.isTrue()` 判定（`"true"` / `"1"` 为真），供"拦截型"事件使用；
 * - 脚本抛错只当失败，**绝不把异常抛给书架动作**（Android 也只是记日志）。
 *
 * 边界：Android 里还有点击类事件（`clickCustomButton`/`clickAuthor`…）与阅读会话事件
 * （`startRead`/`saveRead`/`endRead`）——前者属于阅读界面交互，后者由阅读端（前端/插件）
 * 产生，服务端没有对应交互，因此不在服务端触发。
 */
internal fun RuleRunner.runSourceCallback(
    sourceJson: String,
    event: String,
    book: BookContext? = null,
    chapter: Chapter? = null,
    result: String? = null,
): Boolean {
    val source = runCatching { sourceJson.objectValue() }.getOrNull() ?: return false
    val listenerEnabled = (source["eventListener"] as? JsonPrimitive)?.let { value ->
        if (value.isString) value.content.equals("true", ignoreCase = true) else value.content == "true"
    } == true
    if (!listenerEnabled) return false
    val rule = source.objectValue("ruleContent")?.string("callBackJs")?.takeIf { it.isNotBlank() } ?: return false
    return runCatching {
        val execContext = sourceContext(source, sourceId(source), book).let { context ->
            if (chapter == null) {
                context
            } else {
                context.copy(
                    chapterUrl = chapter.url,
                    chapterIndex = chapter.index,
                    chapterTitle = chapter.title,
                )
            }
        }
        jsSandbox.withSourceContext(execContext) {
            jsSandbox.eval(
                rule,
                bindings = mapOf("event" to event, "result" to result),
                execContext = execContext,
            )?.isTrue() == true
        }
    }.getOrDefault(false)
}

/** 需要解密时返回解密器，规则为空返回 null（调用方据此走「不解密」的短路路径）。 */
internal fun RuleRunner.imageDecoder(sourceJson: String, isCover: Boolean, book: BookContext? = null): ImageByteDecoder? =
    imageDecodeRule(sourceJson, isCover)?.let { ImageByteDecoder(this, sourceJson, isCover, book) }

/**
 * 跑一次图片解密脚本（Android `ImageUtils.decode`）。
 *
 * 规则为空 ⇒ 原样返回入参；脚本失败或返回值不是字节 ⇒ 返回 null（判失败，不直出原始字节）。
 * 绑定与 Android 一致：`result`（字节）、`src`（图片地址）、`book`（正文图片会带书）。
 */
internal fun RuleRunner.decodeImageBytes(
    sourceJson: String,
    src: String,
    bytes: ByteArray,
    isCover: Boolean,
    book: BookContext? = null,
): ByteArray? {
    val rule = imageDecodeRule(sourceJson, isCover) ?: return bytes
    val source = sourceJson.objectValue()
    val execContext = sourceContext(source, sourceId(source), book)
    return jsSandbox.withSourceContext(execContext) {
        jsSandbox.evalImageBytes(rule, src, bytes, execContext)
    }
}

// ------------------------------------------------------------------
// 有声书（方案 G2）：章节音频地址解析
// ------------------------------------------------------------------

/**
 * 解析一章的**有序音频分段清单**——与 [mangaImages] 完全同构，只换最后一步的取值语义。
 *
 * 三种形态（G1）：
 * ① **纯文本 URL**（一行一个，Legado 多值规则默认 `\n` 连接）；
 * ② **JSON 数组**（多分段，**保序**；元素可以是字符串，也可以是 `{url, headers}` 对象）；
 * ③ **`url,{"headers":{...}}` 扩展头**（每段可带独立请求头，必须随分段一起交给 Fetcher，否则重拉 403）。
 *
 * 另额外兼容 HTML 片段里的 `<audio src>` / `<source src>`（部分源的音频规则直接给标签）。
 *
 * @return 有序分段规格；**不含上游 URL 的下发**，URL 只留在服务端（见 `AudioCache` 的 key 语义）。
 */
fun RuleRunner.audioTracks(sourceJson: String, chapterUrl: String, bookName: String? = null, book: BookContext? = null): List<AudioTrackSpec> {
    val source = sourceJson.objectValue()
    val sourceUrl = source.string("bookSourceUrl")

    // JS 书源（mainJs）：走 JsSourceRunner 取回文本，再从中提取音频地址
    if (source.string("mainJs")?.isNotBlank() == true) {
        val result = JsSourceRunner(this, source).content(chapterUrl, book)
        return normalizeTracks(splitAudioTracks(result.content), chapterUrl)
    }

    return jsSandbox.withSourceContext(
        // ⚠️ 必须带上书籍上下文：听书音色就靠源里 `book.getVariable('custom')` 读出来拼进音频地址。
        // 漏了它 ⇒ 变量永远读成空串 ⇒ 用户改了音色也**毫无变化且不报错**（实测踩过）。
        sourceContext(source, sourceUrl, book).let { it.copy(chapterUrl = chapterUrl) },
    ) {
        val rule = source.objectValue("ruleContent") ?: throw RuleExecutionException("该书源未配置 ruleContent")
        val dataPayload = dataUrlPayload(chapterUrl)
        val body: String
        val root: NodeValue
        val chapterBase = resolutionBase(source, chapterUrl)
        if (dataPayload != null) {
            body = dataPayload
            root = NodeValue.document(dataPayload)
        } else {
            val (url, options) = splitUrlOptions(chapterUrl)
            val mergedOptions = mergeOptions(parseSourceHeaders(source, sourceUrl), options)
            body = fetchUrl(url, mergedOptions, null, sourceUrl, database)
            root = NodeValue.document(body)
        }
        val raw = root.value(rule.string("content"), jsSandbox, body, chapterBase)?.trim() ?: ""
        normalizeTracks(splitAudioTracks(raw), chapterBase)
    }
}

/**
 * 把相对地址补全到章节页，并**保序去重**。
 *
 * 为什么去重：对外 key = `sha256(sourceId + '\n' + url)` 是 `audio_cache` 的主键，
 * 同一章里出现两条完全相同的地址只会互相覆盖（`segment_index` 丢失），
 * 因此与漫画清单保持同一口径（同一地址只保留首次出现的位置）。
 */
private fun RuleRunner.normalizeTracks(tracks: List<AudioTrackSpec>, chapterUrl: String): List<AudioTrackSpec> {
    val seen = mutableSetOf<String>()
    return tracks.mapNotNull { spec ->
        val url = spec.url.absolute(chapterUrl).trim()
        if (url.isBlank()) return@mapNotNull null
        if (!seen.add("$url\u0000${spec.headersJson.orEmpty()}")) return@mapNotNull null
        spec.copy(url = url)
    }
}

/**
 * 从规则求值所得的字符串里提取有序音频分段。
 *
 * 拆分顺序：JSON 数组 → HTML `<audio>/<source>` → 换行纯文本。
 * 元素级的 `url,{"headers":…}` / `{"url":…,"headers":…}` 拆解见 [parseAudioTrackItem]。
 */
internal fun RuleRunner.splitAudioTracks(raw: String?): List<AudioTrackSpec> {
    if (raw.isNullOrBlank()) return emptyList()
    val items = mutableListOf<String>()

    // ① JSON 数组：既可能是 ["url1","url2"]，也可能是 [{"url":…,"headers":…}]
    val trimmed = raw.trim()
    if (trimmed.startsWith("[")) {
        val parsed = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull() as? JsonArray
        if (parsed != null) {
            parsed.forEach { element ->
                when (element) {
                    is JsonPrimitive -> element.contentOrNull?.let { items += it }
                    // 对象形态：**整条对象**交给 parseAudioTrackItem
                    //（它才知道怎么取 `headers`；只取 url 会把每段专属头静默丢掉 ⇒ 重拉 403）
                    is JsonObject -> items += element.toString()
                    else -> Unit
                }
            }
        }
    }

    // ② HTML 片段：<audio src> / <source src>（含 <audio><source src=…></audio> 的嵌套形态）
    if (items.isEmpty()) {
        val doc = Jsoup.parse(raw)
        val selected = doc.select("audio[src], source[src]")
        if (selected.isNotEmpty()) selected.forEach { items += it.attr("src") }
    }

    // ③ 换行分隔的纯文本（Legado 多元素规则的默认连接符）
    if (items.isEmpty()) items += raw.lines()

    return items.mapNotNull(::parseAudioTrackItem)
}

/**
 * 拆解单条音频项，**同时支持两种扩展头写法**：
 * - `https://a/b.mp3,{"headers":{"Referer":"…"}}`（Legado 的 `url,{options}` 形态）
 * - `{"url":"https://a/b.mp3","headers":{"Referer":"…"}}`（对象形态）
 *
 * 认不出来就当作**裸 URL**（绝不因为"选项解析失败"而丢掉整条音频——
 * 静默丢数据比报错危险得多，而裸 URL 至少还能播）。
 */
internal fun RuleRunner.parseAudioTrackItem(rawItem: String): AudioTrackSpec? {
    val item = rawItem.trim().trim(',', ' ').removeSurrounding("\"").trim()
    if (item.isEmpty()) return null

    if (item.startsWith("{")) {
        val obj = runCatching { Json.parseToJsonElement(item).jsonObject }.getOrNull()
            ?: return AudioTrackSpec(item, null)
        val url = obj.string("url") ?: obj.string("src") ?: return null
        return AudioTrackSpec(cleanAudioUrl(url), obj["headers"]?.toString())
    }

    // `,{` 与 URL 编码后的 `,%7B` 都出现过（上游/书源会自行编码）
    val plainIndex = item.indexOf(",{").takeIf { it >= 0 } ?: Int.MAX_VALUE
    val encodedIndex = item.indexOf(",%7B", ignoreCase = true).takeIf { it >= 0 } ?: Int.MAX_VALUE
    val index = minOf(plainIndex, encodedIndex)
    if (index == Int.MAX_VALUE) return AudioTrackSpec(cleanAudioUrl(item), null)

    val url = cleanAudioUrl(item.substring(0, index))
    val optionsText = item.substring(index + 1).trim()
    val headers = runCatching {
        Json.parseToJsonElement(optionsText).jsonObject["headers"]?.toString()
    }.getOrNull()
    return AudioTrackSpec(url, headers)
}

private fun RuleRunner.cleanAudioUrl(url: String): String = url.trim().trimEnd(',', ' ')

