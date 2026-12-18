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


fun Database.listSources(query: String?): List<SourceSummary> = connect { db ->
    val sql = if (query.isNullOrBlank()) {
        "select id, name, source_url, source_group, enabled, is_js, updated_at, version, has_login, enabled_explore, has_explore, custom_order, book_source_type from source order by name collate nocase"
    } else {
        "select id, name, source_url, source_group, enabled, is_js, updated_at, version, has_login, enabled_explore, has_explore, custom_order, book_source_type from source where name like ? or source_url like ? order by name collate nocase"
    }
    db.prepareStatement(sql).use { statement ->
        if (!query.isNullOrBlank()) { statement.setString(1, "%$query%"); statement.setString(2, "%$query%") }
        statement.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        SourceSummary(
                            id = rs.getString(1),
                            name = rs.getString(2),
                            url = rs.getString(3),
                            group = rs.getString(4),
                            enabled = rs.getInt(5) == 1,
                            isJsSource = rs.getInt(6) == 1,
                            hasLogin = rs.getInt(9) == 1,
                            updatedAt = rs.getLong(7),
                            version = rs.getLong(8),
                            enabledExplore = rs.getInt(10) == 1,
                            hasExplore = rs.getInt(11) == 1,
                            customOrder = rs.getInt(12),
                            bookSourceType = rs.getInt(13),
                        )
                    )
                }
            }
        }
    }
}

/**
 * 书库搜索范围选择器的候选书源查询。
 *
 * 只筛选已启用书源，按名称、地址或分组匹配。这里刻意不加 limit：用户要求
 * 查询结果完整返回，前端通过关键词或分组缩小范围，而不是静默截断候选。
 */
fun Database.searchSourcePicker(query: String?, groups: List<String> = emptyList()): SourcePickerResponse = connect { db ->
    val conditions = mutableListOf("enabled = 1")
    val params = mutableListOf<String>()
    val keyword = query?.trim()?.takeIf { it.isNotEmpty() }
    if (keyword != null) {
        conditions += "(name like ? collate nocase or source_url like ? collate nocase or coalesce(source_group, '') like ? collate nocase)"
        val pattern = "%$keyword%"
        params += pattern
        params += pattern
        params += pattern
    }
    val groupNames = groups.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
    if (groupNames.isNotEmpty()) {
        val groupConditions = mutableListOf<String>()
        groupNames.forEach { group ->
            if (group == SourceGroupFilter.UNGROUPED) {
                groupConditions += "(source_group is null or trim(source_group) = '')"
            } else {
                groupConditions += "source_group = ? collate nocase"
                params += group
            }
        }
        conditions += "(${groupConditions.joinToString(" or ")})"
    }
    val sql = "select id, name, source_url, source_group, enabled, is_js, updated_at, version, has_login, enabled_explore, has_explore, custom_order, book_source_type from source where ${conditions.joinToString(" and ")} order by name collate nocase"
    val items = db.prepareStatement(sql).use { statement ->
        params.forEachIndexed { index, value -> statement.setString(index + 1, value) }
        statement.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        SourceSummary(
                            id = rs.getString(1),
                            name = rs.getString(2),
                            url = rs.getString(3),
                            group = rs.getString(4),
                            enabled = rs.getInt(5) == 1,
                            isJsSource = rs.getInt(6) == 1,
                            hasLogin = rs.getInt(9) == 1,
                            updatedAt = rs.getLong(7),
                            version = rs.getLong(8),
                            enabledExplore = rs.getInt(10) == 1,
                            hasExplore = rs.getInt(11) == 1,
                            customOrder = rs.getInt(12),
                            bookSourceType = rs.getInt(13),
                        )
                    )
                }
            }
        }
    }
    SourcePickerResponse(items = items, total = items.size)
}

fun Database.getSource(id: String): SourceRecord? = connect { db ->
    db.prepareStatement("select id, payload, version, updated_at, source_group, enabled from source where id = ?").use {
        it.setString(1, id)
        it.executeQuery().use { rs ->
            if (rs.next()) {
                val rawPayload = rs.getString(2)
                val sourceGroup = rs.getString(5)
                val enabled = rs.getInt(6) == 1
                val syncedPayload = SourceCodec.withEnabled(SourceCodec.withGroup(rawPayload, sourceGroup), enabled)
                SourceRecord(rs.getString(1), syncedPayload, rs.getLong(3), rs.getLong(4))
            } else null
        }
    }
}

/**
 * 书源分组概览：按 `source_group` 聚合，供「按分组搜书」的下拉与分组管理使用。
 *
 * - 只返回**真实分组**：`source_group` 为 null / 全空白的书源是「未分组」，
 *   它不是分组本身，由前端单独提供选项，这里不合成一行假数据。
 * - 同时给出总数与已启用数：搜索只会用到已启用的书源，两个数字都摆出来，
 *   用户看到「某分组 12 个源」时不会因为其中 5 个被停用而困惑。
 * - 分组名按 `trim()` 后聚合，避免导入数据里带尾空格的分组名被拆成两组。
 * - 聚合用 `collate nocase`：范围过滤（[listSearchSourceRecords]）本身就是大小写不敏感的，
 *   若这里区分大小写，列表会把 `News`/`news` 显示成两组、而点选任一组都会同时命中两者。
 */
fun Database.listSourceGroups(): List<SourceGroupSummary> = connect { db ->
    db.prepareStatement(
        """
        select trim(source_group) as group_name,
               count(*) as source_count,
               sum(case when enabled = 1 then 1 else 0 end) as enabled_count
        from source
        where source_group is not null and trim(source_group) <> ''
        group by trim(source_group) collate nocase
        order by group_name collate nocase
        """.trimIndent()
    ).use { statement ->
        statement.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(SourceGroupSummary(name = rs.getString(1), sourceCount = rs.getInt(2), enabledCount = rs.getInt(3)))
                }
            }
        }
    }
}

