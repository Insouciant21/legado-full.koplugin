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


fun Database.saveProgress(progress: ReadingProgress): ReadingProgress = write { db ->
    val now = System.currentTimeMillis()
    val positionStarted = progress.positionStarted || progress.scrollPosition > 0.0 || (progress.positionMs ?: 0L) > 0L
    // `position_ms` 用 `coalesce(excluded, ...)` 而不是直接覆盖：
    // 小说/漫画的写入路径从不带这个字段（null），绝不能因为一次文本阅读把音频的毫秒进度抹掉。
    db.prepareStatement("""insert into reading_progress(source_id,book_url,chapter_url,chapter_index,position_started,scroll_position,position_ms,updated_at) values(?,?,?,?,?,?,?,?)
        on conflict(source_id,book_url) do update set chapter_url=excluded.chapter_url,chapter_index=excluded.chapter_index,position_started=excluded.position_started,scroll_position=excluded.scroll_position,position_ms=coalesce(excluded.position_ms,reading_progress.position_ms),updated_at=excluded.updated_at""").use {
        it.setString(1, progress.sourceId); it.setString(2, progress.bookUrl); it.setString(3, progress.chapterUrl); it.setInt(4, progress.chapterIndex)
        it.setInt(5, if (positionStarted) 1 else 0); it.setDouble(6, progress.scrollPosition)
        progress.positionMs?.let { value -> it.setLong(7, value) } ?: it.setNull(7, java.sql.Types.INTEGER)
        it.setLong(8, now); it.executeUpdate()
    }
    db.prepareStatement("update book_shelf set last_read_at=? where source_id=? and book_url=?").use {
        it.setLong(1, now); it.setString(2, progress.sourceId); it.setString(3, progress.bookUrl); it.executeUpdate()
    }
    progress.copy(updatedAt = now)
}
fun Database.getProgress(sourceId: String, bookUrl: String): ReadingProgress? = connect { db -> getProgress(db, sourceId, bookUrl) }
internal fun Database.getProgress(db: Connection, sourceId: String, bookUrl: String): ReadingProgress? = db.prepareStatement("select source_id,book_url,chapter_url,chapter_index,scroll_position,updated_at,position_ms,position_started from reading_progress where source_id=? and book_url=?").use {
    it.setString(1, sourceId); it.setString(2, bookUrl); it.executeQuery().use { rs -> if (rs.next()) rs.toReadingProgress() else null }
}

/** 读取服务端设置（前端设置存 localStorage，但**服务端自己用的**配置必须可持久化）。 */

fun Database.saveBookshelf(request: BookshelfWriteRequest, cover: CachedCover?): BookshelfItem = write { db ->
    val now = System.currentTimeMillis()
    db.autoCommit = false
    try {
        cover?.let { value -> db.prepareStatement("insert into cover_cache(cache_key,content_type) values(?,?) on conflict(cache_key) do update set content_type=excluded.content_type").use { it.setString(1, value.key); it.setString(2, value.contentType); it.executeUpdate() } }
        val altJson = request.alternateSources?.let { Json.encodeToString(it) }
        val cleanGroup = request.groupName?.trim()?.takeIf { it.isNotEmpty() }
        // 书名入库前统一清洗：去掉换行（目录页规则常把「最新章节标题」带进书名，
        // 书名可能出现 `"书名\n第八十章 …"` 这种脏数据。
        val cleanName = sanitizeBookName(request.name).ifBlank { request.name.trim() }
        // cover_url 与 cover_key 的「缺省」语义必须对齐成**保留**。
        //
        // 原先 cover_url 是 `excluded.cover_url` 无条件覆盖，而 cover_key 有 coalesce 保护 ——
        // 这个不对称会造成不可逆的数据损失：前端每次开书都会调一次「加入书架」
        // （main.tsx 的 openReader），而它传的 coverUrl 对「只靠外链、没有本地副本」的书是 undefined
        // ⇒ cover_url 被抹成 NULL ⇒ 该书的封面引用彻底消失，返回书架就再也看不到封面。
        // 实测（2026-10-03）已因此弄丢 2 本书的封面。缺省一律视为「保留」。
        //
        // cover_key 反过来改成「已有副本优先」：重复加入书架（例如再次从书源页打开）不该顶掉
        // 已经物化好的封面，手动选好的封面同理。
        db.prepareStatement("""insert into book_shelf(source_id,book_url,name,author,toc_url,cover_url,cover_key,last_read_at,alternate_sources,group_name,book_kind,catalog_chapters) values(?,?,?,?,?,?,?,?,?,?,?,?)
            on conflict(source_id,book_url) do update set name=excluded.name,author=excluded.author,toc_url=excluded.toc_url,cover_url=coalesce(excluded.cover_url,book_shelf.cover_url),cover_key=coalesce(book_shelf.cover_key,excluded.cover_key),last_read_at=excluded.last_read_at,alternate_sources=coalesce(excluded.alternate_sources,book_shelf.alternate_sources),group_name=coalesce(excluded.group_name,book_shelf.group_name),book_kind=coalesce(excluded.book_kind,book_shelf.book_kind),catalog_chapters=case when excluded.catalog_chapters > 0 then excluded.catalog_chapters else book_shelf.catalog_chapters end""").use {
            it.setString(1, request.sourceId); it.setString(2, request.bookUrl); it.setString(3, cleanName); it.setString(4, request.author); it.setString(5, request.tocUrl); it.setString(6, request.coverUrl?.trim()?.takeIf { u -> u.isNotEmpty() && !isSelfCoverReference(u, cover?.key) }); it.setString(7, cover?.key); it.setLong(8, now); it.setString(9, altJson); it.setString(10, cleanGroup); it.setString(11, request.bookKind); it.setInt(12, request.catalogChapters.coerceAtLeast(0)); it.executeUpdate()
        }
        val saved = getBookshelf(db, request.sourceId, request.bookUrl)!!
        db.commit()
        recordKindleChange(KindleChangeSignal.PLAN_CHANGED)
        saved
    } catch (error: Throwable) { db.rollback(); throw error } finally { db.autoCommit = true }
}
/** 静默回填书架类型（用于解析器在后端识别到漫画时的幂等修正）。 */
fun Database.setBookKindSilently(sourceId: String, bookUrl: String, kind: String = "comic") = write { db ->
    val updated = db.prepareStatement("update book_shelf set book_kind=? where source_id=? and book_url=?").use {
        it.setString(1, kind); it.setString(2, sourceId); it.setString(3, bookUrl); it.executeUpdate()
    }
    if (updated > 0) recordKindleChange(KindleChangeSignal.PLAN_CHANGED)
}

/**
 * 读书架上的书籍类型（`comic` / `audio` / `local` / `novel`）。
 *
 * ⚠️ **不在书架上不是错误**：调用方要的是"这本书是不是漫画"，
 * 不在书架上（例如从书源页直接打开）一律按 `novel` 处理，与 `BookshelfItem.bookKind` 的默认值同源。
 */
fun Database.getBookKind(sourceId: String, bookUrl: String): String = rawBookKind(sourceId, bookUrl) ?: "novel"

/**
 * 原始 `book_kind` 列（**不做默认值补齐**）：`null` / 空串表示"未分类"。
 *
 * `getBookKind` 会把未分类补成 `novel`，于是**分不清"没分类"与"明确是小说"**。
 * 判断"导入到底写没写这一列"（即"已经一样就跳过"是否真的跳过）必须看原始值。
 */
