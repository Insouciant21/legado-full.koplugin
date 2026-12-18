package io.legado.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.sql.Connection

private const val RSS_MAX_ARTICLES_PER_SOURCE = 1000
private const val RSS_MAX_IMAGE_CACHE_BYTES = 256L * 1024 * 1024

/** 分页写入与缓存辅助结构（服务端内部使用）。 */
data class RssArticleDraft(
    val origin: String,
    val link: String,
    val sort: String,
    val title: String,
    val order: Long,
    val pubDate: String? = null,
    val description: String? = null,
    val content: String? = null,
    val image: String? = null,
    val group: String = "默认分组",
    val variable: String? = null,
    val type: Int = 0,
)

data class RssStarImportEntry(
    val origin: String,
    val sort: String = "",
    val title: String,
    val starTime: Long = 0,
    val link: String,
    val pubDate: String? = null,
    val description: String? = null,
    val content: String? = null,
    val image: String? = null,
    val group: String = "默认分组",
    val variable: String? = null,
    val type: Int = 0,
    val durPos: Int = 0,
)

data class RssImageCacheEntry(
    val cacheKey: String,
    val sourceUrl: String,
    val imageUrl: String,
    val contentType: String,
    val filePath: String,
    val byteSize: Long,
    val etag: String?,
    val updatedAt: Long,
    val lastAccessedAt: Long,
)

fun Database.listRssSources(
    query: String? = null,
    group: String? = null,
    enabled: Boolean? = null,
): List<RssSourceSummary> = connect { db ->
    val all = db.createStatement().use { stmt ->
        stmt.executeQuery(
            """select id, source_url, source_name, source_icon, source_group, enabled, single_url,
                      source_type, article_style, has_login, has_search, custom_order, last_update_time,
                      version, updated_at, payload
               from rss_source
               order by custom_order asc, source_name collate nocase asc""",
        ).use { rs ->
            buildList {
                while (rs.next()) {
                    val payload = rs.getString(16)
                    val variableComment = RssSourceCodec.extractStringField(payload, "variableComment")
                    add(
                        RssSourceSummary(
                            id = rs.getString(1),
                            sourceUrl = rs.getString(2),
                            sourceName = rs.getString(3),
                            sourceIcon = rs.getString(4).orEmpty(),
                            group = rs.getString(5),
                            enabled = rs.getInt(6) == 1,
                            singleUrl = rs.getInt(7) == 1,
                            type = rs.getInt(8),
                            articleStyle = rs.getInt(9),
                            hasLogin = rs.getInt(10) == 1,
                            hasSearch = rs.getInt(11) == 1,
                            hasVariable = !variableComment.isNullOrBlank(),
                            variableComment = variableComment,
                            customOrder = rs.getInt(12),
                            lastUpdateTime = rs.getLong(13),
                            version = rs.getLong(14),
                            updatedAt = rs.getLong(15),
                        ),
                    )
                }
            }
        }
    }
    val needle = query?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    val groupFilter = group?.trim()?.takeIf { it.isNotEmpty() }
    all.filter { item ->
        if (enabled != null && item.enabled != enabled) return@filter false
        if (groupFilter != null) {
            val itemGroups = RssSourceCodec.splitGroups(item.group)
            if (groupFilter == SourceGroupFilter.UNGROUPED) {
                if (itemGroups.isNotEmpty()) return@filter false
            } else {
                if (itemGroups.none { it.equals(groupFilter, ignoreCase = true) }) return@filter false
            }
        }
        if (needle != null) {
            val hay = buildString {
                append(item.sourceName.lowercase())
                append('\n')
                append(item.sourceUrl.lowercase())
                append('\n')
                append(item.group?.lowercase().orEmpty())
            }
            if (!hay.contains(needle)) return@filter false
        }
        true
    }
}

fun Database.getRssSource(id: String): RssSourceDetail? = connect { db ->
    db.prepareStatement(
        """select id, source_url, source_name, source_icon, source_group, enabled, single_url,
                  source_type, article_style, has_login, has_search, custom_order, last_update_time,
                  payload, version, updated_at
           from rss_source where id = ?""",
    ).use { stmt ->
        stmt.setString(1, id)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return@use null
            RssSourceDetail(
                id = rs.getString(1),
                sourceUrl = rs.getString(2),
                sourceName = rs.getString(3),
                sourceIcon = rs.getString(4).orEmpty(),
                group = rs.getString(5),
                enabled = rs.getInt(6) == 1,
                singleUrl = rs.getInt(7) == 1,
                type = rs.getInt(8),
                articleStyle = rs.getInt(9),
                hasLogin = rs.getInt(10) == 1,
                hasSearch = rs.getInt(11) == 1,
                customOrder = rs.getInt(12),
                lastUpdateTime = rs.getLong(13),
                json = rs.getString(14),
                version = rs.getLong(15),
                updatedAt = rs.getLong(16),
            )
        }
    }
}

fun Database.findRssSourceIdByUrl(sourceUrl: String): String? = connect { db ->
    db.prepareStatement("select id from rss_source where source_url = ?").use { stmt ->
        stmt.setString(1, sourceUrl)
        stmt.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
    }
}

fun Database.saveRssSource(
    parsed: ParsedRssSource,
    expectedVersion: Long? = null,
    existingId: String? = null,
): RssSourceDetail = writeTransaction { db ->
    val now = System.currentTimeMillis()
    val targetRow = if (existingId != null) {
        db.prepareStatement("select id, source_url, version from rss_source where id = ?").use { st ->
            st.setString(1, existingId)
            st.executeQuery().use { rs -> if (rs.next()) Triple(rs.getString(1), rs.getString(2), rs.getLong(3)) else null }
        } ?: throw NoSuchElementException("订阅源不存在或已重命名，请刷新后重试")
    } else {
        db.prepareStatement("select id, source_url, version from rss_source where source_url = ?").use { st ->
            st.setString(1, parsed.sourceUrl)
            st.executeQuery().use { rs -> if (rs.next()) Triple(rs.getString(1), rs.getString(2), rs.getLong(3)) else null }
        }
    }

    if (expectedVersion != null && targetRow != null && targetRow.third != expectedVersion) {
        throw VersionConflict()
    }

    if (targetRow != null && existingId != null && targetRow.second != parsed.sourceUrl) {
        val oldOrigin = targetRow.second
        val conflict = db.prepareStatement("select 1 from rss_source where source_url = ?").use { st ->
            st.setString(1, parsed.sourceUrl)
            st.executeQuery().next()
        }
        require(!conflict) { "目标 sourceUrl 已存在订阅源" }

        // 迁移关联业务数据的 origin 与派生 ID，并使新旧 sourceUrl 的内存 KV 缓存失效
        migrateRssOrigin(db, oldOrigin, parsed.sourceUrl)
        recordSourceKvInvalidation(SourceStateKind.RSS, oldOrigin)
        recordSourceKvInvalidation(SourceStateKind.RSS, parsed.sourceUrl)
        db.prepareStatement("delete from rss_source where id = ?").use { st ->
            st.setString(1, targetRow.first)
            st.executeUpdate()
        }
    }

    val nextVersion = if (targetRow != null) targetRow.third + 1 else 1L
    db.prepareStatement(
        """insert into rss_source(
               id, source_url, source_name, source_group, source_icon, enabled, single_url,
               source_type, article_style, has_login, has_search, custom_order, last_update_time,
               payload, version, updated_at
           ) values(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
           on conflict(source_url) do update set
               source_name = excluded.source_name,
               source_group = excluded.source_group,
               source_icon = excluded.source_icon,
               enabled = excluded.enabled,
               single_url = excluded.single_url,
               source_type = excluded.source_type,
               article_style = excluded.article_style,
               has_login = excluded.has_login,
               has_search = excluded.has_search,
               custom_order = excluded.custom_order,
               last_update_time = excluded.last_update_time,
               payload = excluded.payload,
               version = ?,
               updated_at = excluded.updated_at""",
    ).use { stmt ->
        stmt.setString(1, parsed.id)
        stmt.setString(2, parsed.sourceUrl)
        stmt.setString(3, parsed.sourceName)
        stmt.setString(4, parsed.sourceGroup)
        stmt.setString(5, parsed.sourceIcon)
        stmt.setInt(6, if (parsed.enabled) 1 else 0)
        stmt.setInt(7, if (parsed.singleUrl) 1 else 0)
        stmt.setInt(8, parsed.sourceType)
        stmt.setInt(9, parsed.articleStyle)
        stmt.setInt(10, if (parsed.hasLogin) 1 else 0)
        stmt.setInt(11, if (parsed.hasSearch) 1 else 0)
        stmt.setInt(12, parsed.customOrder)
        stmt.setLong(13, parsed.lastUpdateTime)
        stmt.setString(14, parsed.json)
        stmt.setLong(15, nextVersion)
        stmt.setLong(16, now)
        stmt.setLong(17, nextVersion)
        stmt.executeUpdate()
    }
    db.prepareStatement("delete from rss_source_sort_cache where source_url = ?").use { st ->
        st.setString(1, parsed.sourceUrl)
        st.executeUpdate()
    }
    RssSourceDetail(
        id = parsed.id,
        sourceUrl = parsed.sourceUrl,
        sourceName = parsed.sourceName,
        sourceIcon = parsed.sourceIcon,
        group = parsed.sourceGroup,
        enabled = parsed.enabled,
        singleUrl = parsed.singleUrl,
        type = parsed.sourceType,
        articleStyle = parsed.articleStyle,
        hasLogin = parsed.hasLogin,
        hasSearch = parsed.hasSearch,
        customOrder = parsed.customOrder,
        lastUpdateTime = parsed.lastUpdateTime,
        json = parsed.json,
        version = nextVersion,
        updatedAt = now,
    )
}

