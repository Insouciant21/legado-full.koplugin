package io.legado.server

import com.jayway.jsonpath.InvalidPathException
import com.jayway.jsonpath.JsonPath
import com.jayway.jsonpath.JsonPathException
import com.jayway.jsonpath.PathNotFoundException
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


private data class ChapterDraft(
    val title: String,
    /** Android `BookChapter.url`：用于 URL-only 去重和 formatJs 身份的原始值。 */
    val rawUrl: String,
    /** 服务端 API 的既有绝对 URL；Android 的绝对化延迟到 `BookChapter.getAbsoluteURL`。 */
    val url: String,
    val isVolume: Boolean,
    val isVip: Boolean,
    val isPay: Boolean,
    val tag: String?,
    val wordCount: String?,
    val updateTime: String?,
)

/**
 * 从库里装配一本书的规则执行上下文（含书籍变量）。
 *
 * 书架里没有这本书（例如从搜索页直接进详情）时**依然返回上下文**：书名/作者取不到，
 * 但变量表可以（`getBookVariables` 会返回空表），这样行为与 Legado 一致而不会抛错。
 */

fun RuleRunner.details(
    sourceJson: String,
    bookUrl: String,
    book: BookContext? = null,
    canReName: Boolean = true,
): BookDetails {
    val source = sourceJson.objectValue()
    source.string("mainJs")?.takeIf { it.isNotBlank() }?.let { return JsSourceRunner(this, source).details(bookUrl, book) }
    val sourceKey = sourceId(source)
    val sourceUrl = sourceBaseUrl(source)
    return jsSandbox.withSourceContext(sourceContext(source, sourceKey, book)) {
        declarativeDetails(source, bookUrl, book, canReName)
    }
}

/**
 * Android `AnalyzeRule.reGetBook()` / `refreshTocUrl()` 的落地实现：在同一个书源上下文里
 * 重新解析详情页，把新的 `tocUrl` 交回目录解析继续使用（`preUpdateJs` 本身不动地址）。
 *
 * - `reGetBook`：先按 `WebBook.preciseSearchAwait` 精确搜索（书名 + 作者全等）换书链，
 *   并把命中结果的变量并回书籍变量，再解析详情；
 * - `refreshTocUrl`：直接用当前书链重解析详情（`getBookInfoAwait(..., canReName = false)`）；
 * - 搜不到书 / 详情规则失败按 Android 语义中断本次刷新；没有书籍上下文时等同 Android 的
 *   `book == null` 分支，静默返回原地址。
 */
private fun RuleRunner.resolvePreUpdateTocUrl(
    sourceJson: String,
    book: BookContext?,
    currentTocUrl: String,
    reGetBook: Boolean,
): String {
    val context = book ?: return currentTocUrl
    if (reGetBook) {
        val name = context.name.orEmpty()
        val author = context.author.orEmpty()
        val match = search(sourceJson, name)
            .firstOrNull { it.name == name && it.author.orEmpty() == author }
            ?: throw RuleExecutionException("未搜索到 $name($author) 书籍")
        context.bookUrl = match.bookUrl
        match.variables.forEach { (key, value) -> context.variables[key] = value }
    }
    val details = details(sourceJson, context.bookUrl.ifBlank { currentTocUrl }, context, canReName = false)
    val toc = details.tocUrl.takeIf { it.isNotBlank() } ?: currentTocUrl
    context.tocUrl = toc
    return toc
}

/**
 * 解析相对链接、以及交给规则的 `baseUrl` 时该用的**基准地址**。
 *
 * Android 用真实响应的最终 URL（重定向后）。`data:` 载荷是聚合源的服务端扩展：
 * 它本身是**参数载体**、不是可请求的地址，没有"最终 URL" ⇒ 退回书源地址
 * （等价于 Android `AnalyzeRule.setBaseUrl(书源地址)`）。否则载荷里的相对链接
 * 会原样留在结果里，下游（详情/目录/正文请求）必然失败。
 */
internal fun RuleRunner.resolutionBase(source: JsonObject, responseUrl: String): String =
    if (responseUrl.startsWith("data:", ignoreCase = true)) sourceBaseUrl(source) else responseUrl

/**
 * 解析 `data:;base64,<载荷>,<类型标记>` 形式的数据地址，返回解码后的载荷；非数据地址返回 null。
 *
 * 聚合类书源用它把 book_id/来源/分栏等参数从搜索结果一路带到详情、目录和正文。
 */
internal fun RuleRunner.dataUrlPayload(url: String): String? {
    val value = url.trim()
    if (!value.startsWith("data:", ignoreCase = true)) return null
    val comma = value.indexOf(',')
    if (comma < 0) return null
    val meta = value.substring(5, comma)
    var payload = value.substring(comma + 1)
    // 末尾可能跟一个类型标记（如 ,{"type":"qingtian2"}），取最后一个逗号之前的部分
    val typeIndex = payload.lastIndexOf(',')
    if (typeIndex > 0 && payload.substring(typeIndex + 1).trimStart().startsWith("{")) {
        payload = payload.substring(0, typeIndex)
    }
    return if (meta.contains("base64", ignoreCase = true)) {
        runCatching { String(java.util.Base64.getDecoder().decode(payload.trim()), Charsets.UTF_8) }
            .getOrElse { payload }
    } else {
        runCatching { java.net.URLDecoder.decode(payload, Charsets.UTF_8) }.getOrDefault(payload)
    }
}

