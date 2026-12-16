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


private const val MANGA_CHAPTER_SELECT =
    "select source_id,book_url,chapter_url,chapter_index,pinned,images_json,total,ready,skipped,state,last_error,created_at,updated_at from manga_chapter_cache"
private const val MANGA_IMAGE_SELECT =
    "select url_hash,cache_key,source_id,book_url,chapter_url,chapter_index,segment_index,upstream_url,content_type,byte_size,width,height,state,last_error,created_at,last_access_at,file_path from manga_image_cache"
private const val AUDIO_SELECT =
    "select cache_key,source_id,book_url,chapter_url,chapter_index,segment_index,upstream_url,headers_json,content_type,byte_size,duration_ms,state,last_error,pinned,listened,created_at,last_access_at,file_path from audio_cache"
private const val ILLUSTRATION_SELECT =
    "select url_hash,source_id,book_url,chapter_url,upstream_url,chapter_index,segment_index,content_type,byte_size,cache_key,state,created_at,last_access_at,file_path from illustration_cache"

fun Database.getMangaChapter(sourceId: String, bookUrl: String, chapterUrl: String): MangaChapterRecord? = connect { db ->
    db.prepareStatement(MANGA_CHAPTER_SELECT + " where source_id=? and book_url=? and chapter_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl); it.setString(3, chapterUrl)
        it.executeQuery().use { rs -> if (rs.next()) rs.toMangaChapter() else null }
    }
}

fun Database.listMangaChaptersForBook(sourceId: String, bookUrl: String): List<MangaChapterRecord> = connect { db ->
    db.prepareStatement(MANGA_CHAPTER_SELECT + " where source_id=? and book_url=? order by chapter_index asc").use {
        it.setString(1, sourceId); it.setString(2, bookUrl)
        it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toMangaChapter()) } }
    }
}

/**
 * 写入/覆盖某章的清单。
 *
 * `created_at` **不参与 update**：重解析清单不应让「创建时间」漂移（它同时被 GC 当作
 * 「这本书多久没碰过」的兜底信号）。
 */
fun Database.saveMangaChapter(record: MangaChapterRecord) = write { db ->
    val now = System.currentTimeMillis()
    db.prepareStatement(
        """insert into manga_chapter_cache(source_id,book_url,chapter_url,chapter_index,pinned,images_json,total,ready,skipped,state,last_error,created_at,updated_at)
           values(?,?,?,?,?,?,?,?,?,?,?,?,?)
           on conflict(source_id,book_url,chapter_url) do update set
             chapter_index=excluded.chapter_index, pinned=excluded.pinned, images_json=excluded.images_json,
             total=excluded.total, ready=excluded.ready, skipped=excluded.skipped, state=excluded.state,
             last_error=excluded.last_error, updated_at=excluded.updated_at""",
    ).use {
        it.setString(1, record.sourceId); it.setString(2, record.bookUrl); it.setString(3, record.chapterUrl)
        it.setInt(4, record.chapterIndex); it.setInt(5, if (record.pinned) 1 else 0)
        it.setString(6, record.imagesJson); it.setInt(7, record.total); it.setInt(8, record.ready)
        it.setInt(9, record.skipped); it.setString(10, record.state); it.setString(11, record.lastError)
        it.setLong(12, if (record.createdAt > 0) record.createdAt else now); it.setLong(13, now)
        it.executeUpdate()
    }
}

/** 只更新就绪度与状态（每张图落盘后调用；不动 `images_json`）。 */
fun Database.updateMangaChapterProgress(
    sourceId: String,
    bookUrl: String,
    chapterUrl: String,
    ready: Int,
    skipped: Int,
    state: String,
    lastError: String? = null,
) = write { db ->
    db.prepareStatement(
        "update manga_chapter_cache set ready=?, skipped=?, state=?, last_error=?, updated_at=? where source_id=? and book_url=? and chapter_url=?",
    ).use {
        it.setInt(1, ready); it.setInt(2, skipped); it.setString(3, state); it.setString(4, lastError)
        it.setLong(5, System.currentTimeMillis())
        it.setString(6, sourceId); it.setString(7, bookUrl); it.setString(8, chapterUrl)
        it.executeUpdate()
    }
}

/** 目录绿点 `●` 的唯一口径：**整章全部图片都落盘**才返回该章。 */
fun Database.listReadyMangaChapterUrls(sourceId: String, bookUrl: String): List<String> = connect { db ->
    db.prepareStatement("select chapter_url from manga_chapter_cache where source_id=? and book_url=? and state='ready' order by chapter_index asc").use {
        it.setString(1, sourceId); it.setString(2, bookUrl)
        it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
    }
}

fun Database.countMangaChapters(sourceId: String, bookUrl: String): Int = connect { db ->
    db.prepareStatement("select count(*) from manga_chapter_cache where source_id=? and book_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl)
        it.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
    }
}

/**
 * 一次查全架：每本书"整章图片全部落盘"的章数（key = "sourceId\u0000bookUrl"）。
 *
 * 书架列表要按**媒体口径**显示漫画/有声的缓存进度（过去只读 book_cache_status 这张
 * 正文缓存表 ⇒ 漫画/有声永远显示 0 章 / 失败，与目录抽屉里绿点在涨自相矛盾）。
 * 逐本查会变成 N 次 SQL（书架近 400 本），所以这里按书聚合一次取完。
 */
