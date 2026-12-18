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


fun RuleRunner.parseLoginUi(
    sourceJson: String,
    evaluateViewNames: Boolean = true,
    stateKindOverride: SourceStateKind? = null,
    sourceUrlOverride: String? = null,
): List<SourceLoginUiItem> {
    val source = sourceJson.objectValue()
    val stateKind = stateKindOverride ?: inferStateKind(source)
    val sourceUrl = sourceUrlOverride ?: source.string("bookSourceUrl") ?: source.string("sourceUrl") ?: ""
    val loginUi = source.string("loginUi")
    val loginUiStr = loginUi?.trim()
    val loginUrl = source.string("loginUrl")?.trim()

    if (loginUiStr.isNullOrBlank()) {
        if (!loginUrl.isNullOrBlank() && (loginUrl.startsWith("http://") || loginUrl.startsWith("https://"))) {
            return listOf(
                SourceLoginUiItem(
                    name = "打开登录网页",
                    type = "button",
                    action = loginUrl,
                    style = FlexChildStyle(layout_flexBasisPercent = 1.0f),
                ),
            )
        }
        return emptyList()
    }

    val savedLoginInfo = database?.getSourceLoginState(sourceUrl, stateKind)?.loginInfo.orEmpty()
    val loginJs = getLoginJs(source)
    val sourceName = source.string("bookSourceName") ?: source.string("sourceName") ?: sourceUrl

    fun evalUiJs(jsExpr: String, currentResult: Map<String, String>): String? {
        // Android evalUiJs 将 getLoginJs() 与动态脚本放进同一次 evalJS，并注入 result=loginInfo。
        val mainScript = listOf("//", loginJs, jsExpr).joinToString("\n")
        val execContext = sourceContext(source, sourceUrl, stateKind = stateKind).copy(
            sourceName = sourceName,
            initialLoginInfo = currentResult.toMutableMap(),
        )
        return jsSandbox.eval(
            mainScript,
            mapOf(
                "result" to currentResult,
                "sourceId" to sourceUrl,
                "baseUrl" to sourceUrl,
                "bookSourceUrl" to sourceUrl,
            ),
            execContext,
        )
    }

    val codeStr = when {
        loginUi.startsWith("@js:") -> loginUi.substring(4)
        loginUi.startsWith("<js>") -> loginUi.substring(4, loginUi.lastIndexOf('<'))
        else -> null
    }

    val rawJson = if (codeStr != null) {
        evalUiJs(codeStr, savedLoginInfo) ?: "[]"
    } else {
        loginUi.orEmpty()
    }

    val items = runCatching {
        json.decodeFromString<List<SourceLoginUiItem>>(rawJson)
    }.getOrDefault(emptyList())

    if (!evaluateViewNames || items.isEmpty()) return items

    // 构建对齐 Android getLoginData 的初始 result 供 viewName 表达式读取
    val effectiveInfo = buildMap<String, String> {
        items.forEach { item ->
            val key = item.key ?: item.name
            if (key.isNotEmpty() && item.type != "button") {
                val existing = savedLoginInfo[key]
                if (!existing.isNullOrEmpty()) {
                    put(key, existing)
                } else if (!item.default.isNullOrEmpty()) {
                    put(key, item.default)
                } else if (item.type == "toggle" || item.type == "select") {
                    item.chars?.filterNotNull()?.firstOrNull()?.let { put(key, it) }
                }
            }
        }
        putAll(savedLoginInfo)
    }

    // 对齐 Android SourceLoginDialog：viewName 若为 3..19 字符的单引号包裹字面量则去引号，
    // 否则按 JS 表达式求值，空串显示 "null"，异常显示 "err"。
    return items.map { item ->
        val rawViewName = item.viewName ?: return@map item
        val resolved = if (rawViewName.length in 3..19 && rawViewName.first() == '\'' && rawViewName.last() == '\'') {
            rawViewName.substring(1, rawViewName.length - 1)
        } else {
            runCatching {
                evalUiJs(rawViewName, effectiveInfo)?.takeIf { it.isNotEmpty() } ?: "null"
            }.getOrElse { "err" }
        }
        item.copy(viewName = resolved)
    }
}