private fun migrateRssOrigin(db: Connection, oldOrigin: String, newOrigin: String) {
    // 迁移文章缓存（重建 id 避免与唯一键冲突）
    val articles = db.prepareStatement(
        "select link, sort from rss_article where origin = ?",
    ).use { st ->
        st.setString(1, oldOrigin)
        st.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.getString(1) to rs.getString(2)) }
        }
    }
    for ((link, sort) in articles) {
        db.prepareStatement("update or ignore rss_article set origin = ?, id = ? where origin = ? and link = ? and sort = ?").use { st ->
            st.setString(1, newOrigin)
            st.setString(2, RssSourceCodec.stableArticleId(newOrigin, link, sort))
            st.setString(3, oldOrigin)
            st.setString(4, link)
            st.setString(5, sort)
            st.executeUpdate()
        }
    }
    val stars = db.prepareStatement("select link from rss_star where origin = ?").use { st ->
        st.setString(1, oldOrigin)
        st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
    }
    for (link in stars) {
        db.prepareStatement("update or ignore rss_star set origin = ?, id = ? where origin = ? and link = ?").use { st ->
            st.setString(1, newOrigin)
            st.setString(2, RssSourceCodec.stableStarId(newOrigin, link))
            st.setString(3, oldOrigin)
            st.setString(4, link)
            st.executeUpdate()
        }
    }
    db.prepareStatement("update rss_read_record set origin = ? where origin = ?").use { st ->
        st.setString(1, newOrigin)
        st.setString(2, oldOrigin)
        st.executeUpdate()
    }
    db.prepareStatement("update or ignore rss_source_login_state set source_url = ? where source_url = ?").use { st ->
        st.setString(1, newOrigin)
        st.setString(2, oldOrigin)
        st.executeUpdate()
    }
    db.prepareStatement("delete from rss_source_login_state where source_url = ?").use { st ->
        st.setString(1, oldOrigin)
        st.executeUpdate()
    }
    db.prepareStatement("delete from rss_source_sort_cache where source_url = ?").use { st ->
        st.setString(1, oldOrigin)
        st.executeUpdate()
    }
}

fun Database.patchRssSource(id: String, patch: RssSourcePatchRequest): RssSourceDetail? = writeTransaction { db ->
    val existing = db.prepareStatement(
        "select payload, version, source_group, enabled, article_style, custom_order, source_url from rss_source where id = ?",
    ).use { st ->
        st.setString(1, id)
        st.executeQuery().use { rs ->
            if (!rs.next()) return@writeTransaction null
            Triple(rs.getString(1), rs.getLong(2), Triple(rs.getString(3), rs.getInt(4) == 1, rs.getInt(5) to rs.getInt(6)))
        }
    }
    val rawPayload = existing.first
    val nextVersion = existing.second + 1
    val curGroup = existing.third.first
    val curEnabled = existing.third.second
    val (curStyle, curOrder) = existing.third.third

    val nextGroup = patch.group ?: curGroup
    val nextEnabled = patch.enabled ?: curEnabled
    val nextStyle = (patch.articleStyle ?: curStyle).coerceIn(0, 4)
    val nextOrder = patch.customOrder ?: curOrder
    val updatedPayload = RssSourceCodec.withMetadata(
        payload = rawPayload,
        group = nextGroup,
        updateGroup = patch.group != null,
        enabled = nextEnabled,
        articleStyle = nextStyle,
        customOrder = nextOrder,
    )
    val now = System.currentTimeMillis()
    db.prepareStatement(
        """update rss_source set source_group = ?, enabled = ?, article_style = ?, custom_order = ?,
                  payload = ?, version = ?, updated_at = ?
           where id = ?""",
    ).use { st ->
        st.setString(1, nextGroup?.trim()?.takeIf { it.isNotEmpty() })
        st.setInt(2, if (nextEnabled) 1 else 0)
        st.setInt(3, nextStyle)
        st.setInt(4, nextOrder)
        st.setString(5, updatedPayload)
        st.setLong(6, nextVersion)
        st.setLong(7, now)
        st.setString(8, id)
        st.executeUpdate()
    }
    db.prepareStatement(
        """select id, source_url, source_name, source_icon, source_group, enabled, single_url,
                  source_type, article_style, has_login, has_search, custom_order, last_update_time,
                  payload, version, updated_at
           from rss_source where id = ?""",
    ).use { st ->
        st.setString(1, id)
        st.executeQuery().use { rs ->
            if (!rs.next()) null else RssSourceDetail(
                id = rs.getString(1),
                sourceUrl = rs.getString(2),
                sourceName = rs.getString(3),
                sourceIcon = rs.getString(4).orEmpty(),
                group = rs.getString(5),
                enabled = rs.getInt(6) == 1,
                singleUrl = rs.getInt(7) == 1,
                type = rs.getInt(8),
                articleStyle = rs.getInt(9),
                hasLogin = rs.getInt(10) == 1,
                hasSearch = rs.getInt(11) == 1,
                customOrder = rs.getInt(12),
                lastUpdateTime = rs.getLong(13),
                json = rs.getString(14),
                version = rs.getLong(15),
                updatedAt = rs.getLong(16),
            )
        }
    }
}

