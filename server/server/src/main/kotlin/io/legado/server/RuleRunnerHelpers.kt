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
import org.mozilla.javascript.ContextFactory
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


data class BookContext(
    val sourceId: String,
    /** Android `Book.bookUrl`：`reGetBook` 精确搜索命中后会就地替换。 */
    var bookUrl: String,
    val name: String? = null,
    val author: String? = null,
    /** Android `Book.tocUrl`：`refreshTocUrl`/`reGetBook` 重解析详情后就地更新。 */
    var tocUrl: String? = null,
    /** `novel` / `comic` / `audio` / `local`（[BookKind] 的 wire 值）。 */
    val kind: String? = null,
    /** 书籍变量表（Legado `Book.variableMap`）。 */
    val variables: MutableMap<String, String> = mutableMapOf(),
    /** Legado `Book.useReplaceRule`：全局替换净化开关（默认 true=应用全局规则）。JS `setUseReplaceRule` 在执行时写它。 */
    var useReplaceRule: Boolean = true,
) {
    /** Legado 的 `Book.type`：0=文本 1=音频 2=图像（书源里 `book.type` 会按它分派）。 */
    val numericType: Int
        get() = when (kind?.lowercase()) {
            "audio" -> 1
            "comic" -> 2
            else -> 0
        }
}

/** 目录解析中间态：去重/反转/formatJs 期间完整保留 Android 章节元数据。 */

internal fun Database.bookContext(sourceId: String, bookUrl: String): BookContext {
    val shelf = getBookshelf(sourceId, bookUrl)
    return BookContext(
        sourceId = sourceId,
        bookUrl = bookUrl,
        name = shelf?.name,
        author = shelf?.author,
        tocUrl = shelf?.tocUrl,
        kind = shelf?.bookKind,
        variables = getBookVariables(sourceId, bookUrl).toMutableMap(),
        useReplaceRule = getUseReplaceRule(sourceId, bookUrl),
    )
}

/** [Database.bookContext] 的 overlay 变体：搜索后未入架的书用请求字段补齐上下文，书架已有值优先保留。 */
internal fun Database.bookContext(sourceId: String, bookUrl: String, overlay: BookContext?): BookContext {
    val shelf = getBookshelf(sourceId, bookUrl)
    val variables = getBookVariables(sourceId, bookUrl).toMutableMap()
    overlay?.variables?.forEach { (key, value) -> if (!variables.containsKey(key)) variables[key] = value }
    return BookContext(
        sourceId = sourceId,
        bookUrl = bookUrl,
        name = overlay?.name?.takeIf { it.isNotBlank() } ?: shelf?.name,
        author = overlay?.author?.takeIf { it.isNotBlank() } ?: shelf?.author,
        tocUrl = overlay?.tocUrl?.takeIf { it.isNotBlank() } ?: shelf?.tocUrl,
        kind = overlay?.kind?.takeIf { it.isNotBlank() } ?: shelf?.bookKind,
        variables = variables,
        useReplaceRule = getUseReplaceRule(sourceId, bookUrl),
    )
}

/** 书籍加载请求 → 未入架书的上下文 overlay（仅当请求携带身份字段时非空）。 */
internal fun BookRequest.toBookContextOverlay(): BookContext? {
    val hasOverlay = !tocUrl.isNullOrBlank() || !name.isNullOrBlank() || !author.isNullOrBlank() || !bookKind.isNullOrBlank() || variables.isNotEmpty()
    if (!hasOverlay) return null
    return BookContext(
        sourceId = sourceId,
        bookUrl = bookUrl,
        name = name,
        author = author,
        tocUrl = tocUrl,
        kind = bookKind,
        variables = variables.toMutableMap(),
    )
}

/** 正文请求 → 未入架书的上下文 overlay（仅当请求携带身份字段时非空）。 */
internal fun ContentRequest.toBookContextOverlay(bookUrl: String): BookContext? {
    val hasOverlay = !bookName.isNullOrBlank() || !bookAuthor.isNullOrBlank() || !bookKind.isNullOrBlank() || variables.isNotEmpty()
    if (!hasOverlay) return null
    return BookContext(
        sourceId = sourceId,
        bookUrl = bookUrl,
        name = bookName,
        author = bookAuthor,
        kind = bookKind,
        variables = variables.toMutableMap(),
    )
}

