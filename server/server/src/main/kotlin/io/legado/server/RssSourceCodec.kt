package io.legado.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.security.MessageDigest

/**
 * Android `RssSource` 无损编解码器。
 *
 * 与 [SourceCodec] 保持相同原则：
 * - 数据库保留完整原始 JSON `payload`（含 Sigma 扩展字段与未知字段），确保双向无损导出；
 * - 对外暴露派生稳定不透明 `id`（`sha256Hex32(sourceUrl)`），避免含 `@js:` / 查询串 / 引号的
 *   `sourceUrl` 直接暴露在 REST URL 路径段中。
 */
object RssSourceCodec {
    private const val MAX_RSS_SOURCE_BYTES = 1024 * 1024
    private val GROUP_SPLIT_REGEX = Regex("""[,，;；\n]+""")

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    fun stableId(vararg parts: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        parts.forEachIndexed { index, part ->
            if (index > 0) digest.update(0)
            digest.update(part.toByteArray(Charsets.UTF_8))
        }
        return digest.digest().take(16).joinToString("") { "%02x".format(it) }
    }

    fun stableSourceId(sourceUrl: String): String = stableId("rss-source", sourceUrl)
    fun stableArticleId(origin: String, link: String, sort: String): String = stableId("rss-article", origin, link, sort)
    fun stableStarId(origin: String, link: String): String = stableId("rss-star", origin, link)
    fun stableRecordId(record: String): String = stableId("rss-record", record)

    fun validate(text: String): ValidateResponse = try {
        parse(text)
        ValidateResponse(true, emptyList(), emptyList())
    } catch (error: IllegalArgumentException) {
        ValidateResponse(false, listOf(error.message ?: "JSON 无效"), emptyList())
    }

    fun parse(text: String, keepGroup: Boolean = true): ParsedRssSource {
        val cleanText = text.trim().removePrefix("\uFEFF")
        require(cleanText.toByteArray().size <= MAX_RSS_SOURCE_BYTES) { "订阅源不能超过 1 MiB" }
        val obj = try { json.parseToJsonElement(cleanText) as? JsonObject } catch (_: Exception) { null }
            ?: throw IllegalArgumentException("订阅源必须是 JSON 对象")

        val rawUrl = (obj.str("sourceUrl") ?: obj.str("url"))?.trim()
            ?: throw IllegalArgumentException("缺少 sourceUrl")
        require(rawUrl.isNotBlank()) { "sourceUrl 不能为空" }
        val fixedUrl = if (rawUrl.startsWith("//")) "https:$rawUrl" else rawUrl

        val name = (obj.str("sourceName") ?: obj.str("name"))?.trim()?.takeIf { it.isNotBlank() } ?: fixedUrl
        val icon = obj.str("sourceIcon")?.trim().orEmpty()
        val group = (obj.str("sourceGroup") ?: obj.str("group"))?.trim()?.takeIf { it.isNotBlank() }
        val enabled = obj.bool("enabled") ?: obj.bool("enable") ?: true
        val singleUrl = obj.bool("singleUrl") ?: false
        val sourceType = (obj.intVal("type") ?: 0).coerceIn(0, 2)
        val articleStyle = (obj.intVal("articleStyle") ?: 0).coerceIn(0, 4)
        val customOrder = obj.intVal("customOrder") ?: 0
        val lastUpdateTime = obj.longVal("lastUpdateTime") ?: 0L
        val hasLogin = !obj.str("loginUi").isNullOrBlank() ||
            !obj.str("loginUrl").isNullOrBlank() ||
            !obj.str("loginCheckJs").isNullOrBlank()
        val hasSearch = !obj.str("searchUrl").isNullOrBlank()

        val normalized = obj.toMutableMap()
        normalized["sourceUrl"] = JsonPrimitive(fixedUrl)
        normalized["sourceName"] = JsonPrimitive(name)
        if (!keepGroup) {
            normalized.remove("sourceGroup")
            normalized.remove("group")
        }
        val normalizedJson = json.encodeToString(JsonElement.serializer(), JsonObject(normalized))

        return ParsedRssSource(
            id = stableSourceId(fixedUrl),
            sourceUrl = fixedUrl,
            sourceName = name,
            sourceIcon = icon,
            sourceGroup = group?.takeIf { keepGroup },
            enabled = enabled,
            singleUrl = singleUrl,
            sourceType = sourceType,
            articleStyle = articleStyle,
            hasLogin = hasLogin,
            hasSearch = hasSearch,
            customOrder = customOrder,
            lastUpdateTime = lastUpdateTime,
            json = normalizedJson,
        )
    }

    fun parseSourceList(body: String): List<String> {
        val cleanBody = body.trim().removePrefix("\uFEFF")
        val element = try { json.parseToJsonElement(cleanBody) } catch (_: Exception) { null }
            ?: return cleanBody.lineSequence().map { it.trim() }.filter { it.startsWith("{") && it.endsWith("}") }.toList()
        return when (element) {
            is JsonArray -> element.filterIsInstance<JsonObject>().map { json.encodeToString(JsonElement.serializer(), it) }
            is JsonObject -> {
                val array = listOf("rssSources", "sources", "data", "list")
                    .firstNotNullOfOrNull { key -> element[key] as? JsonArray }
                if (array != null) {
                    array.filterIsInstance<JsonObject>().map { json.encodeToString(JsonElement.serializer(), it) }
                } else {
                    listOf(json.encodeToString(JsonElement.serializer(), element))
                }
            }
            else -> emptyList()
        }
    }

    fun splitGroups(raw: String?): List<String> =
        raw?.split(GROUP_SPLIT_REGEX)
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinctBy { it.lowercase() }
            ?: emptyList()

    fun joinGroups(groups: Collection<String>): String? {
        val cleaned = groups.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
        return if (cleaned.isEmpty()) null else cleaned.joinToString(",")
    }

    fun withMetadata(
        payload: String,
        group: String? = null,
        updateGroup: Boolean = false,
        enabled: Boolean? = null,
        articleStyle: Int? = null,
        customOrder: Int? = null,
    ): String {
        val obj = runCatching { json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return payload
        val map = obj.toMutableMap()
        if (updateGroup) {
            val clean = group?.trim()?.takeIf { it.isNotEmpty() }
            if (clean == null) map.remove("sourceGroup") else map["sourceGroup"] = JsonPrimitive(clean)
        }
        if (enabled != null) map["enabled"] = JsonPrimitive(enabled)
        if (articleStyle != null) map["articleStyle"] = JsonPrimitive(articleStyle.coerceIn(0, 4))
        if (customOrder != null) map["customOrder"] = JsonPrimitive(customOrder)
        return json.encodeToString(JsonElement.serializer(), JsonObject(map))
    }

    fun extractStringField(payload: String, key: String): String? =
        runCatching { json.parseToJsonElement(payload) as? JsonObject }.getOrNull()?.str(key)

    fun extractBooleanField(payload: String, key: String): Boolean? {
        val elem = runCatching { json.parseToJsonElement(payload) as? JsonObject }.getOrNull()?.get(key)
        val prim = elem as? JsonPrimitive ?: return null
        return prim.booleanOrNull ?: prim.contentOrNull?.trim()?.lowercase()?.let {
            when (it) {
                "true", "1" -> true
                "false", "0" -> false
                else -> null
            }
        }
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.intVal(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.longVal(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
}