/**
 * Android `AnalyzeRule.getElement(initRule)` 的分段语义。
 *
 * init 形如 `<js>…</js>$.data` 时 `getElement` 逐段求值，末段的 JSON 路径走
 * `AnalyzeByJSonPath.getObject`：取到的是**原始值**（对象/数组保持结构化），
 * `setContent` 后后续规则的 `result` 就是那个对象，因此源里可以直接写
 * `result.book_id` / `result.source`。🍅大灰狼聚合的目录链接规则正是这样取参：
 * 若 `result` 退化成 JSON 文本，`book_id` 变 undefined、`JSON.stringify` 直接丢掉字段，
 * 生成的 `data:` 目录地址缺参数，目录必然为空（服务端「搜索目录失效」，而书源本身可用）。
 *
 * 纯 JS 的 init 走 `evalRawJsRule`：脚本返回对象/数组时同样**不字符串化**
 * （Android `getElement` 的 `Mode.Js` 分支返回什么就是什么）；只有末段是 HTML/XPath/正则
 * 或带 `##正则` 的 init 才回到整条规则的文本求值。
 */
internal fun RuleRunner.initRuleRoot(
    initRule: String,
    baseDoc: NodeValue,
    jsSandbox: JsSandbox?,
    body: String,
    bookUrl: String,
    variables: MutableMap<String, String>,
    stopOnMissingTail: Boolean = false,
    isTail: Boolean = false,
): NodeValue? {
    if (baseDoc.hasTopLevelCombinationBeforeJs(initRule)) {
        val (separator, parts) = baseDoc.splitTopLevelAlternatives(initRule)
        if (separator == "||") {
            for (part in parts) {
                val trimmedPart = part.trim()
                if (trimmedPart.isBlank()) continue
                val candidate = if (baseDoc.hasJavaScriptChain(trimmedPart)) {
                    initRuleRoot(trimmedPart, baseDoc, jsSandbox, body, bookUrl, variables, stopOnMissingTail, isTail)
                } else {
                    baseDoc.value(trimmedPart, jsSandbox, body, bookUrl, variables, unescape = false)
                        ?.takeIf { it.isNotBlank() }
                        ?.let { NodeValue.document(it) }
                }
                if (candidate != null) return candidate
            }
            return null
        }
        return baseDoc.value(initRule, jsSandbox, body, bookUrl, variables, unescape = false)
            ?.takeIf { it.isNotBlank() }
            ?.let { NodeValue.document(it) }
    }
    val jsEnd = initRule.lastIndexOf("</js>")
    val initTail = if (jsEnd < 0) "" else initRule.substring(jsEnd + "</js>".length).trim()
    if ((initTail.isBlank() || initTail.startsWith("##")) && baseDoc.isRawJsRule(initRule)) {
        // Android `setContent(getElement(init))`：单一 JS 段的 init 直接吃脚本返回值，
        // 无正则后缀时对象/数组**不字符串化**（`JSON.parse(result)` 正是这种写法），
        // 带正则后缀时仅对前置段执行 `@put`（不误破坏 JS 字符串里的 `@put` 字面量）。
        // 脚本执行失败会抛出 JsExecutionException（由调用方按探测/正式路径区分处理），
        // 前置动态下标缺失返回 MISSING_INIT_ROOT 立即停探；正则替换产出空文本返回 EMPTY_REGEX_RESULT，
        // 探测路径下停止探测而不误回退外层文档；仅在脚本正常执行但无返回值时回退当前文档。
        val raw = baseDoc.evalRawJsRule(
            initRule,
            jsSandbox,
            body,
            bookUrl,
            variables,
            allowDynamicPropertyPreRule = isTail,
        )
        if (raw === NodeValue.MISSING_INIT_ROOT) return null
        if (raw === NodeValue.EMPTY_REGEX_RESULT) return if (stopOnMissingTail) null else baseDoc.withOwnSource()
        return raw?.let { NodeValue.document(it, baseDoc.originalSourceValue()) } ?: baseDoc.withOwnSource()
    }
    if (jsEnd < 0) {
        // 兜底：`@js:` / `js:` 之类前缀形式但带尾处理段，仍按文本链求值。
        return baseDoc.value(initRule, jsSandbox, body, bookUrl, variables, unescape = false)
            ?.takeIf { it.isNotBlank() }
            ?.let { NodeValue.document(it, baseDoc.originalSourceValue()) }
    }
    val jsSegment = initRule.substring(0, jsEnd + "</js>".length)
    val tail = initTail
    val originalSource = baseDoc.originalSourceValue()
    val (jsDoc, jsText) = if (baseDoc.isRawJsRule(jsSegment)) {
        val raw = baseDoc.evalRawJsRule(
            jsSegment,
            jsSandbox,
            body,
            bookUrl,
            variables,
            allowDynamicPropertyPreRule = isTail,
        )
        if (raw === NodeValue.MISSING_INIT_ROOT || raw === NodeValue.EMPTY_REGEX_RESULT || raw == null) return null
        if (raw is String && raw.isBlank()) return null
        val text = if (raw is String) raw else jsSandbox?.stringifyJsValue(raw).orEmpty()
        NodeValue.document(raw, originalSource) to text
    } else {
        val text = baseDoc.value(jsSegment, jsSandbox, body, bookUrl, variables, unescape = false)
            ?.takeIf { it.isNotBlank() } ?: return null
        NodeValue.document(text, originalSource) to text
    }
    if (tail.isBlank()) return jsDoc.withOwnSource()

    // 若尾部仍含 JS 链（如 `@json:$.alt@js:result`、`book{{$.suffix}}@js:result`），直接在 jsDoc 上递归求值，
    // 保持前导脚本只执行一次，并沿用原始 `src` 绑定（Android AnalyzeRule.kt:835,839）。
    if (jsDoc.hasJavaScriptChain(tail)) {
        return initRuleRoot(tail, jsDoc, jsSandbox, jsText, bookUrl, variables, stopOnMissingTail, isTail = true)
    }

    // 先在 jsResult 文档上求值尾部 @put（只执行一次，不回退到外层 baseDoc，也不重复执行 <js>）。
    val tailWithoutPut = if (tail.contains("@put:", ignoreCase = true)) {
        jsDoc.extractPutRules(tail, jsSandbox, jsText, bookUrl, variables)
    } else {
        tail
    }
    if (tailWithoutPut.isBlank()) return jsDoc.withOwnSource()

    // 对单一纯 JSON 选择器（可带尾部 `##regex`）走强类型节点读取保留对象/数组结构与 null 占位，
    // 且先分类再展开模板，避免非 JSON 尾部（CSS/XPath 等）中的模板表达式被执行两次。
    val (tailSelector, tailRegex) = jsDoc.splitRegexSuffixOutsideSyntax(tailWithoutPut)
    if (jsDoc.isSinglePlainJsonSelectorRule(tailSelector)) {
        val expandedTail = jsDoc.expandDynamicSelector(tailSelector, jsSandbox, jsText, bookUrl, variables)
        if (expandedTail.hadMissingDynamicIndex) {
            jsDoc.validateJsonSelector(expandedTail.validationPath, forceJson = true)
            return if (stopOnMissingTail) null else jsDoc.withOwnSource()
        }
        jsDoc.validateJsonSelector(expandedTail.value, forceJson = true)
        val raw = try {
            jsDoc.readJsonTailValue(expandedTail.value)
        } catch (_: PathNotFoundException) {
            null
        } catch (error: IndexOutOfBoundsException) {
            if (stopOnMissingTail) null else throw error
        } catch (error: JsonPathException) {
            if (stopOnMissingTail && error !is InvalidPathException) null else throw error
        }
        val selected = when {
            raw != null -> NodeValue.document(raw)
            stopOnMissingTail -> return null
            else -> jsDoc.withOwnSource()
        }
        if (tailRegex.isBlank()) return selected
        return jsDoc.applyRegexSuffix(selected, tailRegex, jsSandbox, jsText, bookUrl, variables)
            ?: if (stopOnMissingTail) null else selected
    }

    // 复合尾部（`||`/`&&`/`%%`）与非 JSON 尾部（HTML/CSS/XPath/正则）：直接在 jsDoc 上求值。
    return jsDoc.value(tailWithoutPut, jsSandbox, jsText, bookUrl, variables, unescape = false)
        ?.takeIf { it.isNotBlank() }
        ?.let { NodeValue.document(it) }
}