/**
 * 书源分组改名：把整个分组的书源一次性挂到新名字下。
 *
 * - 目标分组已存在时**等价于合并**（不做重名拦截）：书源分组不像书架分组那样是用户手建的实体，
 *   它只是书源上的一个字符串，合并是两个分组「同名」的必然结果，拦下来反而要用户先删空另一组。
 * - 名字大小写不敏感（`collate nocase`），与 [listSourceGroups] 的展示口径一致。
 * - 严禁使用系统保留字 [SourceGroupFilter.UNGROUPED] 作为目标分组名。
 *
 * @return 受影响的书源数（0 表示原分组不存在）。
 */
fun Database.renameSourceGroup(from: String, to: String): Int {
    val target = to.trim()
    require(!target.equals(SourceGroupFilter.UNGROUPED, ignoreCase = true)) {
        "不能使用系统保留字「$target」作为分组名称"
    }
    return write { db ->
        db.prepareStatement("update source set source_group = ?, updated_at = ? where source_group = ? collate nocase").use { stmt ->
            stmt.setString(1, target)
            stmt.setLong(2, System.currentTimeMillis())
            stmt.setString(3, from.trim())
            stmt.executeUpdate()
        }
    }
}

/**
 * 删除书源分组：**只解绑、不删书源**（书源退化为未分组）。
 *
 * 与书架分组删除语义对齐（见 [deleteBookGroup]）：分组消失绝不能让书源跟着消失，
 * 否则一次误点会静默丢掉整组书源。
 *
 * @return 受影响的书源数（0 表示分组不存在）。
 */
fun Database.clearSourceGroup(name: String): Int = write { db ->
    db.prepareStatement("update source set source_group = null, updated_at = ? where source_group = ? collate nocase").use { stmt ->
        stmt.setLong(1, System.currentTimeMillis())
        stmt.setString(2, name)
        stmt.executeUpdate()
    }
}

/**
 * 取出用于一次搜索的书源。
 *
 * @param sourceIds 只搜这些书源（null / 空表示不限）。
 * @param group     只搜这个书源分组；[SourceGroupFilter.UNGROUPED] 表示「未分组」。
 *                  空白表示不限。与 [sourceIds] 同时给出时按 AND 取交集。
 */
fun Database.listSearchSourceRecords(sourceIds: List<String>?, group: String? = null): List<SourceRecord> = connect { db ->
    val ids = sourceIds?.distinct()?.takeIf { it.isNotEmpty() }
    val conditions = mutableListOf("enabled = 1")
    val params = mutableListOf<String>()
    if (ids != null) {
        conditions += "id in (${ids.joinToString(",") { "?" }})"
        params += ids
    }
    val groupName = group?.trim()?.takeIf { it.isNotBlank() }
    if (groupName != null) {
        if (groupName == SourceGroupFilter.UNGROUPED) {
            conditions += "(source_group is null or trim(source_group) = '')"
        } else {
            conditions += "source_group = ? collate nocase"
            params += groupName
        }
    }
    val sql = "select id, payload, version, updated_at from source where ${conditions.joinToString(" and ")} order by name collate nocase"
    db.prepareStatement(sql).use { statement ->
        params.forEachIndexed { index, value -> statement.setString(index + 1, value) }
        statement.executeQuery().use { rs -> buildList { while (rs.next()) add(SourceRecord(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4))) } }
    }
}

/**
 * 解析新的搜索范围协议：分组与单个书源按并集搜索，结果按书源 id 去重。
 *
 * 旧版 [listSearchSourceRecords] 保留其「sourceIds 与 group 取交集」语义，供旧客户端
 * 与既有调用方继续使用；新 HTTP/WS 搜索统一调用本方法。按 500 个 id 分块查询，避免
 * SQLite 参数数量限制阻断大量单独书源的组合搜索。
 */
fun Database.listSearchSourceRecordsForScope(
    sourceIds: List<String>?,
    groups: List<String> = emptyList(),
    legacyGroup: String? = null,
): List<SourceRecord> = connect { db ->
    val ids = sourceIds?.filter { it.isNotBlank() }?.distinct().orEmpty()
    val groupNames = (groups + listOfNotNull(legacyGroup))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinctBy { it.lowercase() }
    val result = linkedMapOf<String, SourceRecord>()

    fun read(sql: String, params: List<String>) {
        db.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = rs.getString(1)
                    result.putIfAbsent(id, SourceRecord(id, rs.getString(2), rs.getLong(3), rs.getLong(4)))
                }
            }
        }
    }

    if (groupNames.isNotEmpty()) {
        val groupConditions = mutableListOf<String>()
        val params = mutableListOf<String>()
        groupNames.forEach { group ->
            if (group == SourceGroupFilter.UNGROUPED) {
                groupConditions += "(source_group is null or trim(source_group) = '')"
            } else {
                groupConditions += "source_group = ? collate nocase"
                params += group
            }
        }
        read(
            "select id, payload, version, updated_at from source where enabled = 1 and (${groupConditions.joinToString(" or ")}) order by name collate nocase",
            params,
        )
    }
    ids.chunked(500).forEach { chunk ->
        val placeholders = chunk.joinToString(",") { "?" }
        read(
            "select id, payload, version, updated_at from source where enabled = 1 and id in ($placeholders) order by name collate nocase",
            chunk,
        )
    }
    if (groupNames.isEmpty() && ids.isEmpty()) {
        read(
            "select id, payload, version, updated_at from source where enabled = 1 order by name collate nocase",
            emptyList(),
        )
    }
    result.values.toList()
}