/**
 * 把规则执行期间对书籍变量的修改落库（Legado 里 `book.putVariable(...)` 会随 `saveBook` 落库）。
 *
 * **只在真的变了才写**：正文/目录每次都要跑规则，无脑写库会让高频路径多出无谓的写事务。
 */
internal fun Database.persistBookVariables(book: BookContext) {
    if (getBookVariables(book.sourceId, book.bookUrl) != book.variables) {
        saveBookVariables(book.sourceId, book.bookUrl, book.variables)
    }
}

internal val androidOptionSeparator = Regex("\\s*,\\s*(?=\\{)")

/**
 * 解析搜索/详情响应需要暴露给前端的书籍类型。
 *
 * 已在书架上的记录优先复用数据库里的类型；未入架的书则按书自身 URL 载荷，
 * 最后回退到书源声明。这样搜索页直接开书与书架开书使用同一套判定语义。
 */
internal fun resolveBookKind(source: JsonObject, bookUrl: String, book: BookContext? = null): String? {
    val explicit = book?.kind?.trim()?.lowercase()?.takeIf { it == "novel" || it == "comic" || it == "audio" }
    return BookKind.resolveOrNull(explicit, bookUrl, source.toString())
}

/**
 * 书源的 `bookSourceType`（Legado `BookSourceType`：0 文本 / 1 音频 / 2 图片 / 3 文件 / 4 视频）。
 *
 * 只在**书源自己声明**时才有意义；未声明一律按 0（文本）处理，
 * 与 Android 实体默认值一致。
 */
/**
 * Android `NoStackTraceException("下载链接为空")`：文件型书源的 `ruleBookInfo.downloadUrls`
 * 取不到任何链接。属于「书源结论」而不是网络/脚本故障，因此校验时不再追加 `网站失效`。
 */
internal class DownloadUrlsEmptyException : RuntimeException("下载链接为空")

internal fun JsonObject.sourceType(): Int =
    (get("bookSourceType") as? JsonPrimitive)?.contentOrNull?.trim()?.toIntOrNull() ?: 0

/**
 * 图片字节解密器（Android `ImageUtils`）：`isCover = true` 用书源 `coverDecodeJs`，
 * 否则用 `ruleContent.imageDecode`。
 *
 * 规则为空 ⇒ 构造方返回 null，调用方**跳过整段解密**（Android `ImageUtils.skipDecode`）；
 * 规则非空但脚本失败 ⇒ [decode] 返回 null，调用方必须判失败（Android 同样是「解密失败返回 null」
 * 并让图片加载失败，绝不把加密字节当图片直出）。
 */
class ImageByteDecoder internal constructor(
    private val runner: RuleRunner,
    private val sourceJson: String,
    private val isCover: Boolean,
    private val book: BookContext? = null,
) {
    fun decode(src: String, bytes: ByteArray): ByteArray? =
        runner.decodeImageBytes(sourceJson, src, bytes, isCover, book)
}

/** 一次已完成的源响应：最终 URL、解码后的 body、状态码与响应头（登录检查/后续 Chromium 通道复用）。 */
data class FetchedResponse(
    val url: String,
    val body: String,
    val status: Int,
    val headers: Map<String, List<String>>,
    val raw: Any? = null,
)

data class SourceHttpResponse(
    val status: Int,
    val headers: Map<String, List<String>>,
    val bytes: ByteArray,
    val finalUrl: URI,
)


