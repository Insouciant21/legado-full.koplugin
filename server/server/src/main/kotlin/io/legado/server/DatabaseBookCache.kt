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


internal fun Database.tocRevision(sourceId: String, tocUrl: String): Long? = connect { db ->
    db.prepareStatement("""
        select coalesce(revision, 0) from book_toc_cache
        left join book_toc_revision using (source_id, toc_url)
        where source_id=? and toc_url=?
    """.trimIndent()).use { stmt ->
        stmt.setString(1, sourceId)
        stmt.setString(2, tocUrl)
        stmt.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
    }
}

fun Database.getTocCache(sourceId: String, tocUrl: String): List<Chapter>? = connect { db ->
    db.prepareStatement("select chapters_json from book_toc_cache where source_id = ? and toc_url = ?").use { stmt ->
        stmt.setString(1, sourceId)
        stmt.setString(2, tocUrl)
        stmt.executeQuery().use { rs ->
            if (rs.next()) {
                runCatching { Json.decodeFromString<List<Chapter>>(rs.getString(1)) }.getOrNull()
            } else null
        }
    }
}

/**
 * 从目录缓存里找出某章标题。
 *
 * 进度文件（`bookProgress` 下的 JSON）需要写 `durChapterTitle`，而前端只传章节 URL/index，
 * 因此服务端需要回查标题。查不到返回 null（调用方应放弃写文件，而不是写个空标题）。
 *
 * 注意 toc_url 可能有多个变体（如带/不带查询串），所以用 like 兜底匹配。
 */
fun Database.getChapterTitle(sourceId: String, bookUrl: String, chapterUrl: String): String? {
    val sql = "select chapters_json from book_toc_cache where source_id = ? and (toc_url = ? or toc_url like ?) order by updated_at desc limit 5"
    return connect { db ->
        db.prepareStatement(sql).use { stmt ->
            stmt.setString(1, sourceId); stmt.setString(2, bookUrl); stmt.setString(3, "%$bookUrl%")
            stmt.executeQuery().use { rs ->
                var found: String? = null
                while (found == null && rs.next()) {
                    val chapters = runCatching { Json.decodeFromString<List<Chapter>>(rs.getString(1)) }.getOrNull() ?: continue
                    found = chapters.firstOrNull { it.url == chapterUrl }?.title
                }
                found
            }
        }
    }
}

fun Database.saveTocCache(sourceId: String, tocUrl: String, chapters: List<Chapter>) = write { db ->
    saveTocCache(db, sourceId, tocUrl, Json.encodeToString(chapters), System.currentTimeMillis())
    if (chapters.isNotEmpty()) {
        db.prepareStatement("""
            update book_shelf
            set catalog_chapters=?
            where source_id=? and (toc_url=? or book_url=?)
        """.trimIndent()).use { stmt ->
            stmt.setInt(1, chapters.size)
            stmt.setString(2, sourceId)
            stmt.setString(3, tocUrl)
            stmt.setString(4, tocUrl)
            stmt.executeUpdate()
        }
    }
}

internal fun Database.saveTocCacheAliases(sourceId: String, urls: Set<String>, chapters: List<Chapter>) = writeTransaction { db ->
    val chaptersJson = Json.encodeToString(chapters)
    val updatedAt = System.currentTimeMillis()
    for (url in urls) {
        if (url.isNotBlank()) saveTocCache(db, sourceId, url, chaptersJson, updatedAt)
    }
}

internal fun Database.saveTocCache(db: Connection, sourceId: String, tocUrl: String, chaptersJson: String, updatedAt: Long) {
    db.prepareStatement("""
        insert into book_toc_cache(source_id, toc_url, chapters_json, updated_at)
        values(?, ?, ?, ?)
        on conflict(source_id, toc_url) do update set
            chapters_json = excluded.chapters_json, updated_at = excluded.updated_at
    """.trimIndent()).use { stmt ->
        stmt.setString(1, sourceId)
        stmt.setString(2, tocUrl)
        stmt.setString(3, chaptersJson)
        stmt.setLong(4, updatedAt)
        stmt.executeUpdate()
    }
    recordKindleChange(KindleChangeSignal.CACHE_STATE)
}