private fun RuleRunner.declarativeDetails(
    source: JsonObject,
    bookUrl: String,
    book: BookContext? = null,
    canReName: Boolean = true,
): BookDetails {
    val sourceKey = sourceId(source)
    // 聚合源把 bookUrl 当作参数载体（data:;base64,<载荷>,{"type":"qingtian"}），
    // 这类地址无法直接 HTTP 请求，需要先取出解码后的载荷交给规则。
    val dataPayload = dataUrlPayload(bookUrl)
    if (dataPayload != null) {
        return detailsFromBody(source, bookUrl, bookUrl, dataPayload, book, canReName)
    }
    val response = fetchResponse(bookUrl, sourceId = sourceKey, source = source, book = book)
    return detailsFromBody(source, bookUrl, response.url, response.body, book, canReName)
}

/**
 * 用「已经拿到的响应体」解析详情。
 *
 * 抽出来是因为搜索的详情页直出分支（Android `BookList.getInfoItem`）拿到的就是搜索响应本身，
 * 不能为了解析详情再请求一次；两条路径必须共用同一份字段语义。
 *
 * @param responseBase 相对链接基准：真实响应的最终 URL（重定向后）；data: 载荷没有网络响应，退回 bookUrl。
 * @param nameFallback 书名缺失时的占位；搜索的详情页直出分支要求「书名为空即无结果」，
 *   因此传空串（Android `BookList.getInfoItem` 用 `book.name.isNotBlank()` 判定）。
 */
private fun RuleExecutionException.isFatalSpeculativeBlocker(): Boolean =
    this is JsExecutionException && isFatal

internal fun RuleRunner.detailsFromBody(
    source: JsonObject,
    bookUrl: String,
    responseBase: String,
    body: String,
    book: BookContext?,
    canReName: Boolean,
    nameFallback: String = "未命名书籍",
): BookDetails = requireNotNull(
    parseDetailsFromBody(
        source = source,
        bookUrl = bookUrl,
        responseBase = responseBase,
        body = body,
        book = book,
        canReName = canReName,
        nameFallback = nameFallback,
        requireName = false,
        speculative = false,
    ),
)