fun Database.readyMangaChapterCountsByBook(): Map<String, Int> = connect { db ->
    db.prepareStatement(
        "select source_id, book_url, count(*) from manga_chapter_cache where state='ready' group by source_id, book_url",
    ).use { ps ->
        ps.executeQuery().use { rs ->
            buildMap { while (rs.next()) put("${rs.getString(1)}\u0000${rs.getString(2)}", rs.getInt(3)) }
        }
    }
}

/** 同上，有声：整章所有音频分段都 ready 才算一章（与 [readyAudioChapters] 同口径）。 */
fun Database.readyAudioChapterCountsByBook(): Map<String, Int> = connect { db ->
    db.prepareStatement(
        """select source_id, book_url, count(*) from (
               select source_id, book_url, chapter_url from audio_cache
                group by source_id, book_url, chapter_url
               having count(*) > 0 and sum(case when state='ready' then 1 else 0 end) = count(*)
           ) group by source_id, book_url""",
    ).use { ps ->
        ps.executeQuery().use { rs ->
            buildMap { while (rs.next()) put("${rs.getString(1)}\u0000${rs.getString(2)}", rs.getInt(3)) }
        }
    }
}

fun Database.countReadyMangaChapters(sourceId: String, bookUrl: String): Int = connect { db ->
    db.prepareStatement("select count(*) from manga_chapter_cache where source_id=? and book_url=? and state='ready'").use {
        it.setString(1, sourceId); it.setString(2, bookUrl)
        it.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
    }
}

/** 手动「整本离线（pinned）」开关：GC 免死金牌。 */
fun Database.setMangaBookPinned(sourceId: String, bookUrl: String, pinned: Boolean) = write { db ->
    db.prepareStatement("update manga_chapter_cache set pinned=?, updated_at=? where source_id=? and book_url=?").use {
        it.setInt(1, if (pinned) 1 else 0); it.setLong(2, System.currentTimeMillis())
        it.setString(3, sourceId); it.setString(4, bookUrl); it.executeUpdate()
    }
}

fun Database.deleteMangaChapters(sourceId: String, bookUrl: String): Int = write { db ->
    db.prepareStatement("delete from manga_chapter_cache where source_id=? and book_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl); it.executeUpdate()
    }
}

// ------------------------------------------------------------------
// 漫画链路 · 图片字节索引（L1）
// ------------------------------------------------------------------

fun Database.findMangaImageByUrlHash(urlHash: String): MangaImageRecord? = connect { db ->
    db.prepareStatement(MANGA_IMAGE_SELECT + " where url_hash=?").use {
        it.setString(1, urlHash)
        it.executeQuery().use { rs -> if (rs.next()) rs.toMangaImage() else null }
    }
}

/**
 * 记录一次成功落盘（**先盘后表**：文件已经在磁盘上才写这行），并把该行置为 `ready`。
 *
 * `created_at` 不参与 update：同一 URL 若字节变了（上游换图），新 key 会覆盖旧值，
 * 但创建时间保持首次，避免 GC 把"老图"当新图保护。
 */
fun Database.recordMangaImage(record: MangaImageRecord) = write { db ->
    val now = System.currentTimeMillis()
    db.prepareStatement(
        """insert into manga_image_cache(url_hash,cache_key,source_id,book_url,chapter_url,chapter_index,segment_index,upstream_url,content_type,byte_size,width,height,state,last_error,created_at,last_access_at,file_path)
           values(?,?,?,?,?,?,?,?,?,?,?,?,'ready',null,?,?,?)
           on conflict(url_hash) do update set
             cache_key=excluded.cache_key, source_id=excluded.source_id, book_url=excluded.book_url,
             chapter_url=excluded.chapter_url, chapter_index=excluded.chapter_index,
             segment_index=excluded.segment_index, upstream_url=excluded.upstream_url,
             content_type=excluded.content_type, byte_size=excluded.byte_size,
             width=excluded.width, height=excluded.height, state='ready', last_error=null,
             last_access_at=excluded.last_access_at, file_path=coalesce(nullif(excluded.file_path,''), manga_image_cache.file_path)""",
    ).use {
        it.setString(1, record.urlHash); it.setString(2, record.cacheKey); it.setString(3, record.sourceId)
        it.setString(4, record.bookUrl); it.setString(5, record.chapterUrl); it.setInt(6, record.chapterIndex)
        it.setInt(7, record.segmentIndex); it.setString(8, record.upstreamUrl); it.setString(9, record.contentType)
        it.setLong(10, record.byteSize)
        if (record.width != null) it.setInt(11, record.width) else it.setNull(11, java.sql.Types.INTEGER)
        if (record.height != null) it.setInt(12, record.height) else it.setNull(12, java.sql.Types.INTEGER)
        it.setLong(13, if (record.createdAt > 0) record.createdAt else now)
        it.setLong(14, if (record.lastAccessAt > 0) record.lastAccessAt else now)
        // 空路径只是"不知道"，不是"没有文件"：绝不能把已有行的可用路径抹成空
        it.setString(15, record.filePath)
        it.executeUpdate()
    }
}

/**
 * 清单阶段的**登记**（幂等批量）：把「这一章有哪些图、分别是什么 key」先落库，
 * 但**不动 `state`** —— 已经 ready 的行不能被重新登记打回 pending。
 *
 * 为什么必须登记：对外 key 是 URL 派生的哈希、**不可逆**，服务端必须留着 `upstream_url`
 * 才知道按需去哪个地址抓。
 */