fun Database.saveSource(parsed: ParsedSource, expectedVersion: Long?): SourceRecord = write { db ->
    db.autoCommit = false
    try {
        val current = db.prepareStatement("select version from source where id = ?").use { it.setString(1, parsed.id); it.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null } }
        if (expectedVersion != null && current != expectedVersion) throw VersionConflict()
        val version = (current ?: 0) + 1; val now = System.currentTimeMillis()
        db.prepareStatement("""insert into source(id,name,source_url,source_group,enabled,is_js,payload,version,updated_at,has_login,enabled_explore,has_explore,custom_order,book_source_type)
            values(?,?,?,?,?,?,?,?,?,?,?,?,?,?) on conflict(id) do update set name=excluded.name,source_url=excluded.source_url,source_group=excluded.source_group,enabled=excluded.enabled,is_js=excluded.is_js,payload=excluded.payload,version=excluded.version,updated_at=excluded.updated_at,has_login=excluded.has_login,enabled_explore=excluded.enabled_explore,has_explore=excluded.has_explore,custom_order=excluded.custom_order,book_source_type=excluded.book_source_type""").use {
            it.setString(1, parsed.id); it.setString(2, parsed.name); it.setString(3, parsed.url); it.setString(4, parsed.group); it.setInt(5, if (parsed.enabled) 1 else 0); it.setInt(6, if (parsed.isJs) 1 else 0); it.setString(7, parsed.json); it.setLong(8, version); it.setLong(9, now); it.setInt(10, if (parsed.hasLogin) 1 else 0)
            it.setInt(11, if (parsed.enabledExplore) 1 else 0); it.setInt(12, if (parsed.hasExplore) 1 else 0); it.setInt(13, parsed.customOrder); it.setInt(14, parsed.bookSourceType)
            it.executeUpdate()
        }
        db.prepareStatement("delete from source_explore_cache where source_id = ?").use { it.setString(1, parsed.id); it.executeUpdate() }
        db.commit()
        recordKindleChange(KindleChangeSignal.PLAN_CHANGED)
        SourceRecord(parsed.id, parsed.json, version, now)
    } catch (error: Throwable) { db.rollback(); throw error } finally { db.autoCommit = true }
}

fun Database.deleteSource(id: String): Boolean = writeTransaction { db ->
    db.prepareStatement("delete from source_explore_cache where source_id = ?").use { it.setString(1, id); it.executeUpdate() }
    db.prepareStatement("delete from source_explore_state where source_id = ?").use { it.setString(1, id); it.executeUpdate() }
    val deleted = db.prepareStatement("delete from source where id = ?").use { it.setString(1, id); it.executeUpdate() == 1 }
    if (deleted) {
        recordSourceKvInvalidation(SourceStateKind.BOOK, id)
        recordKindleChange(KindleChangeSignal.PLAN_CHANGED)
    }
    deleted
}

fun Database.batchUpdateSources(ids: List<String>, action: String, group: String? = null): Int {
    val distinctIds = ids.filter { it.isNotBlank() }.distinct()
    if (distinctIds.isEmpty()) return 0
    val now = System.currentTimeMillis()
    var affectedTotal = 0
    write { db ->
        db.autoCommit = false
        try {
            distinctIds.chunked(200).forEach { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                when (action) {
                    "enable" -> {
                        val sql = "update source set enabled = 1, updated_at = ? where id in ($placeholders)"
                        db.prepareStatement(sql).use { stmt ->
                            stmt.setLong(1, now)
                            chunk.forEachIndexed { i, id -> stmt.setString(i + 2, id) }
                            affectedTotal += stmt.executeUpdate()
                        }
                    }
                    "disable" -> {
                        val sql = "update source set enabled = 0, updated_at = ? where id in ($placeholders)"
                        db.prepareStatement(sql).use { stmt ->
                            stmt.setLong(1, now)
                            chunk.forEachIndexed { i, id -> stmt.setString(i + 2, id) }
                            affectedTotal += stmt.executeUpdate()
                        }
                    }
                    "set_group" -> {
                        val targetGroup = group?.trim()?.takeIf { it.isNotBlank() }
                        require(targetGroup == null || !targetGroup.equals(SourceGroupFilter.UNGROUPED, ignoreCase = true)) {
                            "不能使用系统保留字「$targetGroup」作为分组名称"
                        }
                        val sql = "update source set source_group = ?, updated_at = ? where id in ($placeholders)"
                        db.prepareStatement(sql).use { stmt ->
                            stmt.setString(1, targetGroup)
                            stmt.setLong(2, now)
                            chunk.forEachIndexed { i, id -> stmt.setString(i + 3, id) }
                            affectedTotal += stmt.executeUpdate()
                        }
                    }
                    "delete" -> {
                        val delSql = "delete from source where id in ($placeholders)"
                        db.prepareStatement(delSql).use { stmt ->
                            chunk.forEachIndexed { i, id -> stmt.setString(i + 1, id) }
                            affectedTotal += stmt.executeUpdate()
                        }
                        val delLoginSql = "delete from source_login_state where source_id in ($placeholders)"
                        db.prepareStatement(delLoginSql).use { stmt ->
                            chunk.forEachIndexed { i, id -> stmt.setString(i + 1, id) }
                            stmt.executeUpdate()
                        }
                        val delExploreCacheSql = "delete from source_explore_cache where source_id in ($placeholders)"
                        db.prepareStatement(delExploreCacheSql).use { stmt ->
                            chunk.forEachIndexed { i, id -> stmt.setString(i + 1, id) }
                            stmt.executeUpdate()
                        }
                        val delExploreStateSql = "delete from source_explore_state where source_id in ($placeholders)"
                        db.prepareStatement(delExploreStateSql).use { stmt ->
                            chunk.forEachIndexed { i, id -> stmt.setString(i + 1, id) }
                            stmt.executeUpdate()
                        }
                        chunk.forEach { id -> recordSourceKvInvalidation(SourceStateKind.BOOK, id) }
                    }
                    else -> throw IllegalArgumentException("不支持的批量操作: $action")
                }
            }
            db.commit()
            if (action == "delete" && affectedTotal > 0) {
                recordKindleChange(KindleChangeSignal.PLAN_CHANGED)
            }
        } catch (error: Throwable) {
            db.rollback()
            throw error
        } finally {
            db.autoCommit = true
        }
    }
    return affectedTotal
}

