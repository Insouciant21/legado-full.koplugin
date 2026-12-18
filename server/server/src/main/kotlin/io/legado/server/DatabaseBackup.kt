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


fun Database.importLibrary(entries: List<BackupShelfEntry>): LibraryImportResult {
    if (entries.isEmpty()) return LibraryImportResult(0, 0, 0)
    val now = System.currentTimeMillis()
    var imported = 0
    var updated = 0
    var progressApplied = 0
    write { db ->
        db.autoCommit = false
        try {
            db.prepareStatement("select 1 from book_shelf where source_id = ? and book_url = ?").use { existing ->
                db.prepareStatement("""
                    insert into book_shelf(source_id,book_url,name,author,toc_url,cover_url,cover_key,last_read_at,completed,alternate_sources,book_kind,variable,catalog_chapters,latest_chapter_title,latest_chapter_time,last_check_time,last_check_count,can_update,update_error)
                    values(?,?,?,?,?,?,null,?,?,null,?,?,?,?,?,?,?,?,?)
                    on conflict(source_id,book_url) do update set
                      name=excluded.name, author=excluded.author, toc_url=excluded.toc_url,
                      cover_url=coalesce(excluded.cover_url,book_shelf.cover_url),
                      last_read_at=excluded.last_read_at, completed=book_shelf.completed,
                      catalog_chapters=case when excluded.catalog_chapters > 0 then excluded.catalog_chapters else book_shelf.catalog_chapters end,
                      latest_chapter_title=coalesce(excluded.latest_chapter_title,book_shelf.latest_chapter_title),
                      latest_chapter_time=max(excluded.latest_chapter_time,book_shelf.latest_chapter_time),
                      last_check_time=max(excluded.last_check_time,book_shelf.last_check_time),
                      last_check_count=case when excluded.last_check_time >= book_shelf.last_check_time then excluded.last_check_count else book_shelf.last_check_count end,
                      can_update=excluded.can_update,
                      update_error=excluded.update_error,
                      book_kind=coalesce(excluded.book_kind,book_shelf.book_kind),
                      -- 书籍变量：备份里没有就**保留本机已有的**（用户可能刚在这台机器上改过音色）
                      variable=coalesce(excluded.variable,book_shelf.variable)
                """.trimIndent()).use { save ->
                    entries.forEach { entry ->
                        existing.setString(1, entry.sourceId); existing.setString(2, entry.bookUrl)
                        if (existing.executeQuery().use { it.next() }) updated++ else imported++
                        save.setString(1, entry.sourceId); save.setString(2, entry.bookUrl); save.setString(3, entry.name)
                        save.setString(4, entry.author); save.setString(5, entry.tocUrl); save.setString(6, entry.coverUrl)
                        save.setLong(7, if (entry.readAt > 0) entry.readAt else now)
                        save.setInt(8, if (entry.completed) 1 else 0)
                        save.setString(9, entry.bookKind)
                        save.setString(10, entry.variable?.takeIf { it.isNotBlank() })
                        save.setInt(11, entry.totalChapterNum.coerceAtLeast(0))
                        save.setString(12, entry.latestChapterTitle)
                        save.setLong(13, entry.latestChapterTime.coerceAtLeast(0))
                        save.setLong(14, entry.lastCheckTime.coerceAtLeast(0))
                        save.setInt(15, entry.lastCheckCount.coerceAtLeast(0))
                        save.setInt(16, if (entry.canUpdate) 1 else 0)
                        save.setInt(17, if (entry.updateError) 1 else 0)
                        save.addBatch()
                    }
                    save.executeBatch()
                }
            }
            val progressed = entries.filter { it.chapterIndex > 0 || it.chapterPos > 0 }
            if (progressed.isNotEmpty()) {
                // `position_ms` 只对**有声书**写：`durChapterPos` 对音频就是毫秒（同语义直传），
                // 而对文本/漫画它是字符偏移量，塞进这里毫无意义（AGENTS.md 明文禁止混用）。
                db.prepareStatement("""
                    insert into reading_progress(source_id,book_url,chapter_url,chapter_index,position_started,scroll_position,position_ms,updated_at)
                    values(?,?,?,?,?,0,?,?)
                    on conflict(source_id,book_url) do update set
                      chapter_url=excluded.chapter_url, chapter_index=excluded.chapter_index,
                      position_started=excluded.position_started,
                      position_ms=coalesce(excluded.position_ms, reading_progress.position_ms),
                      updated_at=excluded.updated_at
                    where excluded.updated_at >= reading_progress.updated_at
                """.trimIndent()).use { stmt ->
                    progressed.forEach { entry ->
                        stmt.setString(1, entry.sourceId); stmt.setString(2, entry.bookUrl); stmt.setString(3, "")
                        stmt.setInt(4, entry.chapterIndex)
                        stmt.setInt(5, if (entry.chapterPos > 0) 1 else 0)
                        if (entry.bookKind == "audio") stmt.setLong(6, entry.chapterPos.toLong())
                        else stmt.setNull(6, java.sql.Types.INTEGER)
                        stmt.setLong(7, if (entry.readAt > 0) entry.readAt else now)
                        stmt.addBatch()
                    }
                    progressApplied = stmt.executeBatch().sum()
                }
            }
            db.commit()
            if (imported > 0 || updated > 0) {
                recordKindleChange(KindleChangeSignal.PLAN_CHANGED)
                recordKindleChange(KindleChangeSignal.CACHE_STATE)
            }
        } catch (error: Throwable) { db.rollback(); throw error } finally { db.autoCommit = true }
    }
    return LibraryImportResult(imported, updated, progressApplied)
}