/** 对齐 Android `SourceHelp.deleteRssSource`：删源、文章缓存、登录状态与分类缓存，但永久保留收藏与阅读历史。 */
fun Database.deleteRssSources(ids: List<String>): Int = writeTransaction { db ->
    if (ids.isEmpty()) return@writeTransaction 0
    val placeholders = ids.joinToString(",") { "?" }
    val origins = db.prepareStatement("select source_url from rss_source where id in ($placeholders)").use { st ->
        ids.forEachIndexed { idx, id -> st.setString(idx + 1, id) }
        st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
    }
    if (origins.isEmpty()) return@writeTransaction 0
    val originPlaceholders = origins.joinToString(",") { "?" }
    db.prepareStatement("delete from rss_article where origin in ($originPlaceholders)").use { st ->
        origins.forEachIndexed { idx, o -> st.setString(idx + 1, o) }
        st.executeUpdate()
    }
    db.prepareStatement("delete from rss_source_login_state where source_url in ($originPlaceholders)").use { st ->
        origins.forEachIndexed { idx, o -> st.setString(idx + 1, o) }
        st.executeUpdate()
    }
    db.prepareStatement("delete from rss_source_sort_cache where source_url in ($originPlaceholders)").use { st ->
        origins.forEachIndexed { idx, o -> st.setString(idx + 1, o) }
        st.executeUpdate()
    }
    val deletedCount = db.prepareStatement("delete from rss_source where id in ($placeholders)").use { st ->
        ids.forEachIndexed { idx, id -> st.setString(idx + 1, id) }
        st.executeUpdate()
    }
    origins.forEach { origin -> recordSourceKvInvalidation(SourceStateKind.RSS, origin) }
    deletedCount
}

fun Database.batchMutateRssSources(req: RssBatchSourcesRequest): RssBatchSourcesResponse {
    val ids = req.ids.distinct()
    if (ids.isEmpty()) return RssBatchSourcesResponse(0, emptyList())
    val action = req.action.trim().lowercase()
    if (action == "delete") {
        val deleted = deleteRssSources(ids)
        return RssBatchSourcesResponse(deleted, ids)
    }
    val affected = writeTransaction { db ->
        val minOrder = db.createStatement().use { st ->
            st.executeQuery("select coalesce(min(custom_order), 0) from rss_source").use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
        val maxOrder = db.createStatement().use { st ->
            st.executeQuery("select coalesce(max(custom_order), 0) from rss_source").use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
        val placeholders = ids.joinToString(",") { "?" }
        val rows = db.prepareStatement(
            "select id, source_url, source_group, enabled, custom_order, payload, version from rss_source where id in ($placeholders)",
        ).use { st ->
            ids.forEachIndexed { idx, id -> st.setString(idx + 1, id) }
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            Triple(
                                rs.getString(1) to rs.getString(2),
                                Triple(rs.getString(3), rs.getInt(4) == 1, rs.getInt(5)),
                                rs.getString(6) to rs.getLong(7),
                            ),
                        )
                    }
                }
            }
        }
        val now = System.currentTimeMillis()
        var count = 0
        rows.forEachIndexed { index, (idUrl, meta, payloadVer) ->
            val id = idUrl.first
            val (curGroup, curEnabled, curOrder) = meta
            val (payload, ver) = payloadVer
            var nextGroup = curGroup
            var updateGroup = false
            var nextEnabled = curEnabled
            var nextOrder = curOrder
            when (action) {
                "enable" -> nextEnabled = true
                "disable" -> nextEnabled = false
                "set_group" -> {
                    nextGroup = req.group?.trim()?.takeIf { it.isNotEmpty() }
                    updateGroup = true
                }
                "add_group" -> {
                    val add = req.group?.trim()?.takeIf { it.isNotEmpty() }
                    if (add != null) {
                        nextGroup = RssSourceCodec.joinGroups(RssSourceCodec.splitGroups(curGroup) + add)
                        updateGroup = true
                    }
                }
                "remove_group" -> {
                    val rem = req.group?.trim()?.takeIf { it.isNotEmpty() }
                    if (rem != null) {
                        nextGroup = RssSourceCodec.joinGroups(
                            RssSourceCodec.splitGroups(curGroup).filterNot { it.equals(rem, ignoreCase = true) },
                        )
                        updateGroup = true
                    }
                }
                "top" -> nextOrder = minOrder - (rows.size - index)
                "bottom" -> nextOrder = maxOrder + index + 1
                else -> throw IllegalArgumentException("不支持的批量操作: $action")
            }
            val nextPayload = RssSourceCodec.withMetadata(
                payload = payload,
                group = nextGroup,
                updateGroup = updateGroup,
                enabled = nextEnabled,
                customOrder = nextOrder,
            )
            db.prepareStatement(
                "update rss_source set source_group = ?, enabled = ?, custom_order = ?, payload = ?, version = ?, updated_at = ? where id = ?",
            ).use { up ->
                up.setString(1, nextGroup)
                up.setInt(2, if (nextEnabled) 1 else 0)
                up.setInt(3, nextOrder)
                up.setString(4, nextPayload)
                up.setLong(5, ver + 1)
                up.setLong(6, now)
                up.setString(7, id)
                count += up.executeUpdate()
            }
        }
        count
    }
    return RssBatchSourcesResponse(affected, ids)
}

fun Database.listRssSourceGroups(): List<SourceGroupSummary> = connect { db ->
    val counts = linkedMapOf<String, Int>()
    val enabledCounts = linkedMapOf<String, Int>()
    val displayNames = linkedMapOf<String, String>()
    var ungrouped = 0
    var ungroupedEnabled = 0
    db.createStatement().use { st ->
        st.executeQuery("select source_group, enabled from rss_source").use { rs ->
            while (rs.next()) {
                val isEnabled = rs.getInt(2) == 1
                val groups = RssSourceCodec.splitGroups(rs.getString(1))
                if (groups.isEmpty()) {
                    ungrouped++
                    if (isEnabled) ungroupedEnabled++
                } else {
                    groups.forEach { g ->
                        val key = g.lowercase()
                        displayNames.putIfAbsent(key, g)
                        counts[key] = (counts[key] ?: 0) + 1
                        if (isEnabled) enabledCounts[key] = (enabledCounts[key] ?: 0) + 1
                    }
                }
            }
        }
    }
    val items = counts.entries
        .map { (key, cnt) ->
            SourceGroupSummary(
                name = displayNames.getValue(key),
                sourceCount = cnt,
                enabledCount = enabledCounts[key] ?: 0,
            )
        }
        .sortedBy { it.name.lowercase() }
        .toMutableList()
    if (ungrouped > 0) {
        items += SourceGroupSummary(
            name = SourceGroupFilter.UNGROUPED,
            sourceCount = ungrouped,
            enabledCount = ungroupedEnabled,
        )
    }
    items
}

fun Database.renameRssSourceGroup(from: String, to: String): SourceGroupMutationResponse {
    val oldName = from.trim()
    val newName = to.trim()
    require(oldName.isNotEmpty() && newName.isNotEmpty()) { "分组名不能为空" }
    val affected = writeTransaction { db ->
        val rows = db.createStatement().use { st ->
            st.executeQuery("select id, source_group, payload, version from rss_source").use { rs ->
                buildList {
                    while (rs.next()) {
                        add(Pair(rs.getString(1) to rs.getString(2), rs.getString(3) to rs.getLong(4)))
                    }
                }
            }
        }
        val now = System.currentTimeMillis()
        var changed = 0
        for ((idGroup, payloadVer) in rows) {
            val groups = RssSourceCodec.splitGroups(idGroup.second)
            if (groups.none { it.equals(oldName, ignoreCase = true) }) continue
            val nextGroups = RssSourceCodec.joinGroups(
                groups.map { if (it.equals(oldName, ignoreCase = true)) newName else it },
            )
            val nextPayload = RssSourceCodec.withMetadata(payloadVer.first, group = nextGroups, updateGroup = true)
            db.prepareStatement("update rss_source set source_group = ?, payload = ?, version = ?, updated_at = ? where id = ?").use { up ->
                up.setString(1, nextGroups)
                up.setString(2, nextPayload)
                up.setLong(3, payloadVer.second + 1)
                up.setLong(4, now)
                up.setString(5, idGroup.first)
                changed += up.executeUpdate()
            }
        }
        changed
    }
    return SourceGroupMutationResponse(ok = true, affected = affected, message = "已重命名分组 $oldName -> $newName")
}