fun Database.importSources(rawSources: List<String>, applyGroups: Boolean = false): ImportResponse {
    val errors = mutableListOf<String>()
    val unique = linkedMapOf<String, ParsedSource>()
    rawSources.forEachIndexed { index, raw ->
        try {
            val parsed = SourceCodec.parse(raw, keepGroup = true)
            unique[parsed.id] = parsed
        } catch (error: IllegalArgumentException) {
            errors += "第 ${index + 1} 项：${error.message}"
        }
    }
    var imported = 0
    var updated = 0
    // 分组是书源自带的元数据，落库时与书源同批写入 `source_group`；
    // 这里顺手统计「本批带来了几个不同的分组」，供导入提示如实回报（未分组不计）。
    val sourceGroups = unique.values
        .mapNotNull { it.group?.trim()?.takeIf { name -> name.isNotBlank() } }
        .distinctBy { it.lowercase() }
        .size
    // 备份导入以备份为准（包括空分组）；普通导入只填补空分组，绝不覆盖用户已有分组。
    val groupOnConflict = if (applyGroups) {
        "source_group=excluded.source_group,"
    } else {
        "source_group=coalesce(nullif(trim(source_group), ''),excluded.source_group),"
    }
    write { db ->
        db.autoCommit = false
        try {
            db.prepareStatement("select version from source where id = ?").use { current ->
                db.prepareStatement(
                    "insert into source(id,name,source_url,source_group,enabled,is_js,payload,version,updated_at,has_login,enabled_explore,has_explore,custom_order,book_source_type) " +
                        "values(?,?,?,?,?,?,?,?,?,?,?,?,?,?) on conflict(id) do update set " +
                        "name=excluded.name,source_url=excluded.source_url,${groupOnConflict}enabled=excluded.enabled," +
                        "is_js=excluded.is_js,payload=excluded.payload,version=excluded.version," +
                        "updated_at=excluded.updated_at,has_login=excluded.has_login," +
                        "enabled_explore=excluded.enabled_explore,has_explore=excluded.has_explore," +
                        "custom_order=excluded.custom_order,book_source_type=excluded.book_source_type",
                ).use { save ->
                    unique.values.forEach { parsed ->
                        current.setString(1, parsed.id)
                        val version = current.executeQuery().use { result -> if (result.next()) result.getLong(1) else null }
                        if (version == null) imported++ else updated++
                        save.setString(1, parsed.id); save.setString(2, parsed.name); save.setString(3, parsed.url); save.setString(4, parsed.group)
                        save.setInt(5, if (parsed.enabled) 1 else 0); save.setInt(6, if (parsed.isJs) 1 else 0); save.setString(7, parsed.json)
                        save.setLong(8, (version ?: 0) + 1); save.setLong(9, System.currentTimeMillis()); save.setInt(10, if (parsed.hasLogin) 1 else 0)
                        save.setInt(11, if (parsed.enabledExplore) 1 else 0); save.setInt(12, if (parsed.hasExplore) 1 else 0)
                        save.setInt(13, parsed.customOrder); save.setInt(14, parsed.bookSourceType)
                        save.addBatch()
                    }
                    save.executeBatch()
                }
                db.prepareStatement("delete from source_explore_cache where source_id = ?").use { clearCache ->
                    unique.keys.forEach { id ->
                        clearCache.setString(1, id)
                        clearCache.addBatch()
                    }
                    clearCache.executeBatch()
                }
            }
            db.commit()
            if (imported > 0 || updated > 0) {
                recordKindleChange(KindleChangeSignal.PLAN_CHANGED)
            }
        } catch (error: Throwable) { db.rollback(); throw error } finally { db.autoCommit = true }
    }
    return ImportResponse(imported, updated, rawSources.size - unique.size, errors, sourceGroups)
}

/**
 * 备份导入：批量写入书架条目，并写入阅读进度（仅当备份时间不早于库中进度时覆盖，避免进度回退）。
 * 备份包只带章节序号与字符偏移，因此 [BackupShelfEntry.chapterIndex] 之外的定位信息不落库。
 */

fun Database.listSubscriptions(enabledOnly: Boolean = false): List<SourceSubscription> = connect { db ->        val sql = "select * from source_subscription" + (if (enabledOnly) " where enabled=1" else "") + " order by id"
    db.prepareStatement(sql).use { statement -> statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSubscription()) } } }
}

fun Database.saveSubscription(request: SubscriptionWriteRequest): SourceSubscription = write { db ->
    val now = System.currentTimeMillis()
    db.prepareStatement("""insert into source_subscription(url,enabled,created_at,updated_at) values(?,?,?,?)
        on conflict(url) do update set enabled=excluded.enabled,updated_at=excluded.updated_at""").use {
        it.setString(1, request.url); it.setInt(2, if (request.enabled) 1 else 0); it.setLong(3, now); it.setLong(4, now); it.executeUpdate()
    }
    db.prepareStatement("select * from source_subscription where url=?").use { it.setString(1, request.url); it.executeQuery().use { rs -> rs.next(); rs.toSubscription() } }
}

fun Database.getSubscription(id: Long): SourceSubscription? = connect { db -> db.prepareStatement("select * from source_subscription where id=?").use { it.setLong(1, id); it.executeQuery().use { rs -> if (rs.next()) rs.toSubscription() else null } } }
fun Database.deleteSubscription(id: Long): Boolean = write { db -> db.prepareStatement("delete from source_subscription where id=?").use { it.setLong(1, id); it.executeUpdate() == 1 } }
fun Database.recordSubscriptionSuccess(id: Long, response: ImportResponse, contentHash: String) = write { db ->
    val now = System.currentTimeMillis()
    db.prepareStatement("update source_subscription set last_success_at=?,last_attempt_at=?,last_error=null,last_imported=?,content_hash=?,updated_at=? where id=?").use {
        it.setLong(1, now); it.setLong(2, now); it.setInt(3, response.imported + response.updated); it.setString(4, contentHash); it.setLong(5, now); it.setLong(6, id); it.executeUpdate()
    }
}
fun Database.recordSubscriptionFailure(id: Long, message: String) = write { db ->
    val now = System.currentTimeMillis()
    db.prepareStatement("update source_subscription set last_attempt_at=?,last_error=?,updated_at=? where id=?").use { it.setLong(1, now); it.setString(2, message.take(500)); it.setLong(3, now); it.setLong(4, id); it.executeUpdate() }
}
fun Database.exportSources(ids: List<String>?): List<String> = connect { db ->
    val sql = if (ids.isNullOrEmpty()) {
        "select payload, source_group from source order by name collate nocase"
    } else {
        "select payload, source_group from source where id in (${ids.joinToString(",") { "?" }}) order by name collate nocase"
    }
    db.prepareStatement(sql).use { statement ->
        ids?.forEachIndexed { index, id -> statement.setString(index + 1, id) }
        statement.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(SourceCodec.withGroup(rs.getString(1), rs.getString(2)))
                }
            }
        }
    }
}

