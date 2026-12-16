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


fun Database.jsCachePut(key: String, value: String, saveTimeSeconds: Int = 0) = write { db ->
    val deadline = if (saveTimeSeconds == 0) 0L else System.currentTimeMillis() + saveTimeSeconds * 1000L
    db.prepareStatement("insert into js_cache(key,value,deadline) values(?,?,?) on conflict(key) do update set value=excluded.value, deadline=excluded.deadline").use {
        it.setString(1, key); it.setString(2, value); it.setLong(3, deadline)
        it.executeUpdate()
    }
}

/** JS `cache.get` 持久化读取：过期返回 null（不返回旧值），deadline=0 永不过期。 */
fun Database.jsCacheGet(key: String): String? = connect { db ->
    db.prepareStatement("select value, deadline from js_cache where key=?").use {
        it.setString(1, key)
        it.executeQuery().use { rs ->
            if (!rs.next()) return@connect null
            val deadline = rs.getLong(2)
            if (deadline != 0L && deadline <= System.currentTimeMillis()) return@connect null
            rs.getString(1)
        }
    }
}

/**
 * 写入**原始 JSON 字符串**（不做解析）。
 *
 * 用于备份导入原样搬运手机端的 `variable`，也兼容已有脏数据。
 * 常规写入请走 [saveBookVariables]（它会做空表归一化）。
 */

private fun java.sql.ResultSet.toReplaceRule(): ReplaceRule = ReplaceRule(
    id = getString(1),
    name = getString(2),
    group = getString(3),
    pattern = getString(4),
    replacement = getString(5) ?: "",
    isRegex = getInt(6) != 0,
    scope = getString(7),
    excludeScope = getString(8),
    scopeTitle = getInt(9) != 0,
    scopeContent = getInt(10) != 0,
    isEnabled = getInt(11) != 0,
    order = getInt(12),
    timeoutMillisecond = getLong(13),
    createdAt = getLong(14),
    updatedAt = getLong(15),
)

fun Database.listReplaceRules(query: String? = null, group: String? = null, scope: String? = null): List<ReplaceRule> = connect { db ->
    val conditions = mutableListOf<String>()
    val params = mutableListOf<String>()
    if (!query.isNullOrBlank()) {
        conditions.add("(name like ? or pattern like ? or replacement like ?)")
        val q = "%${query.trim()}%"
        params.add(q); params.add(q); params.add(q)
    }
    if (!group.isNullOrBlank()) {
        conditions.add("group_name = ?")
        params.add(group.trim())
    }
    if (!scope.isNullOrBlank()) {
        conditions.add("scope like ?")
        params.add("%${scope.trim()}%")
    }
    val whereClause = if (conditions.isEmpty()) "" else "where " + conditions.joinToString(" and ")
    val sql = "select id, name, group_name, pattern, replacement, is_regex, scope, exclude_scope, scope_title, scope_content, is_enabled, sort_order, timeout_ms, created_at, updated_at from replace_rule $whereClause order by sort_order asc, created_at asc"
    db.prepareStatement(sql).use { stmt ->
        params.forEachIndexed { i, p -> stmt.setString(i + 1, p) }
        stmt.executeQuery().use { rs ->
            val list = mutableListOf<ReplaceRule>()
            while (rs.next()) {
                list.add(rs.toReplaceRule())
            }
            list
        }
    }
}

fun Database.getReplaceRule(id: String): ReplaceRule? = connect { db ->
    db.prepareStatement("select id, name, group_name, pattern, replacement, is_regex, scope, exclude_scope, scope_title, scope_content, is_enabled, sort_order, timeout_ms, created_at, updated_at from replace_rule where id = ?").use { stmt ->
        stmt.setString(1, id)
        stmt.executeQuery().use { rs -> if (rs.next()) rs.toReplaceRule() else null }
    }
}