fun Database.deleteRssSourceGroup(groupName: String): SourceGroupMutationResponse {
    val target = groupName.trim()
    require(target.isNotEmpty()) { "分组名不能为空" }
    val affected = writeTransaction { db ->
        val rows = db.createStatement().use { st ->
            st.executeQuery("select id, source_group, payload, version from rss_source").use { rs ->
                buildList {
                    while (rs.next()) {
                        add(Pair(rs.getString(1) to rs.getString(2), rs.getString(3) to rs.getLong(4)))
                    }
                }
            }
        }
        val now = System.currentTimeMillis()
        var changed = 0
        for ((idGroup, payloadVer) in rows) {
            val groups = RssSourceCodec.splitGroups(idGroup.second)
            if (groups.none { it.equals(target, ignoreCase = true) }) continue
            val nextGroups = RssSourceCodec.joinGroups(groups.filterNot { it.equals(target, ignoreCase = true) })
            val nextPayload = RssSourceCodec.withMetadata(payloadVer.first, group = nextGroups, updateGroup = true)
            db.prepareStatement("update rss_source set source_group = ?, payload = ?, version = ?, updated_at = ? where id = ?").use { up ->
                up.setString(1, nextGroups)
                up.setString(2, nextPayload)
                up.setLong(3, payloadVer.second + 1)
                up.setLong(4, now)
                up.setString(5, idGroup.first)
                changed += up.executeUpdate()
            }
        }
        changed
    }
    return SourceGroupMutationResponse(ok = true, affected = affected, message = "已移除分组 $target")
}

fun Database.importRssSources(rawSources: List<String>, applyGroups: Boolean = true): ImportResponse {
    var imported = 0
    var updated = 0
    var skipped = 0
    val distinctGroups = linkedSetOf<String>()
    writeTransaction { db ->
        val existingByUrl = db.createStatement().use { st ->
            st.executeQuery("select source_url, version, source_group from rss_source").use { rs ->
                buildMap { while (rs.next()) put(rs.getString(1), rs.getLong(2) to rs.getString(3)) }
            }
        }.toMutableMap()
        val now = System.currentTimeMillis()
        for (raw in rawSources) {
            val parsed = runCatching { RssSourceCodec.parse(raw, keepGroup = true) }.getOrNull()
            if (parsed == null) {
                skipped++
                continue
            }
            val existing = existingByUrl[parsed.sourceUrl]
            val finalGroup = when {
                existing == null -> parsed.sourceGroup
                applyGroups -> parsed.sourceGroup
                else -> existing.second?.takeIf { it.isNotBlank() } ?: parsed.sourceGroup
            }
            val finalPayload = if (finalGroup != parsed.sourceGroup) {
                RssSourceCodec.withMetadata(parsed.json, group = finalGroup, updateGroup = true)
            } else {
                parsed.json
            }
            RssSourceCodec.splitGroups(finalGroup).forEach { distinctGroups.add(it.lowercase()) }
            val nextVer = (existing?.first ?: 0L) + 1L
            db.prepareStatement(
                """insert into rss_source(
                       id, source_url, source_name, source_group, source_icon, enabled, single_url,
                       source_type, article_style, has_login, has_search, custom_order, last_update_time,
                       payload, version, updated_at
                   ) values(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                   on conflict(source_url) do update set
                       source_name = excluded.source_name,
                       source_group = excluded.source_group,
                       source_icon = excluded.source_icon,
                       enabled = excluded.enabled,
                       single_url = excluded.single_url,
                       source_type = excluded.source_type,
                       article_style = excluded.article_style,
                       has_login = excluded.has_login,
                       has_search = excluded.has_search,
                       custom_order = excluded.custom_order,
                       last_update_time = excluded.last_update_time,
                       payload = excluded.payload,
                       version = ?,
                       updated_at = excluded.updated_at""",
            ).use { st ->
                st.setString(1, parsed.id)
                st.setString(2, parsed.sourceUrl)
                st.setString(3, parsed.sourceName)
                st.setString(4, finalGroup)
                st.setString(5, parsed.sourceIcon)
                st.setInt(6, if (parsed.enabled) 1 else 0)
                st.setInt(7, if (parsed.singleUrl) 1 else 0)
                st.setInt(8, parsed.sourceType)
                st.setInt(9, parsed.articleStyle)
                st.setInt(10, if (parsed.hasLogin) 1 else 0)
                st.setInt(11, if (parsed.hasSearch) 1 else 0)
                st.setInt(12, parsed.customOrder)
                st.setLong(13, parsed.lastUpdateTime)
                st.setString(14, finalPayload)
                st.setLong(15, nextVer)
                st.setLong(16, now)
                st.setLong(17, nextVer)
                st.executeUpdate()
            }
            db.prepareStatement("delete from rss_source_sort_cache where source_url = ?").use { st ->
                st.setString(1, parsed.sourceUrl)
                st.executeUpdate()
            }
            if (existing == null) imported++ else updated++
            existingByUrl[parsed.sourceUrl] = nextVer to finalGroup
        }
    }
    return ImportResponse(imported = imported, updated = updated, skipped = skipped, errors = emptyList(), sourceGroups = distinctGroups.size)
}

fun Database.exportRssSources(ids: List<String>? = null): List<String> = connect { db ->
    val sql = if (ids.isNullOrEmpty()) {
        "select payload, source_group from rss_source order by custom_order asc, source_name collate nocase asc"
    } else {
        val placeholders = ids.joinToString(",") { "?" }
        "select payload, source_group from rss_source where id in ($placeholders) order by custom_order asc, source_name collate nocase asc"
    }
    db.prepareStatement(sql).use { st ->
        ids?.forEachIndexed { idx, id -> st.setString(idx + 1, id) }
        st.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(RssSourceCodec.withMetadata(rs.getString(1), group = rs.getString(2), updateGroup = true))
                }
            }
        }
    }
}

// ------------------------------------------------------------------
// 分类缓存（rss_source_sort_cache）
// ------------------------------------------------------------------

fun Database.getRssSortCache(sourceUrl: String, cacheKey: String): String? = connect { db ->
    db.prepareStatement("select sorts_json from rss_source_sort_cache where source_url = ? and cache_key = ?").use { st ->
        st.setString(1, sourceUrl)
        st.setString(2, cacheKey)
        st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
    }
}

fun Database.saveRssSortCache(sourceUrl: String, cacheKey: String, sortsJson: String) = write { db ->
    db.prepareStatement(
        """insert into rss_source_sort_cache(source_url, cache_key, sorts_json, updated_at) values(?, ?, ?, ?)
           on conflict(source_url) do update set cache_key = excluded.cache_key, sorts_json = excluded.sorts_json, updated_at = excluded.updated_at""",
    ).use { st ->
        st.setString(1, sourceUrl)
        st.setString(2, cacheKey)
        st.setString(3, sortsJson)
        st.setLong(4, System.currentTimeMillis())
        st.executeUpdate()
    }
}

fun Database.clearRssSortCache(sourceUrl: String) = write { db ->
    db.prepareStatement("delete from rss_source_sort_cache where source_url = ?").use { st ->
        st.setString(1, sourceUrl)
        st.executeUpdate()
    }
}