private fun loginStateTable(kind: SourceStateKind): Pair<String, String> = when (kind) {
    SourceStateKind.BOOK -> "source_login_state" to "source_id"
    SourceStateKind.RSS -> "rss_source_login_state" to "source_url"
}

fun Database.getSourceLoginState(sourceId: String, kind: SourceStateKind = SourceStateKind.BOOK): SourceLoginStateRecord? = connect { db ->
    val (table, col) = loginStateTable(kind)
    db.prepareStatement("select $col, login_info, login_header, source_variable, source_kv, cookie_jar, updated_at from $table where $col = ?").use { stmt ->
        stmt.setString(1, sourceId)
        stmt.executeQuery().use { rs ->
            if (rs.next()) {
                val loginInfo = rs.getString(2)?.takeIf { it.isNotBlank() }?.let { raw ->
                    runCatching { Json.decodeFromString<Map<String, String>>(raw) }.getOrDefault(emptyMap())
                } ?: emptyMap()
                val loginHeader = rs.getString(3)
                val sourceVariable = rs.getString(4)
                val sourceKv = rs.getString(5)?.takeIf { it.isNotBlank() }?.let { raw ->
                    runCatching { Json.decodeFromString<Map<String, String>>(raw) }.getOrDefault(emptyMap())
                } ?: emptyMap()
                val cookieJar = rs.getString(6)?.takeIf { it.isNotBlank() }?.let { raw ->
                    runCatching { Json.decodeFromString<Map<String, String>>(raw) }.getOrDefault(emptyMap())
                } ?: emptyMap()
                val updatedAt = rs.getLong(7)
                SourceLoginStateRecord(
                    sourceId = rs.getString(1),
                    loginInfo = loginInfo,
                    loginHeader = loginHeader,
                    sourceVariable = sourceVariable,
                    sourceKv = sourceKv,
                    cookieJar = cookieJar,
                    updatedAt = updatedAt,
                )
            } else null
        }
    }
}

fun Database.saveSourceLoginInfo(sourceId: String, loginInfo: Map<String, String>, kind: SourceStateKind = SourceStateKind.BOOK): Boolean = write { db ->
    val (table, col) = loginStateTable(kind)
    val now = System.currentTimeMillis()
    val infoJson = Json.encodeToString(loginInfo)
    db.prepareStatement("""
        insert into $table($col, login_info, updated_at) values(?, ?, ?)
        on conflict($col) do update set login_info=excluded.login_info, updated_at=excluded.updated_at
    """).use { stmt ->
        stmt.setString(1, sourceId)
        stmt.setString(2, infoJson)
        stmt.setLong(3, now)
        stmt.executeUpdate() > 0
    }
}

fun Database.saveSourceLoginHeader(sourceId: String, header: String?, syncCookie: Boolean = true, kind: SourceStateKind = SourceStateKind.BOOK): Boolean = writeTransaction { db ->
    val (table, col) = loginStateTable(kind)
    val now = System.currentTimeMillis()
    val saved = db.prepareStatement("""
        insert into $table($col, login_header, updated_at) values(?, ?, ?)
        on conflict($col) do update set login_header=excluded.login_header, updated_at=excluded.updated_at
    """).use { stmt ->
        stmt.setString(1, sourceId)
        stmt.setString(2, header)
        stmt.setLong(3, now)
        stmt.executeUpdate() > 0
    }
    if (syncCookie && header != null) {
        val cookie = runCatching { Json.decodeFromString<Map<String, String>>(header) }.getOrNull()
            ?.entries?.firstOrNull { it.key.equals("Cookie", ignoreCase = true) }?.value
        if (!cookie.isNullOrBlank()) {
            val attributes = setOf("path", "domain", "expires", "max-age", "httponly", "secure", "samesite", "partitioned")
            val values = parseCookieString(cookie).filterKeys { it.lowercase() !in attributes }
            if (values.isNotEmpty()) setSourceCookie(db, sourceId, sourceId, values, kind)
        }
    }
    saved
}

fun Database.removeSourceLoginHeader(sourceId: String, kind: SourceStateKind = SourceStateKind.BOOK): Boolean = writeTransaction { db ->
    val (table, col) = loginStateTable(kind)
    val now = System.currentTimeMillis()
    val removed = db.prepareStatement("""
        update $table set login_header = null, updated_at = ? where $col = ?
    """).use { stmt ->
        stmt.setLong(1, now)
        stmt.setString(2, sourceId)
        stmt.executeUpdate() > 0
    }
    if (removed) removeSourceCookie(db, sourceId, sourceId, kind)
    removed
}

fun Database.removeSourceLoginInfo(sourceId: String, kind: SourceStateKind = SourceStateKind.BOOK): Boolean = write { db ->
    val (table, col) = loginStateTable(kind)
    val now = System.currentTimeMillis()
    db.prepareStatement("""
        update $table set login_info = null, updated_at = ? where $col = ?
    """).use { stmt ->
        stmt.setLong(1, now)
        stmt.setString(2, sourceId)
        stmt.executeUpdate() > 0
    }
}

fun Database.saveSourceVariable(sourceId: String, variable: String?, kind: SourceStateKind = SourceStateKind.BOOK): Boolean = write { db ->
    val (table, col) = loginStateTable(kind)
    val now = System.currentTimeMillis()
    db.prepareStatement("""
        insert into $table($col, source_variable, updated_at) values(?, ?, ?)
        on conflict($col) do update set source_variable=excluded.source_variable, updated_at=excluded.updated_at
    """).use { stmt ->
        stmt.setString(1, sourceId)
        stmt.setString(2, variable)
        stmt.setLong(3, now)
        stmt.executeUpdate() > 0
    }
}

fun Database.getSourceVariable(sourceId: String, kind: SourceStateKind = SourceStateKind.BOOK): String? = connect { db ->
    val (table, col) = loginStateTable(kind)
    db.prepareStatement("select source_variable from $table where $col = ?").use { stmt ->
        stmt.setString(1, sourceId)
        stmt.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
    }
}