fun Database.saveReplaceRule(rule: ReplaceRule): ReplaceRule = write { db ->
    val now = System.currentTimeMillis()
    val ruleId = rule.id.ifBlank { System.currentTimeMillis().toString() + "_" + java.util.UUID.randomUUID().toString().take(6) }
    val existing = db.prepareStatement("select created_at from replace_rule where id = ?").use { stmt ->
        stmt.setString(1, ruleId)
        stmt.executeQuery().use { if (it.next()) it.getLong(1) else null }
    }
    val createdAt = existing ?: (if (rule.createdAt > 0) rule.createdAt else now)
    db.prepareStatement("""
        insert into replace_rule(id, name, group_name, pattern, replacement, is_regex, scope, exclude_scope, scope_title, scope_content, is_enabled, sort_order, timeout_ms, created_at, updated_at)
        values(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        on conflict(id) do update set
          name = excluded.name,
          group_name = excluded.group_name,
          pattern = excluded.pattern,
          replacement = excluded.replacement,
          is_regex = excluded.is_regex,
          scope = excluded.scope,
          exclude_scope = excluded.exclude_scope,
          scope_title = excluded.scope_title,
          scope_content = excluded.scope_content,
          is_enabled = excluded.is_enabled,
          sort_order = excluded.sort_order,
          timeout_ms = excluded.timeout_ms,
          updated_at = excluded.updated_at
    """.trimIndent()).use { stmt ->
        stmt.setString(1, ruleId)
        stmt.setString(2, rule.name.ifBlank { rule.pattern })
        stmt.setString(3, rule.group)
        stmt.setString(4, rule.pattern)
        stmt.setString(5, rule.replacement)
        stmt.setInt(6, if (rule.isRegex) 1 else 0)
        stmt.setString(7, rule.scope)
        stmt.setString(8, rule.excludeScope)
        stmt.setInt(9, if (rule.scopeTitle) 1 else 0)
        stmt.setInt(10, if (rule.scopeContent) 1 else 0)
        stmt.setInt(11, if (rule.isEnabled) 1 else 0)
        stmt.setInt(12, rule.order)
        stmt.setLong(13, if (rule.timeoutMillisecond > 0) rule.timeoutMillisecond else 3000L)
        stmt.setLong(14, createdAt)
        stmt.setLong(15, now)
        stmt.executeUpdate()
    }
    rule.copy(id = ruleId, createdAt = createdAt, updatedAt = now)
}

fun Database.deleteReplaceRule(id: String): Boolean = write { db ->
    db.prepareStatement("delete from replace_rule where id = ?").use { stmt ->
        stmt.setString(1, id)
        stmt.executeUpdate() > 0
    }
}

fun Database.deleteReplaceRules(ids: List<String>): Int = write { db ->
    if (ids.isEmpty()) return@write 0
    val placeholders = ids.joinToString(",") { "?" }
    db.prepareStatement("delete from replace_rule where id in ($placeholders)").use { stmt ->
        ids.forEachIndexed { idx, id -> stmt.setString(idx + 1, id) }
        stmt.executeUpdate()
    }
}

fun Database.toggleReplaceRules(ids: List<String>, enabled: Boolean): Int = write { db ->
    if (ids.isEmpty()) return@write 0
    val placeholders = ids.joinToString(",") { "?" }
    val now = System.currentTimeMillis()
    db.prepareStatement("update replace_rule set is_enabled = ?, updated_at = ? where id in ($placeholders)").use { stmt ->
        stmt.setInt(1, if (enabled) 1 else 0)
        stmt.setLong(2, now)
        ids.forEachIndexed { idx, id -> stmt.setString(idx + 3, id) }
        stmt.executeUpdate()
    }
}

fun Database.batchSetReplaceRulesGroup(ids: List<String>, group: String?): Int = write { db ->
    if (ids.isEmpty()) return@write 0
    val placeholders = ids.joinToString(",") { "?" }
    val targetGroup = group?.trim()?.takeIf { it.isNotBlank() && !it.equals(SourceGroupFilter.UNGROUPED, ignoreCase = true) }
    val now = System.currentTimeMillis()
    db.prepareStatement("update replace_rule set group_name = ?, updated_at = ? where id in ($placeholders)").use { stmt ->
        stmt.setString(1, targetGroup)
        stmt.setLong(2, now)
        ids.forEachIndexed { idx, id -> stmt.setString(idx + 3, id) }
        stmt.executeUpdate()
    }
}

fun Database.listReplaceRuleGroups(): List<ReplaceRuleGroupSummary> = connect { db ->
    val sql = """
        select trim(group_name) as gname,
               count(*) as total,
               sum(case when is_enabled = 1 then 1 else 0 end) as enabled
        from replace_rule
        where group_name is not null and trim(group_name) != ''
        group by trim(group_name) collate nocase
        order by trim(group_name) collate nocase asc
    """.trimIndent()
    db.prepareStatement(sql).use { stmt ->
        stmt.executeQuery().use { rs ->
            val list = mutableListOf<ReplaceRuleGroupSummary>()
            while (rs.next()) {
                list.add(
                    ReplaceRuleGroupSummary(
                        name = rs.getString(1),
                        ruleCount = rs.getInt(2),
                        enabledCount = rs.getInt(3),
                    )
                )
            }
            list
        }
    }
}

fun Database.renameReplaceRuleGroup(from: String, to: String): Int {
    val target = to.trim()
    require(!target.equals(SourceGroupFilter.UNGROUPED, ignoreCase = true)) {
        "不能使用系统保留字「$target」作为分组名称"
    }
    return write { db ->
        db.prepareStatement("update replace_rule set group_name = ?, updated_at = ? where group_name = ? collate nocase").use { stmt ->
            stmt.setString(1, target)
            stmt.setLong(2, System.currentTimeMillis())
            stmt.setString(3, from.trim())
            stmt.executeUpdate()
        }
    }
}