fun RuleRunner.executeLoginAction(
    sourceJson: String,
    actionCode: String,
    loginData: Map<String, String>,
    isLongClick: Boolean = false,
    browserHook: BrowserHook? = null,
    book: BookContext? = null,
    chapter: Chapter? = null,
    refreshTargets: MutableSet<SourceLoginRefreshTarget>? = null,
    stateKindOverride: SourceStateKind? = null,
    sourceUrlOverride: String? = null,
): SourceLoginActionResult {
    val source = sourceJson.objectValue()
    val stateKind = stateKindOverride ?: inferStateKind(source)
    val sourceUrl = sourceUrlOverride ?: source.string("bookSourceUrl") ?: source.string("sourceUrl") ?: ""
    val sourceName = source.string("bookSourceName") ?: source.string("sourceName") ?: sourceUrl

    // Android 只在显式登录动作前拼 getLoginJs；普通规则始终只共享 jsLib。
    val execContext = sourceContext(source, sourceUrl, book, stateKind).copy(
        sourceName = sourceName,
        initialLoginInfo = loginData.toMutableMap(),
        isLongClick = isLongClick,
        browserHook = browserHook,
        chapterUrl = chapter?.url,
        chapterIndex = chapter?.index,
        chapterTitle = chapter?.title,
        loginRefreshTargets = refreshTargets,
    )
    execContext.loginUiDefaults.putAll(
        parseLoginUi(sourceJson, evaluateViewNames = false, stateKindOverride = stateKind, sourceUrlOverride = sourceUrl)
            .filter { it.type != "button" }
            .associate { item ->
                val defaultVal = item.default
                    ?: if (item.type == "toggle" || item.type == "select") item.chars?.filterNotNull()?.firstOrNull() else null
                item.name to (defaultVal ?: "")
            },
    )

    val trimmedAction = actionCode.trim()
    if (trimmedAction.startsWith("http://") || trimmedAction.startsWith("https://")) {
        return SourceLoginActionResult(
            success = true,
            openUrl = trimmedAction,
        )
    }

    val fullScript = if (trimmedAction.equals("login", ignoreCase = true) || trimmedAction.startsWith("login(")) {
        val actionArguments = if (trimmedAction.startsWith("login(", true)) {
            trimmedAction.substringAfter('(', "").substringBeforeLast(')', "").trim()
        } else {
            ""
        }
        "function __executeLoginAction() { if (typeof login === 'function') { login.apply(this, arguments); } else { throw('Function login not implements!!!'); } } __executeLoginAction($actionArguments);"
    } else {
        trimmedAction
    }
    // Android 将 getLoginJs() 与 action 按一次 evalJS 求值，登录脚本抛错会阻断动作。
    // 服务端沙箱会额外剥离整段脚本前缀；注释行保持 Android 的原始脚本边界。
    val mainScript = listOf("//", getLoginJs(source), fullScript).joinToString("\n")

    val bindings = mapOf(
        "result" to loginData,
        "baseUrl" to sourceUrl,
        "sourceId" to sourceUrl,
        "bookSourceUrl" to sourceUrl,
        "isLongClick" to isLongClick,
    )

    jsSandbox.eval(mainScript, bindings, execContext)
    // 内联页会把用户带回前端完成设置；历史脚本在此刻弹出的「未读取到设置结果」
    // 是无头端必然触发的误报，只有在本次确实打开了 data 内联页时才替换。
    if (execContext.openUrl?.startsWith("data:", ignoreCase = true) == true) {
        execContext.toastMessages.replaceAll { message ->
            if (message.contains(NO_SETTINGS_RESULT_MARKER)) {
                INLINE_BROWSER_SAVE_HINT
            } else {
                message
            }
        }
    }
    val state = database?.getSourceLoginState(sourceUrl, stateKind)
    val failure = execContext.lastError
    return SourceLoginActionResult(
        success = failure == null,
        error = failure,
        toastMessages = execContext.toastMessages,
        openUrl = execContext.openUrl,
        copyText = execContext.copyText,
        updatedLoginInfo = buildMap {
            putAll(execContext.loginUiDefaults)
            putAll(state?.loginInfo.orEmpty())
            putAll(execContext.initialLoginInfo)
        },
        updatedLoginHeader = state?.loginHeader,
        updatedVariable = state?.sourceVariable,
        reRenderUi = execContext.reRenderUi,
    )
}