// ------------------------------------------------------------------
// 文章列表缓存（rss_article + LEFT JOIN rss_read_record）
// ------------------------------------------------------------------

fun Database.listRssArticles(origin: String, sort: String, limit: Int = 200): List<RssArticleSummary> = connect { db ->
    db.prepareStatement(
        """select t1.id, t1.origin, t1.link, t1.sort, t1.title, t1.article_order, t1.pub_date,
                  t1.description, t1.image, t1.group_name,
                  case when t2.record is not null then 1 else 0 end as is_read,
                  t1.variable, t1.article_type, t1.dur_pos
           from rss_article t1
           left join rss_read_record t2 on t1.link = t2.record
           where t1.origin = ? and t1.sort = ?
           order by t1.article_order desc
           limit ?""",
    ).use { st ->
        st.setString(1, origin)
        st.setString(2, sort)
        st.setInt(3, limit.coerceIn(1, RSS_MAX_ARTICLES_PER_SOURCE))
        st.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        RssArticleSummary(
                            id = rs.getString(1),
                            origin = rs.getString(2),
                            link = rs.getString(3),
                            sort = rs.getString(4),
                            title = rs.getString(5),
                            order = rs.getLong(6),
                            pubDate = rs.getString(7),
                            description = rs.getString(8),
                            image = rs.getString(9),
                            group = rs.getString(10),
                            read = rs.getInt(11) == 1,
                            variable = rs.getString(12),
                            type = rs.getInt(13),
                            durPos = rs.getInt(14),
                        ),
                    )
                }
            }
        }
    }
}

fun Database.listRssArticlesByLinks(origin: String, sort: String, links: List<String>): List<RssArticleSummary> = connect { db ->
    if (links.isEmpty()) return@connect emptyList()
    val byLink = LinkedHashMap<String, RssArticleSummary>(links.size)
    links.distinct().chunked(200).forEach { chunk ->
        val placeholders = chunk.joinToString(",") { "?" }
        db.prepareStatement(
            """select t1.id, t1.origin, t1.link, t1.sort, t1.title, t1.article_order, t1.pub_date,
                      t1.description, t1.image, t1.group_name,
                      case when t2.record is not null then 1 else 0 end as is_read,
                      t1.variable, t1.article_type, t1.dur_pos
               from rss_article t1
               left join rss_read_record t2 on t1.link = t2.record
               where t1.origin = ? and t1.sort = ? and t1.link in ($placeholders)""",
        ).use { st ->
            st.setString(1, origin)
            st.setString(2, sort)
            chunk.forEachIndexed { idx, link -> st.setString(idx + 3, link) }
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    val item = RssArticleSummary(
                        id = rs.getString(1),
                        origin = rs.getString(2),
                        link = rs.getString(3),
                        sort = rs.getString(4),
                        title = rs.getString(5),
                        order = rs.getLong(6),
                        pubDate = rs.getString(7),
                        description = rs.getString(8),
                        image = rs.getString(9),
                        group = rs.getString(10),
                        read = rs.getInt(11) == 1,
                        variable = rs.getString(12),
                        type = rs.getInt(13),
                        durPos = rs.getInt(14),
                    )
                    byLink[item.link] = item
                }
            }
        }
    }
    links.mapNotNull { byLink[it] }
}

fun Database.getRssArticleRawBody(origin: String, articleId: String): Pair<String?, String?> = connect { db ->
    db.prepareStatement("select description, content from rss_article where origin = ? and id = ?").use { st ->
        st.setString(1, origin)
        st.setString(2, articleId)
        st.executeQuery().use { rs ->
            if (rs.next()) rs.getString(1) to rs.getString(2) else null to null
        }
    }
}

fun Database.getRssArticleById(origin: String, articleId: String): RssArticleSummary? = connect { db ->
    db.prepareStatement(
        """select t1.id, t1.origin, t1.link, t1.sort, t1.title, t1.article_order, t1.pub_date,
                  t1.description, t1.image, t1.group_name,
                  case when t2.record is not null then 1 else 0 end as is_read,
                  t1.variable, t1.article_type, t1.dur_pos
           from rss_article t1
           left join rss_read_record t2 on t1.link = t2.record
           where t1.origin = ? and t1.id = ?""",
    ).use { st ->
        st.setString(1, origin)
        st.setString(2, articleId)
        st.executeQuery().use { rs ->
            if (!rs.next()) return@use null
            RssArticleSummary(
                id = rs.getString(1),
                origin = rs.getString(2),
                link = rs.getString(3),
                sort = rs.getString(4),
                title = rs.getString(5),
                order = rs.getLong(6),
                pubDate = rs.getString(7),
                description = rs.getString(8),
                image = rs.getString(9),
                group = rs.getString(10),
                read = rs.getInt(11) == 1,
                variable = rs.getString(12),
                type = rs.getInt(13),
                durPos = rs.getInt(14),
            )
        }
    }
}

/**
 * 镜像 Android `RssArticlesViewModel` 第 1 页刷新语义：
 * - `REPLACE` 写入本批文章；
 * - 当 `clearOlderThanOrder != null`（`ruleNextPage` 非空）时删除 `article_order < minOrder` 的旧行；
 * - 同时做单源上限裁剪与 30 天闲置文章清理（仅清缓存表，绝不触碰 `rss_star` / `rss_read_record`）。
 */
fun Database.replaceRssArticlesFirstPage(
    origin: String,
    sort: String,
    articles: List<RssArticleDraft>,
    clearOld: Boolean,
) = writeTransaction { db ->
    val now = System.currentTimeMillis()
    for (item in articles) {
        insertOrReplaceArticle(db, item, now)
    }
    if (clearOld && articles.isNotEmpty()) {
        val minOrder = articles.last().order
        db.prepareStatement("delete from rss_article where origin = ? and sort = ? and article_order < ?").use { st ->
            st.setString(1, origin)
            st.setString(2, sort)
            st.setLong(3, minOrder)
            st.executeUpdate()
        }
    }
    trimRssArticlesForSource(db, origin, activePinnedMinOrder = null, now = now)
}

/**
 * 镜像 Android `RssArticlesViewModel.loadMore`：
 * 首尾两条均已存在于库中时判定无更多；否则按 `INSERT OR IGNORE` 追加。
 */
fun Database.appendRssArticlesPage(
    origin: String,
    sort: String,
    articles: List<RssArticleDraft>,
    activePinnedMinOrder: Long? = null,
): Pair<Boolean, Boolean> = writeTransaction { db ->
    if (articles.isEmpty()) return@writeTransaction false to false
    val firstExists = articleExists(db, origin, articles.first().link, sort)
    val lastExists = articleExists(db, origin, articles.last().link, sort)
    if (firstExists && lastExists) {
        return@writeTransaction false to false
    }
    val now = System.currentTimeMillis()
    for (item in articles) {
        db.prepareStatement(
            """insert or ignore into rss_article(
                   id, origin, link, sort, title, article_order, pub_date,
                   description, content, image, group_name, variable, article_type, dur_pos, updated_at
               ) values(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)""",
        ).use { st ->
            st.setString(1, RssSourceCodec.stableArticleId(item.origin, item.link, item.sort))
            st.setString(2, item.origin)
            st.setString(3, item.link)
            st.setString(4, item.sort)
            st.setString(5, item.title)
            st.setLong(6, item.order)
            st.setString(7, item.pubDate)
            st.setString(8, item.description)
            st.setString(9, item.content)
            st.setString(10, item.image)
            st.setString(11, item.group.ifBlank { "默认分组" })
            st.setString(12, item.variable)
            st.setInt(13, item.type)
            st.setLong(14, now)
            st.executeUpdate()
        }
    }
    val capped = trimRssArticlesForSource(db, origin, activePinnedMinOrder, now)
    true to capped
}