fun Database.registerMangaImages(records: List<MangaImageRecord>): Int {
    if (records.isEmpty()) return 0
    return write { db ->
        var affected = 0
        db.autoCommit = false
        try {
            db.prepareStatement(
                """insert into manga_image_cache(url_hash,cache_key,source_id,book_url,chapter_url,chapter_index,segment_index,upstream_url,content_type,byte_size,state,created_at,last_access_at)
                   values(?,?,?,?,?,?,?,?,'',0,'pending',?,?)
                   on conflict(url_hash) do update set
                     source_id=excluded.source_id, book_url=excluded.book_url,
                     chapter_url=excluded.chapter_url, chapter_index=excluded.chapter_index,
                     segment_index=excluded.segment_index, upstream_url=excluded.upstream_url""",
            ).use { st ->
                val now = System.currentTimeMillis()
                records.forEach { r ->
                    st.setString(1, r.urlHash); st.setString(2, r.cacheKey); st.setString(3, r.sourceId)
                    st.setString(4, r.bookUrl); st.setString(5, r.chapterUrl); st.setInt(6, r.chapterIndex)
                    st.setInt(7, r.segmentIndex); st.setString(8, r.upstreamUrl)
                    st.setLong(9, now); st.setLong(10, now)
                    st.addBatch()
                }
                affected = st.executeBatch().sum()
            }
            db.commit()
            affected
        } catch (error: Throwable) {
            db.rollback(); throw error
        } finally {
            db.autoCommit = true
        }
    }
}

/** 某一章的全部图片行（按章节内序号排序）—— 清单接口的取数口径。 */
fun Database.listMangaImagesForChapter(sourceId: String, bookUrl: String, chapterUrl: String): List<MangaImageRecord> = connect { db ->
    db.prepareStatement(MANGA_IMAGE_SELECT + " where source_id=? and book_url=? and chapter_url=? order by segment_index asc").use {
        it.setString(1, sourceId); it.setString(2, bookUrl); it.setString(3, chapterUrl)
        it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toMangaImage()) } }
    }
}

fun Database.markMangaImageFailed(urlHash: String, error: String?) = write { db ->
    db.prepareStatement("update manga_image_cache set state='failed', last_error=? where url_hash=?").use {
        it.setString(1, error?.take(500)); it.setString(2, urlHash); it.executeUpdate()
    }
}

fun Database.touchMangaImage(urlHash: String, at: Long = System.currentTimeMillis()) = write { db ->
    db.prepareStatement("update manga_image_cache set last_access_at=? where url_hash=?").use {
        it.setLong(1, at); it.setString(2, urlHash); it.executeUpdate()
    }
}

/** 引用计数：同一份字节可能被多个上游 URL 引用 ⇒ 删文件前必须先问它。 */
fun Database.countMangaImageRefs(cacheKey: String): Int = connect { db ->
    db.prepareStatement("select count(*) from manga_image_cache where cache_key=?").use {
        it.setString(1, cacheKey)
        it.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
    }
}

/**
 * 路径引用计数：**删物理文件前的判据**。
 *
 * 内容寻址时代问的是 `cache_key`（同一份字节被多个 URL 共用）；现在每段落自己的文件，
 * 判据换成 `file_path` —— 万一两行指向同一个文件（历史数据/极端重名），也不能误删。
 */
fun Database.countMangaImagePaths(filePath: String): Int = connect { db ->
    db.prepareStatement("select count(*) from manga_image_cache where file_path=?").use {
        it.setString(1, filePath)
        it.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
    }
}

/** 无中文定位命中的**回填**：把 `file_path` 这条快路径修好（下次直出少一次扫盘）。 */
fun Database.updateMangaImageFilePath(urlHash: String, filePath: String) = write { db ->
    db.prepareStatement("update manga_image_cache set file_path=? where url_hash=?").use {
        it.setString(1, filePath); it.setString(2, urlHash); it.executeUpdate()
    }
}

/**
 * 取「任一引用该字节的行」（`fileFor(cacheKey)` 口径）。
 *
 * 返回行而不是路径：快路径失效时调用方还要拿它的 `sourceId/bookUrl/chapterIndex/segmentIndex`
 * 退到无中文定位，不会因为 `file_path` 过期就判定"文件不存在"。
 */
fun Database.findMangaImageByCacheKey(cacheKey: String): MangaImageRecord? = connect { db ->
    db.prepareStatement(MANGA_IMAGE_SELECT + " where cache_key=? limit 1").use {
        it.setString(1, cacheKey)
        it.executeQuery().use { rs -> if (rs.next()) rs.toMangaImage() else null }
    }
}

/**
 * 书名（缓存目录用）。
 *
 * 书**不在书架**上也要能落盘 ⇒ 返回 null，调用方用短哈希兜底，绝不因此失败。
 */
fun Database.cacheBookName(sourceId: String, bookUrl: String): String? = connect { db ->
    db.prepareStatement("select name from book_shelf where source_id=? and book_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl)
        it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
    }
}

/**
 * 章节标题（缓存目录用）：先按 `tocUrl = bookUrl` / `bookUrl + "/toc"` 两种形态查 TOC 缓存，
 * 按章节地址匹配、退而按序号匹配；都拿不到再退到 `getChapterTitle`（like 兜底）。
 *
 * 第 4 条回退是**聚合源的必需品**：大灰狼这类源的目录缓存在**书架行的 `toc_url`** 下
 * （`data:;base64,…{"type":"qingtian2"}`），而 `bookUrl` 是另一个 `data:` 载荷
 * —— 少了这一条，整本书的章节目录就全退化成 `未命名 (哈希)`（实测）。
 *
 * 一律允许返回 null —— **标题只是给人看的装饰**，取不到就只用 8 位章节号。
 */