/**
 * 解析详情正文的可空版本：供搜索/发现的「详情页解析」分支使用。
 *
 * @param requireName 为 true 时要求书名非空：若 `ruleBookInfo` 缺失或书名为空，
 *   立即返回 null，不再继续求值 `author`/`downloadUrls`/`tocUrl` 等依赖详情页结构的规则
 *   （避免空搜索响应触发 `tocUrl` JS 模板缺值报错、自定义脚本抛错或文件源 `DownloadUrlsEmptyException`）。
 * @param speculative 为 true 时表示这是「`bookList` 正常执行但结果为空」后的兜底探测
 *   （Android `BookList.kt:100`）：若 `init` / `name` 在非详情页响应上抛出 [RuleExecutionException]，
 *   视为响应并非详情页并返回 null，而不是把空搜索结果误报为 502 / 规则失败。
 */
internal fun RuleRunner.parseDetailsFromBody(
    source: JsonObject,
    bookUrl: String,
    responseBase: String,
    body: String,
    book: BookContext?,
    canReName: Boolean,
    nameFallback: String = "未命名书籍",
    requireName: Boolean = false,
    speculative: Boolean = false,
): BookDetails? {
    val sourceKey = sourceId(source)
    val rule = source.objectValue("ruleBookInfo")
        ?: if (requireName) return null else throw RuleExecutionException("该书源未配置 ruleBookInfo")
    val initRule = rule.string("init")
    // **必须**用 document(String)：它按首字符自动识别 JSON/HTML；
    // `NodeValue.json(String)` 会把字符串当作已解析值，JSONPath 规则一律取不到值
    // （聚合源的 data: 载荷因此整条正文/目录/详情链失效）。
    val baseDoc = NodeValue.document(body)
    // 相对链接与 JS `baseUrl` 的基准：真实响应的最终 URL；`data:` 载荷退回书源地址。
    val linkBase = resolutionBase(source, responseBase)
    // init 常写成「JS + 后置取值路径」的规则链（如 <js>…</js>$.data）：必须求值，不能当路径用。
    // 纯路径（如 $.data）仍走原有 at() 语义，避免把 JSON 对象退化成字符串。
    // Android `AnalyzeRule` 的变量表挂在 Book/Chapter/RuleData 上：`@put` 写在详情步骤里的
    // 变量（如 `author@put:{id:$.book_id}`）既是同一份详情各字段共享的，也要落进 Book 变量，
    // 后续目录/正文步骤才能用 `@get:{id}` 读到。这里直接用书籍变量表本身当求值变量表。
    val sharedVariables = book?.variables ?: mutableMapOf()
    val root = try {
        NodeValue.withToleratedEmptyJsonPath(speculative) {
            val effectiveInit = when {
                initRule.isNullOrBlank() -> ""
                baseDoc.isBlankJsPrefixRule(initRule) -> ""
                baseDoc.hasJavaScriptChain(initRule) -> initRule
                initRule.contains("@put:", ignoreCase = true) ->
                    baseDoc.extractPutRules(initRule, jsSandbox, body, linkBase, sharedVariables)
                else -> initRule
            }
            when {
                effectiveInit.isBlank() || baseDoc.isBlankJsPrefixRule(effectiveInit) -> baseDoc
                baseDoc.hasJavaScriptChain(effectiveInit) -> {
                    val resolved = initRuleRoot(
                        effectiveInit,
                        baseDoc,
                        jsSandbox,
                        body,
                        bookUrl,
                        sharedVariables,
                        stopOnMissingTail = speculative,
                    )
                    if (resolved == null && speculative) return@withToleratedEmptyJsonPath null
                    resolved ?: baseDoc
                }
                speculative -> {
                    val (initSelector, initRegex) = baseDoc.splitRegexSuffixOutsideSyntax(effectiveInit)
                    val selected = if (initSelector.isBlank()) {
                        baseDoc
                    } else {
                        val originalIsJson = baseDoc.isJsonSelectorBase(initSelector, allowDynamicProperty = true)
                        val expanded = baseDoc.expandDynamicSelector(initSelector, jsSandbox, body, linkBase, sharedVariables)
                        when {
                            expanded.value.isBlank() -> baseDoc
                            expanded.hadMissingDynamicIndex && (originalIsJson || baseDoc.isJsonSelector(expanded.validationPath)) -> {
                                baseDoc.validateJsonSelector(expanded.validationPath, forceJson = originalIsJson)
                                null
                            }
                            else -> baseDoc.atOrNull(expanded.value, forceJson = originalIsJson)
                        }
                    } ?: return@withToleratedEmptyJsonPath null
                    if (initRegex.isBlank()) {
                        selected
                    } else {
                        baseDoc.applyRegexSuffix(selected, initRegex, jsSandbox, body, linkBase, sharedVariables)
                    }
                }
                else -> {
                    val (initSelector, initRegex) = baseDoc.splitRegexSuffixOutsideSyntax(effectiveInit)
                    val expanded = baseDoc.expandRuleExpressions(initSelector, jsSandbox, body, linkBase, sharedVariables)
                    val selected = if (expanded.isBlank()) baseDoc else baseDoc.at(expanded)
                    if (initRegex.isBlank()) {
                        selected
                    } else {
                        baseDoc.applyRegexSuffix(selected, initRegex, jsSandbox, body, linkBase, sharedVariables) ?: selected
                    }
                }
            }
        }
    } catch (error: RuleExecutionException) {
        if (speculative && !error.isFatalSpeculativeBlocker()) return null
        throw error
    } ?: return null
    fun optionalValue(key: String): String? =
        runCatching { root.value(rule.string(key), jsSandbox, body, linkBase, sharedVariables) }.getOrNull()
    fun criticalValue(key: String): String? = root.value(rule.string(key), jsSandbox, body, linkBase, sharedVariables)
    // Android BookInfo：书名/作者走 BookHelp 的格式化，简介走 HtmlFormatter（或前缀透传）。
    val extractedName = try {
        NodeValue.withToleratedEmptyJsonPath(speculative) {
            formatBookName(criticalValue("name"))
        }
    } catch (error: RuleExecutionException) {
        if (speculative && !error.isFatalSpeculativeBlocker()) return null
        throw error
    }
    val contextName = book?.name?.trim().orEmpty()
    val allowRename = canReName && !rule.string("canReName").isNullOrBlank()
    val name = when {
        extractedName.isNotBlank() && (contextName.isBlank() || allowRename) -> extractedName
        contextName.isNotBlank() -> contextName
        else -> extractedName
    }
    if (requireName && name.isBlank()) return null

    val extractedAuthor = formatBookAuthor(criticalValue("author")).takeIf { it.isNotBlank() }
    val contextAuthor = book?.author?.trim().orEmpty()
    val author = when {
        extractedAuthor != null && (contextAuthor.isBlank() || allowRename) -> extractedAuthor
        contextAuthor.isNotBlank() -> contextAuthor
        else -> extractedAuthor
    }
    // Android `Book.isWebFile`（bookSourceType = file）：详情只取下载链接，
    // 没有目录链接；取不到链接时整条详情失败（BookInfo 抛「下载链接为空」）。
    val isWebFile = source.sourceType() == WEB_FILE_SOURCE_TYPE
    val downloadUrls = if (isWebFile) {
        root.valueList(rule.string("downloadUrls"), jsSandbox, body, linkBase, sharedVariables)
            .orEmpty()
            .map { it.absolute(linkBase).trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .also { if (it.isEmpty()) throw DownloadUrlsEmptyException() }
    } else {
        emptyList()
    }
    val bookKind = resolveBookKind(source, bookUrl, book)
    // Android `ReadBook.upWebBook`：`ruleContent.imageStyle` 优先；
    // 没声明且是图片书（漫画）时默认 `FULL`（整页）。
    val imageStyle = source.objectValue("ruleContent")?.string("imageStyle")?.trim()?.takeIf { it.isNotBlank() }
        ?: IMAGE_BOOK_DEFAULT_IMAGE_STYLE.takeIf { bookKind == "comic" }
    return BookDetails(
        sourceId = sourceKey,
        name = name.ifBlank { nameFallback },
        author = author, intro = formatBookIntro(optionalValue("intro")),
            kind = optionalValue("kind"),
            wordCount = optionalValue("wordCount"),
            lastChapter = optionalValue("lastChapter"),
        coverUrl = optionalValue("coverUrl")?.absolute(linkBase),
        tocUrl = if (isWebFile) "" else criticalValue("tocUrl")?.absolute(linkBase) ?: bookUrl,
        downloadUrls = downloadUrls,
        bookKind = bookKind,
        imageStyle = imageStyle,
    )
}

fun RuleRunner.chapters(
    sourceJson: String,
    tocUrl: String,
    book: BookContext? = null,
    cancellationCheck: (() -> Unit)? = null,
    runPreUpdateJs: Boolean = false,
    /**
     * Android `getChapterListAwait(isFromBookInfo=...)`：详情页规则刚解析完就顺势取目录时，
     * `preUpdateJs` 里的 `refreshTocUrl()` 只记日志跳过重解析，`reGetBook()` 也只记日志。
     */
    fromBookInfo: Boolean = false,
): List<Chapter> {
    val source = sourceJson.objectValue()
    source.string("mainJs")?.takeIf { it.isNotBlank() }?.let { return JsSourceRunner(this, source).chapters(tocUrl, book) }
    val sourceKey = sourceId(source)
    val execContext = sourceContext(source, sourceKey, book)
    return jsSandbox.withSourceContext(execContext) {
        val rule = source.objectValue("ruleToc") ?: throw RuleExecutionException("该书源未配置 ruleToc")
        // Android WebBook.runPreUpdateJs：刷新目录前先执行 ruleToc.preUpdateJs，
        // 脚本失败会中断本次刷新（Android 记日志后仍把失败往上抛），因此这里同样抛错。
        var effectiveTocUrl = tocUrl
        if (runPreUpdateJs) {
            rule.string("preUpdateJs")?.takeIf { it.isNotBlank() }?.let { preUpdateScript ->
                execContext.fromBookInfo = fromBookInfo
                execContext.inPreUpdateJs = true
                try {
                    jsSandbox.eval(preUpdateScript, execContext = execContext)
                } finally {
                    execContext.inPreUpdateJs = false
                }
                execContext.lastError?.let { message ->
                    throw RuleExecutionException("执行 preUpdateJs 失败: $message")
                }
                // Android `AnalyzeRule.reGetBook()` / `refreshTocUrl()` 本身不动地址，只置标记：
                // 真正的「换书链 + 重解析详情」在这里（同一个书源上下文内）完成。
                if (execContext.reGetBookRequested || execContext.refreshTocRequested) {
                    effectiveTocUrl = resolvePreUpdateTocUrl(
                        sourceJson = sourceJson,
                        book = book,
                        currentTocUrl = effectiveTocUrl,
                        reGetBook = execContext.reGetBookRequested,
                    )
                }
            }
        }
        val listRuleRaw = rule.string("chapterList") ?: throw RuleExecutionException("缺少 ruleToc.chapterList")
        // Android BookChapterList.kt:124-132 在 URL-only 去重（BookChapter.kt:111-118）前
        // 对整个已收集列表按 `-` 语义反转，随后按书架 reverseToc=false 再反转输出。
        val reverseOutput = listRuleRaw.trimStart().startsWith("-")
        val listRule = listRuleRaw.trimStart().removePrefix("-").removePrefix("+").trim()
        val formatJs = rule.string("formatJs")?.trim().takeUnless { it.isNullOrBlank() }
        val nextTocRule = rule.string("nextTocUrl")?.trim().takeUnless { it.isNullOrBlank() }
        val collected = mutableListOf<ChapterDraft>()
        // Android `BookChapterList`：**逐页**解析并跟随 `nextTocUrl`，直到没有下一页。
        // 目录首页与后续页共用同一条队列循环 —— 包括聚合源的 `data:` 载荷
        // （`fetchResponse` 会直接解码它），这样 data: 目录也能翻页；旧实现对
        // data: 载荷只解析第一页，`nextTocUrl` 被完全忽略。
        // 首个目录地址必须是可抓取地址（http(s) 或聚合源的 `data:` 载荷）。
        require(effectiveTocUrl.isFetchableSourceUrl()) {
            "URL 格式无效或包含未解析变量: $effectiveTocUrl"
        }
        val queue = ArrayDeque<String>()
        queue.add(effectiveTocUrl)
        val visited = LinkedHashSet<String>()
        // Android `BookChapterList.analyzeChapterList` 每个目录页建一个 AnalyzeRule，
        // 该页所有规则（列表/章节字段/nextTocUrl）共享变量表，并落在 Book 变量上。
        val stepVariables = book?.variables ?: mutableMapOf()
        while (queue.isNotEmpty() && collected.size < MAX_LIST_ITEMS) {
            val currentUrl = queue.removeFirst()
            checkTocCancelled(cancellationCheck)
            if (!visited.add(currentUrl)) continue
            val response = fetchResponse(currentUrl, sourceId = sourceKey, source = source, book = book)
            checkTocCancelled(cancellationCheck)
            // 链接基准：http(s) 用**最终响应地址**（重定向后）；`data:` 载荷没有网络响应，
            // 退回书源地址（与详情/正文路径同一套 resolutionBase 约定）。
            val pageBase = resolutionBase(source, response.url)
            val pageNodes = if (isJsRule(listRule)) {
                jsListNodes(NodeValue.document(response.body), listRule, response.body, pageBase, stepVariables)
            } else {
                nodes(response.body, listRule, pageBase, stepVariables)
            }
            collectChapters(
                rule = rule,
                nodes = pageNodes,
                body = response.body,
                baseUrl = pageBase,
                // Android BookChapterList 的 `baseUrl` 参数是**请求地址**，不是重定向后的地址。
                fallbackUrl = currentUrl,
                collected = collected,
                variables = stepVariables,
                cancellationCheck = cancellationCheck,
            )
            checkTocCancelled(cancellationCheck)
            val nextRule = nextTocRule ?: break
            val nextRaw = NodeValue.document(response.body)
                .valueList(nextRule, jsSandbox, response.body, pageBase, stepVariables).orEmpty()
            for (nextValue in nextRaw) {
                val trimmed = nextValue.trim()
                if (trimmed.isBlank()) continue
                val absolute = trimmed.absolute(pageBase).trim()
                // 只跟随**可抓取**的地址：JS 规则取不到值时沙箱会把全局 `result` 兜回来
                // （返回整段响应体），那种值不是 URL，绝不能当成下一页去请求。
                if (!absolute.isFetchableSourceUrl()) continue
                if (absolute == currentUrl || absolute == response.url ||
                    absolute in visited || queue.contains(absolute)
                ) {
                    continue
                }
                queue.add(absolute)
            }
        }
        if (collected.isEmpty()) return emptyList()
        finalizeChapters(collected, reverseOutput, formatJs, execContext)
    }
}

/** 从一页目录节点收集章节：按页最终 URL 补全并保留全部行，去重延迟到 Android 收尾路径。 */
private fun RuleRunner.collectChapters(
    rule: JsonObject,
    nodes: List<NodeValue>,
    body: String,
    /** 相对链接基准：Android `AnalyzeRule.setRedirectUrl` 的对应物（目录页最终 URL）。 */
    baseUrl: String,
    /** 规则取不到 chapterUrl 时的兜底地址：Android 用请求时的 baseUrl，而非重定向后的 URL。 */
    fallbackUrl: String = baseUrl,
    collected: MutableList<ChapterDraft>,
    /** 该目录页的共享变量表（`@put`/`@get`）；与 Android 的 AnalyzeRule 变量表同语义。 */
    variables: MutableMap<String, String> = mutableMapOf(),
    cancellationCheck: (() -> Unit)? = null,
) {
    for ((rowIndex, node) in nodes.withIndex()) {
        if (collected.size >= MAX_LIST_ITEMS) return
        checkTocCancelled(cancellationCheck)
        val title = runCatching { node.value(rule.string("chapterName"), jsSandbox, body, baseUrl, variables) }.getOrNull()
            ?.trim().orEmpty()
        if (title.isBlank()) continue
        val isVolume = runCatching { node.value(rule.string("isVolume"), jsSandbox, body, baseUrl, variables) }.getOrNull().isTrue()
        val updateTime = runCatching { node.value(rule.string("updateTime"), jsSandbox, body, baseUrl, variables) }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }
        var tag = updateTime
        var wordCount: String? = null
        if (!isVolume && tag != null) {
            Regex("(?:^|字数[：:、]?|\\s+)([0-9万千百\\.]{1,6}字)").find(tag)?.let { match ->
                wordCount = match.groupValues[1].trim()
                tag = tag?.replaceFirst(match.value, "")
            }
        }
        val rawChapterUrl = node.value(rule.string("chapterUrl"), jsSandbox, body, baseUrl, variables).orEmpty()
        // Android BookChapterList：先按「一级目录用标题 + index」/「正文用 baseUrl」兜底 url，
        // 兜底值是**原始值**（不是补全后的地址）；去重键也是它。
        val emptyUrlFallback = if (isVolume) title + rowIndex else fallbackUrl
        val rawUrl = rawChapterUrl.ifEmpty { emptyUrlFallback }
        val chapterUrl = rawChapterUrl.takeIf { it.isNotEmpty() }
            ?.trim()?.absolute(baseUrl, normalizeAndroidOptionSeparator = true).orEmpty().ifBlank {
                rawUrl
            }
        val isVip = runCatching { node.value(rule.string("isVip"), jsSandbox, body, baseUrl, variables) }.getOrNull().isTrue()
        val isPay = runCatching { node.value(rule.string("isPay"), jsSandbox, body, baseUrl, variables) }.getOrNull().isTrue()
        val entry = ChapterDraft(
            title = title,
            rawUrl = rawUrl,
            url = chapterUrl,
            isVolume = isVolume,
            isVip = isVip,
            isPay = isPay,
            tag = tag,
            wordCount = wordCount,
            updateTime = updateTime,
        )
        collected.add(entry)
        checkTocCancelled(cancellationCheck)
    }
}