private fun insertOrReplaceArticle(db: Connection, item: RssArticleDraft, now: Long) {
    db.prepareStatement(
        """insert into rss_article(
               id, origin, link, sort, title, article_order, pub_date,
               description, content, image, group_name, variable, article_type, dur_pos, updated_at
           ) values(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)
           on conflict(origin, link, sort) do update set
               title = excluded.title,
               article_order = excluded.article_order,
               pub_date = excluded.pub_date,
               description = coalesce(excluded.description, rss_article.description),
               content = coalesce(excluded.content, rss_article.content),
               image = coalesce(excluded.image, rss_article.image),
               variable = coalesce(excluded.variable, rss_article.variable),
               article_type = excluded.article_type,
               updated_at = excluded.updated_at""",
    ).use { st ->
        st.setString(1, RssSourceCodec.stableArticleId(item.origin, item.link, item.sort))
        st.setString(2, item.origin)
        st.setString(3, item.link)
        st.setString(4, item.sort)
        st.setString(5, item.title)
        st.setLong(6, item.order)
        st.setString(7, item.pubDate)
        st.setString(8, item.description)
        st.setString(9, item.content)
        st.setString(10, item.image)
        st.setString(11, item.group.ifBlank { "默认分组" })
        st.setString(12, item.variable)
        st.setInt(13, item.type)
        st.setLong(14, now)
        st.executeUpdate()
    }
}

private fun articleExists(db: Connection, origin: String, link: String, sort: String): Boolean =
    db.prepareStatement("select 1 from rss_article where origin = ? and link = ? and sort = ?").use { st ->
        st.setString(1, origin)
        st.setString(2, link)
        st.setString(3, sort)
        st.executeQuery().next()
    }

private fun trimRssArticlesForSource(
    db: Connection,
    origin: String,
    activePinnedMinOrder: Long?,
    now: Long,
): Boolean {
    val idleCutoff = now - 30L * 24L * 3600L * 1000L
    db.prepareStatement("delete from rss_article where origin = ? and updated_at < ?").use { st ->
        st.setString(1, origin)
        st.setLong(2, idleCutoff)
        st.executeUpdate()
    }
    fun countTotal(): Int = db.prepareStatement("select count(*) from rss_article where origin = ?").use { st ->
        st.setString(1, origin)
        st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
    }

    var total = countTotal()
    if (total <= RSS_MAX_ARTICLES_PER_SOURCE) return false

    if (activePinnedMinOrder != null) {
        val excess = total - RSS_MAX_ARTICLES_PER_SOURCE
        db.prepareStatement(
            """delete from rss_article where rowid in (
                   select rowid from rss_article
                   where origin = ? and article_order < ?
                   order by updated_at asc, article_order asc
                   limit ?
               )""",
        ).use { st ->
            st.setString(1, origin)
            st.setLong(2, activePinnedMinOrder)
            st.setInt(3, excess)
            st.executeUpdate()
        }
        total = countTotal()
    }
    if (total > RSS_MAX_ARTICLES_PER_SOURCE) {
        val remainingExcess = total - RSS_MAX_ARTICLES_PER_SOURCE
        db.prepareStatement(
            """delete from rss_article where rowid in (
                   select rowid from rss_article
                   where origin = ?
                   order by updated_at asc, rowid asc
                   limit ?
               )""",
        ).use { st ->
            st.setString(1, origin)
            st.setInt(2, remainingExcess)
            st.executeUpdate()
        }
    }
    return true
}

fun Database.saveRssArticleContent(origin: String, link: String, sort: String, content: String) = writeTransaction { db ->
    db.prepareStatement("update rss_article set content = ?, updated_at = ? where origin = ? and link = ? and sort = ?").use { st ->
        st.setString(1, content)
        st.setLong(2, System.currentTimeMillis())
        st.setString(3, origin)
        st.setString(4, link)
        st.setString(5, sort)
        st.executeUpdate()
    }
    // 正文提取结果单独保存到 content 列，不覆盖摘要 description
    db.prepareStatement("update rss_star set content = ? where origin = ? and link = ?").use { st ->
        st.setString(1, content)
        st.setString(2, origin)
        st.setString(3, link)
        st.executeUpdate()
    }
}

// ------------------------------------------------------------------
// 阅读历史（rss_read_record：对齐 Android record 全局主键语义）
// ------------------------------------------------------------------

fun Database.upsertRssReadRecord(
    record: String,
    origin: String,
    sort: String,
    title: String?,
    image: String?,
    type: Int,
    durPos: Int = 0,
    pubDate: String? = null,
) = writeTransaction { db ->
    val now = System.currentTimeMillis()
    val id = RssSourceCodec.stableRecordId(record)
    db.prepareStatement(
        """insert into rss_read_record(id, record, title, read_time, read_flag, origin, sort, image, article_type, dur_pos, pub_date)
           values(?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?)
           on conflict(record) do update set
               title = coalesce(excluded.title, rss_read_record.title),
               read_time = excluded.read_time,
               read_flag = 1,
               origin = excluded.origin,
               sort = excluded.sort,
               image = coalesce(excluded.image, rss_read_record.image),
               article_type = excluded.article_type,
               dur_pos = excluded.dur_pos,
               pub_date = coalesce(excluded.pub_date, rss_read_record.pub_date)""",
    ).use { st ->
        st.setString(1, id)
        st.setString(2, record)
        st.setString(3, title)
        st.setLong(4, now)
        st.setString(5, origin)
        st.setString(6, sort)
        st.setString(7, image)
        st.setInt(8, type)
        st.setInt(9, durPos)
        st.setString(10, pubDate)
        st.executeUpdate()
    }
    db.prepareStatement("update rss_article set dur_pos = ? where origin = ? and link = ? and sort = ?").use { st ->
        st.setInt(1, durPos)
        st.setString(2, origin)
        st.setString(3, linkOrRecord(record))
        st.setString(4, sort)
        st.executeUpdate()
    }
    db.prepareStatement("update rss_star set dur_pos = ? where origin = ? and link = ?").use { st ->
        st.setInt(1, durPos)
        st.setString(2, origin)
        st.setString(3, record)
        st.executeUpdate()
    }
}

private fun linkOrRecord(record: String): String = record

fun Database.listRssReadHistory(sourceId: String? = null, limit: Int = 200): List<RssReadHistoryItem> = connect { db ->
    val originFilter = sourceId?.let { id ->
        db.prepareStatement("select source_url from rss_source where id = ?").use { st ->
            st.setString(1, id)
            st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        } ?: return@connect emptyList()
    }
    val sql = buildString {
        append(
            """select r.id, r.record, r.origin, s.id, s.source_name, r.sort, r.title,
                      r.read_time, r.image, r.article_type, r.dur_pos, r.pub_date
               from rss_read_record r
               left join rss_source s on s.source_url = r.origin""",
        )
        if (originFilter != null) append(" where r.origin = ?")
        append(" order by coalesce(r.read_time, 0) desc limit ?")
    }
    db.prepareStatement(sql).use { st ->
        var idx = 1
        if (originFilter != null) st.setString(idx++, originFilter)
        st.setInt(idx, limit.coerceIn(1, 500))
        st.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        RssReadHistoryItem(
                            id = rs.getString(1),
                            record = rs.getString(2),
                            origin = rs.getString(3),
                            sourceId = rs.getString(4),
                            sourceName = rs.getString(5),
                            sort = rs.getString(6).orEmpty(),
                            title = rs.getString(7) ?: rs.getString(2),
                            readTime = rs.getLong(8),
                            image = rs.getString(9),
                            type = rs.getInt(10),
                            durPos = rs.getInt(11),
                            pubDate = rs.getString(12),
                        ),
                    )
                }
            }
        }
    }
}

