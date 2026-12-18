package io.legado.server

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 服务端内部完整发现项（含原始 `url`、`action`、`viewName`），不直接序列化给前端。
 * 前端只拿到脱敏后的 [ExploreKindItem]，并通过确定性 [id] 回调服务端。
 */
@Serializable
internal data class InternalExploreKind(
    val id: String,
    val title: String,
    val url: String? = null,
    val type: String = "url",
    val action: String? = null,
    val chars: List<String>? = null,
    val default: String? = null,
    val viewName: String? = null,
    val style: FlexChildStyle? = null,
)

private data class MemoryExploreCacheEntry(
    val cacheKey: String,
    val kinds: List<InternalExploreKind>,
    val cachedAt: Long,
)

private const val EXPLORE_CACHE_TTL_MS = 10 * 60 * 1000L

private val exploreLocks = ConcurrentHashMap<String, ReentrantLock>()
private val exploreMemoryCache = ConcurrentHashMap<String, MemoryExploreCacheEntry>()

private val exploreJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
    explicitNulls = false
}

private fun exploreLockFor(sourceId: String): ReentrantLock =
    exploreLocks.computeIfAbsent(sourceId) { ReentrantLock() }

private fun sha256Hex(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

private fun exploreCacheKey(sourceId: String, sourceVersion: Long, sourceUpdatedAt: Long, rawExploreUrl: String): String =
    "$sourceVersion:$sourceUpdatedAt:${sha256Hex("$sourceId\u0000$rawExploreUrl").take(24)}"

private fun deterministicKindId(index: Int, type: String, title: String, url: String?, action: String?): String =
    sha256Hex("$index\u0000$type\u0000$title\u0000${url.orEmpty()}\u0000${action.orEmpty()}").take(16)

fun RuleRunner.invalidateExploreCache(sourceId: String) {
    exploreMemoryCache.remove(sourceId)
    database?.clearExploreCache(sourceId)
}

fun RuleRunner.invalidateExploreMemoryCache(sourceIds: Collection<String>? = null) {
    if (sourceIds == null) {
        exploreMemoryCache.clear()
    } else {
        sourceIds.forEach { exploreMemoryCache.remove(it) }
    }
}

/**
 * 按 Android `BookSourceExtensions.exploreKinds()` 解析书源的发现分类列表：
 * - 优先使用内存 + SQLite 缓存（key 含 `sourceVersion`、`sourceUpdatedAt` 与 `exploreUrl` 指纹），单源互斥防并发重算；
 * - 支持 `@js:` / `<js>…</js>`（带 `infoMap` 上下文）、JSON 数组（含 `ExploreKind` 全部字段与 `FlexChildStyle`）
 *   以及 Android 经典文本格式（按 `(&&|\n)+` 切分，每项再按 `::` 分离标题与 URL）。
 */
internal fun RuleRunner.resolveInternalExploreKinds(
    sourceId: String,
    sourceJson: String,
    sourceVersion: Long = 0L,
    sourceUpdatedAt: Long = 0L,
    forceRefresh: Boolean = false,
    persistCache: Boolean = true,
): Pair<List<InternalExploreKind>, Boolean> {
    val source = sourceJson.objectValue()
    val rawExploreUrl = source.string("exploreUrl")?.trim().orEmpty()
    if (rawExploreUrl.isBlank()) return emptyList<InternalExploreKind>() to false

    val cacheKey = exploreCacheKey(sourceId, sourceVersion, sourceUpdatedAt, rawExploreUrl)
    val now = System.currentTimeMillis()

    if (!forceRefresh && persistCache) {
        val mem = exploreMemoryCache[sourceId]
        if (mem != null && mem.cacheKey == cacheKey && (now - mem.cachedAt) < EXPLORE_CACHE_TTL_MS) {
            return mem.kinds to true
        }
    }

    val lock = exploreLockFor(sourceId)
    return lock.withLock {
        if (!forceRefresh && persistCache) {
            val mem = exploreMemoryCache[sourceId]
            if (mem != null && mem.cacheKey == cacheKey && (now - mem.cachedAt) < EXPLORE_CACHE_TTL_MS) {
                return@withLock mem.kinds to true
            }
            val dbEntry = database?.getExploreCache(sourceId, cacheKey)
            if (dbEntry != null && (now - dbEntry.updatedAt) < EXPLORE_CACHE_TTL_MS) {
                val decoded = runCatching {
                    exploreJson.decodeFromString<List<InternalExploreKind>>(dbEntry.kindsJson)
                }.getOrNull()
                if (decoded != null) {
                    exploreMemoryCache[sourceId] = MemoryExploreCacheEntry(cacheKey, decoded, dbEntry.updatedAt)
                    return@withLock decoded to true
                }
            }
        }

        val infoMap = database?.getExploreInfoMap(sourceId) ?: linkedMapOf()
        val beforeSnapshot = infoMap.toMap()
        val execContext = sourceContext(source, sourceId).copy(
            sourceName = source.string("bookSourceName") ?: sourceId,
            exploreInfoMap = infoMap,
        )

        val evaluated = jsSandbox.withSourceContext(execContext) {
            val trimmed = rawExploreUrl.trimStart()
            when {
                trimmed.startsWith("@js:", ignoreCase = true) -> {
                    val code = trimmed.substring(4)
                    jsSandbox.eval(code, mapOf("baseUrl" to sourceId, "sourceId" to sourceId), execContext)
                        ?: throw RuleExecutionException(execContext.lastError ?: "exploreUrl JS 未返回内容")
                }
                trimmed.startsWith("js:", ignoreCase = true) -> {
                    val code = trimmed.substring(3)
                    jsSandbox.eval(code, mapOf("baseUrl" to sourceId, "sourceId" to sourceId), execContext)
                        ?: throw RuleExecutionException(execContext.lastError ?: "exploreUrl JS 未返回内容")
                }
                trimmed.startsWith("<js>", ignoreCase = true) || rawExploreUrl.contains("<js>", ignoreCase = true) -> {
                    val startIdx = rawExploreUrl.indexOf("<js>", ignoreCase = true) + 4
                    val endIdx = rawExploreUrl.lastIndexOf("</js>", ignoreCase = true).takeIf { it >= startIdx }
                        ?: rawExploreUrl.lastIndexOf("<").takeIf { it >= startIdx }
                        ?: rawExploreUrl.length
                    val code = rawExploreUrl.substring(startIdx, endIdx)
                    jsSandbox.eval(code, mapOf("baseUrl" to sourceId, "sourceId" to sourceId), execContext)
                        ?: throw RuleExecutionException(execContext.lastError ?: "exploreUrl JS 未返回内容")
                }
                else -> rawExploreUrl
            }
        }.trim()

        if (persistCache && infoMap != beforeSnapshot) {
            database?.saveExploreInfoMap(sourceId, infoMap)
        }

        val kinds = if (evaluated.isBlank()) emptyList() else parseAndroidExploreKinds(evaluated)
        if (persistCache && kinds.isNotEmpty()) {
            val savedAt = System.currentTimeMillis()
            exploreMemoryCache[sourceId] = MemoryExploreCacheEntry(cacheKey, kinds, savedAt)
            runCatching {
                database?.saveExploreCache(sourceId, cacheKey, exploreJson.encodeToString(kinds))
            }
        }
        kinds to false
    }
}

/**
 * 解析计算后的发现文本为扁平化的 [InternalExploreKind] 列表：
 * - JSON 数组：完整保留 `title/url/type/action/chars/default/viewName/style`，同时兼容含嵌套 `subCategories/children/url: [...]` 的扩展书源；
 * - 传统文本：严格对齐 Android `ruleStr.split(Regex("(&&|\n)+"))`，每段按 `::` 分离 `title` 与 `url`。
 */
internal fun parseAndroidExploreKinds(text: String): List<InternalExploreKind> {
    val trimmed = text.trim()
    if (trimmed.isBlank()) return emptyList()

    if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
        val parsedArray = runCatching {
            exploreJson.parseToJsonElement(trimmed) as? JsonArray
        }.getOrNull()
        if (parsedArray != null) {
            val out = mutableListOf<InternalExploreKind>()
            flattenJsonExploreKinds(parsedArray, out)
            if (out.isNotEmpty()) return out
        }
    }

    val out = mutableListOf<InternalExploreKind>()
    trimmed.split(Regex("(&&|\\r?\\n)+")).forEach { segment ->
        val entry = segment.trim()
        if (entry.isEmpty()) return@forEach
        val sepIdx = entry.indexOf("::")
        val title: String
        val url: String?
        if (sepIdx >= 0) {
            title = entry.substring(0, sepIdx).trim()
            url = entry.substring(sepIdx + 2).trim().takeIf { it.isNotEmpty() }
        } else {
            title = entry
            url = null
        }
        if (title.isEmpty() && url == null) return@forEach
        val idx = out.size
        out += InternalExploreKind(
            id = deterministicKindId(idx, "url", title, url, null),
            title = title,
            url = url,
            type = "url",
            style = if (url == null) FlexChildStyle(layout_flexBasisPercent = 1.0f) else null,
        )
    }
    return out
}