fun Database.importLocalBook(
    bookId: String,
    parsed: ParsedBook,
    coverKey: String?,
    fileSha256: String? = null,
    fileExt: String? = null,
    fileSize: Long? = null,
    deliveryMode: String? = null,
    preserveUserMetadata: Boolean = false,
): BookshelfItem = write { db ->
    db.autoCommit = false
    try {
        val sourceId = LocalBookParser.LOC_BOOK_SOURCE_ID
        val bookUrl = "local://$bookId"
        val tocUrl = "local://$bookId/toc"
        val now = System.currentTimeMillis()
        val normExt = LocalBookFormats.normalizeExtension(fileExt)
        val resolvedMode = LocalBookFormats.resolveDeliveryMode(normExt, deliveryMode)

        // 1. Insert/update book_shelf
        // `book_kind` 显式写 `local`（issue #66）：本地书自成一类，四类角标（本地/漫画/听书/小说）互斥。
        // 本地书**定义上**就是 local，因此 on conflict 直接覆盖（不像在线书那样 coalesce 保留旧值），
        // 这样历史被误写成 `novel` 的本地书在重新导入时也会被纠正。
        // `preserveUserMetadata=true` 用于「替换原文件但保留书架信息与阅读进度」：保留原书名/作者/分组/上次阅读时间。
        // 替换已有书时，先在事务内读取旧目录与旧阅读进度，方便在写入新目录后重映射章节索引与 URL（避免悬空进度）
        val previousToc: List<Chapter> = if (preserveUserMetadata) {
            db.prepareStatement("select chapters_json from book_toc_cache where source_id=? and toc_url=?").use { stmt ->
                stmt.setString(1, sourceId)
                stmt.setString(2, tocUrl)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) runCatching { Json.decodeFromString<List<Chapter>>(rs.getString(1)) }.getOrDefault(emptyList())
                    else emptyList()
                }
            }
        } else emptyList()
        val previousProgress = if (preserveUserMetadata) {
            db.prepareStatement("select chapter_url, chapter_index, scroll_position, position_started, position_ms from reading_progress where source_id=? and book_url=?").use { stmt ->
                stmt.setString(1, sourceId)
                stmt.setString(2, bookUrl)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) {
                        ReadingProgress(
                            sourceId = sourceId,
                            bookUrl = bookUrl,
                            chapterUrl = rs.getString(1),
                            chapterIndex = rs.getInt(2),
                            scrollPosition = rs.getDouble(3),
                            positionStarted = rs.getInt(4) != 0,
                            updatedAt = now,
                            positionMs = (rs.getObject(5) as? Number)?.toLong(),
                        )
                    } else null
                }
            }
        } else null

        val conflictUpdate = if (preserveUserMetadata) {
            """
                toc_url = excluded.toc_url,
                cover_key = coalesce(excluded.cover_key, book_shelf.cover_key),
                book_kind = excluded.book_kind,
                catalog_chapters = excluded.catalog_chapters,
                local_file_sha256 = coalesce(excluded.local_file_sha256, book_shelf.local_file_sha256),
                local_file_ext = coalesce(excluded.local_file_ext, book_shelf.local_file_ext),
                local_file_size = coalesce(excluded.local_file_size, book_shelf.local_file_size),
                local_delivery_mode = coalesce(excluded.local_delivery_mode, book_shelf.local_delivery_mode),
                local_page_count = excluded.local_page_count
            """.trimIndent()
        } else {
            """
                name = excluded.name, author = excluded.author, toc_url = excluded.toc_url,
                cover_key = coalesce(excluded.cover_key, book_shelf.cover_key),
                last_read_at = excluded.last_read_at,
                book_kind = excluded.book_kind,
                catalog_chapters = excluded.catalog_chapters,
                local_file_sha256 = coalesce(excluded.local_file_sha256, book_shelf.local_file_sha256),
                local_file_ext = coalesce(excluded.local_file_ext, book_shelf.local_file_ext),
                local_file_size = coalesce(excluded.local_file_size, book_shelf.local_file_size),
                local_delivery_mode = coalesce(excluded.local_delivery_mode, book_shelf.local_delivery_mode),
                local_page_count = excluded.local_page_count
            """.trimIndent()
        }
        db.prepareStatement("""
            insert into book_shelf(
                source_id, book_url, name, author, toc_url, cover_url, cover_key,
                last_read_at, completed, alternate_sources, book_kind, catalog_chapters,
                local_file_sha256, local_file_ext, local_file_size, local_delivery_mode, local_page_count
            )
            values(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            on conflict(source_id, book_url) do update set
                $conflictUpdate
        """.trimIndent()).use { stmt ->
            stmt.setString(1, sourceId)
            stmt.setString(2, bookUrl)
            stmt.setString(3, parsed.title)
            stmt.setString(4, parsed.author)
            stmt.setString(5, tocUrl)
            stmt.setString(6, null)
            stmt.setString(7, coverKey)
            stmt.setLong(8, now)
            stmt.setInt(9, 0)
            stmt.setString(10, "[]")
            stmt.setString(11, BookKind.LOCAL.wire)
            stmt.setInt(12, parsed.chapters.size)
            stmt.setString(13, fileSha256?.lowercase())
            stmt.setString(14, normExt)
            if (fileSize != null) stmt.setLong(15, fileSize) else stmt.setNull(15, java.sql.Types.INTEGER)
            stmt.setString(16, resolvedMode)
            if (parsed.pageCount != null && parsed.pageCount > 0) stmt.setInt(17, parsed.pageCount) else stmt.setNull(17, java.sql.Types.INTEGER)
            stmt.executeUpdate()
        }

        // 2. Insert cover into cover_cache if present
        if (coverKey != null && parsed.coverContentType != null) {
            db.prepareStatement("insert into cover_cache(cache_key, content_type) values(?, ?) on conflict(cache_key) do update set content_type=excluded.content_type").use {
                it.setString(1, coverKey)
                it.setString(2, parsed.coverContentType)
                it.executeUpdate()
            }
        }

        // 3~5. 目录 + 正文 + 缓存状态
        writeLocalBookCaches(db, bookId, parsed, now)

        // 6. 替换时将旧阅读进度重映射到新目录（唯一标题优先，否则钳位到有效章数，确保不指向不存在章节）
        if (previousProgress != null && parsed.chapters.isNotEmpty()) {
            val oldChapterTitle = previousToc.getOrNull(previousProgress.chapterIndex)?.title?.trim()?.lowercase()
            val newTitleCounts = parsed.chapters.groupingBy { it.title.trim().lowercase() }.eachCount()
            val mappedIndex = if (!oldChapterTitle.isNullOrEmpty() && newTitleCounts[oldChapterTitle] == 1) {
                parsed.chapters.indexOfFirst { it.title.trim().lowercase() == oldChapterTitle }
                    .takeIf { it >= 0 }
                    ?: previousProgress.chapterIndex.coerceIn(0, parsed.chapters.lastIndex)
            } else {
                previousProgress.chapterIndex.coerceIn(0, parsed.chapters.lastIndex)
            }
            val mappedUrl = "local://$bookId/chapter_${mappedIndex + 1}"
            val mappedScroll = if (mappedIndex == previousProgress.chapterIndex || !oldChapterTitle.isNullOrEmpty() && newTitleCounts[oldChapterTitle] == 1) {
                previousProgress.scrollPosition.coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            db.prepareStatement("""
                update reading_progress
                set chapter_url = ?, chapter_index = ?, scroll_position = ?, updated_at = ?
                where source_id = ? and book_url = ?
            """.trimIndent()).use { stmt ->
                stmt.setString(1, mappedUrl)
                stmt.setInt(2, mappedIndex)
                stmt.setDouble(3, mappedScroll)
                stmt.setLong(4, now)
                stmt.setString(5, sourceId)
                stmt.setString(6, bookUrl)
                stmt.executeUpdate()
            }
        }

        val imported = getBookshelf(db, sourceId, bookUrl)!!
        db.commit()
        recordKindleChange(KindleChangeSignal.PLAN_CHANGED)
        recordKindleChange(KindleChangeSignal.CACHE_STATE)
        imported
    } catch (e: Throwable) {
        db.rollback()
        throw e
    } finally {
        db.autoCommit = true
    }
}

/**
 * 写入本地书的目录 + 正文 + 缓存状态。
 *
 * 「首次导入」([importLocalBook]) 与「存量重新解析」([replaceLocalBookCache]) 共用这一段落盘路径，
 * 避免两条代码路径各自演化出不一致的缓存形状（目录键、章节 URL 规则、双副本都需要完全一致）。
 *
 * 调用方负责事务：两处调用点都已在 `autoCommit = false` 下执行，成功各自 `commit()`、失败 `rollback()`。
 *
 * @return 写入的章节数
 */