internal class JsSourceRunner(
    private val runner: RuleRunner,
    private val source: JsonObject,
) {
    private val script = source.string("mainJs") ?: error("mainJs 缺失")

    fun search(keyword: String): List<SearchResult> {
        try {
            val rawItems = call("search", arrayOf(keyword, 1)).jsonArray()
            val results = rawItems.mapNotNull { value ->
                val book = Json.parseToJsonElement(value).jsonObject
                val url = book.string("bookUrl") ?: return@mapNotNull null
                val name = book.string("name") ?: return@mapNotNull null
                SearchResult(
                    sourceId = source.string("bookSourceUrl")!!,
                    name = name,
                    author = book.string("author"),
                    bookUrl = url,
                    coverUrl = book.string("coverUrl"),
                    intro = book.string("intro"),
                    bookKind = resolveBookKind(source, url),
                )
            }
            return results
        } catch (error: Throwable) {
            throw error
        }
    }
    fun details(bookUrl: String, book: BookContext? = null): BookDetails {
        val value = callOptional("getBookInfo", arrayOf(bookObject(bookUrl, book)))?.jsonObjectOrEmpty() ?: JsonObject(emptyMap())
        val name = sanitizeBookName(value.string("name"))
        return BookDetails(
            sourceId = source.string("bookSourceUrl")!!,
            name = name.ifBlank { "未命名书籍" },
            author = value.string("author"),
            intro = value.string("intro"),
            coverUrl = value.string("coverUrl"),
            tocUrl = value.string("tocUrl") ?: bookUrl,
            bookKind = resolveBookKind(source, bookUrl, book),
        )
    }
    fun chapters(tocUrl: String, book: BookContext? = null): List<Chapter> = call("getChapters", arrayOf(bookObject(tocUrl, book))).jsonArray().mapIndexedNotNull { index, value ->
        val chapter = Json.parseToJsonElement(value).jsonObject; val url = chapter.string("url") ?: return@mapIndexedNotNull null; Chapter(index, chapter.string("title") ?: "第 ${index + 1} 章", url)
    }
    fun content(chapterUrl: String, book: BookContext? = null): ChapterContent = ChapterContent(content = call("getContent", arrayOf(chapterObject(chapterUrl), bookObject("", book), null)).trim().also { if (it.isBlank()) throw RuleExecutionException("JS书源正文为空") })

    private fun call(name: String, args: Array<Any?>): String = callOptional(name, args) ?: throw RuleExecutionException("JS书源缺少函数 $name")
    private fun callOptional(name: String, args: Array<Any?>): String? {
        val context = object : Context() {
            override fun observeInstructionCount(instructionCount: Int) {
                SearchCancellation.ensureActive()
            }
        }.also { if (SearchCancellation.isActive()) it.setInstructionObserverThreshold(2_500) }
        ContextFactory().enterContext(context)
        try {
            context.optimizationLevel = -1; context.setClassShutter(ClassShutter { false })
            val scope = context.initSafeStandardObjects()
            ScriptableObject.putProperty(scope, "java", ajaxFunction(scope))
            context.evaluateString(scope, script, "source.js", 1, null)
            val function = ScriptableObject.getProperty(scope, name) as? Function ?: return null
            val raw = function.call(context, scope, scope, args.map { toJsValue(it, scope) }.toTypedArray())
            if (raw == null || raw == Context.getUndefinedValue()) return null
            if (raw is CharSequence) return raw.toString()
            return NativeJSON.stringify(context, scope, raw, null, null).toString()
        } catch (error: RuleExecutionException) { throw error }
        catch (error: Exception) { throw RuleExecutionException("JS书源 $name 执行失败: ${error.message}") }
        finally { Context.exit() }
    }
    private fun ajaxFunction(scope: Scriptable): NativeObject = NativeObject().also { api ->
        api.parentScope = scope
        ScriptableObject.putProperty(api, "ajax", object : BaseFunction() {
            override fun call(cx: Context, scope: Scriptable, thisObj: Scriptable, args: Array<out Any?>): Any {
                val url = args.firstOrNull()?.toString() ?: throw RuleExecutionException("ajax 缺少 URL")
                // 同 JsSandbox.jsBridge：受检异常直接冒泡会触发 Rhino 的 (Error) 强转 CCE，
                // 掩盖真实原因并击穿书源自身的 try/catch 容错。
                return try {
                    runner.fetch(url)
                } catch (error: Throwable) {
                    throw normalizeScriptThrowable(error)
                }
            }
        })
    }
    private fun toJsValue(value: Any?, scope: Scriptable): Any? = when (value) {
        is Map<*, *> -> NativeObject().also { objectValue ->
            objectValue.parentScope = scope
            value.forEach { (key, item) -> if (key is String) ScriptableObject.putProperty(objectValue, key, toJsValue(item, scope)) }
        }
        is List<*> -> Context.getCurrentContext().newArray(scope, value.map { toJsValue(it, scope) }.toTypedArray())
        else -> Context.javaToJS(value, scope)
    }
    /**
     * JS 书源（`mainJs`）看到的 `book` 对象。
     *
     * 与声明式书源的沙箱 `book` 桥接保持**同一份字段**（含 `variable` 变量表 JSON 与 `name/author/kind`），
     * 否则同一本书在两种书源形态下行为不一致 —— 这类"只在某一条路径生效"的差异最难排查。
     */
    private fun bookObject(url: String, book: BookContext? = null): Map<String, Any?> = mapOf(
        "bookUrl" to url,
        "tocUrl" to url,
        "name" to (book?.name ?: ""),
        "author" to (book?.author ?: ""),
        "kind" to (book?.kind ?: ""),
        "type" to (book?.numericType ?: 0),
        "variable" to (book?.variables?.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) } ?: ""),
        "variableMap" to (book?.variables ?: emptyMap<String, String>()),
    )
    private fun chapterObject(url: String) = mapOf("url" to url)
    private fun String.jsonArray(): List<String> = (Json.parseToJsonElement(this) as? JsonArray)?.map { it.toString() } ?: throw RuleExecutionException("JS书源返回值必须是数组")
    private fun String.jsonObjectOrEmpty(): JsonObject = runCatching { Json.parseToJsonElement(this).jsonObject }.getOrDefault(JsonObject(emptyMap()))
    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
}