fun Database.saveSourceKv(
    sourceId: String,
    key: String,
    value: String?,
    kind: SourceStateKind = SourceStateKind.BOOK,
    expectedEpoch: Long? = null,
): Boolean = write { db ->
    if (expectedEpoch != null && sourceKvEpoch(sourceId, kind) != expectedEpoch) {
        return@write false
    }
    if (expectedEpoch != null) {
        val ownerCheckSql = if (kind == SourceStateKind.RSS) {
            "select 1 from rss_source where source_url = ?"
        } else {
            "select 1 from source where id = ?"
        }
        val exists = db.prepareStatement(ownerCheckSql).use { stmt ->
            stmt.setString(1, sourceId)
            stmt.executeQuery().next()
        }
        if (!exists) return@write false
    }
    val (table, col) = loginStateTable(kind)
    val now = System.currentTimeMillis()
    val currentKv = db.prepareStatement("select source_kv from $table where $col = ?").use { stmt ->
        stmt.setString(1, sourceId)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) mutableMapOf()
            else rs.getString(1)?.let { raw ->
                runCatching { Json.decodeFromString<Map<String, String>>(raw).toMutableMap() }.getOrElse { mutableMapOf() }
            } ?: mutableMapOf()
        }
    }
    if (value != null) {
        currentKv[key] = value
    } else {
        currentKv.remove(key)
    }
    val kvJson = Json.encodeToString(currentKv)
    db.prepareStatement("""
        insert into $table($col, source_kv, updated_at) values(?, ?, ?)
        on conflict($col) do update set source_kv=excluded.source_kv, updated_at=excluded.updated_at
    """).use { stmt ->
        stmt.setString(1, sourceId)
        stmt.setString(2, kvJson)
        stmt.setLong(3, now)
        stmt.executeUpdate() > 0
    }
}

fun Database.getSourceKv(sourceId: String, key: String, kind: SourceStateKind = SourceStateKind.BOOK): String? = connect { db ->
    val (table, col) = loginStateTable(kind)
    db.prepareStatement("select source_kv from $table where $col = ?").use { stmt ->
        stmt.setString(1, sourceId)
        stmt.executeQuery().use { rs ->
            if (rs.next()) {
                val kvJson = rs.getString(1) ?: return@use null
                runCatching { Json.decodeFromString<Map<String, String>>(kvJson)[key] }.getOrNull()
            } else null
        }
    }
}

fun Database.saveSourceCookieJar(sourceId: String, cookies: Map<String, String>, kind: SourceStateKind = SourceStateKind.BOOK): Boolean =
    write { db -> saveSourceCookieJar(db, sourceId, cookies, kind) }

private fun Database.saveSourceCookieJar(db: Connection, sourceId: String, cookies: Map<String, String>, kind: SourceStateKind = SourceStateKind.BOOK): Boolean {
    val (table, col) = loginStateTable(kind)
    val now = System.currentTimeMillis()
    val jarJson = Json.encodeToString(cookies)
    return db.prepareStatement("""
        insert into $table($col, cookie_jar, updated_at) values(?, ?, ?)
        on conflict($col) do update set cookie_jar=excluded.cookie_jar, updated_at=excluded.updated_at
    """).use { stmt ->
        stmt.setString(1, sourceId)
        stmt.setString(2, jarJson)
        stmt.setLong(3, now)
        stmt.executeUpdate() > 0
    }
}

fun Database.getSourceCookieJar(sourceId: String, kind: SourceStateKind = SourceStateKind.BOOK): Map<String, String> =
    connect { db -> getSourceCookieJar(db, sourceId, kind) }

private fun Database.getSourceCookieJar(db: Connection, sourceId: String, kind: SourceStateKind = SourceStateKind.BOOK): Map<String, String> {
    val (table, col) = loginStateTable(kind)
    return db.prepareStatement("select cookie_jar from $table where $col = ?").use { stmt ->
        stmt.setString(1, sourceId)
        stmt.executeQuery().use { rs ->
            if (rs.next()) {
                val jarJson = rs.getString(1) ?: return@use emptyMap()
                runCatching { Json.decodeFromString<Map<String, String>>(jarJson) }.getOrDefault(emptyMap())
            } else emptyMap()
        }
    }
}

fun Database.getSourceCookie(sourceId: String, url: String, kind: SourceStateKind = SourceStateKind.BOOK): String? {
    val jar = getSourceCookieJar(sourceId, kind)
    if (jar.isEmpty()) return null
    if (jar.containsKey(url)) return jar[url]
    val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
    // 精确域名优先，再逐级回退到父域（a.b.com -> b.com），与浏览器 Cookie 语义一致
    val ordered = mutableListOf<String>()
    jar[host]?.let { ordered += it }
    val parts = host.split('.')
    for (index in 1..parts.size - 2) {
        jar[parts.subList(index, parts.size).joinToString(".")]?.let { ordered += it }
    }
    if (ordered.isEmpty()) return null
    val merged = linkedMapOf<String, String>()
    ordered.reversed().forEach { merged.putAll(parseCookieString(it)) }
    return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }.ifBlank { null }
}

/**
 * 从 Set-Cookie 响应头中提取第一个 name=value 对。
 * 整行入库会把 Path / Expires / HttpOnly 等属性误当成 Cookie 一并发送。
 */
fun Database.extractCookiePair(setCookieHeader: String): String? {
    val first = setCookieHeader.substringBefore(';').trim()
    val separator = first.indexOf('=')
    if (separator <= 0) return null
    if (first.substring(0, separator).isBlank()) return null
    return first
}

fun Database.setSourceCookieFromSetCookie(sourceId: String, url: String, setCookieHeader: String, kind: SourceStateKind = SourceStateKind.BOOK): Boolean {
    val pair = extractCookiePair(setCookieHeader) ?: return false
    return setSourceCookie(sourceId, url, pair, kind)
}

fun Database.setSourceCookie(sourceId: String, url: String, cookie: String, kind: SourceStateKind = SourceStateKind.BOOK): Boolean {
    val values = parseCookieString(cookie)
    if (values.isEmpty()) return false
    return write { db -> setSourceCookie(db, sourceId, url, values, kind) }
}