private fun flattenJsonExploreKinds(array: JsonArray, out: MutableList<InternalExploreKind>) {
    for (elem in array) {
        val obj = elem as? JsonObject ?: continue
        val title = (obj["title"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["name"] as? JsonPrimitive)?.contentOrNull
            ?: ""
        val type = ((obj["type"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase())
            ?.takeIf { it.isNotEmpty() } ?: "url"
        val action = (obj["action"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val defaultVal = (obj["default"] as? JsonPrimitive)?.contentOrNull
        val viewName = (obj["viewName"] as? JsonPrimitive)?.contentOrNull
        val chars = (obj["chars"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val style = parseFlexChildStyle(obj["style"] as? JsonObject)

        val urlElem = obj["url"]
        val subArray = (obj["subCategories"] ?: obj["children"] ?: obj["list"] ?: obj["items"]) as? JsonArray

        if (urlElem is JsonArray) {
            val idx = out.size
            out += InternalExploreKind(
                id = deterministicKindId(idx, "url", title, null, null),
                title = title,
                url = null,
                type = "url",
                viewName = viewName,
                style = style ?: FlexChildStyle(layout_flexBasisPercent = 1.0f),
            )
            flattenJsonExploreKinds(urlElem, out)
        } else {
            val url = (urlElem as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val idx = out.size
            out += InternalExploreKind(
                id = deterministicKindId(idx, type, title, url, action),
                title = title,
                url = url,
                type = type,
                action = action,
                chars = chars,
                default = defaultVal,
                viewName = viewName,
                style = style,
            )
            if (subArray != null) {
                flattenJsonExploreKinds(subArray, out)
            }
        }
    }
}

private fun parseFlexChildStyle(obj: JsonObject?): FlexChildStyle? {
    if (obj == null) return null
    fun num(key: String, default: Float): Float =
        (obj[key] as? JsonPrimitive)?.floatOrNull
            ?: (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()?.toFloatOrNull()
            ?: default
    fun str(key: String, default: String): String =
        (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: default
    fun bool(key: String, default: Boolean): Boolean =
        (obj[key] as? JsonPrimitive)?.booleanOrNull
            ?: (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.let {
                when (it) {
                    "true", "1" -> true
                    "false", "0" -> false
                    else -> null
                }
            } ?: default

    return FlexChildStyle(
        layout_flexGrow = num("layout_flexGrow", 0f),
        layout_flexShrink = num("layout_flexShrink", 1f),
        layout_alignSelf = str("layout_alignSelf", "auto"),
        layout_flexBasisPercent = num("layout_flexBasisPercent", -1f),
        layout_wrapBefore = bool("layout_wrapBefore", false),
        layout_justifySelf = str("layout_justifySelf", "auto"),
    )
}

private fun applyExploreKindDefaults(
    infoMap: MutableMap<String, String>,
    kinds: List<InternalExploreKind>,
): Boolean {
    var changed = false
    kinds.forEach { kind ->
        if (kind.type == "toggle" || kind.type == "select") {
            val existing = infoMap[kind.title]
            if (existing.isNullOrEmpty()) {
                val fallback = kind.default ?: kind.chars?.firstOrNull() ?: ""
                if (fallback.isNotEmpty()) {
                    infoMap[kind.title] = fallback
                    changed = true
                }
            }
        }
    }
    return changed
}

/**
 * 构建前端发现分类视图：
 * - 在服务端结合 `infoMap` 求值 `viewName`（对齐 Android `ExploreAdapter.kt` 单引号字面量 / JS 表达式语义）；
 * - 补齐并持久化 `toggle` / `select` 的初始默认值到 `infoMap`（对齐 Android `ExploreAdapter.kt`）；
 * - 剥离原始 `url` / `action` / `viewName` 脚本，仅返回安全 [ExploreKindItem]。
 */
fun RuleRunner.exploreKindsForUi(
    sourceId: String,
    sourceJson: String,
    sourceVersion: Long = 0L,
    sourceUpdatedAt: Long = 0L,
    forceRefresh: Boolean = false,
): ExploreCategoriesResponse {
    val source = sourceJson.objectValue()
    val sourceName = source.string("bookSourceName") ?: sourceId
    val (kinds, cached) = try {
        resolveInternalExploreKinds(sourceId, sourceJson, sourceVersion, sourceUpdatedAt, forceRefresh)
    } catch (error: Throwable) {
        return ExploreCategoriesResponse(
            sourceId = sourceId,
            sourceName = sourceName,
            cached = false,
            items = emptyList(),
            infoMap = database?.getExploreInfoMap(sourceId).orEmpty(),
            error = error.message ?: error.javaClass.simpleName,
        )
    }

    val effectiveInfoMap = exploreLockFor(sourceId).withLock {
        val current = database?.getExploreInfoMap(sourceId) ?: linkedMapOf()
        if (applyExploreKindDefaults(current, kinds)) {
            database?.saveExploreInfoMap(sourceId, current)
        }
        current.toMutableMap()
    }

    val execContext = sourceContext(source, sourceId).copy(
        sourceName = sourceName,
        exploreInfoMap = effectiveInfoMap,
    )

    val items = kinds.map { kind ->
        val resolvedTitle = resolveExploreViewName(kind, sourceId, execContext)
        ExploreKindItem(
            id = kind.id,
            title = kind.title,
            displayTitle = resolvedTitle,
            type = kind.type,
            hasUrl = !kind.url.isNullOrBlank(),
            hasAction = !kind.action.isNullOrBlank(),
            chars = kind.chars,
            default = kind.default,
            style = kind.style,
        )
    }

    return ExploreCategoriesResponse(
        sourceId = sourceId,
        sourceName = sourceName,
        cached = cached,
        items = items,
        infoMap = effectiveInfoMap,
    )
}

private fun RuleRunner.resolveExploreViewName(
    kind: InternalExploreKind,
    sourceId: String,
    execContext: JsExecutionContext,
): String {
    val rawViewName = kind.viewName ?: return kind.title
    if (rawViewName.length in 3..19 && rawViewName.first() == '\'' && rawViewName.last() == '\'') {
        return rawViewName.substring(1, rawViewName.length - 1)
    }
    return runCatching {
        execContext.lastError = null
        val evaluated = jsSandbox.withSourceContext(execContext) {
            jsSandbox.eval(rawViewName, mapOf("baseUrl" to sourceId, "sourceId" to sourceId), execContext)
        }
        if (execContext.lastError != null) "err"
        else evaluated?.takeIf { it.isNotEmpty() } ?: "null"
    }.getOrElse { "err" }
}

/**
 * 通过确定性 [categoryId] 在服务端查出对应发现 URL 并执行分页抓书，避免前端直接传任意 URL。
 * 同步注入该书源的 `infoMap`，使 URL 模板与书籍规则都能读取发现控件状态（对齐 Android `WebBook.exploreBook`）。
 */
fun RuleRunner.exploreBooksByCategoryId(
    sourceId: String,
    sourceJson: String,
    sourceVersion: Long,
    sourceUpdatedAt: Long = 0L,
    categoryId: String,
    page: Int = 1,
): ExploreBooksResponse {
    val safePage = page.coerceAtLeast(1)
    val (kinds, _) = resolveInternalExploreKinds(sourceId, sourceJson, sourceVersion, sourceUpdatedAt, forceRefresh = false)
    val target = kinds.firstOrNull { it.id == categoryId }
        ?: throw IllegalArgumentException("未找到对应的发现分类，请刷新分类后重试")
    val url = target.url?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("该分类项没有可用的发现链接")
    val infoMap = exploreLockFor(sourceId).withLock {
        val current = database?.getExploreInfoMap(sourceId) ?: linkedMapOf()
        if (applyExploreKindDefaults(current, kinds)) {
            database?.saveExploreInfoMap(sourceId, current)
        }
        current.toMutableMap()
    }
    val beforeBooksSnapshot = infoMap.toMap()
    val books = exploreBooks(sourceJson, url, safePage, infoMap)
    if (infoMap != beforeBooksSnapshot) {
        exploreLockFor(sourceId).withLock {
            val latest = database?.getExploreInfoMap(sourceId) ?: linkedMapOf()
            for ((k, v) in infoMap) {
                if (beforeBooksSnapshot[k] != v) latest[k] = v
            }
            for (k in beforeBooksSnapshot.keys) {
                if (!infoMap.containsKey(k)) latest.remove(k)
            }
            database?.saveExploreInfoMap(sourceId, latest)
        }
    }
    return ExploreBooksResponse(
        sourceId = sourceId,
        categoryId = target.id,
        title = target.title,
        page = safePage,
        books = books,
        hasMore = books.isNotEmpty(),
    )
}

/**
 * 执行发现页交互控件（`button` / `toggle` / `select` / `text`）的 `action` 脚本（对齐 Android `ExploreAdapter.evalButtonClick`）。
 * 使用同源互斥锁串行化“读 `infoMap` → 应用变更 → 跑脚本 → 落库”，防止并发动作相互覆盖状态。
 */
fun RuleRunner.executeExploreAction(
    sourceId: String,
    sourceJson: String,
    sourceVersion: Long,
    sourceUpdatedAt: Long = 0L,
    request: ExploreActionRequest,
    browserHook: BrowserHook? = null,
): ExploreActionResponse {
    val source = sourceJson.objectValue()
    val sourceName = source.string("bookSourceName") ?: sourceId
    val (kinds, _) = resolveInternalExploreKinds(sourceId, sourceJson, sourceVersion, sourceUpdatedAt, forceRefresh = false)
    val target = kinds.firstOrNull { it.id == request.controlId }
        ?: throw IllegalArgumentException("未找到对应的发现控件，请刷新分类后重试")

    val lock = exploreLockFor(sourceId)
    return lock.withLock {
        val infoMap = database?.getExploreInfoMap(sourceId) ?: linkedMapOf()
        applyExploreKindDefaults(infoMap, kinds)
        // 仅在调用方未通过单字段 value 提交时，才按缺失键补充或合并传入的增量 map
        if (request.infoMap.isNotEmpty()) {
            infoMap.putAll(request.infoMap)
        }
        if (request.value != null && target.type != "button") {
            infoMap[target.title] = request.value
        }

        val actionCode = target.action?.trim()
        if (actionCode.isNullOrBlank()) {
            database?.saveExploreInfoMap(sourceId, infoMap)
            return@withLock ExploreActionResponse(success = true, infoMap = infoMap.toMap())
        }

        if (actionCode.startsWith("http://", ignoreCase = true) || actionCode.startsWith("https://", ignoreCase = true)) {
            database?.saveExploreInfoMap(sourceId, infoMap)
            return@withLock ExploreActionResponse(success = true, openUrl = actionCode, infoMap = infoMap.toMap())
        }

        val execContext = sourceContext(source, sourceId).copy(
            sourceName = sourceName,
            isLongClick = request.isLongClick,
            browserHook = browserHook,
            exploreInfoMap = infoMap,
        )

        jsSandbox.withSourceContext(execContext) {
            jsSandbox.eval(
                actionCode,
                mapOf(
                    "baseUrl" to sourceId,
                    "sourceId" to sourceId,
                    "bookSourceUrl" to sourceId,
                    "isLongClick" to request.isLongClick,
                ),
                execContext,
            )
        }

        database?.saveExploreInfoMap(sourceId, infoMap)
        if (execContext.reRenderUi) {
            invalidateExploreCache(sourceId)
        }

        val failure = execContext.lastError
        ExploreActionResponse(
            success = failure == null,
            error = failure,
            toastMessages = execContext.toastMessages,
            openUrl = execContext.openUrl,
            copyText = execContext.copyText,
            infoMap = infoMap.toMap(),
            refreshExplore = execContext.reRenderUi,
        )
    }
}