/**
 * 清洗书名。
 *
 * 兼容性示例：某书源的书架条目名是
 * `"十日终焉我成魔\n第八十章 星尘归寂，余念长存"` ——
 * 目录页的规则把「最新章节标题」一并取进了书名（`id.info@h1@text` 命中了包含
 * 章节信息的标题块），导致书架显示成两行、且「书名」里混入章节名。
 *
 * 清洗策略（保守，避免误伤合法书名）：
 * 1. 仅取第一行（换行后的内容一律丢弃）；
 * 2. 折叠内部连续空白；
 * 3. 去掉首尾书名号/引号等包裹符。
 *
 * **刻意不做**「按"第X章"截断」——那会误伤本身就叫《第X章》之类的书名。
 */

internal fun sanitizeBookName(raw: String?): String {
    val text = raw ?: return ""
    // 取第一行
    val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() } ?: return ""
    return firstLine
        .replace(Regex("\\s+"), " ")
        .trim()
        .trim('《', '》', '"', '"', '\'', '「', '」')
        .trim()
}

/**
 * Android `BookHelp.formatBookName`：先去掉「作者×××」/「××× 著」尾巴，再按空白裁剪。
 *
 * 与 [sanitizeBookName] 的区别是**语义来源**：本函数用于书源规则提取结果的格式化，
 * 必须与 Android 逐字一致（搜索结果的同名合并、详情页取名都依赖它）；
 * [sanitizeBookName] 用于写入书架时的清洗，行为保持不变。
 */
internal fun formatBookName(raw: String?): String =
    (raw ?: "").replace(Regex("\\s+作\\s*者.*|\\s+\\S+\\s+著"), "").trim { it <= ' ' }

/** Android `BookHelp.formatBookAuthor`：去掉「作者：」前缀与「著」标记。 */
internal fun formatBookAuthor(raw: String?): String =
    (raw ?: "").replace(Regex("^\\s*作\\s*者[:：\\s]+|\\s+著"), "").trim { it <= ' ' }