fun RuleRunner.checkLoginStatus(
    sourceJson: String,
    stateKindOverride: SourceStateKind? = null,
    sourceUrlOverride: String? = null,
): SourceLoginCheckResult {
    val source = sourceJson.objectValue()
    val stateKind = stateKindOverride ?: inferStateKind(source)
    val sourceUrl = sourceUrlOverride ?: source.string("bookSourceUrl") ?: source.string("sourceUrl") ?: ""
    // Android 的 loginCheckJs 只在 WebBook 每条真实响应上执行（见 SourceResponseLogin），
    // 没有“无响应独立执行”的语义；脱离响应跑脚本会把任意非空结果当登录成功。
    // 独立 /login-check 只如实报告凭据配置状态，不执行 loginCheckJs。
    val jar = database?.getSourceCookieJar(sourceUrl, stateKind)
    val state = database?.getSourceLoginState(sourceUrl, stateKind)
    val hasCookie = jar?.isNotEmpty() == true
    val hasInfo = state?.loginInfo?.isNotEmpty() == true
    return SourceLoginCheckResult(
        loggedIn = false,
        message = when {
            hasCookie && hasInfo -> "已配置 Cookie 与登录信息/未验证"
            hasCookie -> "已配置 Cookie/未验证"
            hasInfo -> "已配置登录信息/未验证"
            else -> "未配置登录凭据"
        },
    )
}


internal fun RuleRunner.parseSourceHeaders(
    source: JsonObject,
    sourceUrl: String? = null,
    stateKind: SourceStateKind = inferStateKind(source),
    hasLoginHeader: Boolean = stateKind != SourceStateKind.RSS,
    execContext: JsExecutionContext? = null,
): Map<String, String> {
    val sUrl = sourceUrl ?: (if (stateKind == SourceStateKind.RSS) source.string("sourceUrl") ?: source.string("bookSourceUrl") else source.string("bookSourceUrl") ?: source.string("sourceUrl"))
    val headers = mutableMapOf<String, String>()
    when (val rawHeader = source["header"]) {
        is JsonObject -> rawHeader.entries.filter { it.value is JsonPrimitive }
            .associateTo(headers) { it.key to ((it.value as JsonPrimitive).contentOrNull ?: "") }
        is JsonPrimitive -> {
            val rawText = rawHeader.contentOrNull?.trim().orEmpty()
            if (rawText.isNotBlank()) {
                val evaluated = evaluateDynamicHeader(rawText, source, sUrl, stateKind, execContext)
                if (!evaluated.isNullOrBlank()) {
                    headers.putAll(parseHeaderMap(evaluated))
                }
            }
        }
        else -> Unit
    }
    val db = database
    if (db != null && !sUrl.isNullOrBlank()) {
        if (hasLoginHeader) {
            val state = db.getSourceLoginState(sUrl, stateKind)
            state?.loginHeader?.takeIf { it.isNotBlank() }?.let { h ->
                headers.putAll(parseHeaderMap(h))
            }
        }
        val cookie = db.getSourceCookie(sUrl, sUrl, stateKind)
        if (!cookie.isNullOrBlank()) {
            headers["Cookie"] = cookie
        }
    }
    return headers
}

private fun RuleRunner.evaluateDynamicHeader(
    rawText: String,
    source: JsonObject,
    sourceUrl: String?,
    stateKind: SourceStateKind,
    execContext: JsExecutionContext?,
): String? {
    val trimmed = rawText.trim()
    val code = when {
        trimmed.startsWith("@js:", ignoreCase = true) -> trimmed.substring(4)
        trimmed.startsWith("js:", ignoreCase = true) -> trimmed.substring(3)
        trimmed.contains("<js>") && trimmed.contains("</js>") -> trimmed.substringAfter("<js>").substringBefore("</js>")
        else -> return rawText
    }
    val base = sourceUrl.orEmpty()
    val ctx = execContext ?: sourceContext(source, sourceUrl, stateKind = stateKind)
    return runCatching {
        jsSandbox.eval(
            code,
            mapOf("baseUrl" to base, "sourceId" to base),
            ctx,
        )
    }.getOrNull()
}