internal fun Database.writeLocalBookCaches(db: Connection, bookId: String, parsed: ParsedBook, now: Long): Int {
    val sourceId = LocalBookParser.LOC_BOOK_SOURCE_ID
    val bookUrl = "local://$bookId"
    val tocUrl = "local://$bookId/toc"

    // 1. 目录缓存：`tocUrl` 与 `bookUrl` 两个键都要写。
    //    前者是标准目录接口用的键，后者是 `getCachedChaptersFallback` 的兜底查询键。
    val chapters = parsed.chapters.mapIndexed { idx, ch ->
        Chapter(
            index = idx,
            title = ch.title,
            url = "local://$bookId/chapter_${idx + 1}"
        )
    }
    db.prepareStatement("""
        insert into book_toc_cache(source_id, toc_url, chapters_json, updated_at)
        values(?, ?, ?, ?)
        on conflict(source_id, toc_url) do update set
            chapters_json = excluded.chapters_json, updated_at = excluded.updated_at
    """.trimIndent()).use { stmt ->
        stmt.setString(1, sourceId)
        stmt.setString(2, tocUrl)
        stmt.setString(3, Json.encodeToString(chapters))
        stmt.setLong(4, now)
        stmt.executeUpdate()
    }
    db.prepareStatement("""
        insert into book_toc_cache(source_id, toc_url, chapters_json, updated_at)
        values(?, ?, ?, ?)
        on conflict(source_id, toc_url) do update set
            chapters_json = excluded.chapters_json, updated_at = excluded.updated_at
    """.trimIndent()).use { stmt ->
        stmt.setString(1, sourceId)
        stmt.setString(2, bookUrl)
        stmt.setString(3, Json.encodeToString(chapters))
        stmt.setLong(4, now)
        stmt.executeUpdate()
    }

    // 2. 正文缓存：先清后写，保证重新解析后不残留旧章节行（章节数变少时尤其重要）。
    db.prepareStatement("delete from book_content_cache where source_id = ? and book_url = ?").use {
        it.setString(1, sourceId)
        it.setString(2, bookUrl)
        it.executeUpdate()
    }
    db.prepareStatement("""
        insert into book_content_cache(source_id, book_url, chapter_url, title, content, cached_at, raw_title, raw_content)
        values(?, ?, ?, ?, ?, ?, ?, ?)
    """.trimIndent()).use { stmt ->
        chapters.forEachIndexed { idx, ch ->
            val contentText = parsed.chapters.getOrNull(idx)?.content ?: ""
            stmt.setString(1, sourceId)
            stmt.setString(2, bookUrl)
            stmt.setString(3, ch.url)
            stmt.setString(4, ch.title)
            stmt.setString(5, contentText)
            stmt.setLong(6, now)
            stmt.setString(7, ch.title)
            stmt.setString(8, contentText)
            stmt.addBatch()
        }
        stmt.executeBatch()
    }

    // 3. 缓存状态置为 ready（本地书不存在「待抓取」中间态）
    db.prepareStatement("""
        insert into book_cache_status(source_id, book_url, total_chapters, cached_chapters, state, last_error, updated_at)
        values(?, ?, ?, ?, 'ready', null, ?)
        on conflict(source_id, book_url) do update set
            total_chapters = excluded.total_chapters, cached_chapters = excluded.cached_chapters,
            state = 'ready', last_error = null, updated_at = excluded.updated_at
    """.trimIndent()).use { stmt ->
        stmt.setString(1, sourceId)
        stmt.setString(2, bookUrl)
        stmt.setInt(3, chapters.size)
        stmt.setInt(4, chapters.size)
        stmt.setLong(5, now)
        stmt.executeUpdate()
    }
    db.prepareStatement("update book_shelf set catalog_chapters=? where source_id=? and book_url=?").use { stmt ->
        stmt.setInt(1, chapters.size)
        stmt.setString(2, sourceId)
        stmt.setString(3, bookUrl)
        stmt.executeUpdate()
    }

    return chapters.size
}

/**
 * 用重新解析的结果**覆盖**已有本地书的目录与正文缓存（只动缓存，不碰书架行）。
 *
 * 存在理由：本地书（尤其 EPUB）的目录与正文是在**导入那一刻**解析落库的，
 * 因此解析器的缺陷修好之后，**老数据不会自动变好**——正文段落边界在导入时已被压成单行、
 * 信息不可逆丢失，替换净化规则也救不回来，只能重新解析。
 * 原始文件一直保留在 `local_books` 目录（`<bookId>.<ext>`），所以可以直接就地重解析，
 * 用户既不用重新上传，`local://<bookId>` 也不用变 ⇒ 书架元数据、分组、封面、
 * 阅读进度与书签全部延续。
 *
 * 幂等：同一本书反复调用结果一致（先清后写，章节 URL 由序号推导）。
 *
 * @return 写入的章节数；书籍不在书架中时返回 0（拒绝为孤儿文件凭空造缓存）
 */
fun Database.replaceLocalBookCache(
    bookId: String,
    parsed: ParsedBook,
    fileSha256: String? = null,
    fileExt: String? = null,
    fileSize: Long? = null,
): Int = write { db ->
    val sourceId = LocalBookParser.LOC_BOOK_SOURCE_ID
    val bookUrl = "local://$bookId"
    db.autoCommit = false
    try {
        val existing = getBookshelf(db, sourceId, bookUrl)
        if (existing == null) {
            db.rollback()
            0
        } else {
            val count = writeLocalBookCaches(db, bookId, parsed, System.currentTimeMillis())
            val normExt = LocalBookFormats.normalizeExtension(fileExt ?: existing.localFileExt)
            val resolvedMode = existing.localDeliveryMode?.takeIf { it.isNotBlank() }
                ?: LocalBookFormats.defaultDeliveryMode(normExt)
            db.prepareStatement("""
                update book_shelf
                set catalog_chapters = ?,
                    local_file_sha256 = coalesce(?, local_file_sha256),
                    local_file_ext = coalesce(?, local_file_ext),
                    local_file_size = coalesce(?, local_file_size),
                    local_delivery_mode = coalesce(local_delivery_mode, ?),
                    local_page_count = coalesce(?, local_page_count)
                where source_id = ? and book_url = ?
            """.trimIndent()).use { stmt ->
                stmt.setInt(1, count)
                stmt.setString(2, fileSha256?.lowercase())
                stmt.setString(3, normExt)
                if (fileSize != null) stmt.setLong(4, fileSize) else stmt.setNull(4, java.sql.Types.INTEGER)
                stmt.setString(5, resolvedMode)
                if (parsed.pageCount != null && parsed.pageCount > 0) stmt.setInt(6, parsed.pageCount) else stmt.setNull(6, java.sql.Types.INTEGER)
                stmt.setString(7, sourceId)
                stmt.setString(8, bookUrl)
                stmt.executeUpdate()
            }
            db.commit()
            recordKindleChange(KindleChangeSignal.PLAN_CHANGED)
            recordKindleChange(KindleChangeSignal.CACHE_STATE)
            count
        }
    } catch (e: Throwable) {
        db.rollback()
        throw e
    } finally {
        db.autoCommit = true
    }
}

fun Database.backfillLocalFileMetadata(
    bookId: String,
    fileSha256: String,
    fileExt: String,
    fileSize: Long,
): Boolean = write { db ->
    val normExt = LocalBookFormats.normalizeExtension(fileExt) ?: return@write false
    val defaultMode = LocalBookFormats.defaultDeliveryMode(normExt)
    db.prepareStatement("""
        update book_shelf
        set local_file_sha256 = coalesce(local_file_sha256, ?),
            local_file_ext = coalesce(local_file_ext, ?),
            local_file_size = coalesce(local_file_size, ?),
            local_delivery_mode = coalesce(local_delivery_mode, ?)
        where source_id = ? and book_url = ?
    """.trimIndent()).use { stmt ->
        stmt.setString(1, fileSha256.lowercase())
        stmt.setString(2, normExt)
        stmt.setLong(3, fileSize)
        stmt.setString(4, defaultMode)
        stmt.setString(5, LocalBookParser.LOC_BOOK_SOURCE_ID)
        stmt.setString(6, "local://$bookId")
        stmt.executeUpdate() > 0
    }
}