/**
 * 目录取消检查：显式回调来自共用 suspend seam；否则仍响应调用线程的中断标志。
 * 回调必须在规则字段失败兜底外触发，避免被 runCatching 吞掉。
 */
private fun RuleRunner.checkTocCancelled(cancellationCheck: (() -> Unit)?) {
    if (Thread.currentThread().isInterrupted) throw CancellationException("TOC pagination interrupted")
    cancellationCheck?.invoke()
}

/** Android BookChapterList 收尾：reverse 输出、formatJs 逐章求值（失败保持原标题，不吞整次执行）。 */
private fun RuleRunner.finalizeChapters(
    collected: List<ChapterDraft>,
    reverseOutput: Boolean,
    formatJs: String?,
    execContext: JsExecutionContext,
): List<Chapter> {
    // Android `BookChapter.url`（而非延迟解析后的绝对 URL）是唯一相等键。默认先将整个列表反转后取首见项，
    // 再随书架 reverseToc=false 反转输出；`-` 跳过前置反转，两者最后都反转收尾。
    val deduped = LinkedHashMap<String, ChapterDraft>()
    if (reverseOutput) {
        for (draft in collected) deduped.putIfAbsent(draft.rawUrl, draft)
    } else {
        for (draft in collected.asReversed()) deduped.putIfAbsent(draft.rawUrl, draft)
    }
    val ordered = deduped.values.reversed()
        .mapIndexed { index, draft -> Chapter(index, draft.title, draft.url, draft.isVolume, draft.isVip, draft.isPay, draft.tag, draft.wordCount, draft.updateTime) }
    if (formatJs.isNullOrBlank()) return ordered
    val sharedBindings = NativeObject().also { ScriptableObject.putProperty(it, "gInt", 0) }
    return ordered.mapIndexed { index, chapter ->
        val chapterBridge = NativeObject().also { bridge ->
            ScriptableObject.putProperty(bridge, "title", chapter.title)
            ScriptableObject.putProperty(bridge, "url", chapter.url)
            ScriptableObject.putProperty(bridge, "bookUrl", chapter.url)
            ScriptableObject.putProperty(bridge, "isVolume", chapter.isVolume)
            ScriptableObject.putProperty(bridge, "isVip", chapter.isVip)
            ScriptableObject.putProperty(bridge, "isPay", chapter.isPay)
            ScriptableObject.putProperty(bridge, "tag", chapter.tag)
            ScriptableObject.putProperty(bridge, "wordCount", chapter.wordCount)
            ScriptableObject.putProperty(bridge, "updateTime", chapter.updateTime)
        }
        val evaluated = runCatching {
            jsSandbox.eval(
                formatJs,
                mapOf(
                    "gInt" to sharedBindings,
                    "index" to index + 1,
                    "chapter" to chapterBridge,
                    "title" to chapter.title,
                ),
                execContext,
            )
        }.getOrNull()?.trim()
            .also { if (it.isNullOrBlank()) throw RuleExecutionException("formatJs 计算失败：${execContext.lastError ?: "脚本无返回值"}") }
        if (evaluated.isNullOrBlank()) chapter else chapter.copy(title = evaluated)
    }
}