fun Database.cacheChapterTitle(sourceId: String, bookUrl: String, chapterUrl: String, chapterIndex: Int): String? {
    val chapters = getTocCache(sourceId, bookUrl)
        ?: getTocCache(sourceId, "$bookUrl/toc")
        ?: getShelfBookByUrl(bookUrl)?.tocUrl?.takeIf { it.isNotBlank() && it != bookUrl }?.let { getTocCache(sourceId, it) }
    val title = chapters?.let { list ->
        list.firstOrNull { it.url == chapterUrl }?.title
            ?: list.firstOrNull { it.index == chapterIndex }?.title
    }
    return title?.takeIf { it.isNotBlank() } ?: getChapterTitle(sourceId, bookUrl, chapterUrl)
}

fun Database.sumMangaImageBytes(): Long = connect { db ->
    db.prepareStatement("select coalesce(sum(byte_size),0) from manga_image_cache").use {
        it.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
    }
}

fun Database.countMangaImages(): Int = connect { db ->
    db.prepareStatement("select count(*) from manga_image_cache").use {
        it.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
    }
}

/** GC 候选（按最后访问时间升序）。滑窗分档的**筛选**在 `ImageCacheGc` 里做（需读进度锚点）。 */
fun Database.listMangaImagesByLastAccess(limit: Int): List<MangaImageRecord> = connect { db ->
    db.prepareStatement(MANGA_IMAGE_SELECT + " order by last_access_at asc limit ?").use {
        it.setInt(1, limit)
        it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toMangaImage()) } }
    }
}

/**
 * 全部「免死金牌」书（`pinned = 1`）。
 *
 * 返回 `(sourceId, bookUrl)` 集合而不是拼接字符串：拼接需要约定一个分隔符，
 * 而书源 ID 允许任意非空字符串（AGENTS.md 记过：中文标识都会有），分隔符早晚撞上。
 */
fun Database.listPinnedMangaBooks(): Set<Pair<String, String>> = connect { db ->
    db.prepareStatement("select distinct source_id, book_url from manga_chapter_cache where pinned=1").use {
        it.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1) to rs.getString(2)) } }
    }
}

/**
 * 批量删除索引行（**GC 专用**）。
 *
 * 一条事务删一批：GC 一轮可能淘汰几百行，逐行 `deleteMangaImageRow` 就是几百次事务提交
 * （GC 与阅读路径抢同一个写连接 ⇒ 前台接口卡顿）。
 */
fun Database.deleteMangaImageRows(urlHashes: List<String>): Int {
    if (urlHashes.isEmpty()) return 0
    return write { db ->
        db.autoCommit = false
        try {
            var removed = 0
            db.prepareStatement("delete from manga_image_cache where url_hash=?").use { statement ->
                urlHashes.forEach { hash -> statement.setString(1, hash); removed += statement.executeUpdate() }
            }
            db.commit()
            removed
        } catch (error: Throwable) {
            db.rollback()
            throw error
        } finally {
            db.autoCommit = true
        }
    }
}

fun Database.deleteMangaImageRow(urlHash: String) = write { db ->
    db.prepareStatement("delete from manga_image_cache where url_hash=?").use {
        it.setString(1, urlHash); it.executeUpdate()
    }
}

fun Database.deleteMangaImageRowsByBook(sourceId: String, bookUrl: String): Int = write { db ->
    db.prepareStatement("delete from manga_image_cache where source_id=? and book_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl); it.executeUpdate()
    }
}

fun Database.listMangaImagesByBook(sourceId: String, bookUrl: String): List<MangaImageRecord> = connect { db ->
    db.prepareStatement(MANGA_IMAGE_SELECT + " where source_id=? and book_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl)
        it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toMangaImage()) } }
    }
}

fun Database.listAllMangaImages(): List<MangaImageRecord> = connect { db ->
    db.prepareStatement(MANGA_IMAGE_SELECT).use {
        it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toMangaImage()) } }
    }
}

/** 清空全部图片索引（`?all=true` 的清理入口）。返回受影响行数。 */
fun Database.deleteAllMangaImageRows(): Int = write { db ->
    db.createStatement().use { it.executeUpdate("delete from manga_image_cache") }
}

fun Database.mangaCacheStatsByBook(): List<MangaCacheBookStat> = connect { db ->
    db.prepareStatement(
        """select i.source_id, i.book_url, s.name, count(*) as image_count, coalesce(sum(i.byte_size),0) as total_bytes,
                  coalesce(c.chapter_count,0), coalesce(c.ready_count,0), coalesce(c.pinned,0)
           from manga_image_cache i
           left join book_shelf s on s.source_id = i.source_id and s.book_url = i.book_url
           left join (
             select source_id, book_url, count(*) as chapter_count,
                    sum(case when state='ready' then 1 else 0 end) as ready_count,
                    max(pinned) as pinned
             from manga_chapter_cache group by source_id, book_url
           ) c on c.source_id = i.source_id and c.book_url = i.book_url
           group by i.source_id, i.book_url
           order by total_bytes desc""",
    ).use { st ->
        st.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(
                    MangaCacheBookStat(
                        sourceId = rs.getString(1), bookUrl = rs.getString(2), name = rs.getString(3),
                        imageCount = rs.getInt(4), totalBytes = rs.getLong(5),
                        chapterCount = rs.getInt(6), readyChapterCount = rs.getInt(7),
                        pinned = rs.getInt(8) != 0,
                    ),
                )
            }
        }
    }
}