fun Database.getCachedChaptersFallback(sourceId: String, bookUrl: String): List<Chapter> = connect { db ->
    db.prepareStatement("""
        select chapter_url, title from book_content_cache
        where source_id = ? and (book_url = ? or chapter_url like ?)
        order by rowid asc
    """.trimIndent()).use { stmt ->
        stmt.setString(1, sourceId)
        stmt.setString(2, bookUrl)
        stmt.setString(3, "%$bookUrl%")
        stmt.executeQuery().use { rs ->
            buildList {
                var index = 0
                while (rs.next()) {
                    val url = rs.getString(1)
                    val title = rs.getString(2)?.ifBlank { null } ?: "第 ${index + 1} 章"
                    add(Chapter(index++, title, url))
                }
            }
        }
    }
}

fun Database.cachedContent(sourceId: String, bookUrl: String, chapterUrl: String): ChapterContent? = connect { db ->
    db.prepareStatement("select title, content, raw_title, raw_content from book_content_cache where source_id=? and book_url=? and chapter_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl); it.setString(3, chapterUrl)
        it.executeQuery().use { rs ->
            if (rs.next()) {
                val title = rs.getString(1)
                val content = rs.getString(2)
                val rawTitle = rs.getString(3) ?: title
                val rawContent = rs.getString(4) ?: content
                ChapterContent(title, content, rawTitle, rawContent)
            } else null
        }
    }
}
fun Database.cachedChapterUrls(sourceId: String, bookUrl: String): Set<String> = connect { db ->
    db.prepareStatement("select chapter_url from book_content_cache where source_id = ? and book_url = ?").use { statement ->
        statement.setString(1, sourceId)
        statement.setString(2, bookUrl)
        statement.executeQuery().use { rs ->
            buildSet {
                while (rs.next()) add(rs.getString(1))
            }
        }
    }
}

/**
 * Progress is successful chapters in the current TOC, not raw cache-table row count.
 *
 * A chapter may have been cached under both `chapter.html` and
 * `chapter.html,{"webView":true}`. Android treats the option object as request
 * metadata, so both rows refer to one current chapter and must collapse here.
 */
internal fun Database.cachedChapterCount(
    db: Connection,
    sourceId: String,
    bookUrl: String,
    chapters: List<Chapter>,
): Int = cachedChapterCount(db, sourceId, bookUrl, chapterCacheKeys(chapters))

internal fun Database.cachedChapterCount(db: Connection, sourceId: String, bookUrl: String, expected: Set<String>): Int {
    if (expected.isEmpty()) return 0
    val cached = db.prepareStatement(
        "select chapter_url from book_content_cache where source_id=? and book_url=?"
    ).use { statement ->
        statement.setString(1, sourceId)
        statement.setString(2, bookUrl)
        statement.executeQuery().use { rs ->
            buildSet {
                while (rs.next()) add(SourceUrlOptions.cacheKey(rs.getString(1)))
            }
        }
    }
    return expected.count { it in cached }
}

/**
 * Prefer the book URL persisted by the cache path, then the shelf TOC hint,
 * then a URL-prefix fallback. This handles both direct and details-fallback TOCs.
 */
internal fun Database.latestCachedChapters(db: Connection, sourceId: String, bookUrl: String): List<Chapter>? {
    val shelfTocUrl = db.prepareStatement(
        "select toc_url from book_shelf where source_id=? and book_url=?"
    ).use { statement ->
        statement.setString(1, sourceId)
        statement.setString(2, bookUrl)
        statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
    }

    val candidates = linkedSetOf<String>()
    candidates += bookUrl
    shelfTocUrl?.takeIf { it.isNotBlank() }?.let(candidates::add)

    fun load(candidate: String): List<Chapter>? {
        if (candidate.isBlank()) return null
        return db.prepareStatement(
            "select chapters_json from book_toc_cache where source_id=? and toc_url=?"
        ).use { statement ->
            statement.setString(1, sourceId)
            statement.setString(2, candidate)
            statement.executeQuery().use { rs ->
                if (rs.next()) {
                    runCatching { Json.decodeFromString<List<Chapter>>(rs.getString(1)) }
                        .getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                } else null
            }
        }
    }

    candidates.forEach { candidate -> load(candidate)?.let { return it } }

    return db.prepareStatement("""
        select chapters_json from book_toc_cache
        where source_id=? and toc_url like ?
        order by updated_at desc limit 5
    """.trimIndent()).use { statement ->
        statement.setString(1, sourceId)
        statement.setString(2, "%$bookUrl%")
        statement.executeQuery().use { rs ->
            while (rs.next()) {
                val chapters = runCatching { Json.decodeFromString<List<Chapter>>(rs.getString(1)) }
                    .getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                if (chapters != null) return@use chapters
            }
            null
        }
    }
}

internal fun Database.reconciledCachedChapterCount(db: Connection, sourceId: String, bookUrl: String): Int? =
    latestCachedChapters(db, sourceId, bookUrl)?.let { cachedChapterCount(db, sourceId, bookUrl, it) }

/**
 * Reconcile stored progress against the current TOC. Older builds recorded
 * successful catalog refreshes without queuing the missing chapters.
 */
fun Database.reconcileBookCacheProgressAndTotalsFromTocCache(queueAutomaticCache: Boolean = false): Int = write { db ->
    val books = db.prepareStatement("""
        select c.source_id, c.book_url,
               c.state='ready' and s.last_check_time>0 and s.update_error=0
                   and coalesce(s.book_kind, 'novel')='novel'
        from book_cache_status c
        join book_shelf s on s.source_id=c.source_id and s.book_url=c.book_url
    """.trimIndent()).use { statement ->
        statement.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(Triple(rs.getString(1), rs.getString(2), rs.getBoolean(3)))
            }
        }
    }
    val update = db.prepareStatement("""
        update book_cache_status
        set cached_chapters=?,
            total_chapters=case when total_chapters <= 0 and ? > 0 then ? else total_chapters end
        where source_id=? and book_url=?
          and (cached_chapters<>? or (total_chapters <= 0 and ?>0))
    """.trimIndent())
    var changed = 0
    update.use {
        for ((sourceId, bookUrl, refreshWasSuccessful) in books) {
            val chapters = latestCachedChapters(db, sourceId, bookUrl) ?: continue
            val expected = chapterCacheKeys(chapters)
            val exactCount = cachedChapterCount(db, sourceId, bookUrl, expected)
            val exactTotal = chapters.size
            if (queueAutomaticCache && refreshWasSuccessful && exactCount < expected.size &&
                !BookKind.isLocalRef(sourceId, bookUrl) &&
                !bookUrl.startsWith("file://") && !bookUrl.startsWith("content://")
            ) {
                queueBookCache(db, sourceId, bookUrl, exactTotal, exactCount)
                changed++
                continue
            }
            it.setInt(1, exactCount)
            it.setInt(2, exactTotal)
            it.setInt(3, exactTotal)
            it.setString(4, sourceId)
            it.setString(5, bookUrl)
            it.setInt(6, exactCount)
            it.setInt(7, exactTotal)
            changed += it.executeUpdate()
        }
    }
    if (changed > 0) recordKindleChange(KindleChangeSignal.CACHE_STATE)
    changed
}