internal fun RuleRunner.isJsRule(rule: String): Boolean {
    val trimmed = rule.trimStart()
    return trimmed.startsWith("@js:") || trimmed.startsWith("js:") || (rule.contains("<js>") && rule.contains("</js>"))
}

internal fun String?.isTrue(): Boolean {
    if (isNullOrBlank() || this == "null") return false
    return !trim().matches(Regex("(?i)^(?:false|no|not|0|0\\.0)$"))
}

/** `<js>` 形式的列表规则：求值得到 JSON 数组后逐项包装成可继续取值的节点。 */
internal fun RuleRunner.jsListNodes(
    base: NodeValue,
    listRule: String,
    body: String,
    baseUrl: String,
    variables: MutableMap<String, String> = mutableMapOf(),
): List<NodeValue> {
    val pureJsRule = pureJsListScript(listRule)
    if (pureJsRule != null) {
        val jsResult = body.trimStart().takeIf { it.startsWith("{") || it.startsWith("[") }
            ?.let { runCatching { JsonPath.parse(body).json<Any>() }.getOrNull() }
            ?: body
        val evaluated = jsSandbox.evalObject(
            pureJsRule,
            mapOf("result" to jsResult, "src" to body, "baseUrl" to baseUrl),
        )
        JsoupBridge.unwrapElements(evaluated)?.let { elements ->
            return elements.take(MAX_LIST_ITEMS).map { NodeValue.html(it) }
        }
        val items = nativeListItems(evaluated)
        if (items != null) return items.map { NodeValue.json(toPlainJsValue(it)) }
    }

    // Android 这条路径是 `getElements`（列表节点），与 `getElement` 一样**不做**实体解码。
    // Android `getElements` 对单元素结果同样是一个 1 项列表（多元素才拼成 JSON 数组），
    // 因此 JSON 对象/标量结果也必须包成一项，不能当成"没有列表"丢掉。
    val json = base.value(listRule, jsSandbox, body, baseUrl, variables, unescape = false) ?: return emptyList()
    return when (val parsed = runCatching { Json.parseToJsonElement(json) }.getOrNull()) {
        null -> emptyList()
        is JsonArray -> parsed.map { NodeValue.json(it.toPlainJava()) }
        else -> listOf(NodeValue.json(parsed.toPlainJava()))
    }
}