// ------------------------------------------------------------------
// 有声书链路 · 音频字节索引（L1）
//
// 与漫画的**唯一结构差异**：音频是 URL 寻址（一个 URL 一份字节，不做内容寻址去重），
// 因此没有 `cache_key`（内容哈希）这一层，key 直接就是 URL 派生的哈希
// —— 前端于是能在**抓取之前**就拼出 `GET /api/audio/{key}`（G-2 裁决）。
// ------------------------------------------------------------------

fun Database.findAudioByKey(cacheKey: String): AudioCacheRecord? = connect { db ->
    db.prepareStatement(AUDIO_SELECT + " where cache_key=?").use {
        it.setString(1, cacheKey)
        it.executeQuery().use { rs -> if (rs.next()) rs.toAudioCache() else null }
    }
}

/**
 * 清单阶段的**登记**（幂等批量）：先落 `(key → 上游地址 + 该段专属头)`，但**不动 `state`**
 * —— 已经 `ready` 的行不能被重新登记打回 `pending`。
 *
 * 同时**清掉本章已不在清单里的旧 key**：书源换了某段地址时，旧行会永远留在表里占盘、
 * 还会把"整章就绪度"算成一个永远凑不齐的分数（绿点永远不亮）。
 */
fun Database.registerAudioTracks(records: List<AudioCacheRecord>, keepKeys: List<String>): Int {
    if (records.isEmpty()) return 0
    val head = records.first()
    return write { db ->
        var affected = 0
        db.autoCommit = false
        try {
            val now = System.currentTimeMillis()
            db.prepareStatement(
                """insert into audio_cache(cache_key,source_id,book_url,chapter_url,chapter_index,segment_index,upstream_url,headers_json,content_type,byte_size,duration_ms,state,pinned,listened,created_at,last_access_at)
                   values(?,?,?,?,?,?,?,?,'',0,0,'pending',0,0,?,?)
                   on conflict(cache_key) do update set
                     source_id=excluded.source_id, book_url=excluded.book_url, chapter_url=excluded.chapter_url,
                     chapter_index=excluded.chapter_index, segment_index=excluded.segment_index,
                     upstream_url=excluded.upstream_url, headers_json=excluded.headers_json""",
            ).use { st ->
                records.forEach { r ->
                    st.setString(1, r.cacheKey); st.setString(2, r.sourceId); st.setString(3, r.bookUrl)
                    st.setString(4, r.chapterUrl); st.setInt(5, r.chapterIndex); st.setInt(6, r.segmentIndex)
                    st.setString(7, r.upstreamUrl); st.setString(8, r.headersJson)
                    st.setLong(9, now); st.setLong(10, now)
                    st.addBatch()
                }
                affected = st.executeBatch().sum()
            }
            if (keepKeys.isNotEmpty()) {
                val placeholders = keepKeys.joinToString(",") { "?" }
                db.prepareStatement(
                    "delete from audio_cache where source_id=? and book_url=? and chapter_url=? and cache_key not in ($placeholders)",
                ).use { st ->
                    st.setString(1, head.sourceId); st.setString(2, head.bookUrl); st.setString(3, head.chapterUrl)
                    keepKeys.forEachIndexed { index, key -> st.setString(4 + index, key) }
                    st.executeUpdate()
                }
            }
            db.commit()
            affected
        } catch (error: Throwable) {
            db.rollback(); throw error
        } finally {
            db.autoCommit = true
        }
    }
}

/** 某一章的全部分段行（按段序号排序）—— 清单接口的取数口径。 */
fun Database.listAudioForChapter(sourceId: String, bookUrl: String, chapterUrl: String): List<AudioCacheRecord> = connect { db ->
    db.prepareStatement(AUDIO_SELECT + " where source_id=? and book_url=? and chapter_url=? order by segment_index asc").use {
        it.setString(1, sourceId); it.setString(2, bookUrl); it.setString(3, chapterUrl)
        it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toAudioCache()) } }
    }
}

/**
 * 记录一次成功落盘（**先盘后表**：文件已经在磁盘上才写这行）。
 *
 * `pinned` / `listened` **不参与 update**：重新下载一段已 pin 的音频不该把免死金牌弄丢。
 */
fun Database.recordAudioTrack(record: AudioCacheRecord) = write { db ->
    val now = System.currentTimeMillis()
    db.prepareStatement(
        """insert into audio_cache(cache_key,source_id,book_url,chapter_url,chapter_index,segment_index,upstream_url,headers_json,content_type,byte_size,duration_ms,state,last_error,pinned,listened,created_at,last_access_at,file_path)
           values(?,?,?,?,?,?,?,?,?,?,?,'ready',null,?,?,?,?,?)
           on conflict(cache_key) do update set
             source_id=excluded.source_id, book_url=excluded.book_url, chapter_url=excluded.chapter_url,
             chapter_index=excluded.chapter_index, segment_index=excluded.segment_index,
             upstream_url=excluded.upstream_url, headers_json=excluded.headers_json,
             content_type=excluded.content_type, byte_size=excluded.byte_size,
             duration_ms=excluded.duration_ms, state='ready', last_error=null,
             last_access_at=excluded.last_access_at,
             file_path=coalesce(nullif(excluded.file_path,''), audio_cache.file_path)""",
    ).use {
        it.setString(1, record.cacheKey); it.setString(2, record.sourceId); it.setString(3, record.bookUrl)
        it.setString(4, record.chapterUrl); it.setInt(5, record.chapterIndex); it.setInt(6, record.segmentIndex)
        it.setString(7, record.upstreamUrl); it.setString(8, record.headersJson); it.setString(9, record.contentType)
        it.setLong(10, record.byteSize); it.setLong(11, record.durationMs)
        it.setInt(12, if (record.pinned) 1 else 0); it.setInt(13, if (record.listened) 1 else 0)
        it.setLong(14, if (record.createdAt > 0) record.createdAt else now)
        it.setLong(15, if (record.lastAccessAt > 0) record.lastAccessAt else now)
        // 空路径只是"不知道"，不是"没有文件"：绝不能把已有行的可用路径抹成空
        it.setString(16, record.filePath)
        it.executeUpdate()
    }
}

