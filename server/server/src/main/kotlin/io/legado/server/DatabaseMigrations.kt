package io.legado.server

import java.net.URI

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.sqlite.SQLiteConfig
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.sql.ResultSet
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlin.concurrent.withLock


internal fun Database.migrateReadingProgress(db: Connection) {
    val columns = db.createStatement().use { statement ->
        statement.executeQuery("pragma table_info(reading_progress)").use { result ->
            buildSet { while (result.next()) add(result.getString("name")) }
        }
    }
    if ("scroll_position" !in columns) {
        db.createStatement().use { it.executeUpdate("alter table reading_progress add column scroll_position real not null default 0") }
    }
    // 有声书的毫秒进度（G-1 裁决选 (a)：新增列，不动既有 0..1 校验与文本/漫画语义）。
    // 幂等：老库补列，新库由上方 create table + 本句都安全。
    if ("position_ms" !in columns) {
        db.createStatement().use { it.executeUpdate("alter table reading_progress add column position_ms integer") }
    }
    // Android 智能组只关心 `durChapterPos` 是否为 0。文本/漫画的字符偏移仍不能塞进
    // `scroll_position`，因此单独保存“章内位置已开始”这一位，供 Android 分组边界精确复用。
    if ("position_started" !in columns) {
        db.createStatement().use { it.executeUpdate("alter table reading_progress add column position_started integer not null default 0") }
    }
    db.createStatement().use {
        it.executeUpdate(
            """
            update reading_progress
            set position_started = 1
            where position_started = 0
              and (scroll_position > 0 or coalesce(position_ms, 0) > 0)
            """.trimIndent(),
        )
    }
}
internal fun Database.migrateBookshelf(db: Connection) {
    val columns = db.createStatement().use { statement -> statement.executeQuery("pragma table_info(book_shelf)").use { rs -> buildSet { while (rs.next()) add(rs.getString("name")) } } }
    if ("completed" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column completed integer not null default 0") }
    if ("catalog_chapters" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column catalog_chapters integer not null default 0") }
    if ("latest_chapter_title" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column latest_chapter_title text") }
    if ("latest_chapter_time" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column latest_chapter_time integer not null default 0") }
    if ("last_check_time" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column last_check_time integer not null default 0") }
    if ("last_check_count" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column last_check_count integer not null default 0") }
    if ("can_update" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column can_update integer not null default 1") }
    if ("update_error" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column update_error integer not null default 0") }
    if ("alternate_sources" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column alternate_sources text") }
    if ("group_name" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column group_name text") }
    if ("book_kind" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column book_kind text") }
    // 书籍变量（Legado `Book.variable`）：JSON 对象字符串，供书源 JS 的 `book.getVariable(...)` 读取。
    // 幂等：老库补列，新库由 create table 之外的这条也安全（列已存在则跳过）。
    if ("variable" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column variable text") }
    if ("use_replace_rule" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column use_replace_rule integer not null default 1") }
    if ("local_file_sha256" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column local_file_sha256 text") }
    if ("local_file_ext" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column local_file_ext text") }
    if ("local_file_size" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column local_file_size integer") }
    if ("local_delivery_mode" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column local_delivery_mode text") }
    if ("local_page_count" !in columns) db.createStatement().use { it.executeUpdate("alter table book_shelf add column local_page_count integer") }
    db.createStatement().use { it.executeUpdate("create index if not exists idx_book_shelf_local_sha256 on book_shelf(local_file_sha256)") }
    backfillCatalogChapters(db)
    backfillBookKind(db)
}

/**
 * 老库没有 Android 的 `Book.totalChapterNum`，从已有 TOC / 缓存状态做一次幂等回填。
 *
 * 必须用 Kotlin 解码而不是相关子查询：SQLite 在 `UPDATE` 的标量子查询里不支持引用
 * 目标行的列（隔离迁移实测报 `no such column: book_shelf.toc_url`）。
 * 后续每次保存目录/启动缓存都会增量维护该列，因此这里只需处理仍为 0 的历史行。
 */
internal fun Database.backfillCatalogChapters(db: Connection) {
    val missing = db.prepareStatement(
        """
        select source_id, book_url, toc_url
        from book_shelf
        where coalesce(catalog_chapters, 0) <= 0
        """.trimIndent(),
    ).use { stmt ->
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(Triple(rs.getString(1), rs.getString(2), rs.getString(3)))
                }
            }
        }
    }
    if (missing.isEmpty()) return

    fun key(sourceId: String, url: String) = "$sourceId\u0000$url"

    // updated_at desc + putIfAbsent：同 URL 有多个缓存时优先采用最新目录。
    val tocCounts = mutableMapOf<String, Int>()
    db.createStatement().use { stmt ->
        stmt.executeQuery(
            "select source_id,toc_url,chapters_json from book_toc_cache order by updated_at desc",
        ).use { rs ->
            while (rs.next()) {
                val mapKey = key(rs.getString(1), rs.getString(2))
                if (mapKey in tocCounts) continue
                val count = runCatching {
                    Json.decodeFromString<List<Chapter>>(rs.getString(3)).size
                }.getOrDefault(0)
                if (count > 0) tocCounts[mapKey] = count
            }
        }
    }

    val statusTotals = mutableMapOf<String, Int>()
    db.createStatement().use { stmt ->
        stmt.executeQuery(
            "select source_id,book_url,total_chapters from book_cache_status where total_chapters > 0",
        ).use { rs ->
            while (rs.next()) {
                statusTotals[key(rs.getString(1), rs.getString(2))] = rs.getInt(3)
            }
        }
    }

    db.prepareStatement(
        "update book_shelf set catalog_chapters=? where source_id=? and book_url=?",
    ).use { update ->
        missing.forEach { (sourceId, bookUrl, tocUrl) ->
            val count = tocCounts[key(sourceId, tocUrl)]
                ?: tocCounts[key(sourceId, bookUrl)]
                ?: statusTotals[key(sourceId, bookUrl)]
                ?: 0
            if (count <= 0) return@forEach
            update.setInt(1, count)
            update.setString(2, sourceId)
            update.setString(3, bookUrl)
            update.addBatch()
        }
        update.executeBatch()
    }
}

/**
 * 一次性回填书架 `book_kind`：**本地书身份优先 → 书自己的 `tab` → 书源声明兜底**
 * （见 [BookKind.isLocalRef] / [BookKind.resolveOrNull]）。
 *
 * 覆盖三类历史数据：老书架行 `book_kind` 为空；备份导入时"书自己没说类型"但书源声明了类型的行；
 * 以及**本地导入书**（可能是空、也可能是早年按小说写成的 `novel`）—— issue #66 起本地书自成一类，
 * 必须落库成 `local`，否则前端只能靠 `sourceId` 猜、备份导出的 `type` 位也写不对。
 *
 * 「新数据不再出错」≠「老数据自动好了」（AGENTS.md）：此函数幂等，只动上面这三类；
 * 只做一次 `select` + 少量 `update`，**不解析任何书**（启动路径不许重 I/O）。
 */
internal fun Database.backfillBookKind(db: Connection) {
    val resolved = mutableListOf<Triple<String, String, String>>()
    // 也覆盖**已被写成 'novel' 的历史行**：老逻辑只认源声明，把聚合源里的漫画写成了 novel
    // （真实现场：用户书架上 15 本漫画全被写成 novel）。「新数据不再出错」≠「老数据自动好了」，
    // 所以这里对 `novel` 也做一次幂等纠正 —— 判据是**书自己的 tab**，不是猜。
    db.prepareStatement(
        """select s.source_id, s.book_url, s.book_kind, src.payload from book_shelf s
           left join source src on src.id = s.source_id
           where s.book_kind is null or s.book_kind = '' or s.book_kind = 'novel'""",
    ).use { st ->
        st.executeQuery().use { rs ->
            while (rs.next()) {
                val sourceId = rs.getString(1)
                val bookUrl = rs.getString(2)
                val current = rs.getString(3)?.trim()?.lowercase().orEmpty()
                // 本地书是**身份**而非"书的说法"：`loc_book` / `local://` 一律 `local`，
                // 绝不让它掉进下面的 tab/源声明推导（那是给在线书用的）。
                val kind = if (BookKind.isLocalRef(sourceId, bookUrl)) {
                    BookKind.LOCAL.wire
                } else {
                    // 书自己的 tab 优先（聚合源不声明类型，只能靠这个）；都没有 ⇒ 不写
                    BookKind.resolveOrNull(null, bookUrl, rs.getString(4)) ?: continue
                }
                if (kind == current) continue // 已经是这个值 ⇒ 跳过，不做无谓写库
                resolved.add(Triple(sourceId, bookUrl, kind))
            }
        }
    }
    for ((sourceId, bookUrl, kind) in resolved) {
        db.prepareStatement("update book_shelf set book_kind=? where source_id=? and book_url=?").use { u ->
            u.setString(1, kind); u.setString(2, sourceId); u.setString(3, bookUrl); u.executeUpdate()
        }
    }
}

/**
 * 立刻跑一次「书籍类型回填」（备份导入后调用）。
 *
 * ## 为什么需要它（而不是等下次启动）
 * 备份导入只按**书自己的 `tab`** 定类型；书自己没说、但书源确实声明了类型的书，
 * 要等启动期回填才会被修正 ⇒ 导入完立刻点开那本漫画会先落到文字阅读器。
 * 因此导入流程结束时显式调一次（与启动期回填同一个实现，幂等）。
 */
fun Database.backfillBookKindFromSources() = write { db -> backfillBookKind(db) }
internal fun Database.migrateSourceTable(db: Connection) {
    val columns = db.createStatement().use { statement ->
        statement.executeQuery("pragma table_info(source)").use { rs ->
            buildSet { while (rs.next()) add(rs.getString("name")) }
        }
    }
    if ("has_login" !in columns) {
        db.createStatement().use {
            it.executeUpdate("alter table source add column has_login integer not null default 0")
        }
    }
    var addedExploreColumn = false
    if ("enabled_explore" !in columns) {
        db.createStatement().use {
            it.executeUpdate("alter table source add column enabled_explore integer not null default 1")
        }
        addedExploreColumn = true
    }
    if ("has_explore" !in columns) {
        db.createStatement().use {
            it.executeUpdate("alter table source add column has_explore integer not null default 0")
        }
        addedExploreColumn = true
    }
    if ("custom_order" !in columns) {
        db.createStatement().use {
            it.executeUpdate("alter table source add column custom_order integer not null default 0")
        }
        addedExploreColumn = true
    }
    if ("book_source_type" !in columns) {
        db.createStatement().use {
            it.executeUpdate("alter table source add column book_source_type integer not null default 0")
        }
        addedExploreColumn = true
    }
    db.createStatement().use {
        it.executeUpdate("update source set has_login = 1 where (payload like '%\"loginUi\"%' or payload like '%\"loginUrl\"%' or payload like '%\"loginCheckJs\"%') and (has_login is null or has_login = 0)")
    }
    val backfillDone = db.prepareStatement("select value from app_setting where key = 'source_explore_index_v1'").use { stmt ->
        stmt.executeQuery().use { rs -> rs.next() && rs.getString(1) == "1" }
    }
    if (addedExploreColumn || !backfillDone) {
        // 原子回填派生索引列并写入完成标记（中断重启后可安全重试），严禁修改 payload 原文。
        val rows = db.createStatement().use { stmt ->
            stmt.executeQuery("select id, payload from source").use { rs ->
                buildList {
                    while (rs.next()) {
                        add(rs.getString(1) to rs.getString(2))
                    }
                }
            }
        }
        val prevAutoCommit = db.autoCommit
        db.autoCommit = false
        try {
            if (rows.isNotEmpty()) {
                db.prepareStatement(
                    "update source set enabled_explore = ?, has_explore = ?, custom_order = ?, book_source_type = ? where id = ?",
                ).use { update ->
                    rows.forEach { (id, payload) ->
                        val meta = SourceCodec.extractExploreIndex(payload)
                        update.setInt(1, if (meta.enabledExplore) 1 else 0)
                        update.setInt(2, if (meta.hasExplore) 1 else 0)
                        update.setInt(3, meta.customOrder)
                        update.setInt(4, meta.bookSourceType)
                        update.setString(5, id)
                        update.addBatch()
                    }
                    update.executeBatch()
                }
            }
            db.prepareStatement(
                """
                insert into app_setting(key, value, updated_at) values('source_explore_index_v1', '1', ?)
                on conflict(key) do update set value = excluded.value, updated_at = excluded.updated_at
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, System.currentTimeMillis())
                stmt.executeUpdate()
            }
            db.commit()
        } catch (error: Throwable) {
            db.rollback()
            throw error
        } finally {
            db.autoCommit = prevAutoCommit
        }
    }
    db.createStatement().use {
        it.executeUpdate("create index if not exists idx_source_explore on source(enabled_explore, has_explore, custom_order asc)")
    }
}
internal fun Database.migrateBookContentCache(db: Connection) {
    val columns = db.createStatement().use { statement ->
        statement.executeQuery("pragma table_info(book_content_cache)").use { rs ->
            buildSet { while (rs.next()) add(rs.getString("name")) }
        }
    }
    if ("raw_title" !in columns) {
        db.createStatement().use { it.executeUpdate("alter table book_content_cache add column raw_title text") }
    }
    if ("raw_content" !in columns) {
        db.createStatement().use { it.executeUpdate("alter table book_content_cache add column raw_content text") }
    }
}

/**
 * 漫画图片索引的增量迁移（幂等）。
 *
 * 为什么需要它：`manga_image_cache` 在实现中途调整过形状 —— 从「只记已落盘的字节」
 * 改成「**清单阶段先登记 pending 行**（因为对外 key 是 URL 派生的哈希、不可逆，
 * 服务端必须留着 URL 才知道去哪抓），按需再填充字节」。开发期已经建过表的库必须能平滑加上新列。
 */
internal fun Database.migrateBookCacheStatus(db: Connection) {
    val columns = db.createStatement().use { statement ->
        statement.executeQuery("pragma table_info(book_cache_status)").use { rs ->
            buildSet { while (rs.next()) add(rs.getString("name")) }
        }
    }
    if ("request_start_index" !in columns) {
        db.createStatement().use { it.executeUpdate("alter table book_cache_status add column request_start_index integer") }
    }
    if ("request_end_index" !in columns) {
        db.createStatement().use { it.executeUpdate("alter table book_cache_status add column request_end_index integer") }
    }
    if ("request_count" !in columns) {
        db.createStatement().use { it.executeUpdate("alter table book_cache_status add column request_count integer") }
    }
    if ("chapter_concurrency" !in columns) {
        db.createStatement().use {
            it.executeUpdate(
                "alter table book_cache_status add column chapter_concurrency integer not null default $BOOK_CACHE_DEFAULT_CONCURRENCY",
            )
        }
    }
    if ("automatic" !in columns) {
        db.createStatement().use {
            it.executeUpdate("alter table book_cache_status add column automatic integer not null default 0")
        }
    }
}

internal fun Database.migrateMangaImageCache(db: Connection) {
    val columns = db.createStatement().use { statement ->
        statement.executeQuery("pragma table_info(manga_image_cache)").use { rs ->
            buildSet { while (rs.next()) add(rs.getString("name")) }
        }
    }
    if (columns.isEmpty()) return
    if ("chapter_index" !in columns) {
        db.createStatement().use { it.executeUpdate("alter table manga_image_cache add column chapter_index integer not null default 0") }
    }
    if ("segment_index" !in columns) {
        db.createStatement().use { it.executeUpdate("alter table manga_image_cache add column segment_index integer not null default 0") }
    }
    if ("state" !in columns) {
        db.createStatement().use { it.executeUpdate("alter table manga_image_cache add column state text not null default 'pending'") }
    }
    if ("last_error" !in columns) {
        db.createStatement().use { it.executeUpdate("alter table manga_image_cache add column last_error text") }
    }
}

/**
 * 缓存落盘相对路径（`file_path`）的增量迁移（幂等）。
 *
 * 缓存目录从「散列两级目录」改成「书/章可读目录」后，行必须记住自己落在哪 ——
 * 但**它只是快路径缓存**：读取定位还有第二级（无中文的哈希+序号扫描，见
 * `AtomicFileStore.findByNameFree`），所以即使这一列为空也不会读不到文件。
 */
internal fun Database.migrateCacheFilePaths(db: Connection) {
    // `cover_cache` 同列同理：封面文件名从 `covers/<key>` 改成 `<书名 (书哈希).扩展名>` 后，
    // 行必须记住自己落在哪；读取侧同样有兜底（哈希段无中文扫描 + 旧形态 `covers/<key>`）。
    listOf("manga_image_cache", "audio_cache", "cover_cache").forEach { table ->
        val columns = db.createStatement().use { statement ->
            statement.executeQuery("pragma table_info($table)").use { rs ->
                buildSet { while (rs.next()) add(rs.getString("name")) }
            }
        }
        if (columns.isEmpty()) return@forEach
        if ("file_path" !in columns) {
            db.createStatement().use { it.executeUpdate("alter table $table add column file_path text not null default ''") }
        }
    }
}

/** 幂等校验并补齐 RSS 相关表列与索引，同时写入 schema 版本标记。 */
internal fun Database.migrateRssTables(db: Connection) {
    fun tableCols(table: String): Set<String> = db.createStatement().use { statement ->
        statement.executeQuery("pragma table_info($table)").use { rs ->
            buildSet { while (rs.next()) add(rs.getString("name")) }
        }
    }
    val sourceCols = tableCols("rss_source")
    if (sourceCols.isNotEmpty()) {
        if ("has_search" !in sourceCols) {
            db.createStatement().use { it.executeUpdate("alter table rss_source add column has_search integer not null default 0") }
        }
        if ("last_update_time" !in sourceCols) {
            db.createStatement().use { it.executeUpdate("alter table rss_source add column last_update_time integer not null default 0") }
        }
    }
    val done = db.prepareStatement("select value from app_setting where key = 'rss_schema_v1'").use { stmt ->
        stmt.executeQuery().use { rs -> rs.next() && rs.getString(1) == "1" }
    }
    if (!done) {
        db.prepareStatement(
            """insert into app_setting(key, value, updated_at) values('rss_schema_v1', '1', ?)
               on conflict(key) do update set value=excluded.value, updated_at=excluded.updated_at""",
        ).use { stmt ->
            stmt.setLong(1, System.currentTimeMillis())
            stmt.executeUpdate()
        }
    }
}