/**
 * 删除一本书的正文缓存（仅"服务端缓存"范围会走到这里）。
 *
 * **本地书恒不删正文**（issue #66 的数据层守卫）：本地书的正文是用户上传的原文件解析后落库的，
 * 线上没有"下次阅读会重新下载"这一步 —— 删了只能靠「重新解析本地文件」从留存的原文件重建。
 * 前端已经不给本地书任何缓存/清缓存入口，这道守卫是**防 UI 绕过**（直接打 HTTP 也一样安全），
 * 因此放在数据层而不是路由层。
 *
 * @return 实际删除的正文行数；本地书恒为 0
 */
fun Database.clearBookCacheContent(sourceId: String, bookUrl: String): Int = write { db ->
    if (BookKind.isLocalRef(sourceId, bookUrl)) return@write 0
    val deleted = db.prepareStatement("delete from book_content_cache where source_id = ? and book_url = ?").use { statement ->
        statement.setString(1, sourceId)
        statement.setString(2, bookUrl)
        statement.executeUpdate()
    }
    db.prepareStatement("update book_cache_status set cached_chapters = 0, state = 'idle', last_error = null, updated_at = ? where source_id = ? and book_url = ?").use { statement ->
        statement.setLong(1, System.currentTimeMillis())
        statement.setString(2, sourceId)
        statement.setString(3, bookUrl)
        statement.executeUpdate()
    }
    recordKindleChange(KindleChangeSignal.CACHE_STATE)
    deleted
}

fun Database.updateBookCacheProgress(sourceId: String, bookUrl: String, cachedCount: Int) = write { db ->
    db.prepareStatement("update book_cache_status set cached_chapters = ?, updated_at = ? where source_id = ? and book_url = ?").use { statement ->
        statement.setInt(1, cachedCount)
        statement.setLong(2, System.currentTimeMillis())
        statement.setString(3, sourceId)
        statement.setString(4, bookUrl)
        statement.executeUpdate()
    }
    recordKindleChange(KindleChangeSignal.CACHE_PROGRESS)
}
fun Database.cacheBookContent(
    sourceId: String,
    bookUrl: String,
    chapterUrl: String,
    content: ChapterContent,
    cachedChapterCount: Int? = null,
    reconcileProgress: Boolean = false,
): Unit = write { db ->
    db.autoCommit = false
    try {
        db.prepareStatement("""
            insert into book_content_cache(source_id, book_url, chapter_url, title, content, cached_at, raw_title, raw_content)
            values(?, ?, ?, ?, ?, ?, ?, ?)
            on conflict(source_id, book_url, chapter_url) do update set
                title = excluded.title,
                content = excluded.content,
                cached_at = excluded.cached_at,
                raw_title = coalesce(excluded.raw_title, book_content_cache.raw_title),
                raw_content = coalesce(excluded.raw_content, book_content_cache.raw_content)
        """.trimIndent()).use { statement ->
            statement.setString(1, sourceId)
            statement.setString(2, bookUrl)
            statement.setString(3, chapterUrl)
            statement.setString(4, content.title)
            statement.setString(5, content.content)
            statement.setLong(6, System.currentTimeMillis())
            statement.setString(7, content.rawTitle ?: content.title)
            statement.setString(8, content.rawContent ?: content.content)
            statement.executeUpdate()
        }
        // 正文与进度必须在同一事务内落库。Android 每成功下载一章就立即从
        // onDownloadSet 移到 successDownloadSet；服务端若把进度另做秒级节流，
        // 慢章节等待期间界面会长期显示旧值，而并发更新还可能用较小计数覆盖较大计数。
        // 这里直接按正文表重算，既保持精确，也不会在服务重启/断点续传后产生累计偏差。
        val actualCount = cachedChapterCount
            ?: if (reconcileProgress) reconciledCachedChapterCount(db, sourceId, bookUrl) else null
        if (actualCount == null) {
            db.prepareStatement("""
                update book_cache_status
                set cached_chapters = (
                        select count(*) from book_content_cache
                        where source_id = ? and book_url = ?
                    ),
                    updated_at = ?
                where source_id = ? and book_url = ?
            """.trimIndent()).use { statement ->
                val now = System.currentTimeMillis()
                statement.setString(1, sourceId)
                statement.setString(2, bookUrl)
                statement.setLong(3, now)
                statement.setString(4, sourceId)
                statement.setString(5, bookUrl)
                statement.executeUpdate()
            }
        } else {
            db.prepareStatement("""
                update book_cache_status
                set cached_chapters = ?, updated_at = ?
                where source_id = ? and book_url = ?
            """.trimIndent()).use { statement ->
                statement.setInt(1, actualCount)
                statement.setLong(2, System.currentTimeMillis())
                statement.setString(3, sourceId)
                statement.setString(4, bookUrl)
                statement.executeUpdate()
            }
        }
        db.commit()
        recordKindleChange(KindleChangeSignal.CACHE_PROGRESS)
    } catch (error: Throwable) {
        db.rollback()
        throw error
    } finally {
        db.autoCommit = true
    }
}
fun Database.recleanBookCache(sourceId: String, bookUrl: String, jsSandbox: JsSandbox? = null): BookRecleanResponse {
    val shelfItem = listBookshelf().firstOrNull { it.sourceId == sourceId && it.bookUrl == bookUrl }
    val bookName = shelfItem?.name
    val sourceRecord = if (sourceId != LocalBookParser.LOC_BOOK_SOURCE_ID) getSource(sourceId) else null
    val parsedSource = sourceRecord?.let { runCatching { SourceCodec.parse(it.json) }.getOrNull() }
    val sourceUrl = if (sourceId == LocalBookParser.LOC_BOOK_SOURCE_ID) "local://" else parsedSource?.url ?: sourceId
    val sourceName = parsedSource?.name

    val rules = getEnabledReplaceRulesForScope(bookName, sourceUrl, sourceName)

    data class ChapterRaw(val chapterUrl: String, val rawTitle: String?, val rawContent: String)
    val cachedList = connect { db ->
        db.prepareStatement("select chapter_url, coalesce(raw_title, title), coalesce(raw_content, content) from book_content_cache where source_id = ? and book_url = ?").use { stmt ->
            stmt.setString(1, sourceId)
            stmt.setString(2, bookUrl)
            stmt.executeQuery().use { rs ->
                val list = mutableListOf<ChapterRaw>()
                while (rs.next()) {
                    list.add(ChapterRaw(rs.getString(1), rs.getString(2), rs.getString(3) ?: ""))
                }
                list
            }
        }
    }

    if (cachedList.isEmpty()) {
        return BookRecleanResponse(sourceId, bookUrl, 0, 0)
    }

    val total = cachedList.size
    var recleaned = 0
    write { db ->
        db.prepareStatement("""
            update book_content_cache
            set title = ?, content = ?, raw_title = ?, raw_content = ?
            where source_id = ? and book_url = ? and chapter_url = ?
        """.trimIndent()).use { stmt ->
            for (item in cachedList) {
                val rawTitle = item.rawTitle
                val rawContent = item.rawContent
                val cleanedContent = if (rules.isNotEmpty()) {
                    ContentProcessor.processContent(rawContent, rules, jsSandbox, bookName, rawTitle)
                } else rawContent
                val cleanedTitle = if (rules.isNotEmpty() && rawTitle != null) {
                    ContentProcessor.processTitle(rawTitle, rules, jsSandbox, bookName)
                } else rawTitle

                stmt.setString(1, cleanedTitle)
                stmt.setString(2, cleanedContent)
                stmt.setString(3, rawTitle)
                stmt.setString(4, rawContent)
                stmt.setString(5, sourceId)
                stmt.setString(6, bookUrl)
                stmt.setString(7, item.chapterUrl)
                stmt.addBatch()
                recleaned++
            }
            stmt.executeBatch()
        }
    }

    return BookRecleanResponse(sourceId, bookUrl, recleaned, total)
}
fun Database.beginBookCache(
    sourceId: String,
    bookUrl: String,
    total: Int,
    startIndex: Int? = null,
    endIndex: Int? = null,
    count: Int? = null,
    chapterConcurrency: Int? = null,
    automatic: Boolean = false,
) = write { db ->
    db.prepareStatement("""
        insert into book_cache_status(
            source_id, book_url, total_chapters, cached_chapters, state, last_error, updated_at,
            request_start_index, request_end_index, request_count, chapter_concurrency, automatic
        ) values(?, ?, ?, ?, 'caching', null, ?, ?, ?, ?, coalesce(?, $BOOK_CACHE_DEFAULT_CONCURRENCY), ?)
        on conflict(source_id, book_url) do update set
            total_chapters=case
                when excluded.total_chapters > 0 then excluded.total_chapters
                else book_cache_status.total_chapters
            end,
            cached_chapters=excluded.cached_chapters,
            state=excluded.state,
            last_error=null,
            updated_at=excluded.updated_at,
            request_start_index=excluded.request_start_index,
            request_end_index=excluded.request_end_index,
            request_count=excluded.request_count,
            chapter_concurrency=coalesce(?, book_cache_status.chapter_concurrency),
            automatic=excluded.automatic
    """.trimIndent()).use {
        val cachedCount = reconciledCachedChapterCount(db, sourceId, bookUrl)
            ?: db.prepareStatement("select count(*) from book_content_cache where source_id=? and book_url=?").use { query ->
                query.setString(1, sourceId); query.setString(2, bookUrl)
                query.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
            }
        it.setString(1, sourceId); it.setString(2, bookUrl); it.setInt(3, total); it.setInt(4, cachedCount)
        it.setLong(5, System.currentTimeMillis())
        if (startIndex == null) it.setNull(6, java.sql.Types.INTEGER) else it.setInt(6, startIndex)
        if (endIndex == null) it.setNull(7, java.sql.Types.INTEGER) else it.setInt(7, endIndex)
        if (count == null) it.setNull(8, java.sql.Types.INTEGER) else it.setInt(8, count)
        if (chapterConcurrency == null) it.setNull(9, java.sql.Types.INTEGER) else it.setInt(9, chapterConcurrency)
        if (chapterConcurrency == null) it.setNull(10, java.sql.Types.INTEGER) else it.setInt(10, chapterConcurrency)
        it.setInt(11, if (automatic) 1 else 0)
        it.executeUpdate()
    }
    if (total > 0) {
        db.prepareStatement("update book_shelf set catalog_chapters=? where source_id=? and book_url=? and catalog_chapters<=0").use {
            it.setInt(1, total)
            it.setString(2, sourceId)
            it.setString(3, bookUrl)
            it.executeUpdate()
        }
    }
    recordKindleChange(KindleChangeSignal.CACHE_STATE)
}