fun Database.markAudioFailed(cacheKey: String, error: String?) = write { db ->
    db.prepareStatement("update audio_cache set state='failed', last_error=? where cache_key=?").use {
        it.setString(1, error?.take(500)); it.setString(2, cacheKey); it.executeUpdate()
    }
}

fun Database.touchAudio(cacheKey: String, at: Long = System.currentTimeMillis()) = write { db ->
    db.prepareStatement("update audio_cache set last_access_at=? where cache_key=?").use {
        it.setLong(1, at); it.setString(2, cacheKey); it.executeUpdate()
    }
}

/** 前端 `loadedmetadata` 回传的时长。**只在拿到正数时写**：0 是"未知"，不该覆盖已知值。 */
fun Database.updateAudioDuration(cacheKey: String, durationMs: Long): Int = write { db ->
    db.prepareStatement("update audio_cache set duration_ms=? where cache_key=? and ?>0").use {
        it.setLong(1, durationMs); it.setString(2, cacheKey); it.setLong(3, durationMs); it.executeUpdate()
    }
}

/** 标记"这段听完了"（GC 第 1 顺位的前提条件）。 */
fun Database.markAudioListened(cacheKey: String, listened: Boolean) = write { db ->
    db.prepareStatement("update audio_cache set listened=? where cache_key=?").use {
        it.setInt(1, if (listened) 1 else 0); it.setString(2, cacheKey); it.executeUpdate()
    }
}

fun Database.sumAudioBytes(): Long = connect { db ->
    db.prepareStatement("select coalesce(sum(byte_size),0) from audio_cache").use {
        it.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
    }
}

fun Database.countAudioTracks(): Int = connect { db ->
    db.prepareStatement("select count(*) from audio_cache").use {
        it.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
    }
}

/** GC 候选（按最后访问时间升序）。滑窗分档的**筛选**在 `AudioCacheGc` 里做（需读进度锚点）。 */
fun Database.listAudioByLastAccess(limit: Int): List<AudioCacheRecord> = connect { db ->
    db.prepareStatement(AUDIO_SELECT + " order by last_access_at asc limit ?").use {
        it.setInt(1, limit)
        it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toAudioCache()) } }
    }
}

/** 全部「免死金牌」书（`pinned = 1`）。返回 Pair 而非拼接串：书源 ID 允许任意非空字符串。 */
fun Database.listPinnedAudioBooks(): Set<Pair<String, String>> = connect { db ->
    db.prepareStatement("select distinct source_id, book_url from audio_cache where pinned=1").use {
        it.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1) to rs.getString(2)) } }
    }
}

/** 打/摘免死金牌（整本粒度，落在该书的**所有**行上）。 */
fun Database.setAudioBookPinned(sourceId: String, bookUrl: String, pinned: Boolean): Int = write { db ->
    db.prepareStatement("update audio_cache set pinned=? where source_id=? and book_url=?").use {
        it.setInt(1, if (pinned) 1 else 0); it.setString(2, sourceId); it.setString(3, bookUrl); it.executeUpdate()
    }
}

/** 批量删除索引行（**GC 专用**）：一条事务删一批，避免与前台阅读路径抢写连接。 */
fun Database.deleteAudioRows(cacheKeys: List<String>): Int {
    if (cacheKeys.isEmpty()) return 0
    return write { db ->
        db.autoCommit = false
        try {
            var removed = 0
            db.prepareStatement("delete from audio_cache where cache_key=?").use { statement ->
                cacheKeys.forEach { key -> statement.setString(1, key); removed += statement.executeUpdate() }
            }
            db.commit()
            removed
        } catch (error: Throwable) {
            db.rollback()
            throw error
        } finally {
            db.autoCommit = true
        }
    }
}

fun Database.deleteAudioRow(cacheKey: String) = write { db ->
    db.prepareStatement("delete from audio_cache where cache_key=?").use {
        it.setString(1, cacheKey); it.executeUpdate()
    }
}

/** 路径引用计数：删物理文件前的判据（同 `countMangaImagePaths`）。 */
fun Database.countAudioPaths(filePath: String): Int = connect { db ->
    db.prepareStatement("select count(*) from audio_cache where file_path=?").use {
        it.setString(1, filePath)
        it.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
    }
}

/** 无中文定位命中的**回填**（同 `updateMangaImageFilePath`）。 */
fun Database.updateAudioFilePath(cacheKey: String, filePath: String) = write { db ->
    db.prepareStatement("update audio_cache set file_path=? where cache_key=?").use {
        it.setString(1, filePath); it.setString(2, cacheKey); it.executeUpdate()
    }
}

fun Database.deleteAudioRowsByBook(sourceId: String, bookUrl: String): Int = write { db ->
    db.prepareStatement("delete from audio_cache where source_id=? and book_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl); it.executeUpdate()
    }
}