fun Database.deleteRssReadRecordById(id: String): Boolean = write { db ->
    db.prepareStatement("delete from rss_read_record where id = ?").use { st ->
        st.setString(1, id)
        st.executeUpdate() > 0
    }
}

fun Database.clearRssReadHistory(sourceId: String? = null): Int = writeTransaction { db ->
    if (sourceId.isNullOrBlank()) {
        db.createStatement().use { st -> st.executeUpdate("delete from rss_read_record") }
    } else {
        val origin = db.prepareStatement("select source_url from rss_source where id = ?").use { st ->
            st.setString(1, sourceId)
            st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        } ?: return@writeTransaction 0
        db.prepareStatement("delete from rss_read_record where origin = ?").use { st ->
            st.setString(1, origin)
            st.executeUpdate()
        }
    }
}

// ------------------------------------------------------------------
// 收藏夹（rss_star）
// ------------------------------------------------------------------

fun Database.getRssStarByOriginLink(origin: String, link: String): RssStarRecord? = connect { db ->
    db.prepareStatement(
        """select st.id, st.origin, src.id, src.source_name, st.link, st.sort, st.title, st.star_time,
                  st.pub_date, st.description, st.content, st.image, st.group_name, st.variable,
                  st.article_type, st.dur_pos
           from rss_star st
           left join rss_source src on src.source_url = st.origin
           where st.origin = ? and st.link = ?""",
    ).use { stmt ->
        stmt.setString(1, origin)
        stmt.setString(2, link)
        stmt.executeQuery().use { rs -> if (rs.next()) rs.toRssStarRecord() else null }
    }
}

fun Database.getRssStarById(starId: String): RssStarRecord? = connect { db ->
    db.prepareStatement(
        """select st.id, st.origin, src.id, src.source_name, st.link, st.sort, st.title, st.star_time,
                  st.pub_date, st.description, st.content, st.image, st.group_name, st.variable,
                  st.article_type, st.dur_pos
           from rss_star st
           left join rss_source src on src.source_url = st.origin
           where st.id = ?""",
    ).use { stmt ->
        stmt.setString(1, starId)
        stmt.executeQuery().use { rs -> if (rs.next()) rs.toRssStarRecord() else null }
    }
}

fun Database.listRssStars(group: String? = null, sourceId: String? = null, limit: Int = 500): List<RssStarRecord> = connect { db ->
    val originFilter = sourceId?.takeIf { it.isNotBlank() }?.let { id ->
        db.prepareStatement("select source_url from rss_source where id = ?").use { st ->
            st.setString(1, id)
            st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        } ?: return@connect emptyList()
    }
    val groupFilter = group?.trim()?.takeIf { it.isNotEmpty() }
    db.queryRssStars(groupFilter, originFilter, limit.coerceIn(1, 2000))
}

private fun Connection.queryRssStars(groupFilter: String?, originFilter: String?, limit: Int?): List<RssStarRecord> {
    val sql = buildString {
        append(
            """select st.id, st.origin, src.id, src.source_name, st.link, st.sort, st.title, st.star_time,
                      st.pub_date, st.description, st.content, st.image, st.group_name, st.variable,
                      st.article_type, st.dur_pos
               from rss_star st
               left join rss_source src on src.source_url = st.origin""",
        )
        val clauses = mutableListOf<String>()
        if (groupFilter != null) clauses += "st.group_name = ?"
        if (originFilter != null) clauses += "st.origin = ?"
        if (clauses.isNotEmpty()) append(" where ").append(clauses.joinToString(" and "))
        append(" order by st.star_time desc, st.id asc")
        if (limit != null) append(" limit ?")
    }
    return prepareStatement(sql).use { st ->
        var idx = 1
        if (groupFilter != null) st.setString(idx++, groupFilter)
        if (originFilter != null) st.setString(idx++, originFilter)
        if (limit != null) st.setInt(idx, limit)
        st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toRssStarRecord()) } }
    }
}

fun Database.listRssStarGroups(): List<SourceGroupSummary> = connect { db ->
    db.createStatement().use { st ->
        st.executeQuery("select group_name, count(*) from rss_star group by group_name order by group_name collate nocase asc").use { rs ->
            buildList {
                while (rs.next()) {
                    add(SourceGroupSummary(name = rs.getString(1) ?: "默认分组", sourceCount = rs.getInt(2), enabledCount = rs.getInt(2)))
                }
            }
        }
    }
}

fun Database.upsertRssStarFromArticle(
    origin: String,
    article: RssArticleSummary,
    title: String? = null,
    group: String? = null,
): RssStarRecord = writeTransaction { db ->
    val now = System.currentTimeMillis()
    val starId = RssSourceCodec.stableStarId(origin, article.link)
    val finalTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: article.title
    val finalGroup = group?.trim()?.takeIf { it.isNotEmpty() } ?: article.group.ifBlank { "默认分组" }
    val (storedDesc, storedContent) = db.prepareStatement(
        "select description, content from rss_article where origin = ? and id = ?",
    ).use { st ->
        st.setString(1, origin)
        st.setString(2, article.id)
        st.executeQuery().use { rs ->
            if (rs.next()) rs.getString(1) to rs.getString(2) else article.description to null
        }
    }
    db.prepareStatement(
        """insert into rss_star(
               id, origin, link, sort, title, star_time, pub_date, description,
               content, image, group_name, variable, article_type, dur_pos
           ) values(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
           on conflict(origin, link) do update set
               title = excluded.title,
               group_name = excluded.group_name,
               description = coalesce(excluded.description, rss_star.description),
               content = coalesce(excluded.content, rss_star.content),
               image = coalesce(excluded.image, rss_star.image),
               variable = coalesce(excluded.variable, rss_star.variable),
               star_time = excluded.star_time""",
    ).use { st ->
        st.setString(1, starId)
        st.setString(2, origin)
        st.setString(3, article.link)
        st.setString(4, article.sort)
        st.setString(5, finalTitle)
        st.setLong(6, now)
        st.setString(7, article.pubDate)
        st.setString(8, storedDesc)
        st.setString(9, storedContent)
        st.setString(10, article.image)
        st.setString(11, finalGroup)
        st.setString(12, article.variable)
        st.setInt(13, article.type)
        st.setInt(14, article.durPos)
        st.executeUpdate()
    }
    db.prepareStatement(
        """select st.id, st.origin, src.id, src.source_name, st.link, st.sort, st.title, st.star_time,
                  st.pub_date, st.description, st.content, st.image, st.group_name, st.variable,
                  st.article_type, st.dur_pos
           from rss_star st
           left join rss_source src on src.source_url = st.origin
           where st.id = ?""",
    ).use { st ->
        st.setString(1, starId)
        st.executeQuery().use { rs ->
            rs.next()
            rs.toRssStarRecord()
        }
    }
}