/**
 * 导入备份包里的**分组**，并把书架上已有的 `group_name` 对齐到这些分组。
 *
 * ## 为什么需要「对齐」这一步
 *
 * 备份里书籍的分组是**数字 id**（`bookshelf.json` 的 `group`），而本服务的
 * `book_group` 与 `book_shelf.group_name` 是**按名字**关联的
 * （见 [listBookGroups] 的 `s.group_name = g.name collate nocase`）。
 * 因此这里要做两件事：① 建出分组；② 把已导入书籍的 `group_name` 填上对应的名字。
 *
 * ## 设计取舍
 *
 * - **只导入「有书的分组」**：Legado 内置的智能分组（`groupId` 为负：在读/未读/已读/
 *   小说/漫画/全部/本地/音频…）是按条件动态筛选的虚拟分组，实测在真实备份里都是空的，
 *   导入后只会变成一堆点不动的空分组。调用方据此过滤。
 * - **不覆盖已有分组**：`insert ... on conflict(name) do update` 只更新排序，不动已有的书。
 * - **`group_name` 用 coalesce 语义**：只在本服务该书的 `group_name` 为空时才写入，
 *   避免一次备份导入把用户在服务端手工改过的分组冲掉。
 *
 * @param groups    要导入的分组（调用方已过滤掉空的内置分组）
 * @param shelf     已导入的书架条目（其 [BackupShelfEntry.groupName] 已由 groupId 解析好）
 * @return 新建的分组数与被赋予分组的书籍数
 */
fun Database.importBookGroups(
    groups: List<BackupGroupEntry>,
    shelf: List<BackupShelfEntry>,
): GroupImportResult = write { db ->
    db.autoCommit = false
    var created = 0
    var assigned = 0
    try {
        // ① 建分组（按名字去重；已存在则只更新排序）
        if (groups.isNotEmpty()) {
            db.prepareStatement(
                "insert into book_group(name, sort_order, created_at) values(?,?,?) " +
                    "on conflict(name) do update set sort_order=excluded.sort_order"
            ).use { stmt ->
                val now = System.currentTimeMillis()
                groups.distinctBy { it.groupName.lowercase() }.forEach { group ->
                    stmt.setString(1, group.groupName)
                    stmt.setInt(2, group.order)
                    stmt.setLong(3, now)
                    stmt.addBatch()
                }
                created = stmt.executeBatch().count { it > 0 }
            }
        }

        // ② 把书籍的 group_name 补上（只填空值，不动已存在的分组）
        val withGroup = shelf.filter { !it.groupName.isNullOrBlank() }
        if (withGroup.isNotEmpty()) {
            db.prepareStatement(
                "update book_shelf set group_name=? where source_id=? and book_url=? " +
                    "and (group_name is null or group_name='')"
            ).use { stmt ->
                withGroup.forEach { entry ->
                    stmt.setString(1, entry.groupName)
                    stmt.setString(2, entry.sourceId)
                    stmt.setString(3, entry.bookUrl)
                    stmt.addBatch()
                }
                assigned = stmt.executeBatch().sum()
            }
        }
        db.commit()
    } catch (error: Throwable) { db.rollback(); throw error } finally { db.autoCommit = true }
    GroupImportResult(created = created, assigned = assigned)
}