/**
 * Android `BookInfo` 的简介处理：`<usehtml>`/`<md>`/`<useweb>` 前缀表示
 * 「这段简介本身就是要渲染的标记」，原样保留；其余一律 [HtmlFormatter.format] 成纯文本。
 */
internal fun formatBookIntro(raw: String?): String? {
    if (raw == null) return null
    val trimmedStart = raw.trimStart()
    if (trimmedStart.startsWith("<usehtml>") || trimmedStart.startsWith("<md>") || trimmedStart.startsWith("<useweb>")) {
        return trimmedStart
    }
    return HtmlFormatter.format(raw).takeIf { it.isNotEmpty() }
}

/**
 * Android `BookList.getSearchItem` 的简介处理：**总是**走 [HtmlFormatter.format]。
 *
 * 与详情页的 [formatBookIntro] 不同 —— `<usehtml>`/`<md>` 前缀透传只发生在
 * `BookInfo.analyzeBookInfo`，搜索/发现结果一律格式化成纯文本。
 */
internal fun formatSearchIntro(raw: String?): String? {
    if (raw == null) return null
    return HtmlFormatter.format(raw).takeIf { it.isNotEmpty() }
}

/**
 * Android `StringUtils.wordCountFormat(wc)`：纯数字才换算，`> 10000` 用一位小数 + 万字，
 * 其余原样返回（非数字内容不动，可能是「连载中」这类文案）。
 */
internal fun formatWordCount(raw: String?): String? {
    if (raw == null) return null
    val words = raw.toIntOrNull() ?: return raw
    if (words <= 0) return ""
    if (words > 10000) {
        // Android `DecimalFormat("#.#")`：最多一位小数、去掉末尾 0（20000 => "2"），
        // 且用 float 参与换算（`words * 1.0f / 10000f`）。
        val formatter = java.text.DecimalFormat("#.#", java.text.DecimalFormatSymbols(java.util.Locale.US))
        return formatter.format(words * 1.0f / 10000f.toDouble()) + "万字"
    }
    return words.toString() + "字"
}

/**
 * 把 Java 侧抛出的异常规范化为**脚本可见、可被 `catch(e)` 捕获**的 JS 错误。
 *
 * ## 背景
 * Rhino 在处理「逃逸出脚本的 Java 异常」时假定它是 `java.lang.Error` 系，
 * 会对**受检异常**执行 `(Error)` 强制转换。Kotlin 没有受检异常，桥接函数
 * 会把 `SSLHandshakeException` 这类受检异常原样放行，于是 Rhino 抛出：
 *
 * ```
 * class javax.net.ssl.SSLHandshakeException cannot be cast to class java.lang.Error
 * ```
 *
 * ## 危害（三层，均非「报错难看」）
 * 1. 真实原因（证书/握手/超时）被 `ClassCastException` 完全掩盖；
 * 2. 该 CCE 在 JS 引擎内部抛出，**书源自己的 `try{...}catch(e){}` 抓不到**，
 *    聚合源赖以容错的多节点轮询与主备线路回退被整体击穿；
 * 3. 前端只能显示这行天书，用户无从判断真实原因。
 *
 * ## 实测结论（Rhino 1.8.0，生产沙箱设置 `initSafeStandardObjects` + `ClassShutter{false}`）
 * | 抛出形式 | 可被 JS catch | `e.name` | 错误消息 |
 * | :--- | :--- | :--- | :--- |
 * | 受检异常直接冒泡 | ❌ 抛 CCE | — | — |
 * | `RuntimeException` / `Error` 包装 | ❌ 仍漏过 | — | — |
 * | `Context.throwAsScriptRuntimeEx` | ✅ | `InternalError` | **丢失真实类型名** |
 * | **`ScriptRuntime.constructError`** | ✅ | `Error` | ✅ 保留真实类型名 |
 *
 * 因此采用 `constructError`：既恢复书源容错，又让消息自解释。
 *
 * ## 业务语义异常（RuleExecutionException）同样包裹
 * Android 侧这些异常都来自 Java 方法调用：Rhino 的 `MemberBox` 会把
 * `InvocationTargetException` 包装成 `WrappedException`（RhinoException），
 * 因此书源里的 `try{ java.getString(...) }catch(e){...}` 能捕获到它。服务端桥接是
 * native 函数，异常原样抛出会直接穿过解释器（实测 `java.getString('<js>坏脚本</js>')`
 * 写在 try/catch 里依然整条失败），必须自己转成 JS 错误才与 Android 一致。
 *
 * 未被捕获时行为不变：消息照样冒泡到路由层转成 502「source_execution_failed」提示；
 * `RuleExecutionException` 的文案本身就是给人看的中文提示，因此不再加类名前缀。
 */