private fun Database.setSourceCookie(db: Connection, sourceId: String, url: String, values: Map<String, String>, kind: SourceStateKind = SourceStateKind.BOOK): Boolean {
    val jar = getSourceCookieJar(db, sourceId, kind).toMutableMap()
    val host = sourceCookieHost(url)
    val existing = jar[host] ?: jar[url]
    val finalMap = if (!existing.isNullOrBlank()) {
        val map = parseCookieString(existing).toMutableMap()
        map.putAll(values)
        map
    } else {
        values
    }
    if (host != url) jar.remove(url)
    jar[host] = finalMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
    return saveSourceCookieJar(db, sourceId, jar, kind)
}

fun Database.removeSourceCookie(sourceId: String, url: String, kind: SourceStateKind = SourceStateKind.BOOK): Boolean =
    write { db -> removeSourceCookie(db, sourceId, url, kind) }

private fun Database.removeSourceCookie(db: Connection, sourceId: String, url: String, kind: SourceStateKind = SourceStateKind.BOOK): Boolean {
    val host = sourceCookieHost(url)
    val jar = getSourceCookieJar(db, sourceId, kind).filterKeys { key ->
        val domain = sourceCookieHost(key)
        domain != host && !domain.endsWith(".$host") && !host.endsWith(".$domain")
    }
    return saveSourceCookieJar(db, sourceId, jar, kind)
}

private fun Database.sourceCookieHost(url: String): String =
    runCatching { java.net.URI(url).host }.getOrNull()?.lowercase() ?: url

fun Database.clearSourceLoginState(sourceId: String, kind: SourceStateKind = SourceStateKind.BOOK): Boolean = write { db ->
    val (table, col) = loginStateTable(kind)
    val removed = db.prepareStatement("delete from $table where $col = ?").use { stmt ->
        stmt.setString(1, sourceId)
        stmt.executeUpdate() > 0
    }
    if (removed) recordSourceKvInvalidation(kind, sourceId)
    removed
}

fun Database.parseCookieString(cookieStr: String): Map<String, String> {
    val trimmed = cookieStr.trim()
    if (trimmed.isEmpty()) return emptyMap()

    // 1. JSON Array (e.g. Cookie-Editor / EditThisCookie export format)
    if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
        val fromArray = runCatching {
            val array = Json.parseToJsonElement(trimmed).jsonArray
            val map = linkedMapOf<String, String>()
            for (item in array) {
                val obj = item.jsonObject
                val name = (obj["name"] as? JsonPrimitive)?.contentOrNull
                val value = (obj["value"] as? JsonPrimitive)?.contentOrNull
                if (!name.isNullOrBlank() && value != null) {
                    map[name] = value
                }
            }
            map
        }.getOrNull()
        if (!fromArray.isNullOrEmpty()) return fromArray
    }

    // 2. JSON Object (e.g. {"Cookie": "..."} or {"token": "..."})
    if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
        val fromObj = runCatching {
            val obj = Json.parseToJsonElement(trimmed).jsonObject
            if (obj.containsKey("Cookie") || obj.containsKey("cookie")) {
                val c = (obj["Cookie"] ?: obj["cookie"])?.jsonPrimitive?.contentOrNull
                if (!c.isNullOrBlank()) return parseCookieString(c)
            }
            val map = linkedMapOf<String, String>()
            for ((k, v) in obj) {
                val value = (v as? JsonPrimitive)?.contentOrNull ?: v.toString()
                if (k.isNotBlank()) map[k] = value
            }
            map
        }.getOrNull()
        if (!fromObj.isNullOrEmpty()) return fromObj
    }

    // 3. Netscape format lines (tab separated)
    val lines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    if (lines.isNotEmpty() && lines.any { it.contains("\t") }) {
        val map = linkedMapOf<String, String>()
        for (line in lines) {
            val parts = line.split("\t")
            if (parts.size >= 7) {
                val name = parts[5].trim()
                val value = parts[6].trim()
                if (name.isNotEmpty()) map[name] = value
            }
        }
        if (map.isNotEmpty()) return map
    }

    // 4. Standard key=value; key2=value2 format
    val result = linkedMapOf<String, String>()
    trimmed.split(';').forEach { part ->
        val p = part.trim()
        val eq = p.indexOf('=')
        if (eq > 0) {
            val key = p.substring(0, eq).trim()
            val value = p.substring(eq + 1).trim()
            result[key] = value
        }
    }
    return result
}

// =========================================================================
// 发现（Explore）查询、置顶/开关、infoMap 持久化与分类缓存
// =========================================================================

/**
 * 列出支持发现的书源（对齐 Android `BookSourceDao.flowExplore()`）：
 * 只要求 `enabled_explore = 1` 且 `has_explore = 1`，**不要求**搜索总开关 `enabled = 1`；
 * 按 `custom_order asc, name collate nocase` 排序。
 */
fun Database.listExploreSources(query: String? = null, group: String? = null): List<SourceSummary> = connect { db ->
    val conditions = mutableListOf("enabled_explore = 1", "has_explore = 1")
    val params = mutableListOf<String>()
    val q = query?.trim()?.takeIf { it.isNotEmpty() }
    if (q != null) {
        conditions += "(name like ? collate nocase or source_url like ? collate nocase or coalesce(source_group, '') like ? collate nocase)"
        val pattern = "%$q%"
        params += pattern
        params += pattern
        params += pattern
    }
    val g = group?.trim()?.takeIf { it.isNotEmpty() }
    val wantUngrouped = g == SourceGroupFilter.UNGROUPED
    val groupFilterToken = g?.takeUnless { wantUngrouped }
    val sql = """
        select id, name, source_url, source_group, enabled, is_js, updated_at, version, has_login,
               enabled_explore, has_explore, custom_order, book_source_type
        from source
        where ${conditions.joinToString(" and ")}
        order by custom_order asc, name collate nocase
    """.trimIndent()
    db.prepareStatement(sql).use { stmt ->
        params.forEachIndexed { idx, value -> stmt.setString(idx + 1, value) }
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    val rawGroup = rs.getString(4)
                    if (wantUngrouped || groupFilterToken != null) {
                        val tokens = rawGroup?.split(',', '，', ';', '；')
                            ?.map { it.trim() }
                            ?.filter { it.isNotEmpty() }
                            .orEmpty()
                        if (wantUngrouped && tokens.isNotEmpty()) continue
                        if (groupFilterToken != null && tokens.none { it.equals(groupFilterToken, ignoreCase = true) }) continue
                    }
                    add(
                        SourceSummary(
                            id = rs.getString(1),
                            name = rs.getString(2),
                            url = rs.getString(3),
                            group = rawGroup,
                            enabled = rs.getInt(5) == 1,
                            isJsSource = rs.getInt(6) == 1,
                            hasLogin = rs.getInt(9) == 1,
                            updatedAt = rs.getLong(7),
                            version = rs.getLong(8),
                            enabledExplore = rs.getInt(10) == 1,
                            hasExplore = rs.getInt(11) == 1,
                            customOrder = rs.getInt(12),
                            bookSourceType = rs.getInt(13),
                        )
                    )
                }
            }
        }
    }
}