fun Database.rawBookKind(sourceId: String, bookUrl: String): String? = connect { db ->
    db.prepareStatement("select book_kind from book_shelf where source_id=? and book_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl)
        it.executeQuery().use { rs -> if (rs.next()) rs.getString(1)?.trim()?.takeIf { value -> value.isNotEmpty() } else null }
    }
}

/**
 * 这本书是否还在书架上。
 *
 * GC 的顺位 2 用它判「弃坑且已移出书架」；**查不到时调用方当作"在架"**（保守：不删比误删安全）。
 */
fun Database.shelfHasBook(sourceId: String, bookUrl: String): Boolean = connect { db ->
    db.prepareStatement("select 1 from book_shelf where source_id=? and book_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl)
        it.executeQuery().use { rs -> rs.next() }
    }
}

/**
 * 全部阅读锚点（GC 用：判断"当前读到哪一章"）。
 *
 * 一次性取回而不是逐本书查：GC 需要给**每本有缓存的书**算保护窗口，
 * 逐本 `getProgress` 是 N+1 次连接，在一堆书命中 GC 时会把读路径拖慢。
 */
fun Database.listReadingAnchors(): List<ReadingProgress> = connect { db ->
    db.prepareStatement("select source_id,book_url,chapter_url,chapter_index,scroll_position,updated_at,position_ms,position_started from reading_progress").use {
        it.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(rs.toReadingProgress())
                }
            }
        }
    }
}

/**
 * 读可空的 `position_ms`。
 *
 * ⚠️ AGENTS.md 铁律：**严禁用可空列做存在性 Elvis 判断**。这里读的是"字段可能为 NULL"，
 * 因此必须走 `getObject` 判 null，而不是 `getLong` 得到 0 再当成"有值"——
 * 0 毫秒是**合法进度**（章首），与"没有毫秒进度"是两件事。
 */

fun Database.recordCoverCache(coverKey: String, contentType: String = "image/*", filePath: String? = null) = write { db ->
    db.prepareStatement("insert into cover_cache(cache_key,content_type,file_path) values(?,?,?) on conflict(cache_key) do update set content_type=excluded.content_type, file_path=coalesce(nullif(excluded.file_path,''), cover_cache.file_path)").use {
        it.setString(1, coverKey)
        it.setString(2, contentType)
        it.setString(3, filePath.orEmpty())
        it.executeUpdate()
    }
}

/** 某张封面记下的相对路径（快路径）。没有记录或列为空 ⇒ null。 */
fun Database.coverFilePath(coverKey: String): String? = connect { db ->
    db.prepareStatement("select file_path from cover_cache where cache_key=?").use {
        it.setString(1, coverKey)
        it.executeQuery().use { rs -> if (rs.next()) rs.getString(1)?.takeIf { path -> path.isNotBlank() } else null }
    }
}

/** 无中文定位命中后的**回填**：把快路径修好（下次直出少一次扫盘）。 */
fun Database.updateCoverFilePath(coverKey: String, filePath: String) = write { db ->
    db.prepareStatement("update cover_cache set file_path=? where cache_key=?").use {
        it.setString(1, filePath)
        it.setString(2, coverKey)
        it.executeUpdate()
    }
}

/** 清掉快路径（封面文件被删除时调用，免得留一个指向空气的路径）。 */
fun Database.clearCoverFilePath(coverKey: String) = write { db ->
    db.prepareStatement("update cover_cache set file_path='' where cache_key=?").use {
        it.setString(1, coverKey)
        it.executeUpdate()
    }
}

/**
 * 某个相对路径当前**被哪些 key 认领**（`cover_cache.file_path = ?`）。
 *
 * 用途只有一个：封面按「书哈希」兜底定位时，同一本书可能有两张封面（换过图的常见形态），
 * 而 `书名 (书哈希).扩展名` 这个命名**天生容不下两版**。于是：
 * - **读**：候选文件若已被别的 key 认领 ⇒ 跳过（宁可判"没有"、回源重下，也绝不返回另一版字节）；
 * - **写**：覆盖同名文件前先把别的 key 的快路径清掉（那条路径装的不再是它的字节了）。
 */
fun Database.coverFilePathHolders(filePath: String): List<String> = connect { db ->
    db.prepareStatement("select cache_key from cover_cache where file_path=?").use {
        it.setString(1, filePath)
        it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
    }
}

/** 全部封面索引行（布局迁移用：key + 类型 + 已记的相对路径）。 */
fun Database.listCoverCache(): List<CoverCacheRow> = connect { db ->
    db.prepareStatement("select cache_key,content_type,file_path from cover_cache").use { st ->
        st.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(CoverCacheRow(rs.getString(1), rs.getString(2).orEmpty(), rs.getString(3).orEmpty()))
            }
        }
    }
}

/**
 * 引用某张封面的书架条目（按最近阅读倒序）。
 *
 * 这是封面读取的**兜底依据**：路径失效时用它的 `sourceId`/`bookUrl` 算出书哈希，
 * 再去封面根里按 `(书哈希)` 无中文扫描 —— 中文书名被改名也不会失联。
 */
fun Database.coverOwners(coverKey: String): List<CoverOwner> = connect { db ->
    db.prepareStatement("select name, source_id, book_url from book_shelf where cover_key=? order by last_read_at desc").use {
        it.setString(1, coverKey)
        it.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(CoverOwner(rs.getString(1).orEmpty(), rs.getString(2), rs.getString(3)))
            }
        }
    }
}

/**
 * 回写本地封面副本（`cover_key`），可选**同时**更新外链 `cover_url`。
 *
 * [coverUrl] 只在非空时一起写：默认 null ⇒ 与改动前**逐字一致**的行为
 * （既有调用点传的都是 4 个参数，语义不变）。
 * 深度回源补抓需要它——回源拿到的是原本那份**已过期签名地址的替代品**，
 * 只更新 `cover_key` 的话外链兜底依然是死的。
 */