fun Database.clearReplaceRuleGroup(name: String): Int = write { db ->
    db.prepareStatement("update replace_rule set group_name = null, updated_at = ? where group_name = ? collate nocase").use { stmt ->
        stmt.setLong(1, System.currentTimeMillis())
        stmt.setString(2, name.trim())
        stmt.executeUpdate()
    }
}

fun Database.getEnabledReplaceRules(): List<ReplaceRule> = connect { db ->
    db.prepareStatement("select id, name, group_name, pattern, replacement, is_regex, scope, exclude_scope, scope_title, scope_content, is_enabled, sort_order, timeout_ms, created_at, updated_at from replace_rule where is_enabled = 1 order by sort_order asc, created_at asc").use { stmt ->
        stmt.executeQuery().use { rs ->
            val list = mutableListOf<ReplaceRule>()
            while (rs.next()) list.add(rs.toReplaceRule())
            list
        }
    }
}

fun Database.getEnabledReplaceRulesForScope(bookName: String?, sourceUrl: String?, sourceName: String? = null): List<ReplaceRule> {
    val allEnabled = getEnabledReplaceRules()
    return allEnabled.filter { ContentProcessor.matchesScope(it, bookName, sourceUrl, sourceName) }
}

fun Database.importReplaceRules(rules: List<ReplaceRule>): ReplaceRuleImportResponse = write { db ->
    val now = System.currentTimeMillis()
    var imported = 0
    var updated = 0
    var skipped = 0

    for (rule in rules) {
        if (rule.pattern.isBlank()) {
            skipped++
            continue
        }
        val ruleId = rule.id.ifBlank { System.currentTimeMillis().toString() + "_" + java.util.UUID.randomUUID().toString().take(6) }
        val existing = db.prepareStatement("select 1 from replace_rule where id = ?").use { stmt ->
            stmt.setString(1, ruleId)
            stmt.executeQuery().use { it.next() }
        }
        db.prepareStatement("""
            insert into replace_rule(id, name, group_name, pattern, replacement, is_regex, scope, exclude_scope, scope_title, scope_content, is_enabled, sort_order, timeout_ms, created_at, updated_at)
            values(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            on conflict(id) do update set
              name = excluded.name,
              group_name = excluded.group_name,
              pattern = excluded.pattern,
              replacement = excluded.replacement,
              is_regex = excluded.is_regex,
              scope = excluded.scope,
              exclude_scope = excluded.exclude_scope,
              scope_title = excluded.scope_title,
              scope_content = excluded.scope_content,
              is_enabled = excluded.is_enabled,
              sort_order = excluded.sort_order,
              timeout_ms = excluded.timeout_ms,
              updated_at = excluded.updated_at
        """.trimIndent()).use { stmt ->
            stmt.setString(1, ruleId)
            stmt.setString(2, rule.name.ifBlank { rule.pattern })
            stmt.setString(3, rule.group)
            stmt.setString(4, rule.pattern)
            stmt.setString(5, rule.replacement)
            stmt.setInt(6, if (rule.isRegex) 1 else 0)
            stmt.setString(7, rule.scope)
            stmt.setString(8, rule.excludeScope)
            stmt.setInt(9, if (rule.scopeTitle) 1 else 0)
            stmt.setInt(10, if (rule.scopeContent) 1 else 0)
            stmt.setInt(11, if (rule.isEnabled) 1 else 0)
            stmt.setInt(12, rule.order)
            stmt.setLong(13, if (rule.timeoutMillisecond > 0) rule.timeoutMillisecond else 3000L)
            stmt.setLong(14, if (rule.createdAt > 0) rule.createdAt else now)
            stmt.setLong(15, now)
            stmt.executeUpdate()
        }
        if (existing) updated++ else imported++
    }
    ReplaceRuleImportResponse(imported, updated, skipped, rules.size)
}

fun Database.exportReplaceRules(ids: List<String>? = null): List<ReplaceRule> = connect { db ->
    val sql = if (ids.isNullOrEmpty()) {
        "select id, name, group_name, pattern, replacement, is_regex, scope, exclude_scope, scope_title, scope_content, is_enabled, sort_order, timeout_ms, created_at, updated_at from replace_rule order by sort_order asc, created_at asc"
    } else {
        val placeholders = ids.joinToString(",") { "?" }
        "select id, name, group_name, pattern, replacement, is_regex, scope, exclude_scope, scope_title, scope_content, is_enabled, sort_order, timeout_ms, created_at, updated_at from replace_rule where id in ($placeholders) order by sort_order asc, created_at asc"
    }
    db.prepareStatement(sql).use { stmt ->
        ids?.forEachIndexed { idx, id -> stmt.setString(idx + 1, id) }
        stmt.executeQuery().use { rs ->
            val list = mutableListOf<ReplaceRule>()
            while (rs.next()) list.add(rs.toReplaceRule())
            list
        }
    }
}

