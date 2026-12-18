package io.legado.server

import kotlinx.serialization.Serializable

/** 已落库的一条 RSS 订阅源解析结果（供 RssSourceCodec 与 DatabaseRss 共用）。 */
data class ParsedRssSource(
    val id: String,
    val sourceUrl: String,
    val sourceName: String,
    val sourceIcon: String,
    val sourceGroup: String?,
    val enabled: Boolean,
    val singleUrl: Boolean,
    val sourceType: Int,
    val articleStyle: Int,
    val hasLogin: Boolean,
    val hasSearch: Boolean,
    val customOrder: Int,
    val lastUpdateTime: Long,
    val json: String,
)

@Serializable
data class RssSourceSummary(
    val id: String,
    val sourceUrl: String,
    val sourceName: String,
    val sourceIcon: String = "",
    val group: String? = null,
    val enabled: Boolean = true,
    val singleUrl: Boolean = false,
    val type: Int = 0,
    val articleStyle: Int = 0,
    val hasLogin: Boolean = false,
    val hasSearch: Boolean = false,
    val hasVariable: Boolean = false,
    val variableComment: String? = null,
    val customOrder: Int = 0,
    val lastUpdateTime: Long = 0,
    val version: Long = 1,
    val updatedAt: Long = 0,
)

@Serializable
data class RssSourceDetail(
    val id: String,
    val sourceUrl: String,
    val sourceName: String,
    val sourceIcon: String = "",
    val group: String? = null,
    val enabled: Boolean = true,
    val singleUrl: Boolean = false,
    val type: Int = 0,
    val articleStyle: Int = 0,
    val hasLogin: Boolean = false,
    val hasSearch: Boolean = false,
    val customOrder: Int = 0,
    val lastUpdateTime: Long = 0,
    val json: String,
    val version: Long = 1,
    val updatedAt: Long = 0,
)

@Serializable
data class RssSourcePatchRequest(
    val enabled: Boolean? = null,
    val group: String? = null,
    val articleStyle: Int? = null,
    val customOrder: Int? = null,
)

@Serializable
data class RssBatchSourcesRequest(
    val ids: List<String>,
    val action: String,
    val group: String? = null,
)

@Serializable
data class RssBatchSourcesResponse(
    val affected: Int,
    val ids: List<String> = emptyList(),
)

@Serializable
data class RssSortItem(
    val name: String,
    val url: String,
)

@Serializable
data class RssSortsResponse(
    val sourceId: String,
    val singleUrl: Boolean = false,
    val resolvedUrl: String? = null,
    val sorts: List<RssSortItem> = emptyList(),
    val fromCache: Boolean = false,
)

@Serializable
data class RssArticleSummary(
    val id: String,
    val origin: String,
    val link: String,
    val sort: String = "",
    val title: String,
    val order: Long = 0,
    val pubDate: String? = null,
    val description: String? = null,
    val image: String? = null,
    val imageProxyUrl: String? = null,
    val group: String = "默认分组",
    val read: Boolean = false,
    val variable: String? = null,
    val type: Int = 0,
    val durPos: Int = 0,
    val hasRuleContent: Boolean = false,
)

@Serializable
data class RssArticlesRefreshRequest(
    val sortName: String = "",
    val sortUrl: String = "",
    val searchKey: String? = null,
)

@Serializable
data class RssArticlesPageRequest(
    val cursor: String,
)

@Serializable
data class RssArticlesResponse(
    val sourceId: String,
    val sortName: String = "",
    val sortUrl: String = "",
    val articles: List<RssArticleSummary> = emptyList(),
    val cursor: String? = null,
    val hasMore: Boolean = false,
    val capped: Boolean = false,
)

@Serializable
data class RssArticleContentResponse(
    val sourceId: String,
    val articleId: String,
    val origin: String,
    val link: String,
    val sort: String = "",
    val title: String,
    val pubDate: String? = null,
    val type: Int = 0,
    /** `"sanitized_html"` / `"external_only"` / `"media_image"` / `"media_video"` */
    val renderMode: String,
    val sanitizedHtml: String? = null,
    val mediaUrl: String? = null,
    val mediaProxyUrl: String? = null,
    val degradedReason: String? = null,
    val isStarred: Boolean = false,
    val starId: String? = null,
    val starGroup: String = "默认分组",
    val durPos: Int = 0,
)

@Serializable
data class RssArticleReadRequest(
    val durPos: Int = 0,
)

@Serializable
data class RssStarRecord(
    val id: String,
    val origin: String,
    val sourceId: String? = null,
    val sourceName: String? = null,
    val link: String,
    val sort: String = "",
    val title: String,
    val starTime: Long = 0,
    val pubDate: String? = null,
    val description: String? = null,
    val content: String? = null,
    val image: String? = null,
    val imageProxyUrl: String? = null,
    val group: String = "默认分组",
    val variable: String? = null,
    val type: Int = 0,
    val durPos: Int = 0,
)

@Serializable
data class RssStarCreateRequest(
    val sourceId: String,
    val articleId: String,
    val title: String? = null,
    val group: String? = null,
)

@Serializable
data class RssStarUpdateRequest(
    val title: String? = null,
    val group: String? = null,
)

@Serializable
data class RssReadHistoryItem(
    val id: String,
    val record: String,
    val origin: String,
    val sourceId: String? = null,
    val sourceName: String? = null,
    val sort: String = "",
    val title: String,
    val readTime: Long = 0,
    val image: String? = null,
    val imageProxyUrl: String? = null,
    val type: Int = 0,
    val durPos: Int = 0,
    val pubDate: String? = null,
)

@Serializable
data class RssDebugRequest(
    val key: String = "",
)

@Serializable
data class RssDebugEvent(
    val seq: Int,
    val stage: String,
    val message: String,
    val state: Int = 0,
    val finished: Boolean = false,
    val listSrc: String? = null,
    val contentSrc: String? = null,
    val previewArticles: List<RssArticleSummary> = emptyList(),
)

@Serializable
data class RssDebugStartResponse(
    val runId: String,
)