fun Database.updateBookshelfCover(sourceId: String, bookUrl: String, coverKey: String, contentType: String = "image/*", coverUrl: String? = null): Boolean = write { db ->
    val exists = db.prepareStatement("select 1 from book_shelf where source_id=? and book_url=?").use { stmt ->
        stmt.setString(1, sourceId)
        stmt.setString(2, bookUrl)
        stmt.executeQuery().use { rs -> rs.next() }
    }
    if (!exists) return@write false

    db.prepareStatement("insert into cover_cache(cache_key,content_type) values(?,?) on conflict(cache_key) do update set content_type=excluded.content_type").use {
        it.setString(1, coverKey)
        it.setString(2, contentType)
        it.executeUpdate()
    }
    val updated = if (coverUrl.isNullOrBlank()) {
        db.prepareStatement("update book_shelf set cover_key=? where source_id=? and book_url=?").use {
            it.setString(1, coverKey)
            it.setString(2, sourceId)
            it.setString(3, bookUrl)
            it.executeUpdate() > 0
        }
    } else {
        db.prepareStatement("update book_shelf set cover_key=?, cover_url=? where source_id=? and book_url=?").use {
            it.setString(1, coverKey)
            it.setString(2, coverUrl)
            it.setString(3, sourceId)
            it.setString(4, bookUrl)
            it.executeUpdate() > 0
        }
    }
    if (updated) recordKindleChange(KindleChangeSignal.PLAN_CHANGED)
    updated
}
fun Database.listBookshelf(): List<BookshelfItem> = connect { db -> db.prepareStatement("""select s.source_id,s.book_url,s.name,s.author,s.toc_url,s.cover_key,p.chapter_index,p.scroll_position,s.last_read_at,coalesce(c.cached_chapters,0),coalesce(c.total_chapters,0),coalesce(c.state,'idle'),c.last_error,s.completed,s.alternate_sources,s.group_name,s.cover_url,s.book_kind,s.variable,p.position_ms,coalesce(s.catalog_chapters,0),coalesce(p.position_started,0),s.latest_chapter_title,s.latest_chapter_time,s.last_check_time,s.last_check_count,coalesce(s.can_update,1),coalesce(s.update_error,0),s.local_file_sha256,s.local_file_ext,s.local_file_size,s.local_delivery_mode from book_shelf s left join reading_progress p on p.source_id=s.source_id and p.book_url=s.book_url left join book_cache_status c on c.source_id=s.source_id and c.book_url=s.book_url order by s.last_read_at desc""").use { query -> query.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toShelf()) } } } }
internal fun Database.kindleShelfReadingGroups(db: Connection): Map<String, ShelfReadingGroups> = db.prepareStatement("""
    select entry.entry_key, p.chapter_index, p.position_started, p.scroll_position,
           p.position_ms, s.catalog_chapters
    from kindle_sync_entry entry
    join book_shelf s on s.source_id = json_extract(entry.payload, '$.sourceId')
                     and s.book_url = json_extract(entry.payload, '$.bookUrl')
    left join reading_progress p on p.source_id = s.source_id and p.book_url = s.book_url
    where entry.kind = 'published-summary'
""".trimIndent()).use { query ->
    query.executeQuery().use { rs ->
        buildMap {
            while (rs.next()) {
                val started = rs.getInt(3) != 0 || rs.getDouble(4) > 0.0 || rs.getLong(5) > 0L
                put(rs.getString(1), shelfReadingGroups(rs.getInt(2), started, rs.getInt(6)))
            }
        }
    }
}

fun Database.getShelfBookByUrl(bookUrl: String): BookshelfItem? = connect { db -> db.prepareStatement("""select s.source_id,s.book_url,s.name,s.author,s.toc_url,s.cover_key,p.chapter_index,p.scroll_position,s.last_read_at,coalesce(c.cached_chapters,0),coalesce(c.total_chapters,0),coalesce(c.state,'idle'),c.last_error,s.completed,s.alternate_sources,s.group_name,s.cover_url,s.book_kind,s.variable,p.position_ms,coalesce(s.catalog_chapters,0),coalesce(p.position_started,0),s.latest_chapter_title,s.latest_chapter_time,s.last_check_time,s.last_check_count,coalesce(s.can_update,1),coalesce(s.update_error,0),s.local_file_sha256,s.local_file_ext,s.local_file_size,s.local_delivery_mode from book_shelf s left join reading_progress p on p.source_id=s.source_id and p.book_url=s.book_url left join book_cache_status c on c.source_id=s.source_id and c.book_url=s.book_url where s.book_url=?""").use { it.setString(1, bookUrl); it.executeQuery().use { rs -> if (rs.next()) rs.toShelf() else null } } }

fun Database.findLocalBookBySha256(sha256: String): BookshelfItem? = connect { db ->
    if (sha256.isBlank()) return@connect null
    db.prepareStatement(
        """select s.source_id,s.book_url,s.name,s.author,s.toc_url,s.cover_key,p.chapter_index,p.scroll_position,s.last_read_at,coalesce(c.cached_chapters,0),coalesce(c.total_chapters,0),coalesce(c.state,'idle'),c.last_error,s.completed,s.alternate_sources,s.group_name,s.cover_url,s.book_kind,s.variable,p.position_ms,coalesce(s.catalog_chapters,0),coalesce(p.position_started,0),s.latest_chapter_title,s.latest_chapter_time,s.last_check_time,s.last_check_count,coalesce(s.can_update,1),coalesce(s.update_error,0),s.local_file_sha256,s.local_file_ext,s.local_file_size,s.local_delivery_mode from book_shelf s left join reading_progress p on p.source_id=s.source_id and p.book_url=s.book_url left join book_cache_status c on c.source_id=s.source_id and c.book_url=s.book_url where s.source_id=? and s.local_file_sha256=? order by s.last_read_at desc limit 1""",
    ).use {
        it.setString(1, LocalBookParser.LOC_BOOK_SOURCE_ID)
        it.setString(2, sha256.lowercase())
        it.executeQuery().use { rs -> if (rs.next()) rs.toShelf() else null }
    }
}

fun Database.findLocalBookByNameAndExt(name: String, ext: String?): BookshelfItem? = connect { db ->
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return@connect null
    val normExt = LocalBookFormats.normalizeExtension(ext)
    val sql = if (normExt != null) {
        """select s.source_id,s.book_url,s.name,s.author,s.toc_url,s.cover_key,p.chapter_index,p.scroll_position,s.last_read_at,coalesce(c.cached_chapters,0),coalesce(c.total_chapters,0),coalesce(c.state,'idle'),c.last_error,s.completed,s.alternate_sources,s.group_name,s.cover_url,s.book_kind,s.variable,p.position_ms,coalesce(s.catalog_chapters,0),coalesce(p.position_started,0),s.latest_chapter_title,s.latest_chapter_time,s.last_check_time,s.last_check_count,coalesce(s.can_update,1),coalesce(s.update_error,0),s.local_file_sha256,s.local_file_ext,s.local_file_size,s.local_delivery_mode from book_shelf s left join reading_progress p on p.source_id=s.source_id and p.book_url=s.book_url left join book_cache_status c on c.source_id=s.source_id and c.book_url=s.book_url where s.source_id=? and lower(s.name)=lower(?) and (s.local_file_ext=? or s.local_file_ext is null) order by s.last_read_at desc limit 1"""
    } else {
        """select s.source_id,s.book_url,s.name,s.author,s.toc_url,s.cover_key,p.chapter_index,p.scroll_position,s.last_read_at,coalesce(c.cached_chapters,0),coalesce(c.total_chapters,0),coalesce(c.state,'idle'),c.last_error,s.completed,s.alternate_sources,s.group_name,s.cover_url,s.book_kind,s.variable,p.position_ms,coalesce(s.catalog_chapters,0),coalesce(p.position_started,0),s.latest_chapter_title,s.latest_chapter_time,s.last_check_time,s.last_check_count,coalesce(s.can_update,1),coalesce(s.update_error,0),s.local_file_sha256,s.local_file_ext,s.local_file_size,s.local_delivery_mode from book_shelf s left join reading_progress p on p.source_id=s.source_id and p.book_url=s.book_url left join book_cache_status c on c.source_id=s.source_id and c.book_url=s.book_url where s.source_id=? and lower(s.name)=lower(?) order by s.last_read_at desc limit 1"""
    }
    db.prepareStatement(sql).use {
        it.setString(1, LocalBookParser.LOC_BOOK_SOURCE_ID)
        it.setString(2, trimmed)
        if (normExt != null) it.setString(3, normExt)
        it.executeQuery().use { rs -> if (rs.next()) rs.toShelf() else null }
    }
}
fun Database.setBookshelfCompleted(sourceId: String, bookUrl: String, completed: Boolean): BookshelfItem? = write { db ->
    db.prepareStatement("update book_shelf set completed=? where source_id=? and book_url=?").use {
        it.setInt(1, if (completed) 1 else 0); it.setString(2, sourceId); it.setString(3, bookUrl); it.executeUpdate()
    }
    getBookshelf(db, sourceId, bookUrl)
}
internal fun Database.getBookshelf(sourceId: String, bookUrl: String): BookshelfItem? =
    connect { db -> getBookshelf(db, sourceId, bookUrl) }