/** Persist a control-plane state change without discarding the original request range. */
fun Database.setBookCacheState(sourceId: String, bookUrl: String, state: String, error: String? = null): Boolean = write { db ->
    val updated = db.prepareStatement("""
        update book_cache_status set state=?, last_error=?, updated_at=?
        where source_id=? and book_url=?
    """.trimIndent()).use {
        it.setString(1, state); it.setString(2, error?.take(500)); it.setLong(3, System.currentTimeMillis())
        it.setString(4, sourceId); it.setString(5, bookUrl); it.executeUpdate()
    }
    if (updated > 0) recordKindleChange(KindleChangeSignal.CACHE_STATE)
    updated > 0
}
internal fun Database.queueBookCache(db: Connection, sourceId: String, bookUrl: String, total: Int, cached: Int) {
    db.prepareStatement("""
        insert into book_cache_status(
            source_id, book_url, total_chapters, cached_chapters, state, updated_at, chapter_concurrency, automatic
        ) values(?, ?, ?, ?, 'pending', ?, 1, 1)
        on conflict(source_id, book_url) do update set
            total_chapters=excluded.total_chapters, cached_chapters=excluded.cached_chapters,
            state='pending', updated_at=excluded.updated_at, last_error=null,
            request_start_index=null, request_end_index=null, request_count=null,
            chapter_concurrency=1, automatic=1
    """.trimIndent()).use {
        it.setString(1, sourceId); it.setString(2, bookUrl); it.setInt(3, total); it.setInt(4, cached)
        it.setLong(5, System.currentTimeMillis())
        it.executeUpdate()
    }
    recordKindleChange(KindleChangeSignal.CACHE_STATE)
}