internal fun normalizeScriptThrowable(
    error: Throwable,
    normalizeErrorToJs: Boolean = false,
): Nothing {
    // 协程取消与致命错误（指令/时限超限的 fatal JsExecutionException 或非显式归一的 JVM Error）
    // 绝不能降级成普通 JS EcmaError：否则会被脚本 try/catch 或空搜索探测兜底静默吞掉。
    if (error is CancellationException) throw error
    if (error is JsExecutionException && error.isFatal) {
        throw error.cause ?: error
    }
    if (error is Error && !normalizeErrorToJs) throw error
    // 其余异常统一归一成 Rhino 错误（`EcmaError`）：Android 侧这些异常都来自 Java 方法调用，
    // Rhino 的 `MemberBox` 会把它们包装成 `WrappedException`（RhinoException），因此
    // 书源的 `try { java.getString(...) } catch (e) { ... }` 能捕获。服务端桥接是 native
    // 函数，异常原样抛出会直接穿过解释器（实测 `java.getString('<js>坏脚本</js>')` 在
    // try/catch 里依然整条失败），必须自己转成 JS 错误才对齐。
    //
    // 未被捕获时行为不变：上层把消息转成 502「source_execution_failed」提示。消息格式沿用
    // Rhino 的 `类名: 消息`（与 WrappedException.toString() 一致，便于定位）；业务语义异常
    // （RuleExecutionException）本身就是给人看的中文提示，保持原文不加类名前缀。
    val detail = if (error is RuleExecutionException) {
        error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    } else {
        "${error.javaClass.name}: ${error.message ?: "无详细信息"}"
    }
    throw ScriptRuntime.constructError("Error", detail) as Throwable
}

/** Android `String.isJson()`：只看首尾字符，不校验内容是否为合法 JSON。 */
internal fun String.isJsonLike(): Boolean {
    val value = trim()
    return (value.startsWith("{") && value.endsWith("}")) || (value.startsWith("[") && value.endsWith("]"))
}

/**
 * 目录/正文分页地址是否**真的可以抓取**：只认 http(s) 与 `data:`。
 *
 * 为什么必须挡：沙箱在 JS 规则无返回值时会把全局 `result` 兜回来（`fallbackToGlobalResult`），
 * 于是 `nextTocUrl: <js>JSON.parse(result).next</js>` 这种规则在**没有下一页**时会返回
 * 整段响应体。Android 那边这种值同样不会被当成 URL 请求，服务端也必须在入队前挡掉，
 * 否则会把 JSON 正文当地址去 fetch（表现为「URL 格式无效或包含未解析变量」）。
 */
internal fun String.isFetchableSourceUrl(): Boolean {
    val value = trim()
    return value.startsWith("http://", ignoreCase = true) ||
        value.startsWith("https://", ignoreCase = true) ||
        value.startsWith("data:", ignoreCase = true)
}

/** Android `String.isXml()`：同样只按首尾字符判定。 */
internal fun String.isXmlLike(): Boolean {
    val value = trim()
    return value.startsWith("<") && value.endsWith(">")
}

/**
 * 对照 Android `AnalyzeUrl.encodeParams` 编码表单 body。
 *
 * 无 charset 声明时只编码尚未编码的字段；声明 charset 时始终按该 charset
 * 重新编码。`escape` 使用 Android `EncoderUtils.escape` 的 UTF-16 `%u` 形式。
 */