fun Database.updateRssStar(starId: String, title: String?, group: String?): RssStarRecord? = writeTransaction { db ->
    val existing = db.prepareStatement("select title, group_name from rss_star where id = ?").use { st ->
        st.setString(1, starId)
        st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) to rs.getString(2) else null }
    } ?: return@writeTransaction null
    val nextTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: existing.first
    val nextGroup = group?.trim()?.takeIf { it.isNotEmpty() } ?: existing.second
    db.prepareStatement("update rss_star set title = ?, group_name = ? where id = ?").use { st ->
        st.setString(1, nextTitle)
        st.setString(2, nextGroup)
        st.setString(3, starId)
        st.executeUpdate()
    }
    db.prepareStatement(
        """select st.id, st.origin, src.id, src.source_name, st.link, st.sort, st.title, st.star_time,
                  st.pub_date, st.description, st.content, st.image, st.group_name, st.variable,
                  st.article_type, st.dur_pos
           from rss_star st
           left join rss_source src on src.source_url = st.origin
           where st.id = ?""",
    ).use { st ->
        st.setString(1, starId)
        st.executeQuery().use { rs -> if (rs.next()) rs.toRssStarRecord() else null }
    }
}

fun Database.deleteRssStarById(starId: String): Boolean = write { db ->
    db.prepareStatement("delete from rss_star where id = ?").use { st ->
        st.setString(1, starId)
        st.executeUpdate() > 0
    }
}

fun Database.renameRssStarGroup(from: String, to: String): Int = write { db ->
    val next = to.trim().ifEmpty { "默认分组" }
    db.prepareStatement("update rss_star set group_name = ? where group_name = ?").use { st ->
        st.setString(1, next)
        st.setString(2, from.trim())
        st.executeUpdate()
    }
}

fun Database.deleteRssStarsByGroup(group: String): Int = write { db ->
    db.prepareStatement("delete from rss_star where group_name = ?").use { st ->
        st.setString(1, group)
        st.executeUpdate()
    }
}

fun Database.clearRssStars(): Int = write { db ->
    db.createStatement().use { st -> st.executeUpdate("delete from rss_star") }
}

fun Database.importRssStars(entries: List<RssStarImportEntry>): Int {
    if (entries.isEmpty()) return 0
    return writeTransaction { db ->
        var count = 0
        for (item in entries) {
            if (item.origin.isBlank() || item.link.isBlank()) continue
            val id = RssSourceCodec.stableStarId(item.origin, item.link)
            db.prepareStatement(
                """insert into rss_star(
                       id, origin, link, sort, title, star_time, pub_date, description,
                       content, image, group_name, variable, article_type, dur_pos
                   ) values(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                   on conflict(origin, link) do update set
                       sort = excluded.sort,
                       title = excluded.title,
                       star_time = excluded.star_time,
                       pub_date = coalesce(excluded.pub_date, rss_star.pub_date),
                       description = coalesce(excluded.description, rss_star.description),
                       content = coalesce(excluded.content, rss_star.content),
                       image = coalesce(excluded.image, rss_star.image),
                       group_name = excluded.group_name,
                       variable = coalesce(excluded.variable, rss_star.variable),
                       article_type = excluded.article_type,
                       dur_pos = excluded.dur_pos""",
            ).use { st ->
                st.setString(1, id)
                st.setString(2, item.origin)
                st.setString(3, item.link)
                st.setString(4, item.sort)
                st.setString(5, item.title.ifBlank { item.link })
                st.setLong(6, item.starTime)
                st.setString(7, item.pubDate)
                st.setString(8, item.description)
                st.setString(9, item.content)
                st.setString(10, item.image)
                st.setString(11, item.group.ifBlank { "默认分组" })
                st.setString(12, item.variable)
                st.setInt(13, item.type)
                st.setInt(14, item.durPos)
                count += st.executeUpdate()
            }
        }
        count
    }
}

fun Database.exportRssStars(): List<RssStarRecord> = connect { db ->
    db.queryRssStars(groupFilter = null, originFilter = null, limit = null)
}

// ------------------------------------------------------------------
// RSS 图片缓存元数据（rss_image_cache）
// ------------------------------------------------------------------

fun Database.getRssImageCache(cacheKey: String): RssImageCacheEntry? = connect { db ->
    db.prepareStatement(
        "select cache_key, source_url, image_url, content_type, file_path, byte_size, etag, updated_at, last_accessed_at from rss_image_cache where cache_key = ?",
    ).use { st ->
        st.setString(1, cacheKey)
        st.executeQuery().use { rs ->
            if (!rs.next()) return@use null
            RssImageCacheEntry(
                cacheKey = rs.getString(1),
                sourceUrl = rs.getString(2),
                imageUrl = rs.getString(3),
                contentType = rs.getString(4),
                filePath = rs.getString(5),
                byteSize = rs.getLong(6),
                etag = rs.getString(7),
                updatedAt = rs.getLong(8),
                lastAccessedAt = rs.getLong(9),
            )
        }
    }
}

fun Database.touchRssImageCache(cacheKey: String) = write { db ->
    db.prepareStatement("update rss_image_cache set last_accessed_at = ? where cache_key = ?").use { st ->
        st.setLong(1, System.currentTimeMillis())
        st.setString(2, cacheKey)
        st.executeUpdate()
    }
}

fun Database.putRssImageCache(entry: RssImageCacheEntry): List<String> = writeTransaction { db ->
    db.prepareStatement(
        """insert into rss_image_cache(cache_key, source_url, image_url, content_type, file_path, byte_size, etag, updated_at, last_accessed_at)
           values(?, ?, ?, ?, ?, ?, ?, ?, ?)
           on conflict(cache_key) do update set
               content_type = excluded.content_type,
               file_path = excluded.file_path,
               byte_size = excluded.byte_size,
               etag = excluded.etag,
               updated_at = excluded.updated_at,
               last_accessed_at = excluded.last_accessed_at""",
    ).use { st ->
        st.setString(1, entry.cacheKey)
        st.setString(2, entry.sourceUrl)
        st.setString(3, entry.imageUrl)
        st.setString(4, entry.contentType)
        st.setString(5, entry.filePath)
        st.setLong(6, entry.byteSize)
        st.setString(7, entry.etag)
        st.setLong(8, entry.updatedAt)
        st.setLong(9, entry.lastAccessedAt)
        st.executeUpdate()
    }
    val totalBytes = db.createStatement().use { st ->
        st.executeQuery("select coalesce(sum(byte_size), 0) from rss_image_cache").use { rs -> if (rs.next()) rs.getLong(1) else 0L }
    }
    if (totalBytes <= RSS_MAX_IMAGE_CACHE_BYTES) return@writeTransaction emptyList()
    val toEvict = mutableListOf<Pair<String, String>>()
    var reclaimed = 0L
    val excess = totalBytes - (RSS_MAX_IMAGE_CACHE_BYTES * 8 / 10)
    db.createStatement().use { st ->
        st.executeQuery("select cache_key, file_path, byte_size from rss_image_cache order by last_accessed_at asc").use { rs ->
            while (rs.next() && reclaimed < excess) {
                val key = rs.getString(1)
                if (key == entry.cacheKey) continue
                toEvict += key to rs.getString(2)
                reclaimed += rs.getLong(3)
            }
        }
    }
    if (toEvict.isNotEmpty()) {
        val placeholders = toEvict.joinToString(",") { "?" }
        db.prepareStatement("delete from rss_image_cache where cache_key in ($placeholders)").use { st ->
            toEvict.forEachIndexed { idx, (key, _) -> st.setString(idx + 1, key) }
            st.executeUpdate()
        }
    }
    toEvict.map { it.second }
}

private fun java.sql.ResultSet.toRssStarRecord(): RssStarRecord = RssStarRecord(
    id = getString(1),
    origin = getString(2),
    sourceId = getString(3),
    sourceName = getString(4),
    link = getString(5),
    sort = getString(6).orEmpty(),
    title = getString(7),
    starTime = getLong(8),
    pubDate = getString(9),
    description = getString(10),
    content = getString(11),
    image = getString(12),
    group = getString(13) ?: "默认分组",
    variable = getString(14),
    type = getInt(15),
    durPos = getInt(16),
)