fun Database.setBookshelfCanUpdate(sourceId: String, bookUrl: String, canUpdate: Boolean): BookshelfItem? = write { db ->
    db.prepareStatement("update book_shelf set can_update=? where source_id=? and book_url=?").use {
        it.setInt(1, if (canUpdate) 1 else 0)
        it.setString(2, sourceId)
        it.setString(3, bookUrl)
        it.executeUpdate()
    }
    getBookshelf(db, sourceId, bookUrl)
}

/**
 * Android `MainViewModel.updateToc` 成功落库。
 *
 * `lastCheckCount` / `latestChapterTime` 只在目录变大时变化；没有新章节时仍更新
 * `lastCheckTime` 与末章标题，和 `BookChapterList.updateBookInfo` 的分支完全一致。
 */
fun Database.finishBookshelfRefresh(
    item: BookshelfItem,
    tocUrl: String,
    name: String?,
    author: String?,
    coverUrl: String?,
    chapters: List<Chapter>,
    checkedAt: Long = System.currentTimeMillis(),
    queueAutomaticCache: Boolean = false,
    resolvedBookUrl: String = item.bookUrl,
): BookshelfItem? = writeTransaction { db ->
    val total = chapters.size
    val hasNewChapters = total > item.catalogChapters
    val latestChapterTime = if (hasNewChapters) checkedAt else item.latestChapterTime
    val lastCheckCount = if (hasNewChapters) {
        (total - item.catalogChapters).coerceAtLeast(0)
    } else {
        item.lastCheckCount
    }
    val updated = db.prepareStatement("""
        update book_shelf set
          name=coalesce(?,name),
          author=coalesce(?,author),
          toc_url=case when ?<>'' then ? else toc_url end,
          cover_url=coalesce(?,cover_url),
          catalog_chapters=?,
          latest_chapter_title=?,
          latest_chapter_time=?,
          last_check_time=?,
          last_check_count=?,
          update_error=0
        where source_id=? and book_url=?
    """.trimIndent()).use { stmt ->
        stmt.setString(1, name?.trim()?.takeIf { it.isNotEmpty() })
        stmt.setString(2, author?.trim()?.takeIf { it.isNotEmpty() })
        stmt.setString(3, tocUrl.trim())
        stmt.setString(4, tocUrl.trim())
        stmt.setString(5, coverUrl?.trim()?.takeIf { it.isNotEmpty() })
        stmt.setInt(6, total)
        stmt.setString(7, chapters.lastOrNull()?.title?.trim()?.takeIf { it.isNotEmpty() })
        stmt.setLong(8, latestChapterTime)
        stmt.setLong(9, checkedAt)
        stmt.setInt(10, lastCheckCount)
        stmt.setString(11, item.sourceId)
        stmt.setString(12, item.bookUrl)
        stmt.executeUpdate()
    }
    if (updated == 0) return@writeTransaction null

    val chaptersJson = Json.encodeToString(chapters)
    for (url in setOf(item.bookUrl, tocUrl.trim(), resolvedBookUrl)) {
        if (url.isNotBlank()) saveTocCache(db, item.sourceId, url, chaptersJson, checkedAt)
    }
    val shelf = getBookshelf(db, item.sourceId, item.bookUrl) ?: return@writeTransaction null
    val metaChanged = shelf.name != item.name ||
        shelf.author != item.author ||
        shelf.tocUrl != item.tocUrl ||
        shelf.coverUrl != item.coverUrl
    if (metaChanged) {
        recordKindleChange(KindleChangeSignal.PLAN_CHANGED)
    }
    if (queueAutomaticCache && shelf.bookKind == BookKind.NOVEL.wire &&
        (shelf.cacheState == "ready" || shelf.cacheState == "idle")
    ) {
        val expected = chapterCacheKeys(chapters)
        val cached = cachedChapterCount(db, shelf.sourceId, shelf.bookUrl, expected)
        if (cached < expected.size) {
            queueBookCache(db, shelf.sourceId, shelf.bookUrl, total, cached)
            return@writeTransaction getBookshelf(db, shelf.sourceId, shelf.bookUrl)
        }
    }
    shelf
}

fun Database.markBookshelfRefreshFailed(sourceId: String, bookUrl: String): Boolean = write { db ->
    db.prepareStatement("update book_shelf set update_error=1 where source_id=? and book_url=?").use {
        it.setString(1, sourceId)
        it.setString(2, bookUrl)
        it.executeUpdate() > 0
    }
}

