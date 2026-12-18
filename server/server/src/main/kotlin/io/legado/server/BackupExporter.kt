package io.legado.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Legado App 备份包（`backup<日期>-<设备名>.zip`）**导出器**。
 *
 * 导出 `bookGroup.json`、`bookmark.json`、`bookshelf.json`、`bookSource.json`、`replaceRule.json`、
 * `rssSources.json` 与 `rssStar.json`（均按大小写不敏感文件名升序输出，空列表稳定写出 `[]`）。
 */
class BackupExporter(private val database: Database) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 导出结果：文件名 + 字节内容 + 各部分条数（用于如实回报给用户）。 */
    data class Result(
        val fileName: String,
        val bytes: ByteArray,
        val books: Int,
        val sources: Int,
        val bookmarks: Int,
        val groups: Int,
        val rssSources: Int = 0,
        val rssStars: Int = 0,
    )

    /**
     * 按真实备份格式打包。
     *
     * @param deviceName 设备名后缀（为空则不追加后缀）。已由调用方清洗过非法字符。
     * @param today      用于文件名的日期，注入以便测试固定。
     */
    fun export(deviceName: String, today: LocalDate = LocalDate.now()): Result {
        val shelf = database.listBookshelf()
        val groups = database.listBookGroups()
        val bookmarks = database.listAllBookmarks()
        val sourcePayloads = database.exportSources(null)
        val rssSourcePayloads = database.exportRssSources(null)
        val rssStars = database.exportRssStars()

        // 分组名 → groupId：bookshelf 的 `group` 写的是**数字 id**，
        // 而本服务按「名字」关联。，因此这里建反查表。
        val groupIdByName = groups.associate { it.name.lowercase() to it.id }
        // 书源 id → 展示名，用于 originName；直接从导出的 payload 里取，避免再查一次库。
        val sourceNameById = sourcePayloads.mapNotNull { payload ->
            val obj = runCatching { json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return@mapNotNull null
            val id = obj.str("bookSourceUrl") ?: return@mapNotNull null
            id to (obj.str("bookSourceName") ?: id)
        }.toMap()

        val entries = linkedMapOf<String, JsonElement>(
            "bookGroup.json" to JsonArray(groups.map { groupEntry(it) }),
            "bookmark.json" to JsonArray(bookmarks.map { bookmarkEntry(it) }),
            "bookshelf.json" to JsonArray(shelf.mapIndexed { index, item -> shelfEntry(item, index, groupIdByName, sourceNameById) }),
            // 书源**原样回放**：payload 就是当初导入的那份 JSON，逐字忠实（分组已由 exportSources 合并进去）
            "bookSource.json" to JsonArray(sourcePayloads.map { json.parseToJsonElement(it) }),
            // 替换规则：字段名逐字照抄真实备份（replaceRule.json），
            // 保证与 Legado 手机端互相可读。
            "replaceRule.json" to JsonArray(database.listReplaceRules().map { replaceRuleEntry(it) }),
            "rssSources.json" to JsonArray(rssSourcePayloads.map { json.parseToJsonElement(it) }),
            "rssStar.json" to JsonArray(rssStars.map { rssStarEntry(it) }),
        )

        val bytes = ByteArrayOutputStream().use { buffer ->
            ZipOutputStream(buffer).use { zip ->
                // 条目按名称**大小写不敏感**升序
                entries.entries.sortedBy { it.key.lowercase() }.forEach { (name, element) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(render(element).toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
            buffer.toByteArray()
        }
        return Result(
            fileName = fileName(deviceName, today),
            bytes = bytes,
            books = shelf.size,
            sources = sourcePayloads.size,
            bookmarks = bookmarks.size,
            groups = groups.size,
            rssSources = rssSourcePayloads.size,
            rssStars = rssStars.size,
        )
    }

    /** 设备名后缀为空时退化为 `backup2026-09-30.zip`（与真实备份同构）。 */
    fun fileName(deviceName: String, today: LocalDate = LocalDate.now()): String {
        val suffix = deviceName.trim().takeIf { it.isNotEmpty() }?.let { "-$it" }.orEmpty()
        return "backup${today.format(DateTimeFormatter.ISO_LOCAL_DATE)}$suffix.zip"
    }

    // ------------------------------------------------------------------ 各条目

    /**
     * 替换规则条目：字段名与真实备份 `replaceRule.json` **逐字一致**
     * （实测 `backup2026-09-30-PEPM00.zip`：excludeScope/group/id/isEnabled/isRegex/name/order/
     * pattern/replacement/scope/scopeContent/scopeTitle/timeoutMillisecond）。
     *
     * 注意 `id`：备份里是**数字**（1767407348980），而本服务的规则 id 是字符串，
     * 能转成数字就写数字（与手机端一致），否则原样写字符串（Legado 侧按字符串解析也不会崩）。
     */
    private fun rssStarEntry(item: RssStarRecord): JsonObject = JsonObject(
        linkedMapOf<String, JsonElement>().apply {
            put("origin", JsonPrimitive(item.origin))
            put("sort", JsonPrimitive(item.sort))
            put("title", JsonPrimitive(item.title))
            put("starTime", JsonPrimitive(item.starTime))
            put("link", JsonPrimitive(item.link))
            item.pubDate?.let { put("pubDate", JsonPrimitive(it)) }
            item.description?.let { put("description", JsonPrimitive(it)) }
            item.content?.let { put("content", JsonPrimitive(it)) }
            item.image?.let { put("image", JsonPrimitive(it)) }
            put("group", JsonPrimitive(item.group))
            item.variable?.let { put("variable", JsonPrimitive(it)) }
            put("type", JsonPrimitive(item.type))
            put("durPos", JsonPrimitive(item.durPos))
        },
    )

    private fun replaceRuleEntry(rule: ReplaceRule): JsonObject = buildJsonObject {
        put("id", rule.id.toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(rule.id))
        put("name", JsonPrimitive(rule.name))
        put("group", JsonPrimitive(rule.group ?: ""))
        put("pattern", JsonPrimitive(rule.pattern))
        put("replacement", JsonPrimitive(rule.replacement))
        put("isRegex", JsonPrimitive(rule.isRegex))
        put("isEnabled", JsonPrimitive(rule.isEnabled))
        put("scope", JsonPrimitive(rule.scope ?: ""))
        put("excludeScope", JsonPrimitive(rule.excludeScope ?: ""))
        put("scopeTitle", JsonPrimitive(rule.scopeTitle))
        put("scopeContent", JsonPrimitive(rule.scopeContent))
        put("order", JsonPrimitive(rule.order))
        put("timeoutMillisecond", JsonPrimitive(rule.timeoutMillisecond))
    }

    private fun groupEntry(group: BookGroup): JsonObject = buildJsonObject {
        put("bookSort", JsonPrimitive(-1))
        put("enableRefresh", JsonPrimitive(true))
        put("groupId", JsonPrimitive(group.id))
        put("groupName", JsonPrimitive(group.name))
        put("order", JsonPrimitive(group.sortOrder))
        put("show", JsonPrimitive(false))
    }

    /**
     * 书签条目。字段顺序与省略规则照抄真实备份：
     * `bookAuthor, bookName, bookText, chapterIndex, chapterName, chapterPos, content, time`。
     * 其中 `content` 在真实备份里恒为 `""`（Legado 用它存批注），因此**保留空串**而不是省略。
     */
    private fun bookmarkEntry(mark: Bookmark): JsonObject = buildJsonObject {
        mark.bookAuthor?.takeIf { it.isNotBlank() }?.let { put("bookAuthor", JsonPrimitive(it)) }
        put("bookName", JsonPrimitive(mark.bookName))
        mark.bookText?.takeIf { it.isNotBlank() }?.let { put("bookText", JsonPrimitive(it)) }
        put("chapterIndex", JsonPrimitive(mark.chapterIndex))
        mark.chapterName?.takeIf { it.isNotBlank() }?.let { put("chapterName", JsonPrimitive(it)) }
        put("chapterPos", JsonPrimitive(mark.chapterPos))
        put("content", JsonPrimitive(mark.content.orEmpty()))
        put("time", JsonPrimitive(mark.createdAt))
    }

    /**
     * 书架条目（含阅读进度）。
     *
     * 字段顺序照抄真实备份（Gson 按类字段声明顺序输出）：author, bookUrl, canUpdate, coverUrl,
     * customCoverUrl, durChapterIndex, durChapterPos, durChapterTime, durChapterTitle, group, intro,
     * kind, lastCheckCount, lastCheckTime, latestChapterTime, latestChapterTitle, name, order, origin,
     * originName, originOrder, readConfig, syncTime, tocUrl, totalChapterNum, type, variable, wordCount。
     */
    private fun shelfEntry(
        book: BookshelfItem,
        index: Int,
        groupIdByName: Map<String, Long>,
        sourceNameById: Map<String, String>,
    ): JsonObject = buildJsonObject {
        book.author?.takeIf { it.isNotBlank() }?.let { put("author", JsonPrimitive(it)) }
        put("bookUrl", JsonPrimitive(book.bookUrl))
        put("canUpdate", JsonPrimitive(book.canUpdate))
        book.coverUrl?.takeIf { it.isNotBlank() }?.let { put("coverUrl", JsonPrimitive(it)) }
        // 阅读进度三件套
        put("durChapterIndex", JsonPrimitive(book.chapterIndex ?: 0))
        // `durChapterPos` 的语义**按类型分流**（两套语义绝不混用）：
        // - 有声书：就是**毫秒**（与 `reading_progress.position_ms` 同语义）⇒ 直传，否则换设备后从头播；
        // - 文本/漫画：Legado 存的是字符偏移，服务端只有 `0..1` 比例 ⇒ 写 0，绝不把比例冒充成偏移。
        put("durChapterPos", JsonPrimitive(if (book.bookKind == "audio") book.positionMs ?: 0L else 0L))
        put("durChapterTime", JsonPrimitive(book.lastReadAt))
        put("group", JsonPrimitive(book.groupName?.lowercase()?.let { groupIdByName[it] } ?: 0L))
        put("kind", JsonPrimitive(if (book.completed) "已完结" else "连载中"))
        put("lastCheckCount", JsonPrimitive(book.lastCheckCount))
        put("lastCheckTime", JsonPrimitive(book.lastCheckTime))
        put("latestChapterTime", JsonPrimitive(book.latestChapterTime))
        book.latestChapterTitle?.takeIf { it.isNotBlank() }?.let { put("latestChapterTitle", JsonPrimitive(it)) }
        put("name", JsonPrimitive(book.name))
        // order 只影响书架手动排序；用稳定的递减序号（与真实备份的负值风格一致），
        // 保证同样的数据库多次导出得到完全相同的文件。
        put("order", JsonPrimitive(-(index + 1).toLong()))
        put("origin", JsonPrimitive(book.sourceId))
        sourceNameById[book.sourceId]?.let { put("originName", JsonPrimitive(it)) }
        put("originOrder", JsonPrimitive(0L))
        put("syncTime", JsonPrimitive(book.lastReadAt))
        put("tocUrl", JsonPrimitive(book.tocUrl))
        // 智能分组使用的是目录总章数；`totalChapters` 是正文缓存任务的目标章数。
        // 新库两者通常一致，但旧行可能只有缓存状态，故保留它作为兜底。
        put("totalChapterNum", JsonPrimitive(book.catalogChapters.takeIf { it > 0 } ?: book.totalChapters))
        // 类型位必须跟着 book_kind 走（见类注释「type 必须按 book_kind 写」）：
        // 一律写 8 会让漫画/听书在手机端落进文字阅读器，等于"导出即丢类型"。
        put("type", JsonPrimitive(legadoBookType(book.bookKind, book.updateError)))
        // 书籍变量（Legado `Book.variable`）：**必须导出**，否则换设备后听书音色/朗读者设置就丢了。
        // 字段顺序按 Legado 实体声明顺序，`variable` 在 `type` 之后、`wordCount` 之前。
        book.variable?.takeIf { it.isNotBlank() }?.let { put("variable", JsonPrimitive(it)) }
    }

    /**
     * `book_kind` → Legado `Book.type` **位标志**（唯一映射点）。
     *
     * 数值与 `legado-with-MD3/app/src/main/java/io/legado/app/constant/BookType.kt` 逐字对齐：
     * `text = 0b1000 (8)`、`audio = 0b100000 (32)`、`image = 0b1000000 (64)`。
     * 手机端按位判断用哪个阅读器，所以这里写错就等于「导出后点不开」。
     *
     * 同时带上 `updateError(16)` 位：服务端现已持久化 Android `BookType.updateError`，
     * 导出再导入后应保留“最近一次目录刷新失败”的状态。
     */
    private fun legadoBookType(bookKind: String, updateError: Boolean): Int = when (bookKind.trim().lowercase()) {
        "audio" -> LEGADO_TYPE_AUDIO
        "comic" -> LEGADO_TYPE_IMAGE
        // 本地书 = `local(256) | text(8)` = 264（真实备份里 14 条就是本地书）。
        // 只写 8 会让手机端把本地书当普通网络小说；带上 256 位才是「本地书籍」。
        "local" -> LEGADO_TYPE_LOCAL
        else -> LEGADO_TYPE_TEXT
    } or if (updateError) 0b10000 else 0

    // ------------------------------------------------------------------ 排版
    /** 递归按 2 空格缩进输出（对齐 Gson `setPrettyPrinting` + `disableHtmlEscaping`）。 */
    private fun writeJson(element: JsonElement, depth: Int, out: StringBuilder) {
        when (element) {
            is JsonArray -> {
                if (element.isEmpty()) {
                    out.append("[]")
                    return
                }
                out.append("[\n")
                element.forEachIndexed { index, child ->
                    indent(out, depth + 1)
                    writeJson(child, depth + 1, out)
                    if (index != element.size - 1) out.append(',')
                    out.append('\n')
                }
                indent(out, depth)
                out.append(']')
            }
            is JsonObject -> {
                if (element.isEmpty()) {
                    out.append("{}")
                    return
                }
                out.append("{\n")
                val items = element.entries.toList()
                items.forEachIndexed { index, (key, value) ->
                    indent(out, depth + 1)
                    out.append(quote(key)).append(": ")
                    writeJson(value, depth + 1, out)
                    if (index != items.size - 1) out.append(',')
                    out.append('\n')
                }
                indent(out, depth)
                out.append('}')
            }
            // JsonNull 是 JsonPrimitive 的子类，必须先判
            is JsonNull -> out.append("null")
            is JsonPrimitive -> out.append(if (element.isString) quote(element.content) else element.content)
        }
    }

    private fun render(element: JsonElement): String = StringBuilder().also { writeJson(element, 0, it) }.toString()

    private fun indent(out: StringBuilder, depth: Int) {
        repeat(depth) { out.append("  ") }
    }

    /**
     * 字符串转义。
     *
     * **刻意不转义 `<` `>` `&` `=` `'`** —— 真实备份里书源 `exploreUrl` 是 `<js>…</js>`、
     * 正文里也有这些字符，Gson 关掉 HTML 转义后正是原样输出。
     */
    private fun quote(value: String): String {
        val out = StringBuilder(value.length + 2)
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (ch < '\u0020') out.append("\\u%04x".format(ch.code)) else out.append(ch)
            }
        }
        out.append('"')
        return out.toString()
    }

    /** 只写有值的键，省略空值（对齐真实备份的省略行为）。 */
    private fun buildJsonObject(block: JsonObjectBuilder.() -> Unit): JsonObject =
        JsonObject(JsonObjectBuilder().apply(block).map)

    private class JsonObjectBuilder {
        val map = LinkedHashMap<String, JsonElement>()
        fun put(key: String, value: JsonElement) {
            map[key] = value
        }
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private companion object {
        /** Legado `BookType.text`（0b1000）。 */
        const val LEGADO_TYPE_TEXT = 8

        /** Legado `BookType.audio`（0b100000）。 */
        const val LEGADO_TYPE_AUDIO = 32

        /** Legado `BookType.image`（0b1000000，漫画/图片书）。 */
        const val LEGADO_TYPE_IMAGE = 64

        /** Legado `BookType.local`（0b100000000，256）**按位或**文本位 ⇒ 264。 */
        const val LEGADO_TYPE_LOCAL = 256 or LEGADO_TYPE_TEXT
    }
}