fun Database.listAudioByBook(sourceId: String, bookUrl: String): List<AudioCacheRecord> = connect { db ->
    db.prepareStatement(AUDIO_SELECT + " where source_id=? and book_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl)
        it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toAudioCache()) } }
    }
}

fun Database.listAllAudio(): List<AudioCacheRecord> = connect { db ->
    db.prepareStatement(AUDIO_SELECT).use {
        it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toAudioCache()) } }
    }
}

fun Database.deleteAllAudioRows(): Int = write { db ->
    db.createStatement().use { it.executeUpdate("delete from audio_cache") }
}

/**
 * 已**整章就绪**的章节 URL（目录绿点 `●` 的唯一口径）。
 *
 * 与漫画的差别：音频**没有 L2 章节表**——"整章就绪"就是"这一章的每一段都 ready"，
 * 一条 `having` 就能算出来，多建一张表只会多一处需要同步的状态。
 */
fun Database.readyAudioChapters(sourceId: String, bookUrl: String): List<String> = connect { db ->
    db.prepareStatement(
        """select chapter_url from audio_cache where source_id=? and book_url=?
           group by chapter_url
           having count(*) > 0 and sum(case when state='ready' then 1 else 0 end) = count(*)
           order by min(chapter_index) asc""",
    ).use {
        it.setString(1, sourceId); it.setString(2, bookUrl)
        it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
    }
}

fun Database.audioCacheStatsByBook(): List<AudioCacheBookStat> = connect { db ->
    db.prepareStatement(
        """select a.source_id, a.book_url, s.name, count(*) as track_count, coalesce(sum(a.byte_size),0) as total_bytes,
                  coalesce(c.chapter_count,0), coalesce(c.ready_count,0), coalesce(c.pinned,0)
           from audio_cache a
           left join book_shelf s on s.source_id = a.source_id and s.book_url = a.book_url
           left join (
             select source_id, book_url, count(*) as chapter_count,
                    sum(case when ready_all = 1 then 1 else 0 end) as ready_count,
                    max(pinned) as pinned
             from (
               select source_id, book_url, chapter_url,
                      min(case when state='ready' then 1 else 0 end) as ready_all,
                      max(pinned) as pinned
               from audio_cache group by source_id, book_url, chapter_url
             )
             group by source_id, book_url
           ) c on c.source_id = a.source_id and c.book_url = a.book_url
           group by a.source_id, a.book_url
           order by total_bytes desc""",
    ).use { st ->
        st.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(
                    AudioCacheBookStat(
                        sourceId = rs.getString(1), bookUrl = rs.getString(2), name = rs.getString(3),
                        trackCount = rs.getInt(4), totalBytes = rs.getLong(5),
                        chapterCount = rs.getInt(6), readyChapterCount = rs.getInt(7),
                        pinned = rs.getInt(8) != 0,
                    ),
                )
            }
        }
    }
}

private fun java.sql.ResultSet.toAudioCache(): AudioCacheRecord = AudioCacheRecord(
    cacheKey = getString(1), sourceId = getString(2), bookUrl = getString(3), chapterUrl = getString(4),
    chapterIndex = getInt(5), segmentIndex = getInt(6), upstreamUrl = getString(7), headersJson = getString(8),
    contentType = getString(9), byteSize = getLong(10), durationMs = getLong(11), state = getString(12),
    lastError = getString(13), pinned = getInt(14) != 0, listened = getInt(15) != 0,
    createdAt = getLong(16), lastAccessAt = getLong(17), filePath = getString(18).orEmpty(),
)

// ------------------------------------------------------------------
// 小说正文插图链路 · 插图字节索引（`images/`）
//
// 为什么**不**复用 `manga_image_cache`：漫画的序号来自"整章清单"，
// 插图的序号来自"正文里的出现顺序"，两套语义混表会让任何一方的口径变更污染另一方
// 这里只有一张表：URL 寻址 + 落盘路径 + 序号。
// ------------------------------------------------------------------

fun Database.findIllustrationByUrlHash(urlHash: String): IllustrationRecord? = connect { db ->
    db.prepareStatement(ILLUSTRATION_SELECT + " where url_hash=?").use {
        it.setString(1, urlHash)
        it.executeQuery().use { rs -> if (rs.next()) rs.toIllustration() else null }
    }
}

/**
 * 按正文顺序**登记**一章的插图（幂等批量）。
 *
 * `on conflict do nothing` 是刻意的：序号一旦分配就**永不改写**，否则"正文顺序变了"
 * 会让老文件的序号与文件名错位（读取只认哈希 + 序号 ⇒ 可能拿到另一张图）。
 */
fun Database.insertIllustrationRows(records: List<IllustrationRecord>): Int {
    if (records.isEmpty()) return 0
    return write { db ->
        var affected = 0
        db.autoCommit = false
        try {
            db.prepareStatement(
                """insert into illustration_cache(url_hash,source_id,book_url,chapter_url,chapter_index,segment_index,upstream_url,content_type,byte_size,cache_key,state,created_at,last_access_at)
                   values(?,?,?,?,?,?,?,'',0,'','pending',?,?)
                   on conflict(url_hash) do nothing""",
            ).use { st ->
                val now = System.currentTimeMillis()
                records.forEach { r ->
                    st.setString(1, r.urlHash); st.setString(2, r.sourceId); st.setString(3, r.bookUrl)
                    st.setString(4, r.chapterUrl); st.setInt(5, r.chapterIndex); st.setInt(6, r.segmentIndex)
                    st.setString(7, r.upstreamUrl)
                    st.setLong(8, if (r.createdAt > 0) r.createdAt else now)
                    st.setLong(9, if (r.lastAccessAt > 0) r.lastAccessAt else now)
                    st.addBatch()
                }
                affected = st.executeBatch().sum()
            }
            db.commit()
            affected
        } catch (error: Throwable) {
            db.rollback()
            throw error
        } finally {
            db.autoCommit = true
        }
    }
}