fun Database.updateBookshelfInfo(request: BookshelfInfoUpdateRequest, cover: CachedCover?): BookshelfItem? = write { db ->
    db.autoCommit = false
    try {
        var found = false
        var oldCover: String? = null
        var oldGroup: String? = null
        var oldAlts: String? = null
        var oldCoverUrl: String? = null
        // 必须把 cover_url 一起查出来 —— 「表里有」不等于「读得到」，
        // 缺了它就无从判断「字段缺省时该保留什么」（同类教训见备份导入封面那条）。
        db.prepareStatement("select cover_key, cover_url, group_name, alternate_sources from book_shelf where source_id=? and book_url=?").use {
            it.setString(1, request.sourceId); it.setString(2, request.bookUrl)
            it.executeQuery().use { rs ->
                if (rs.next()) {
                    found = true
                    oldCover = rs.getString(1)
                    oldCoverUrl = rs.getString(2)
                    oldGroup = rs.getString(3)
                    oldAlts = rs.getString(4)
                }
            }
        }
        if (!found) return@write null

        cover?.let { value ->
            db.prepareStatement("insert into cover_cache(cache_key,content_type) values(?,?) on conflict(cache_key) do update set content_type=excluded.content_type").use {
                it.setString(1, value.key); it.setString(2, value.contentType); it.executeUpdate()
            }
        }

        val newCoverKey = cover?.key
            ?: request.coverKey?.takeIf { it.isNotBlank() }
            ?: (if ((request.coverUrl != null && request.coverUrl.isBlank()) || (request.coverKey != null && request.coverKey.isBlank())) null else oldCover)
        val newGroup = if (request.groupName != null) request.groupName.trim().takeIf { it.isNotEmpty() } else oldGroup
        val newAlts = if (request.alternateSources != null) Json.encodeToString(request.alternateSources) else oldAlts
        // 拒绝把本服务自己的封面接口地址回写成 coverUrl。
        //
        // 编辑弹窗在没有外部 URL 时会回退调用 api.cover(coverKey)，
        // 于是把 `/api/covers/<自己的 key>` 当成"外部封面地址"存了回来，形成自引用。
        // 危害：一旦 coverKey 被清空，前端回退到 coverUrl 就指向自身，形成无意义的循环。
        //
        // cover_url 的三种情形必须区分开，不能再拿「缺省」兼职「清空」：
        //   ① 字段缺失（null）⇒ **保留**原值 —— 编辑弹窗只改书名/作者时不该顺手抹掉封面地址。
        //      原实现直接写 null，实测「不改封面点保存」会把 cover_url 抹成 NULL（不可逆）。
        //   ② 显式空串（""）  ⇒ 清除（编辑弹窗的「清除封面」按钮走这条）。
        //   ③ 有值            ⇒ 采用该值。
        // 传入自引用时退回原值而不是写 null —— 写 null 同样会毁掉外链兜底。
        val fallbackCoverUrl = oldCoverUrl?.takeIf { url -> !isSelfCoverReference(url, newCoverKey) }
        val newCoverUrl = when {
            request.coverUrl == null -> fallbackCoverUrl
            request.coverUrl.isBlank() -> null
            else -> request.coverUrl.takeIf { url -> !isSelfCoverReference(url, newCoverKey) } ?: fallbackCoverUrl
        }

        db.prepareStatement("update book_shelf set name=?, author=?, cover_url=?, cover_key=?, group_name=?, alternate_sources=? where source_id=? and book_url=?").use {
            it.setString(1, sanitizeBookName(request.name).ifBlank { request.name.trim() })
            it.setString(2, request.author)
            it.setString(3, newCoverUrl)
            it.setString(4, newCoverKey)
            it.setString(5, newGroup)
            it.setString(6, newAlts)
            it.setString(7, request.sourceId)
            it.setString(8, request.bookUrl)
            it.executeUpdate()
        }

        val orphan = oldCover.takeIf { value ->
            value != newCoverKey && db.prepareStatement("select 1 from book_shelf where cover_key=?").use {
                it.setString(1, value); !it.executeQuery().next()
            }
        }
        orphan?.let { value -> db.prepareStatement("delete from cover_cache where cache_key=?").use { it.setString(1, value); it.executeUpdate() } }

        // 书籍变量：只在**显式给了 custom 值**时才动（null = 不动），
        // 且做的是**合并**（其余键原样保留）—— 对齐 Legado 的 `putCustomVariable()`。
        // 这样「只改书名点保存」绝不会顺手清掉听书音色。
        request.customVariable?.let { value ->
            val merged = parseBookVariables(
                db.prepareStatement("select variable from book_shelf where source_id=? and book_url=?").use {
                    it.setString(1, request.sourceId); it.setString(2, request.bookUrl)
                    it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
                },
            ).toMutableMap()
            merged[Database.CUSTOM_VARIABLE_KEY] = value
            db.prepareStatement("update book_shelf set variable=? where source_id=? and book_url=?").use {
                it.setString(1, Json.encodeToString(merged.toMap()))
                it.setString(2, request.sourceId); it.setString(3, request.bookUrl)
                it.executeUpdate()
            }
        }

        // 本地书的 Kindle 分发模式（仅对本地书生效，且受当前文件格式允许集合约束）
        if (request.localDeliveryMode != null && BookKind.isLocalRef(request.sourceId, request.bookUrl)) {
            val existingExt = db.prepareStatement("select local_file_ext from book_shelf where source_id=? and book_url=?").use {
                it.setString(1, request.sourceId); it.setString(2, request.bookUrl)
                it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
            val resolvedMode = if (existingExt != null) {
                LocalBookFormats.resolveDeliveryMode(existingExt, request.localDeliveryMode)
            } else {
                request.localDeliveryMode.trim().lowercase().takeIf {
                    it == LocalBookFormats.DELIVERY_RAW_FILE || it == LocalBookFormats.DELIVERY_PARSED_EPUB
                }
            }
            if (resolvedMode != null) {
                db.prepareStatement("update book_shelf set local_delivery_mode=? where source_id=? and book_url=?").use {
                    it.setString(1, resolvedMode)
                    it.setString(2, request.sourceId); it.setString(3, request.bookUrl)
                    it.executeUpdate()
                }
            }
        }

        val updatedItem = getBookshelf(db, request.sourceId, request.bookUrl)
        db.commit()
        recordKindleChange(KindleChangeSignal.PLAN_CHANGED)
        updatedItem
    } catch (error: Throwable) {
        db.rollback(); throw error
    } finally {
        db.autoCommit = true
    }
}
fun Database.removeBookshelf(sourceId: String, bookUrl: String): String? = write { db ->
    db.autoCommit = false
    try {
        val key = db.prepareStatement("select cover_key from book_shelf where source_id=? and book_url=?").use { it.setString(1, sourceId); it.setString(2, bookUrl); it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null } }
        db.prepareStatement("delete from book_shelf where source_id=? and book_url=?").use { it.setString(1, sourceId); it.setString(2, bookUrl); it.executeUpdate() }
        db.prepareStatement("delete from reading_progress where source_id=? and book_url=?").use { it.setString(1, sourceId); it.setString(2, bookUrl); it.executeUpdate() }
        db.prepareStatement("delete from book_content_cache where source_id=? and book_url=?").use { it.setString(1, sourceId); it.setString(2, bookUrl); it.executeUpdate() }
        db.prepareStatement("delete from book_cache_status where source_id=? and book_url=?").use { it.setString(1, sourceId); it.setString(2, bookUrl); it.executeUpdate() }
        db.prepareStatement("delete from book_ignored_chapter where source_id=? and book_url=?").use { it.setString(1, sourceId); it.setString(2, bookUrl); it.executeUpdate() }
        db.prepareStatement("delete from book_toc_cache where source_id=? and (toc_url=? or toc_url like ?)").use { it.setString(1, sourceId); it.setString(2, bookUrl); it.setString(3, "%$bookUrl%"); it.executeUpdate() }
        val orphan = key?.takeIf { value -> db.prepareStatement("select 1 from book_shelf where cover_key=?").use { it.setString(1, value); !it.executeQuery().next() } }
        orphan?.let { value -> db.prepareStatement("delete from cover_cache where cache_key=?").use { it.setString(1, value); it.executeUpdate() } }
        db.commit()
        recordKindleChange(KindleChangeSignal.PLAN_CHANGED)
        orphan
    } catch (error: Throwable) { db.rollback(); throw error } finally { db.autoCommit = true }
}
fun Database.switchBookshelf(oldSourceId: String, oldBookUrl: String, request: BookshelfWriteRequest, cover: CachedCover?, alternateSources: List<SearchResult>? = null, identityUpdate: ((Connection) -> Unit)? = null): Pair<BookshelfItem, String?> = write { db ->
    val now = System.currentTimeMillis()
    db.autoCommit = false
    try {
        identityUpdate?.invoke(db)
        var oldCover: String? = null
        var oldGroup: String? = null
        db.prepareStatement("select cover_key, group_name from book_shelf where source_id=? and book_url=?").use {
            it.setString(1, oldSourceId); it.setString(2, oldBookUrl)
            it.executeQuery().use { rs ->
                if (rs.next()) {
                    oldCover = rs.getString(1)
                    oldGroup = rs.getString(2)
                }
            }
        }
        val existingAlts = db.prepareStatement("select alternate_sources from book_shelf where source_id=? and book_url=?").use {
            it.setString(1, oldSourceId); it.setString(2, oldBookUrl)
            it.executeQuery().use { rs ->
                if (rs.next()) rs.getString(1)?.let { raw -> runCatching { Json.decodeFromString<List<SearchResult>>(raw) }.getOrNull() } else null
            }
        } ?: emptyList()
        val oldSourceResult = SearchResult(sourceId = oldSourceId, name = request.name, author = request.author, bookUrl = oldBookUrl)
        val incomingAlts = alternateSources ?: request.alternateSources ?: emptyList()
        val combinedAlts = (listOf(oldSourceResult) + existingAlts + incomingAlts)
            .filter { it.sourceId != request.sourceId || it.bookUrl != request.bookUrl }
            .distinctBy { "${it.sourceId}\u0000${it.bookUrl}" }
        val altJson = Json.encodeToString(combinedAlts)
        val cleanGroup = request.groupName?.trim()?.takeIf { it.isNotEmpty() } ?: oldGroup

        // Android `BookInfoViewModel.saveBook`：新增（或换源）同名同作者的书时，把已有书的
        // `durChapterIndex` / `durChapterPos` / `durChapterTitle` 带过来，所以换源不会丢阅读进度。
        // 服务端的进度行按 (sourceId, bookUrl) 存，因此除了索引与比例，还要把章节地址
        // 重新映射到新源的目录条目上（新源目录缓存里有同下标/同标题的章节）。
        val oldProgress = getProgress(db, oldSourceId, oldBookUrl)
        db.prepareStatement("delete from book_shelf where source_id=? and book_url=?").use { it.setString(1, oldSourceId); it.setString(2, oldBookUrl); it.executeUpdate() }
        db.prepareStatement("delete from reading_progress where source_id=? and book_url=?").use { it.setString(1, oldSourceId); it.setString(2, oldBookUrl); it.executeUpdate() }
        db.prepareStatement("delete from book_content_cache where source_id=? and book_url=?").use { it.setString(1, oldSourceId); it.setString(2, oldBookUrl); it.executeUpdate() }
        db.prepareStatement("delete from book_cache_status where source_id=? and book_url=?").use { it.setString(1, oldSourceId); it.setString(2, oldBookUrl); it.executeUpdate() }
        db.prepareStatement("delete from book_ignored_chapter where source_id=? and book_url=?").use { it.setString(1, oldSourceId); it.setString(2, oldBookUrl); it.executeUpdate() }
        db.prepareStatement("delete from book_toc_cache where source_id=? and (toc_url=? or toc_url like ?)").use { it.setString(1, oldSourceId); it.setString(2, oldBookUrl); it.setString(3, "%$oldBookUrl%"); it.executeUpdate() }
        cover?.let { value -> db.prepareStatement("insert into cover_cache(cache_key,content_type) values(?,?) on conflict(cache_key) do update set content_type=excluded.content_type").use { it.setString(1, value.key); it.setString(2, value.contentType); it.executeUpdate() } }
        val newCoverKey = cover?.key ?: oldCover
        db.prepareStatement("""insert into book_shelf(source_id,book_url,name,author,toc_url,cover_url,cover_key,last_read_at,alternate_sources,group_name,book_kind,catalog_chapters) values(?,?,?,?,?,?,?,?,?,?,?,?)
            on conflict(source_id,book_url) do update set name=excluded.name,author=excluded.author,toc_url=excluded.toc_url,cover_url=coalesce(excluded.cover_url,book_shelf.cover_url),cover_key=coalesce(excluded.cover_key,book_shelf.cover_key),last_read_at=excluded.last_read_at,alternate_sources=excluded.alternate_sources,group_name=coalesce(excluded.group_name,book_shelf.group_name),book_kind=coalesce(excluded.book_kind,book_shelf.book_kind),catalog_chapters=case when excluded.catalog_chapters > 0 then excluded.catalog_chapters else book_shelf.catalog_chapters end""").use {
            it.setString(1, request.sourceId); it.setString(2, request.bookUrl); it.setString(3, request.name); it.setString(4, request.author); it.setString(5, request.tocUrl); it.setString(6, request.coverUrl); it.setString(7, newCoverKey); it.setLong(8, now); it.setString(9, altJson); it.setString(10, cleanGroup); it.setString(11, request.bookKind); it.setInt(12, request.catalogChapters.coerceAtLeast(0)); it.executeUpdate()
        }
        // 换源后把进度写到新书上；章节地址按新源目录缓存重新解析，解析不到就不写（宁可没有进度，
        // 也不能留一个指向旧源的脏章节地址）。
        oldProgress?.let { progress ->
            val remapped = remapChapterUrl(db, request.sourceId, request.tocUrl, progress)
            if (remapped != null) {
                db.prepareStatement("""insert into reading_progress(source_id,book_url,chapter_url,chapter_index,position_started,scroll_position,position_ms,updated_at) values(?,?,?,?,?,?,?,?)
                    on conflict(source_id,book_url) do update set chapter_url=excluded.chapter_url,chapter_index=excluded.chapter_index,position_started=excluded.position_started,scroll_position=excluded.scroll_position,position_ms=excluded.position_ms,updated_at=excluded.updated_at""").use {
                    it.setString(1, request.sourceId)
                    it.setString(2, request.bookUrl)
                    it.setString(3, remapped)
                    it.setInt(4, progress.chapterIndex)
                    it.setInt(5, if (progress.positionStarted || progress.scrollPosition > 0.0 || (progress.positionMs ?: 0L) > 0L) 1 else 0)
                    it.setDouble(6, progress.scrollPosition)
                    val positionMs = progress.positionMs
                    if (positionMs == null) it.setNull(7, java.sql.Types.INTEGER) else it.setLong(7, positionMs)
                    it.setLong(8, now)
                    it.executeUpdate()
                }
            }
        }
        val orphan = oldCover?.takeIf { value -> value != newCoverKey && db.prepareStatement("select 1 from book_shelf where cover_key=?").use { it.setString(1, value); !it.executeQuery().next() } }
        orphan?.let { value -> db.prepareStatement("delete from cover_cache where cache_key=?").use { it.setString(1, value); it.executeUpdate() } }
        val switched = getBookshelf(db, request.sourceId, request.bookUrl)!!
        db.commit()
        recordKindleChange(KindleChangeSignal.PLAN_CHANGED)
        recordKindleChange(KindleChangeSignal.CACHE_STATE)
        switched to orphan
    } catch (error: Throwable) { db.rollback(); throw error } finally { db.autoCommit = true }
}

