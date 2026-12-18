package io.legado.server

import org.jsoup.Jsoup
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamReader

/**
 * 安全的 Java 21 StAX 默认订阅源解析器。
 *
 * 对齐 Android [RssParserDefault] 的 `<item>` 语义并扩展支持标准 Atom 1.0 (`<entry>`) 与
 * RDF/RSS 1.0，同时禁用 DTD/外部实体并约束字节大小、嵌套深度与条目数上限。
 */
object RssParserDefault {
    private const val MAX_ITEMS = 500
    private const val MAX_DEPTH = 64
    private const val MAX_TEXT_CHARS = 1024 * 1024

    fun parse(
        origin: String,
        sort: String,
        xml: String,
        baseUrl: String,
        articleType: Int = 0,
    ): List<RssArticleDraft> {
        val trimmed = xml.trim().removePrefix("\uFEFF")
        if (trimmed.isEmpty() || trimmed.toByteArray(Charsets.UTF_8).size > MAX_BODY_BYTES) {
            return emptyList()
        }
        val sanitizedXml = stripXmlDoctype(trimmed)
        val factory = XMLInputFactory.newFactory().apply {
            setProperty(XMLInputFactory.SUPPORT_DTD, false)
            setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
            setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, true)
            setProperty(XMLInputFactory.IS_COALESCING, true)
            runCatching { setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "") }
            runCatching { setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "") }
        }
        val nowBase = System.currentTimeMillis()
        val rawItems = mutableListOf<RawFeedItem>()
        val reader = factory.createXMLStreamReader(StringReader(sanitizedXml))
        try {
            var depth = 0
            var current: RawFeedItem? = null
            var itemDepth = -1
            var inAtomFeed = false
            val stack = ArrayDeque<TagFrame>()

            while (reader.hasNext() && rawItems.size < MAX_ITEMS) {
                when (reader.next()) {
                    XMLStreamConstants.START_ELEMENT -> {
                        depth++
                        if (depth > MAX_DEPTH) {
                            throw RuleExecutionException("XML 嵌套深度超过限制 ($MAX_DEPTH)")
                        }
                        val local = reader.localName.lowercase()
                        val ns = reader.namespaceURI.orEmpty()
                        val prefix = reader.prefix.orEmpty().lowercase()

                        if (depth == 1 && local == "feed") {
                            inAtomFeed = true
                        }

                        if (current == null && ((local == "item") || (inAtomFeed && local == "entry"))) {
                            current = RawFeedItem()
                            stack.addLast(TagFrame(local, prefix, ns))
                            itemDepth = stack.size
                            continue
                        }

                        val item = current
                        val parentCapture = stack.lastOrNull()?.captureSubtree == true
                        val startsCapture = parentCapture || (item != null && stack.size == itemDepth && (
                            (local == "content" && reader.attr("type")?.equals("xhtml", ignoreCase = true) == true) ||
                                (local == "summary" && reader.attr("type")?.equals("xhtml", ignoreCase = true) == true) ||
                                local == "description" ||
                                (local == "encoded" && framePrefixEquals(prefix, "content"))
                            ))
                        val frame = TagFrame(local, prefix, ns, captureSubtree = startsCapture)
                        if (parentCapture) {
                            stack.firstOrNull { it.captureSubtree }?.let { root ->
                                appendStartTag(root.text, reader, local)
                            }
                        }
                        if (item != null) {
                            stack.addLast(frame)
                            if (!parentCapture) {
                                when {
                                    local == "guid" -> {
                                        val perma = reader.attr("isPermaLink")?.trim()?.lowercase()
                                        if (perma == "false") item.guidIsPermaLink = false
                                    }
                                    local == "link" -> {
                                        val href = reader.attr("href")?.trim()
                                        val rel = reader.attr("rel")?.trim()?.lowercase().orEmpty()
                                        if (!href.isNullOrBlank() && (rel.isEmpty() || rel == "alternate" || item.link.isBlank())) {
                                            if (rel == "alternate" || rel.isEmpty() || item.link.isBlank()) {
                                                item.link = href
                                            }
                                        }
                                    }
                                    (prefix == "media" || ns.contains("search.yahoo.com/mrss")) &&
                                        (local == "thumbnail" || local == "content") -> {
                                        val mediaUrl = reader.attr("url")?.trim()
                                        val medium = reader.attr("medium")?.trim()?.lowercase()
                                        val type = reader.attr("type")?.trim()?.lowercase()
                                        if (!mediaUrl.isNullOrBlank() &&
                                            (local == "thumbnail" || medium == "image" || type?.startsWith("image/") == true || type == null) &&
                                            item.image.isNullOrBlank()
                                        ) {
                                            item.image = mediaUrl
                                        }
                                    }
                                    local == "enclosure" -> {
                                        val encUrl = reader.attr("url")?.trim()
                                        val encType = reader.attr("type")?.trim()?.lowercase()
                                        if (!encUrl.isNullOrBlank() && (encType == null || encType.startsWith("image/")) && item.image.isNullOrBlank()) {
                                            item.image = encUrl
                                        }
                                    }
                                    local == "content" -> {
                                        val src = reader.attr("src")?.trim()
                                        if (!src.isNullOrBlank() && item.link.isBlank()) {
                                            item.link = src
                                        }
                                    }
                                }
                            }
                        } else {
                            stack.addLast(frame)
                        }
                    }

                    XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> {
                        if (current == null) continue
                        val frame = stack.lastOrNull() ?: continue
                        val text = reader.text ?: continue
                        val targetFrame = if (frame.captureSubtree) {
                            stack.firstOrNull { it.captureSubtree } ?: frame
                        } else frame
                        if (targetFrame !== frame && targetFrame.captureSubtree) {
                            appendXmlEscaped(targetFrame.text, text)
                        } else if (targetFrame.text.length < MAX_TEXT_CHARS) {
                            targetFrame.text.append(text)
                        }
                        if (targetFrame.text.length > MAX_TEXT_CHARS) {
                            targetFrame.text.setLength(MAX_TEXT_CHARS)
                        }
                    }

                    XMLStreamConstants.END_ELEMENT -> {
                        depth = (depth - 1).coerceAtLeast(0)
                        val frame = if (stack.isNotEmpty()) stack.removeLast() else continue
                        val item = current ?: continue
                        val local = frame.local

                        if ((local == "item" || (inAtomFeed && local == "entry")) && stack.size == itemDepth - 1) {
                            if (item.title.isNotBlank() || item.link.isNotBlank() || !item.guid.isNullOrBlank() || !item.entryId.isNullOrBlank()) {
                                rawItems += item
                            }
                            current = null
                            itemDepth = -1
                            continue
                        }
                        val ownerCapture = stack.firstOrNull { it.captureSubtree }
                        if (ownerCapture != null && ownerCapture !== frame) {
                            if (ownerCapture.text.length < MAX_TEXT_CHARS) {
                                ownerCapture.text.append("</").append(frame.local).append('>')
                            }
                            continue
                        }
                        val text = frame.text.toString().trim()
                        if (text.isEmpty()) continue
                        val isDirectChild = stack.size == itemDepth
                        when {
                            local == "title" && isDirectChild -> item.title = text
                            local == "link" && isDirectChild && item.link.isBlank() -> item.link = text
                            local == "guid" && isDirectChild && item.guid.isNullOrBlank() -> item.guid = text
                            local == "id" && isDirectChild && item.entryId.isNullOrBlank() -> item.entryId = text
                            (local == "pubdate" || local == "published" || local == "updated" ||
                                (local == "date" && frame.prefix == "dc") || local == "time") && item.pubDate.isNullOrBlank() -> {
                                item.pubDate = text
                            }
                            (local == "description" || local == "summary") && isDirectChild && item.description.isNullOrBlank() -> {
                                item.description = text
                            }
                            (local == "encoded" && frame.prefix == "content") || (local == "content" && isDirectChild) -> {
                                item.contentEncoded = text
                            }
                        }
                    }
                }
            }
        } finally {
            runCatching { reader.close() }
        }

        return rawItems.mapIndexedNotNull { index, raw ->
            val resolvedLink = resolveItemIdentity(origin, baseUrl, sort, index, raw)
            val resolvedTitle = raw.title.ifBlank { resolvedLink }.trim()
            if (resolvedTitle.isBlank()) return@mapIndexedNotNull null
            val htmlForImage = raw.contentEncoded?.takeIf { it.isNotBlank() } ?: raw.description
            val extractedImg = raw.image?.takeIf { it.isNotBlank() } ?: extractFirstImageFromHtml(htmlForImage)
            val resolvedImage = extractedImg?.let { resolveUrl(if (resolvedLink.startsWith("http")) resolvedLink else baseUrl, it) }
            RssArticleDraft(
                origin = origin,
                link = resolvedLink,
                sort = sort,
                title = resolvedTitle,
                order = nowBase - index,
                pubDate = raw.pubDate,
                description = raw.description,
                content = raw.contentEncoded,
                image = resolvedImage,
                type = articleType,
            )
        }
    }

    private fun extractFirstImageFromHtml(html: String?): String? {
        if (html.isNullOrBlank()) return null
        val doc = Jsoup.parseBodyFragment(html)
        val img = doc.selectFirst("img") ?: return null
        return img.attr("src").takeIf { it.isNotBlank() }
            ?: img.attr("data-src").takeIf { it.isNotBlank() }
            ?: img.attr("data-original").takeIf { it.isNotBlank() }
    }

    /**
     * 安全剥离 `<!DOCTYPE ...>` 声明（兼容 `[<!ENTITY ...>]` 内部子集），同时保留 StAX 层的
     * `SUPPORT_DTD = false` 与 `IS_SUPPORTING_EXTERNAL_ENTITIES = false` 兜底防护。
     */
    private fun stripXmlDoctype(xml: String): String {
        val lower = xml.lowercase()
        var cursor = 0
        var out: StringBuilder? = null
        while (cursor < xml.length) {
            val start = lower.indexOf("<!doctype", cursor)
            if (start < 0) break
            if (out == null) out = StringBuilder(xml.length)
            out.append(xml, cursor, start)

            var i = start + 9
            var bracketDepth = 0
            var quote: Char? = null
            var inComment = false
            while (i < xml.length) {
                val ch = xml[i]
                if (inComment) {
                    if (xml.startsWith("-->", i)) {
                        inComment = false
                        i += 3
                        continue
                    }
                    i++
                    continue
                }
                if (quote != null) {
                    if (ch == quote) quote = null
                    i++
                    continue
                }
                if (xml.startsWith("<!--", i)) {
                    inComment = true
                    i += 4
                    continue
                }
                when (ch) {
                    '"', '\'' -> quote = ch
                    '[' -> bracketDepth++
                    ']' -> if (bracketDepth > 0) bracketDepth--
                    '>' -> if (bracketDepth == 0) {
                        i++
                        break
                    }
                }
                i++
            }
            cursor = i
        }
        if (out == null) return xml
        out.append(xml, cursor, xml.length)
        return out.toString()
    }

    private fun resolveUrl(baseUrl: String, candidate: String): String {
        val raw = candidate.trim()
        if (raw.isEmpty()) return ""
        return runCatching { java.net.URI(baseUrl).resolve(raw).toString() }.getOrElse { raw }
    }

    private fun XMLStreamReader.attr(local: String): String? {
        for (i in 0 until attributeCount) {
            if (getAttributeLocalName(i).equals(local, ignoreCase = true)) {
                return getAttributeValue(i)
            }
        }
        return null
    }

    private fun resolveItemIdentity(origin: String, baseUrl: String, sort: String, index: Int, raw: RawFeedItem): String {
        val rawLink = raw.link.trim()
        if (rawLink.isNotEmpty()) {
            return resolveUrl(baseUrl, rawLink).ifBlank { rawLink }
        }
        val guid = raw.guid?.trim()?.takeIf { it.isNotEmpty() }
        if (guid != null) {
            if (raw.guidIsPermaLink != false && (guid.startsWith("http://", true) || guid.startsWith("https://", true))) {
                return guid
            }
            return "urn:legado:guid:${RssSourceCodec.stableId(origin, guid)}"
        }
        val entryId = raw.entryId?.trim()?.takeIf { it.isNotEmpty() }
        if (entryId != null) {
            if (entryId.startsWith("http://", true) || entryId.startsWith("https://", true)) {
                return entryId
            }
            return "urn:legado:id:${RssSourceCodec.stableId(origin, entryId)}"
        }
        return "urn:legado:anon:${
            RssSourceCodec.stableId(
                origin,
                sort,
                index.toString(),
                raw.title,
                raw.pubDate.orEmpty(),
                raw.description.orEmpty(),
                raw.contentEncoded.orEmpty(),
            )
        }"
    }

    private fun framePrefixEquals(prefix: String, target: String): Boolean = prefix.equals(target, ignoreCase = true)

    private fun appendStartTag(sb: StringBuilder, reader: XMLStreamReader, local: String) {
        if (sb.length >= MAX_TEXT_CHARS) return
        sb.append('<').append(local)
        for (i in 0 until reader.attributeCount) {
            val attrName = reader.getAttributeLocalName(i) ?: continue
            val attrVal = reader.getAttributeValue(i) ?: continue
            if (attrName.startsWith("xmlns", ignoreCase = true)) continue
            sb.append(' ').append(attrName).append("=\"")
            appendXmlEscaped(sb, attrVal)
            sb.append('"')
        }
        sb.append('>')
    }

    private fun appendXmlEscaped(sb: StringBuilder, value: String) {
        if (sb.length >= MAX_TEXT_CHARS) return
        for (ch in value) {
            if (sb.length >= MAX_TEXT_CHARS) break
            when (ch) {
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '&' -> sb.append("&amp;")
                '"' -> sb.append("&quot;")
                else -> sb.append(ch)
            }
        }
    }

    private data class TagFrame(
        val local: String,
        val prefix: String,
        val ns: String,
        val text: StringBuilder = StringBuilder(),
        val captureSubtree: Boolean = false,
    )

    private class RawFeedItem {
        var title: String = ""
        var link: String = ""
        var guid: String? = null
        var guidIsPermaLink: Boolean? = null
        var entryId: String? = null
        var pubDate: String? = null
        var description: String? = null
        var contentEncoded: String? = null
        var image: String? = null
    }
}