/**
 * 在同一事务内更新单个书源的发现开关（`enabledExplore`）和/或排序权重（`pinToTop` / `customOrder`），
 * 同步更新 `payload` 与索引列，不改动 `enabled`（搜索开关）。
 */
fun Database.updateSourceExploreSettings(
    id: String,
    enabledExplore: Boolean? = null,
    pinToTop: Boolean? = null,
    customOrder: Int? = null,
): SourceSummary? = writeTransaction { db ->
    val row = db.prepareStatement(
        """
        select name, source_url, source_group, enabled, is_js, payload, version, has_login,
               enabled_explore, has_explore, custom_order, book_source_type
        from source where id = ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setString(1, id)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) null else object {
                val name = rs.getString(1)
                val url = rs.getString(2)
                val group = rs.getString(3)
                val enabled = rs.getInt(4) == 1
                val isJs = rs.getInt(5) == 1
                val payload = rs.getString(6)
                val version = rs.getLong(7)
                val hasLogin = rs.getInt(8) == 1
                val enabledExplore = rs.getInt(9) == 1
                val hasExplore = rs.getInt(10) == 1
                val customOrder = rs.getInt(11)
                val bookSourceType = rs.getInt(12)
            }
        }
    } ?: return@writeTransaction null

    val targetOrder = when {
        pinToTop == true -> {
            val minOrder = db.createStatement().use { stmt ->
                stmt.executeQuery("select coalesce(min(custom_order), 0) from source").use { rs ->
                    if (rs.next()) rs.getInt(1) else 0
                }
            }
            minOrder - 1
        }
        customOrder != null -> customOrder
        else -> row.customOrder
    }
    val targetEnabledExplore = enabledExplore ?: row.enabledExplore
    val syncedPayload = SourceCodec.withExploreSettings(row.payload, targetEnabledExplore, targetOrder)
    val nextVersion = row.version + 1
    val now = System.currentTimeMillis()
    db.prepareStatement(
        "update source set payload = ?, enabled_explore = ?, custom_order = ?, version = ?, updated_at = ? where id = ?",
    ).use { stmt ->
        stmt.setString(1, syncedPayload)
        stmt.setInt(2, if (targetEnabledExplore) 1 else 0)
        stmt.setInt(3, targetOrder)
        stmt.setLong(4, nextVersion)
        stmt.setLong(5, now)
        stmt.setString(6, id)
        stmt.executeUpdate()
    }
    SourceSummary(
        id = id,
        name = row.name,
        url = row.url,
        group = row.group,
        enabled = row.enabled,
        isJsSource = row.isJs,
        hasLogin = row.hasLogin,
        updatedAt = now,
        version = nextVersion,
        enabledExplore = targetEnabledExplore,
        hasExplore = row.hasExplore,
        customOrder = targetOrder,
        bookSourceType = row.bookSourceType,
    )
}

fun Database.getExploreInfoMap(sourceId: String): MutableMap<String, String> = connect { db ->
    db.prepareStatement("select info_map from source_explore_state where source_id = ?").use { stmt ->
        stmt.setString(1, sourceId)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return@connect linkedMapOf()
            val raw = rs.getString(1) ?: return@connect linkedMapOf()
            runCatching {
                Json.decodeFromString<Map<String, String>>(raw).toMutableMap()
            }.getOrDefault(linkedMapOf())
        }
    }
}

fun Database.saveExploreInfoMap(sourceId: String, infoMap: Map<String, String>) = write { db ->
    val now = System.currentTimeMillis()
    val payload = Json.encodeToString(infoMap)
    db.prepareStatement(
        """
        insert into source_explore_state(source_id, info_map, updated_at) values(?, ?, ?)
        on conflict(source_id) do update set info_map = excluded.info_map, updated_at = excluded.updated_at
        """.trimIndent(),
    ).use { stmt ->
        stmt.setString(1, sourceId)
        stmt.setString(2, payload)
        stmt.setLong(3, now)
        stmt.executeUpdate()
    }
}

data class ExploreCacheEntry(val cacheKey: String, val kindsJson: String, val updatedAt: Long)

fun Database.getExploreCache(sourceId: String, cacheKey: String): ExploreCacheEntry? = connect { db ->
    db.prepareStatement("select cache_key, kinds_json, updated_at from source_explore_cache where source_id = ?").use { stmt ->
        stmt.setString(1, sourceId)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return@connect null
            val storedKey = rs.getString(1)
            if (storedKey != cacheKey) return@connect null
            ExploreCacheEntry(storedKey, rs.getString(2), rs.getLong(3))
        }
    }
}

fun Database.saveExploreCache(sourceId: String, cacheKey: String, kindsJson: String) = write { db ->
    val now = System.currentTimeMillis()
    db.prepareStatement(
        """
        insert into source_explore_cache(source_id, cache_key, kinds_json, updated_at) values(?, ?, ?, ?)
        on conflict(source_id) do update set cache_key = excluded.cache_key, kinds_json = excluded.kinds_json, updated_at = excluded.updated_at
        """.trimIndent(),
    ).use { stmt ->
        stmt.setString(1, sourceId)
        stmt.setString(2, cacheKey)
        stmt.setString(3, kindsJson)
        stmt.setLong(4, now)
        stmt.executeUpdate()
    }
}

fun Database.clearExploreCache(sourceId: String) = write { db ->
    db.prepareStatement("delete from source_explore_cache where source_id = ?").use { stmt ->
        stmt.setString(1, sourceId)
        stmt.executeUpdate()
    }
}