/**
 * 宽容解析书源 `header` / 登录头。
 *
 * 先按标准 JSON 解析；失败则回退到**宽容模式**。
 *
 * 为什么必须宽容：Legado 生态里大量书源的 `header`
 * 用的是**单引号**的伪 JSON，例如：
 * ```
 * { 'User-Agent': 'okhttp/4.9.2', 'client-device': '0cde...', 'Authorization': 'bearer...' }
 * ```
 * 这**不是合法 JSON**，`Json.parseToJsonElement` 会抛异常。旧实现把异常
 * `runCatching` 吞掉 ⇒ **所有请求头被静默丢弃** ⇒ 需要鉴权的上游一律返回
 * 403 / `code:4004 device 不能为空`，表现为「搜索能出结果，但打开书正文全空」。
 *
 * 这类静默丢失极难排查，因此宽容模式是必需的，而不是「顺手兼容一下」。
 */
internal fun RuleRunner.parseHeaderMap(raw: String): Map<String, String> {
    val text = raw.trim()
    if (text.isEmpty()) return emptyMap()
    // 1) 标准 JSON
    runCatching {
        val elem = Json.parseToJsonElement(text)
        if (elem is JsonObject) {
            return elem.entries.filter { it.value is JsonPrimitive }
                .associate { it.key to ((it.value as JsonPrimitive).contentOrNull ?: "") }
        }
    }
    // 2) 宽容模式：单引号 / 无引号键 / Python dict 风格
    return parseLooseHeaderMap(text)
}

/**
 * 宽容模式的键值扫描器。
 *
 * 不用正则硬拆（值里可能含逗号、冒号、引号），而是**逐字符扫描**：
 * 先读键（可带单/双引号或裸标识符），再读冒号后的值（带引号则读到配对引号，
 * 否则读到下一个逗号或结尾），从而正确处理 `Authorization: 'bearer eyJ...'` 这类长值。
 */
internal fun RuleRunner.parseLooseHeaderMap(text: String): Map<String, String> {
    val result = linkedMapOf<String, String>()
    var i = text.indexOfFirst { it == '{' }
    i = if (i < 0) 0 else i + 1
    val end = text.lastIndexOf('}').let { if (it < 0) text.length else it }
    while (i < end) {
        // 跳过分隔与空行
        while (i < end && (text[i].isWhitespace() || text[i] == ',' || text[i] == ';')) i++
        if (i >= end) break

        // --- 读键 ---
        val key: String
        val afterKey: Int
        when (text[i]) {
            '\'', '"' -> {
                val quote = text[i]
                val close = text.indexOf(quote, i + 1)
                if (close < 0 || close > end) break
                key = text.substring(i + 1, close)
                afterKey = close + 1
            }
            else -> {
                var j = i
                while (j < end && text[j] != ':' && text[j] != ',' && text[j] != '\n') j++
                key = text.substring(i, j).trim()
                afterKey = j
            }
        }
        i = afterKey
        while (i < end && text[i].isWhitespace()) i++
        if (i >= end || text[i] != ':') {
            // 不是 k:v（例如残留的 `}`），跳到下一个逗号
            while (i < end && text[i] != ',') i++
            continue
        }
        i++ // 跳过 ':'
        while (i < end && text[i].isWhitespace()) i++

        // --- 读值 ---
        val value: String
        if (i < end && (text[i] == '\'' || text[i] == '"')) {
            val quote = text[i]
            val sb = StringBuilder()
            var j = i + 1
            while (j < end) {
                val ch = text[j]
                if (ch == '\\' && j + 1 < end) { sb.append(text[j + 1]); j += 2; continue }
                if (ch == quote) break
                sb.append(ch); j++
            }
            value = sb.toString()
            i = if (j < end) j + 1 else end
        } else {
            var j = i
            while (j < end && text[j] != ',' && text[j] != '\n') j++
            value = text.substring(i, j).trim()
            i = j
        }
        val cleanKey = key.trim().trim('\'', '"')
        if (cleanKey.isNotEmpty()) result[cleanKey] = value
    }
    return result
}