/**
 * 导入备份包里的**书签/阅读记录**（`bookmark.json`）。
 *
 * ## 只导入「书还在书架上」的书签
 *
 * 实测真实备份 47 条书签里，**29 条挂在被过滤掉的书上**（本地图书/音频）——
 * 那些书不在书架上，书签也就没有展示位置。调用方据此过滤后传入。
 *
 * ## 幂等
 *
 * `bookmark` 表上对 `(book_name, book_author, chapter_index, chapter_pos)` 建了唯一键，
 * 重复导入同一备份不会产生重复书签。
 *
 * @return 本次新增的书签数
 */
fun Database.importBookmarks(bookmarks: List<BackupBookmarkEntry>): Int {
    if (bookmarks.isEmpty()) return 0
    return write { db ->
        db.autoCommit = false
        var inserted = 0
        try {
            db.prepareStatement(
                """
                insert into bookmark(book_name,book_author,chapter_index,chapter_name,chapter_pos,book_text,content,created_at)
                values(?,?,?,?,?,?,?,?)
                on conflict(book_name,book_author,chapter_index,chapter_pos) do update set
                  chapter_name=excluded.chapter_name, book_text=excluded.book_text,
                  content=excluded.content, created_at=excluded.created_at
                """.trimIndent()
            ).use { stmt ->
                bookmarks.forEach { mark ->
                    stmt.setString(1, mark.bookName)
                    stmt.setString(2, mark.bookAuthor)
                    stmt.setInt(3, mark.chapterIndex)
                    stmt.setString(4, mark.chapterName)
                    stmt.setInt(5, mark.chapterPos)
                    stmt.setString(6, mark.bookText)
                    stmt.setString(7, mark.content)
                    stmt.setLong(8, if (mark.time > 0) mark.time else System.currentTimeMillis())
                    stmt.addBatch()
                }
                inserted = stmt.executeBatch().count { it > 0 }
            }
            db.commit()
        } catch (error: Throwable) { db.rollback(); throw error } finally { db.autoCommit = true }
        inserted
    }
}

/**
 * 某本书的书签数量。
 *
 * 用于验证导入幂等——**不能拿 upsert 的 `changes()` 判断"是否新增"**：
 * SQLite 在 `do update` 时同样报告 1 行受影响，只有查实际行数才准。
 */
fun Database.countBookmarks(bookName: String, bookAuthor: String?): Int = connect { db ->
    db.prepareStatement(
        "select count(*) from bookmark where book_name=? and coalesce(book_author,'')=coalesce(?,'')"
    ).use { stmt ->
        stmt.setString(1, bookName)
        stmt.setString(2, bookAuthor)
        stmt.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
    }
}

/** 全部书签（导出备份用）。按书籍、章节与位置排序，保证输出稳定。 */
fun Database.listAllBookmarks(): List<Bookmark> = connect { db ->
    db.prepareStatement(
        "select id,book_name,book_author,chapter_index,chapter_name,chapter_pos,book_text,content,created_at " +
            "from bookmark order by book_name asc, chapter_index asc, chapter_pos asc"
    ).use { stmt ->
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(
                    Bookmark(
                        id = rs.getLong(1),
                        bookName = rs.getString(2),
                        bookAuthor = rs.getString(3),
                        chapterIndex = rs.getInt(4),
                        chapterName = rs.getString(5),
                        chapterPos = rs.getInt(6),
                        bookText = rs.getString(7),
                        content = rs.getString(8),
                        createdAt = rs.getLong(9),
                    )
                )
            }
        }
    }
}

/** 某本书的全部书签，按章节与位置排序。 */
fun Database.listBookmarks(bookName: String, bookAuthor: String?): List<Bookmark> = connect { db ->
    db.prepareStatement(
        "select id,book_name,book_author,chapter_index,chapter_name,chapter_pos,book_text,content,created_at " +
            "from bookmark where book_name=? and coalesce(book_author,'')=coalesce(?,'') " +
            "order by chapter_index asc, chapter_pos asc"
    ).use { stmt ->
        stmt.setString(1, bookName)
        stmt.setString(2, bookAuthor)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(
                    Bookmark(
                        id = rs.getLong(1),
                        bookName = rs.getString(2),
                        bookAuthor = rs.getString(3),
                        chapterIndex = rs.getInt(4),
                        chapterName = rs.getString(5),
                        chapterPos = rs.getInt(6),
                        bookText = rs.getString(7),
                        content = rs.getString(8),
                        createdAt = rs.getLong(9),
                    )
                )
            }
        }
    }
}