/**
 * 换源时把进度里的章节地址映射到新源：优先按**章节下标**，下标越界时按旧标题匹配。
 *
 * 只在**已缓存目录**（`book_toc_cache`）里查，不触发网络抓取 —— 换源接口本身不做 IO，
 * 目录抓取由随后的整本离线任务补上。查不到返回 null，调用方据此不写进度行。
 */
internal fun Database.remapChapterUrl(db: Connection, sourceId: String, tocUrl: String, progress: ReadingProgress): String? {
    if (tocUrl.isBlank()) return null
    val chapters = db.prepareStatement("select chapters_json from book_toc_cache where source_id=? and toc_url=?").use {
        it.setString(1, sourceId); it.setString(2, tocUrl)
        it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
    } ?: return null
    val list = runCatching { Json.decodeFromString<List<Chapter>>(chapters) }.getOrNull() ?: return null
    if (list.isEmpty()) return null
    val byIndex = list.getOrNull(progress.chapterIndex)?.url?.takeIf { url -> url.isNotBlank() }
    if (byIndex != null) return byIndex
    val title = progress.chapterTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return list.firstOrNull { chapter -> chapter.title.trim() == title }?.url?.takeIf { url -> url.isNotBlank() }
}

fun Database.listBookGroups(): List<BookGroup> = connect { db ->
    db.prepareStatement("""
        select g.id, g.name, g.sort_order, count(s.book_url) as book_count
        from book_group g
        left join book_shelf s on s.group_name = g.name collate nocase
        group by g.id, g.name, g.sort_order
        order by g.sort_order asc, g.id asc
    """).use { stmt ->
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        BookGroup(
                            id = rs.getLong(1),
                            name = rs.getString(2),
                            sortOrder = rs.getInt(3),
                            bookCount = rs.getInt(4)
                        )
                    )
                }
            }
        }
    }
}