internal fun RuleRunner.jsListNodes(
    body: String,
    listRule: String,
    rawBody: String?,
    baseUrl: String,
    variables: MutableMap<String, String> = mutableMapOf(),
): List<NodeValue> =
    jsListNodes(NodeValue.document(body), listRule, rawBody ?: body, baseUrl, variables)

/** 把 kotlinx JsonElement 转成普通 Java 结构，使 JsonPath 取值与 JS 属性访问都能正常工作。 */
internal fun JsonElement.toPlainJava(): Any? = when (this) {
    is JsonObject -> LinkedHashMap<String, Any?>().also { map -> entries.forEach { (key, value) -> map[key] = value.toPlainJava() } }
    is JsonArray -> map { it.toPlainJava() }
    is JsonPrimitive -> if (isString) content
    else content.toBooleanStrictOrNull() ?: content.toLongOrNull() ?: content.toDoubleOrNull() ?: content
    JsonNull -> null
}

internal fun RuleRunner.pureJsListScript(rule: String): String? {
    val trimmed = rule.trim()
    if (trimmed.contains("##")) return null
    return when {
        trimmed.startsWith("@js:", ignoreCase = true) -> trimmed.substring(4).trim()
        trimmed.startsWith("js:") -> trimmed.substring(3).trim()
        trimmed.startsWith("<js>") && trimmed.endsWith("</js>") ->
            trimmed.removePrefix("<js>").removeSuffix("</js>").trim()
        else -> null
    }
}

internal fun RuleRunner.nativeListItems(value: Any?): List<Any?>? = when (value) {
    null, is String, is Number, is Boolean -> null
    is NativeArray -> List(value.length.toInt()) { index -> value.get(index, value) }
    is List<*> -> value
    is Array<*> -> value.toList()
    else -> null
}

internal fun RuleRunner.toPlainJsValue(value: Any?): Any? = when (value) {
    null, is String, is Number, is Boolean -> value
    is NativeArray -> List(value.length.toInt()) { index -> toPlainJsValue(value.get(index, value)) }
    is NativeObject -> value.ids.filterIsInstance<String>().associateWith { key ->
        toPlainJsValue((value as Map<*, *>)[key])
    }
    is Map<*, *> -> value.entries.associate { (key, item) -> key.toString() to toPlainJsValue(item) }
    is Collection<*> -> value.map { toPlainJsValue(it) }
    else -> value
}