fun Database.finishBookCache(
    sourceId: String,
    bookUrl: String,
    error: String? = null,
    followCatalogFrom: Set<String>? = null,
) = write { db ->
    val state = if (error == null) "ready" else "failed"
    val tocChapters = latestCachedChapters(db, sourceId, bookUrl)
    val expected = tocChapters?.let(::chapterCacheKeys)
    val cachedCount = expected?.let { cachedChapterCount(db, sourceId, bookUrl, it) }
        ?: db.prepareStatement("select count(*) from book_content_cache where source_id=? and book_url=?").use { it.setString(1, sourceId); it.setString(2, bookUrl); it.executeQuery().use { rs -> rs.next(); rs.getInt(1) } }
    // A refresh may have replaced the TOC while this worker was reading the previous one.
    if (error == null && followCatalogFrom != null && expected != null && cachedCount < expected.size &&
        expected.any { it !in followCatalogFrom } &&
        getBookshelf(db, sourceId, bookUrl)?.cacheState == "caching"
    ) {
        queueBookCache(db, sourceId, bookUrl, tocChapters.size, cachedCount)
        return@write
    }
    val existingTotal = db.prepareStatement("select total_chapters from book_cache_status where source_id=? and book_url=?").use { it.setString(1, sourceId); it.setString(2, bookUrl); it.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 } }
    val total = if (existingTotal > 0) existingTotal else tocChapters?.size ?: cachedCount
    db.prepareStatement("insert into book_cache_status(source_id,book_url,total_chapters,cached_chapters,state,last_error,updated_at) values(?,?,?,?,?,?,?) on conflict(source_id,book_url) do update set total_chapters=excluded.total_chapters,cached_chapters=excluded.cached_chapters,state=excluded.state,last_error=excluded.last_error,updated_at=excluded.updated_at").use {
        it.setString(1, sourceId); it.setString(2, bookUrl); it.setInt(3, total); it.setInt(4, cachedCount); it.setString(5, state); it.setString(6, error?.take(500)); it.setLong(7, System.currentTimeMillis()); it.executeUpdate()
    }
    recordKindleChange(KindleChangeSignal.CACHE_STATE)
}

/**
 * 保证本地导入书籍的缓存状态为 ready。
 *
 * 本地图书在导入时已由 [LocalBookParser] 解析完毕并全部入库（写入 [book_content_cache]），
 * 严禁被网络爬虫队列覆盖为 failed。
 */
fun Database.ensureLocalBookStatusReady(sourceId: String, bookUrl: String) = write { db ->
    val cachedCount = db.prepareStatement("select count(*) from book_content_cache where source_id=? and book_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl); it.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
    }
    val existingTotal = db.prepareStatement("select total_chapters from book_cache_status where source_id=? and book_url=?").use {
        it.setString(1, sourceId); it.setString(2, bookUrl); it.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
    }
    val total = if (existingTotal > 0) existingTotal else if (cachedCount > 0) cachedCount else 1
    db.prepareStatement("""
        insert into book_cache_status(source_id, book_url, total_chapters, cached_chapters, state, last_error, updated_at)
        values(?, ?, ?, ?, 'ready', null, ?)
        on conflict(source_id, book_url) do update set
            total_chapters = case when excluded.cached_chapters > 0 then excluded.cached_chapters else book_cache_status.total_chapters end,
            cached_chapters = case when excluded.cached_chapters > 0 then excluded.cached_chapters else book_cache_status.cached_chapters end,
            state = 'ready',
            last_error = null,
            updated_at = excluded.updated_at
    """.trimIndent()).use {
        it.setString(1, sourceId)
        it.setString(2, bookUrl)
        it.setInt(3, total)
        it.setInt(4, cachedCount)
        it.setLong(5, System.currentTimeMillis())
        it.executeUpdate()
    }
    recordKindleChange(KindleChangeSignal.CACHE_STATE)
}

internal fun Database.healLocalBookCacheStatus(db: Connection) {
    // 自愈被历史网络缓存误判为失败的本地图书
    db.prepareStatement("""
        update book_cache_status
        set state = 'ready', last_error = null
        where (source_id = 'loc_book' or book_url like 'local://%')
          and state = 'failed'
    """.trimIndent()).use { it.executeUpdate() }
}

/**
 * 启动时需要**续做**的缓存任务。
 *
 * 只返回上次未跑完的书（`state` 为 `pending`/`caching`），而不是整张书架。
 *
 * 旧实现是 `select ... from book_shelf`（**无任何过滤**），导致每次重启都把
 * 整架书重新下载一遍：实测 435 本的库启动即打满线程池，`Application started`
 * 之后数分钟出不来的都是这台机器；数据库还会从 13MB 膨胀到 256MB。
 * 其中还包括 Android 的 `content://` 本地书——这类路径在服务端**必然失败**，
 * 纯粹是每次启动重复刷屏 + 白白占用连接。
 *
 * 另外跳过非网络来源的 `book_url`：`content://`（Android 本地文件）、
 * `local://`（本项目本地导入）都不是服务端可抓取的地址。
 */
fun Database.cacheRequests(): List<CachedBookRequest> = connect { db ->
    db.prepareStatement(
        """
        select s.source_id, s.book_url, s.toc_url,
               c.request_start_index, c.request_end_index, c.request_count, c.chapter_concurrency,
               c.automatic
        from book_shelf s
        join book_cache_status c on c.source_id = s.source_id and c.book_url = s.book_url
        -- paused/failed 必须等用户显式重试：服务重启不能绕过暂停，
        -- 也不能在封禁/超时失败后立刻重新打满并发。
        where c.state in ('pending', 'caching')
          and s.book_url not like 'content://%'
          and s.book_url not like 'local://%'
          -- 漫画/有声书不续做**文本**缓存：那是给文字阅读器用的（拉章节页抽正文），
          -- 对图片/音频书只会 100% 失败并污染缓存状态（实测：一本漫画 10 章全失败）
          and coalesce(s.book_kind, 'novel') = 'novel'
        order by c.updated_at
        """.trimIndent()
    ).use { query ->
        query.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    fun range(index: Int): Int? {
                        val value = rs.getInt(index); return if (rs.wasNull()) null else value
                    }
                    add(CachedBookRequest(
                        rs.getString(1),
                        rs.getString(2),
                        rs.getString(3),
                        range(4),
                        range(5),
                        range(6),
                        rs.getInt(7).takeIf { !rs.wasNull() } ?: BOOK_CACHE_DEFAULT_CONCURRENCY,
                        rs.getInt(8) != 0,
                    ))
                }
            }
        }
    }
}

fun Database.cacheRequest(sourceId: String, bookUrl: String): CachedBookRequest? =
    cacheRequests().singleOrNull { it.sourceId == sourceId && it.bookUrl == bookUrl }

fun Database.bookCacheLastError(sourceId: String, bookUrl: String): String? = connect { db ->
    db.prepareStatement(
        "select last_error from book_cache_status where source_id=? and book_url=?"
    ).use { statement ->
        statement.setString(1, sourceId)
        statement.setString(2, bookUrl)
        statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
    }
}

/**
 * Explicitly classify a failed chapter as an empty volume node.
 *
 * The source definition stays untouched. The decision is persisted separately so
 * later TOC refreshes retain the Android `BookChapter.isVolume` semantics.
 */