fun Database.getBookGroup(name: String): BookGroup? = connect { db ->
    db.prepareStatement("""
        select g.id, g.name, g.sort_order, count(s.book_url) as book_count
        from book_group g
        left join book_shelf s on s.group_name = g.name collate nocase
        where g.name = ? collate nocase
        group by g.id, g.name, g.sort_order
    """).use { stmt ->
        stmt.setString(1, name.trim())
        stmt.executeQuery().use { rs ->
            if (rs.next()) {
                BookGroup(
                    id = rs.getLong(1),
                    name = rs.getString(2),
                    sortOrder = rs.getInt(3),
                    bookCount = rs.getInt(4)
                )
            } else null
        }
    }
}

fun Database.createBookGroup(name: String): BookGroup = write { db ->
    val trimmed = name.trim()
    require(trimmed.isNotBlank()) { "分组名称不能为空" }
    val exists = db.prepareStatement("select count(*) from book_group where name=? collate nocase").use { stmt ->
        stmt.setString(1, trimmed)
        stmt.executeQuery().use { rs -> rs.next() && rs.getInt(1) > 0 }
    }
    require(!exists) { "分组「$trimmed」已存在" }
    val maxOrder = db.prepareStatement("select coalesce(max(sort_order), 0) from book_group").use { stmt ->
        stmt.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
    }
    val now = System.currentTimeMillis()
    db.prepareStatement("insert into book_group(name, sort_order, created_at) values(?, ?, ?)").use { stmt ->
        stmt.setString(1, trimmed)
        stmt.setInt(2, maxOrder + 1)
        stmt.setLong(3, now)
        stmt.executeUpdate()
    }
    db.prepareStatement("select id, name, sort_order from book_group where name=? collate nocase").use { stmt ->
        stmt.setString(1, trimmed)
        stmt.executeQuery().use { rs ->
            if (rs.next()) BookGroup(rs.getLong(1), rs.getString(2), rs.getInt(3), 0)
            else throw IllegalStateException("创建分组失败")
        }
    }
}

fun Database.renameBookGroup(oldName: String, newName: String): BookGroup = write { db ->
    val oldTrimmed = oldName.trim()
    val newTrimmed = newName.trim()
    require(oldTrimmed.isNotBlank()) { "原分组名称不能为空" }
    require(newTrimmed.isNotBlank()) { "新分组名称不能为空" }
    if (oldTrimmed.equals(newTrimmed, ignoreCase = true)) {
        val group = getBookGroup(newTrimmed) ?: throw NoSuchElementException("原分组不存在")
        return@write group
    }
    val exists = db.prepareStatement("select count(*) from book_group where name=? collate nocase").use { stmt ->
        stmt.setString(1, newTrimmed)
        stmt.executeQuery().use { rs -> rs.next() && rs.getInt(1) > 0 }
    }
    require(!exists) { "分组「$newTrimmed」已存在" }
    db.autoCommit = false
    try {
        db.prepareStatement("update book_group set name=? where name=? collate nocase").use { stmt ->
            stmt.setString(1, newTrimmed)
            stmt.setString(2, oldTrimmed)
            val count = stmt.executeUpdate()
            if (count == 0) throw NoSuchElementException("原分组不存在")
        }
        db.prepareStatement("update book_shelf set group_name=? where group_name=? collate nocase").use { stmt ->
            stmt.setString(1, newTrimmed)
            stmt.setString(2, oldTrimmed)
            stmt.executeUpdate()
        }
        db.commit()
        getBookGroup(newTrimmed) ?: throw IllegalStateException("更新分组失败")
    } catch (e: Exception) {
        db.rollback()
        throw e
    } finally {
        db.autoCommit = true
    }
}

fun Database.deleteBookGroup(name: String): Boolean = write { db ->
    val trimmed = name.trim()
    if (trimmed.isBlank()) return@write false
    db.autoCommit = false
    try {
        db.prepareStatement("update book_shelf set group_name=null where group_name=? collate nocase").use { stmt ->
            stmt.setString(1, trimmed)
            stmt.executeUpdate()
        }
        val deleted = db.prepareStatement("delete from book_group where name=? collate nocase").use { stmt ->
            stmt.setString(1, trimmed)
            stmt.executeUpdate() > 0
        }
        db.commit()
        deleted
    } catch (e: Throwable) {
        db.rollback()
        throw e
    } finally {
        db.autoCommit = true
    }
}

fun Database.updateBookGroupsOrder(groupNames: List<String>): List<BookGroup> = write { db ->
    db.autoCommit = false
    try {
        groupNames.forEachIndexed { index, groupName ->
            db.prepareStatement("update book_group set sort_order=? where name=? collate nocase").use { stmt ->
                stmt.setInt(1, index + 1)
                stmt.setString(2, groupName.trim())
                stmt.executeUpdate()
            }
        }
        db.commit()
    } catch (e: Throwable) {
        db.rollback()
        throw e
    } finally {
        db.autoCommit = true
    }
    listBookGroups()
}

fun Database.updateBookGroup(sourceId: String, bookUrl: String, groupName: String?): BookshelfItem? = write { db ->
    val cleanGroup = groupName?.trim()?.takeIf { it.isNotEmpty() }
    db.prepareStatement("update book_shelf set group_name=? where source_id=? and book_url=?").use { stmt ->
        stmt.setString(1, cleanGroup)
        stmt.setString(2, sourceId)
        stmt.setString(3, bookUrl)
        stmt.executeUpdate()
    }
    getBookshelf(db, sourceId, bookUrl)
}

fun Database.batchBookshelfOperation(request: BookshelfBatchRequest, onRemoveCover: (String) -> Unit = {}): Int = write { db ->
    if (request.items.isEmpty()) return@write 0
    db.autoCommit = false
    try {
        var affected = 0
        when (request.action) {
            "move_group" -> {
                val target = request.targetGroup?.trim()?.takeIf { it.isNotEmpty() }
                db.prepareStatement("update book_shelf set group_name=? where source_id=? and book_url=?").use { stmt ->
                    for (item in request.items) {
                        stmt.setString(1, target)
                        stmt.setString(2, item.sourceId)
                        stmt.setString(3, item.bookUrl)
                        stmt.addBatch()
                    }
                    affected = stmt.executeBatch().count { it > 0 || it == java.sql.Statement.SUCCESS_NO_INFO }
                }
            }
            "mark_completed" -> {
                val comp = if (request.completed == true) 1 else 0
                db.prepareStatement("update book_shelf set completed=? where source_id=? and book_url=?").use { stmt ->
                    for (item in request.items) {
                        stmt.setInt(1, comp)
                        stmt.setString(2, item.sourceId)
                        stmt.setString(3, item.bookUrl)
                        stmt.addBatch()
                    }
                    affected = stmt.executeBatch().count { it > 0 || it == java.sql.Statement.SUCCESS_NO_INFO }
                }
            }
            "delete" -> {
                val orphanCovers = mutableListOf<String>()
                for (item in request.items) {
                    val key = db.prepareStatement("select cover_key from book_shelf where source_id=? and book_url=?").use {
                        it.setString(1, item.sourceId); it.setString(2, item.bookUrl)
                        it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
                    }
                    db.prepareStatement("delete from book_shelf where source_id=? and book_url=?").use { it.setString(1, item.sourceId); it.setString(2, item.bookUrl); it.executeUpdate() }
                    db.prepareStatement("delete from reading_progress where source_id=? and book_url=?").use { it.setString(1, item.sourceId); it.setString(2, item.bookUrl); it.executeUpdate() }
                    db.prepareStatement("delete from book_content_cache where source_id=? and book_url=?").use { it.setString(1, item.sourceId); it.setString(2, item.bookUrl); it.executeUpdate() }
                    db.prepareStatement("delete from book_cache_status where source_id=? and book_url=?").use { it.setString(1, item.sourceId); it.setString(2, item.bookUrl); it.executeUpdate() }
                    val orphan = key?.takeIf { value -> db.prepareStatement("select 1 from book_shelf where cover_key=?").use { it.setString(1, value); !it.executeQuery().next() } }
                    orphan?.let { value ->
                        db.prepareStatement("delete from cover_cache where cache_key=?").use { it.setString(1, value); it.executeUpdate() }
                        orphanCovers.add(value)
                    }
                    affected++
                }
                orphanCovers.forEach(onRemoveCover)
            }
        }
        db.commit()
        if (request.action == "delete" && affected > 0) {
            recordKindleChange(KindleChangeSignal.PLAN_CHANGED)
        }
        affected
    } catch (e: Throwable) {
        db.rollback()
        throw e
    } finally {
        db.autoCommit = true
    }
}
fun Database.coverContentType(key: String): String? = connect { db -> db.prepareStatement("select content_type from cover_cache where cache_key=?").use { it.setString(1, key); it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null } } }