/** 记录一次成功落盘（**先盘后表**：文件已经写好才把行置 `ready`）。 */
fun Database.recordIllustration(record: IllustrationRecord) = write { db ->
    val now = System.currentTimeMillis()
    db.prepareStatement(
        """insert into illustration_cache(url_hash,source_id,book_url,chapter_url,chapter_index,segment_index,upstream_url,content_type,byte_size,cache_key,state,created_at,last_access_at,file_path)
           values(?,?,?,?,?,?,?,?,?,?,'ready',?,?,?)
           on conflict(url_hash) do update set
             content_type=excluded.content_type, byte_size=excluded.byte_size, cache_key=excluded.cache_key,
             state='ready', last_access_at=excluded.last_access_at,
             file_path=coalesce(nullif(excluded.file_path,''), illustration_cache.file_path)""",
    ).use {
        it.setString(1, record.urlHash); it.setString(2, record.sourceId); it.setString(3, record.bookUrl)
        it.setString(4, record.chapterUrl); it.setInt(5, record.chapterIndex); it.setInt(6, record.segmentIndex)
        it.setString(7, record.upstreamUrl); it.setString(8, record.contentType); it.setLong(9, record.byteSize)
        it.setString(10, record.cacheKey)
        it.setLong(11, if (record.createdAt > 0) record.createdAt else now)
        it.setLong(12, if (record.lastAccessAt > 0) record.lastAccessAt else now)
        // 空路径只是"不知道"，不是"没有文件"：绝不能把已有行的可用路径抹成空
        it.setString(13, record.filePath)
        it.executeUpdate()
    }
}

fun Database.listIllustrationsForChapter(sourceId: String, bookUrl: String, chapterUrl: String): List<IllustrationRecord> = connect { db ->
    db.prepareStatement(
        ILLUSTRATION_SELECT + " where source_id=? and book_url=? and chapter_url=? order by segment_index asc",
    ).use {
        it.setString(1, sourceId); it.setString(2, bookUrl); it.setString(3, chapterUrl)
        it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toIllustration()) } }
    }
}

fun Database.listIllustrationsByBook(sourceId: String, bookUrl: String): List<IllustrationRecord> = connect { db ->
    db.prepareStatement(ILLUSTRATION_SELECT + " where source_id=? and book_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl)
        it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toIllustration()) } }
    }
}

fun Database.deleteIllustrationRow(urlHash: String) = write { db ->
    db.prepareStatement("delete from illustration_cache where url_hash=?").use {
        it.setString(1, urlHash); it.executeUpdate()
    }
}

fun Database.deleteIllustrationRowsByBook(sourceId: String, bookUrl: String): Int = write { db ->
    db.prepareStatement("delete from illustration_cache where source_id=? and book_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl); it.executeUpdate()
    }
}

fun Database.updateIllustrationFilePath(urlHash: String, filePath: String) = write { db ->
    db.prepareStatement("update illustration_cache set file_path=? where url_hash=?").use {
        it.setString(1, filePath); it.setString(2, urlHash); it.executeUpdate()
    }
}

fun Database.countIllustrationPaths(filePath: String): Int = connect { db ->
    db.prepareStatement("select count(*) from illustration_cache where file_path=?").use {
        it.setString(1, filePath)
        it.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
    }
}

private fun java.sql.ResultSet.toIllustration(): IllustrationRecord = IllustrationRecord(
    urlHash = getString(1), sourceId = getString(2), bookUrl = getString(3), chapterUrl = getString(4),
    upstreamUrl = getString(5), chapterIndex = getInt(6), segmentIndex = getInt(7),
    contentType = getString(8), byteSize = getLong(9), cacheKey = getString(10),
    state = getString(11), createdAt = getLong(12), lastAccessAt = getLong(13),
    filePath = getString(14).orEmpty(),
)

private fun java.sql.ResultSet.toMangaChapter(): MangaChapterRecord = MangaChapterRecord(
    sourceId = getString(1), bookUrl = getString(2), chapterUrl = getString(3),
    chapterIndex = getInt(4), pinned = getInt(5) != 0, imagesJson = getString(6),
    total = getInt(7), ready = getInt(8), skipped = getInt(9), state = getString(10),
    lastError = getString(11), createdAt = getLong(12), updatedAt = getLong(13),
)

private fun java.sql.ResultSet.toMangaImage(): MangaImageRecord = MangaImageRecord(
    urlHash = getString(1), cacheKey = getString(2), sourceId = getString(3), bookUrl = getString(4),
    chapterUrl = getString(5), chapterIndex = getInt(6), segmentIndex = getInt(7), upstreamUrl = getString(8),
    contentType = getString(9), byteSize = getLong(10), width = getObject(11) as? Int, height = getObject(12) as? Int,
    state = getString(13), lastError = getString(14), createdAt = getLong(15), lastAccessAt = getLong(16),
    filePath = getString(17).orEmpty(),
)
/**
 * 登记一张封面副本（`file_path` 可选）。
 *
 * [filePath] 缺省/空 ⇒ **保留已有值**（`coalesce(nullif(...))`，与 `manga_image_cache` 同一手法）：
 * 既有调用点（上传接口等）只关心 key 与类型，不该顺手把快路径擦掉。
 */