fun Database.ignoreBookCacheChapter(
    sourceId: String,
    bookUrl: String,
    chapterUrl: String,
    reason: String,
): String? = write { db ->
    db.autoCommit = false
    try {
        val tocUrls = linkedSetOf(bookUrl)
        db.prepareStatement(
            "select toc_url from book_shelf where source_id=? and book_url=?"
        ).use { statement ->
            statement.setString(1, sourceId)
            statement.setString(2, bookUrl)
            statement.executeQuery().use { rs ->
                if (rs.next()) rs.getString(1)?.takeIf { it.isNotBlank() }?.let(tocUrls::add)
            }
        }
        db.prepareStatement(
            "select toc_url from book_toc_cache where source_id=? and toc_url like ?"
        ).use { statement ->
            statement.setString(1, sourceId)
            statement.setString(2, "%$bookUrl%")
            statement.executeQuery().use { rs ->
                while (rs.next()) rs.getString(1)?.takeIf { it.isNotBlank() }?.let(tocUrls::add)
            }
        }

        val targetKey = SourceUrlOptions.cacheKey(chapterUrl)
        var title: String? = null
        val update = db.prepareStatement(
            "update book_toc_cache set chapters_json=? where source_id=? and toc_url=?"
        )
        update.use { statement ->
            for (tocUrl in tocUrls) {
                val chapters = db.prepareStatement(
                    "select chapters_json from book_toc_cache where source_id=? and toc_url=?"
                ).use { query ->
                    query.setString(1, sourceId)
                    query.setString(2, tocUrl)
                    query.executeQuery().use { rs ->
                        if (rs.next()) {
                            runCatching { Json.decodeFromString<List<Chapter>>(rs.getString(1)) }.getOrNull()
                        } else null
                    }
                }.orEmpty()
                if (chapters.isEmpty()) continue
                var changed = false
                val updated = chapters.map { chapter ->
                    if (SourceUrlOptions.cacheKey(chapter.url) == targetKey) {
                        title = title ?: chapter.title
                        changed = changed || !chapter.isVolume
                        chapter.copy(isVolume = true)
                    } else {
                        chapter
                    }
                }
                if (!changed) continue
                statement.setString(1, Json.encodeToString(updated))
                statement.setString(2, sourceId)
                statement.setString(3, tocUrl)
                statement.executeUpdate()
            }
        }
        if (title == null) {
            db.rollback()
            return@write null
        }
        db.prepareStatement("""
            insert into book_ignored_chapter(
                source_id, book_url, chapter_url, title, reason, created_at
            ) values(?, ?, ?, ?, ?, ?)
            on conflict(source_id, book_url, chapter_url) do update set
                title=excluded.title,
                reason=excluded.reason,
                created_at=excluded.created_at
        """.trimIndent()).use { statement ->
            statement.setString(1, sourceId)
            statement.setString(2, bookUrl)
            statement.setString(3, chapterUrl)
            statement.setString(4, title)
            statement.setString(5, reason.take(500))
            statement.setLong(6, System.currentTimeMillis())
            statement.executeUpdate()
        }
        db.commit()
        recordKindleChange(KindleChangeSignal.CACHE_STATE)
        title
    } catch (error: Throwable) {
        db.rollback()
        throw error
    } finally {
        db.autoCommit = true
    }
}

/** Apply administrator-confirmed empty-volume decisions after every TOC refresh. */
fun Database.applyIgnoredBookCacheChapters(
    sourceId: String,
    bookUrl: String,
    chapters: List<Chapter>,
): List<Chapter> {
    if (chapters.isEmpty()) return chapters
    val ignored = connect { db ->
        db.prepareStatement(
            "select chapter_url from book_ignored_chapter where source_id=? and book_url=?"
        ).use { statement ->
            statement.setString(1, sourceId)
            statement.setString(2, bookUrl)
            statement.executeQuery().use { rs ->
                buildSet {
                    while (rs.next()) add(SourceUrlOptions.cacheKey(rs.getString(1)))
                }
            }
        }
    }
    if (ignored.isEmpty()) return chapters
    return chapters.map { chapter ->
        if (SourceUrlOptions.cacheKey(chapter.url) in ignored) chapter.copy(isVolume = true)
        else chapter
    }
}

/**
 * Candidates for the automatic cache queue. Persisted work precedes fresh books.
 *
 * Failed and paused tasks require an explicit user action; automatic caching must not
 * hammer a blocked upstream after a failure. The caller still de-duplicates against
 * already-active jobs, so `pending/caching` rows are safe to return.
 */
fun Database.autoCacheCandidates(): List<CachedBookRequest> = connect { db ->
    db.prepareStatement("""
        select s.source_id, s.book_url, s.toc_url
        from book_shelf s
        left join book_cache_status c
          on c.source_id = s.source_id and c.book_url = s.book_url
        where coalesce(s.book_kind, 'novel') = 'novel'
          and s.source_id <> 'loc_book'
          and s.book_url not like 'content://%'
          and s.book_url not like 'local://%'
          and s.book_url not like 'file://%'
          and (
            c.source_id is null
            or c.state = 'idle'
            -- Manual pending/caching rows are resumed by the user-selected task itself,
            -- preserving its range and concurrency. Only automatic rows may be reclaimed here.
            or (c.state in ('pending', 'caching') and c.automatic = 1)
            -- A successful whole-book request is complete even when the catalog contains
            -- volume headings: those rows are intentionally not written to book_content_cache.
            or (c.state = 'ready' and c.total_chapters <= 0)
            or (c.state = 'ready' and (
              c.request_start_index is not null
              or c.request_end_index is not null
              or c.request_count is not null
            ))
          )
        order by case when c.state in ('pending', 'caching') then 0 else 1 end,
                 s.last_read_at desc, s.name collate nocase
    """.trimIndent()).use { query ->
        query.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(CachedBookRequest(
                    sourceId = rs.getString(1),
                    bookUrl = rs.getString(2),
                    tocUrl = rs.getString(3),
                    chapterConcurrency = 1,
                    automatic = true,
                ))
            }
        }
    }
}

fun Database.bookCacheReadiness(sourceId: String, bookUrl: String): BookCacheReadiness? = connect { db ->
    db.prepareStatement("""
        select state, cached_chapters, total_chapters, automatic, last_error,
               request_start_index, request_end_index, request_count
        from book_cache_status
        where source_id=? and book_url=?
    """.trimIndent()).use { query ->
        query.setString(1, sourceId)
        query.setString(2, bookUrl)
        query.executeQuery().use { rs ->
            if (!rs.next()) null
            else BookCacheReadiness(
                state = rs.getString(1),
                cachedChapters = rs.getInt(2),
                totalChapters = rs.getInt(3),
                automatic = rs.getInt(4) != 0,
                lastError = rs.getString(5),
                fullBook = rs.getObject(6) == null &&
                    rs.getObject(7) == null &&
                    rs.getObject(8) == null,
            )
        }
    }
}

/**
 * 批量导入书源。
 *
 * @param applyGroups **是否采用书源自带的 `bookSourceGroup`**：
 *   - `true`（仅**备份导入**用）：分组是手机端整理好的成果，随备份一起带进来；
 *   - `false`（**导入书源 JSON / 订阅更新**用的默认语义）：新书源沿用文件中的分组；
 *     已有书源保留当前分组，只有当前分组为空时才用文件分组补齐。
 *
 *   `applyGroups = false` 时还有一条**不可省的守卫**：upsert 的 `do update` 不覆盖非空
 *   `source_group`，否则一次普通的书源文件导入会把用户手工分好的组全部清空。
 */