fun Database.getBookVariable(sourceId: String, bookUrl: String): String? = connect { db ->
    db.prepareStatement("select variable from book_shelf where source_id=? and book_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl)
        it.executeQuery().use { rs -> if (rs.next()) rs.getString(1)?.trim()?.takeIf { v -> v.isNotEmpty() } else null }
    }
}

/** 解析后的键值表（`book.getVariable(key)` 的取值来源）。**任何脏 JSON 都退化为空表**，绝不抛。 */
fun Database.getBookVariables(sourceId: String, bookUrl: String): Map<String, String> =
    parseBookVariables(getBookVariable(sourceId, bookUrl))

/**
 * 写入整张变量表。
 *
 * ⚠️ 空表写 `null` 而不是 `"{}"`：与 Legado 的"从未设置过"保持同一种形态，
 * 也让 `book.variable` 在"确实没有变量"时保持假值（书源里 `if (!book.variable)` 这类判空才成立）。
 */
fun Database.saveBookVariables(sourceId: String, bookUrl: String, variables: Map<String, String>): Boolean = write { db ->
    val payload = if (variables.isEmpty()) null else Json.encodeToString(variables)
    db.prepareStatement("update book_shelf set variable=? where source_id=? and book_url=?").use {
        it.setString(1, payload); it.setString(2, sourceId); it.setString(3, bookUrl)
        it.executeUpdate() > 0
    }
}

/** Legado `Book.useReplaceRule`：全局替换净化开关（默认 true=应用全局规则）。 */
fun Database.getUseReplaceRule(sourceId: String, bookUrl: String): Boolean = connect { db ->
    db.prepareStatement("select use_replace_rule from book_shelf where source_id=? and book_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl)
        it.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) != 0 else true }
    }
}

fun Database.saveUseReplaceRule(sourceId: String, bookUrl: String, value: Boolean): Boolean = write { db ->
    db.prepareStatement("update book_shelf set use_replace_rule=? where source_id=? and book_url=?").use {
        it.setInt(1, if (value) 1 else 0); it.setString(2, sourceId); it.setString(3, bookUrl)
        it.executeUpdate() > 0
    }
}

/** JS `cache.put` 持久化：saveTime 单位为秒，0 = 不过期（对齐 Android CacheManager）。 */

fun Database.saveBookVariable(sourceId: String, bookUrl: String, raw: String?): Boolean = write { db ->
    db.prepareStatement("update book_shelf set variable=? where source_id=? and book_url=?").use {
        it.setString(1, raw?.trim()?.takeIf { value -> value.isNotEmpty() })
        it.setString(2, sourceId); it.setString(3, bookUrl)
        it.executeUpdate() > 0
    }
}

/** `putCustomVariable(value)`：只为 `custom` 一个键做合并，其余键**原样保留**（对齐 Legado）。 */
fun Database.saveCustomVariable(sourceId: String, bookUrl: String, value: String?): Boolean {
    if (value == null) return false
    val merged = parseBookVariables(getBookVariable(sourceId, bookUrl)).toMutableMap()
    merged[Database.CUSTOM_VARIABLE_KEY] = value
    return saveBookVariables(sourceId, bookUrl, merged)
}

/** 容错解析：非法 JSON / 非字符串值一律丢弃（书源写坏了不能把书架读崩）。 */
internal fun Database.parseBookVariables(raw: String?): Map<String, String> {
    if (raw.isNullOrBlank()) return emptyMap()
    return runCatching {
        val obj = Json.parseToJsonElement(raw) as? JsonObject ?: return@runCatching emptyMap()
        obj.mapNotNull { (key, element) ->
            val text = (element as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            key to text
        }.toMap()
    }.getOrDefault(emptyMap())
}


internal fun Database.getBookshelf(db: Connection, sourceId: String, bookUrl: String): BookshelfItem? = db.prepareStatement("""select s.source_id,s.book_url,s.name,s.author,s.toc_url,s.cover_key,p.chapter_index,p.scroll_position,s.last_read_at,coalesce(c.cached_chapters,0),coalesce(c.total_chapters,0),coalesce(c.state,'idle'),c.last_error,s.completed,s.alternate_sources,s.group_name,s.cover_url,s.book_kind,s.variable,p.position_ms,coalesce(s.catalog_chapters,0),coalesce(p.position_started,0),s.latest_chapter_title,s.latest_chapter_time,s.last_check_time,s.last_check_count,coalesce(s.can_update,1),coalesce(s.update_error,0),s.local_file_sha256,s.local_file_ext,s.local_file_size,s.local_delivery_mode from book_shelf s left join reading_progress p on p.source_id=s.source_id and p.book_url=s.book_url left join book_cache_status c on c.source_id=s.source_id and c.book_url=s.book_url where s.source_id=? and s.book_url=?""").use { it.setString(1, sourceId); it.setString(2, bookUrl); it.executeQuery().use { rs -> if (rs.next()) rs.toShelf() else null } }

/**
 * 判断 `coverUrl` 是否为本服务自己的封面接口地址（自引用）。
 *
 * 形如 `/api/covers/<key>` 或带origin的完整地址都算。允许与当前 `coverKey` 不同：
 * 只要是本服务的封面接口，就不该被当作"外部封面地址"存进 `cover_url`
 * （它本来就由 `cover_key` 表达，重复存放只会产生循环回退）。
 */
internal fun Database.isSelfCoverReference(url: String, coverKey: String?): Boolean {
    val trimmed = url.trim()
    if (!trimmed.contains("/api/covers/")) return false
    val path = runCatching { URI(trimmed).path }.getOrNull() ?: trimmed
    if (!path.startsWith("/api/covers/")) return false
    val key = path.removePrefix("/api/covers/").trim('/')
    // 本服务封面 key 是 64 位 hex；与自身 key 相同、或本身就指向本服务封面接口，均视为自引用
    return coverKey == null || key == coverKey || key.matches(Regex("[0-9a-f]{64}"))
}
