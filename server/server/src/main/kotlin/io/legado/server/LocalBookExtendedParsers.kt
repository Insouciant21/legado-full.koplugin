package io.legado.server

import com.github.junrar.Archive
import io.legado.server.mobi.KF6Book
import io.legado.server.mobi.KF8Book
import io.legado.server.mobi.MobiReader
import io.legado.server.mobi.entities.TOC
import org.jsoup.Jsoup
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.Semaphore
import java.util.zip.Inflater
import java.util.zip.ZipFile

/**
 * 扩展本地电子书解析器：
 * - MOBI / AZW / AZW3（基于工作区 Android Legado `lib/mobi` 纯 JVM 移植）
 * - UMD（纯 JVM 解析 UMD 二进制块、目录、zlib 压缩 UTF-16LE 正文与封面）
 * - PDF（纯 JVM 元数据与页数解析，原文件直传 KOReader + 浏览器原生预览）
 * - CBZ / CBR（ZIP / RAR 漫画归档自然排序图片清单 + 封面提取 + 按页读取）
 */
object LocalBookExtendedParsers {
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
    private const val MAX_UMD_EXPANDED_BYTES = LocalBookFormats.MAX_TEXT_BYTES
    private const val MAX_COMIC_INDEX_CACHE = 32
    private val comicExtractSemaphore = Semaphore(4, true)
    private val comicIndexCache: MutableMap<String, List<String>> = Collections.synchronizedMap(
        object : LinkedHashMap<String, List<String>>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?): Boolean =
                size > MAX_COMIC_INDEX_CACHE
        },
    )

    /** 写入期硬限字节数的内存输出流，防止 RAR/zlib 在校验前就把堆打爆。 */
    private class BoundedByteArrayOutputStream(
        private val maxBytes: Long,
        private val label: String,
    ) : OutputStream() {
        private val delegate = ByteArrayOutputStream()
        private var written = 0L

        override fun write(b: Int) {
            written += 1L
            if (written > maxBytes) {
                throw IllegalArgumentException("${label}超出安全大小限制（${maxBytes / 1024 / 1024} MiB）")
            }
            delegate.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            written += len.toLong()
            if (written > maxBytes) {
                throw IllegalArgumentException("${label}超出安全大小限制（${maxBytes / 1024 / 1024} MiB）")
            }
            delegate.write(b, off, len)
        }

        fun size(): Long = written

        fun toByteArray(): ByteArray = delegate.toByteArray()
    }

    fun parseMobi(filename: String, file: Path): ParsedBook {
        val (fileTitle, fileAuthor) = LocalBookParser.extractTitleAndAuthorFromFilename(filename)
        val mobiBook = MobiReader().readMobi(file.toFile())
        try {
            val metadata = mobiBook.metadata
            val title = metadata.title.trim().ifBlank { fileTitle }
            val author = metadata.author.firstOrNull()?.trim()?.ifBlank { null } ?: fileAuthor
            val intro = metadata.description.trim().ifBlank { null }?.let { raw ->
                LocalBookParser.htmlToText(Jsoup.parse(raw)).take(500).ifBlank { null }
            }

            val rawCover = runCatching { mobiBook.getCover() }.getOrNull()?.takeIf { it.isNotEmpty() }
            val coverBytes: ByteArray
            val coverContentType: String
            if (rawCover != null) {
                coverBytes = rawCover
                coverContentType = detectImageMime(rawCover) ?: "image/jpeg"
            } else {
                coverBytes = LocalBookParser.generateSvgCover(title, author).toByteArray(StandardCharsets.UTF_8)
                coverContentType = "image/svg+xml"
            }

            val chapters = when (mobiBook) {
                is KF8Book -> extractKf8Chapters(mobiBook)
                is KF6Book -> extractKf6Chapters(mobiBook)
                else -> emptyList()
            }
            val finalChapters = if (chapters.isEmpty()) {
                listOf(ParsedChapter("正文", "本书正文解析为空或以图片排版为主，建议在 Kindle 上使用原文件阅读。"))
            } else {
                chapters
            }

            return ParsedBook(
                title = title,
                author = author,
                intro = intro,
                coverBytes = coverBytes,
                coverContentType = coverContentType,
                chapters = finalChapters,
            )
        } finally {
            runCatching { mobiBook.close() }
        }
    }

    private data class FlatTocRef(val label: String, val href: String, val isVolume: Boolean)

    private fun flattenToc(toc: List<TOC>?): List<FlatTocRef> {
        if (toc.isNullOrEmpty()) return emptyList()
        val result = mutableListOf<FlatTocRef>()
        fun visit(item: TOC) {
            val label = item.label.trim().ifBlank { "章节" }
            val href = item.href.trim()
            val isVolume = !item.subitems.isNullOrEmpty()
            result.add(FlatTocRef(label, href, isVolume))
            item.subitems?.forEach(::visit)
        }
        toc.forEach(::visit)
        return result
    }

    private fun extractKf6Chapters(book: KF6Book): List<ParsedChapter> {
        val chapters = mutableListOf<ParsedChapter>()
        val flatToc = flattenToc(book.toc)

        if (flatToc.isNotEmpty()) {
            if (book.sectionIdMap[0] == null) {
                book.sections.firstOrNull()?.let { firstSection ->
                    val html = runCatching { book.getSectionText(firstSection) }.getOrNull().orEmpty()
                    val doc = Jsoup.parse(html)
                    val text = LocalBookParser.htmlToText(doc)
                    if (text.isNotBlank()) {
                        val title = doc.select("title, h1, h2").firstOrNull()?.text()?.trim()?.take(40)?.ifBlank { null } ?: "卷首"
                        chapters.add(ParsedChapter(title, text))
                    }
                }
            }
            for (i in flatToc.indices) {
                val entry = flatToc[i]
                val nextHref = flatToc.getOrNull(i + 1)?.href
                if (entry.isVolume && entry.href == nextHref) continue
                val startSection = runCatching { book.getSectionByHref(entry.href) }.getOrNull() ?: continue
                val sb = StringBuilder()
                var section = startSection
                sb.append(runCatching { book.getSectionText(section) }.getOrDefault(""))
                var guard = 0
                while (guard++ < 10_000) {
                    section = section.next ?: break
                    if (nextHref != null && section.href == nextHref) break
                    if (book.sectionIdMap[section.index] != null) break
                    sb.append(runCatching { book.getSectionText(section) }.getOrDefault(""))
                }
                val doc = Jsoup.parse(sb.toString())
                doc.select("title, [style*=display:none]").remove()
                val text = LocalBookParser.htmlToText(doc)
                if (text.isNotBlank()) {
                    chapters.add(ParsedChapter(entry.label, text))
                }
            }
        }

        if (chapters.isEmpty()) {
            book.sections.forEachIndexed { idx, section ->
                val html = runCatching { book.getSectionText(section) }.getOrNull().orEmpty()
                val doc = Jsoup.parse(html)
                val title = doc.select("h1, h2, title").firstOrNull()?.text()?.trim()?.take(40)?.ifBlank { null }
                    ?: "第 ${idx + 1} 章"
                doc.select("title, [style*=display:none]").remove()
                val text = LocalBookParser.htmlToText(doc)
                if (text.isNotBlank()) {
                    chapters.add(ParsedChapter(title, text))
                }
            }
        }
        return chapters
    }

    private fun extractKf8Chapters(book: KF8Book): List<ParsedChapter> {
        val chapters = mutableListOf<ParsedChapter>()
        val flatToc = flattenToc(book.toc)

        if (flatToc.isNotEmpty()) {
            if (book.sectionIdMap[0] == null) {
                book.sections.firstOrNull { it.href.isNotEmpty() }?.let { firstSection ->
                    val html = runCatching { book.getSectionText(firstSection) }.getOrNull().orEmpty()
                    val doc = Jsoup.parse(html)
                    val text = LocalBookParser.htmlToText(doc)
                    if (text.isNotBlank()) {
                        val title = doc.select("title, h1, h2").firstOrNull()?.text()?.trim()?.take(40)?.ifBlank { null } ?: "卷首"
                        chapters.add(ParsedChapter(title, text))
                    }
                }
            }
            for (i in flatToc.indices) {
                val entry = flatToc[i]
                val nextHref = flatToc.getOrNull(i + 1)?.href
                if (entry.isVolume && entry.href == nextHref) continue
                var section = runCatching { book.getSectionByHref(entry.href) }.getOrNull() ?: continue
                val nextPos = nextHref?.let { runCatching { book.parsePosURI(it) }.getOrNull() }
                val sb = StringBuilder()
                sb.append(runCatching { book.getTextByHref(entry.href, nextHref) }.getOrDefault(""))
                var guard = 0
                while (guard++ < 10_000) {
                    if (nextPos != null && section.frags.any { it.index == nextPos.fid }) break
                    section = section.next ?: break
                    if (!section.linear) continue
                    if (nextHref != null && section.href == nextHref) break
                    if (book.sectionIdMap[section.index] != null) break
                    sb.append(runCatching { book.getSectionText(section) }.getOrDefault(""))
                }
                val doc = Jsoup.parse(sb.toString())
                doc.select("title, [style*=display:none]").remove()
                val text = LocalBookParser.htmlToText(doc)
                if (text.isNotBlank()) {
                    chapters.add(ParsedChapter(entry.label, text))
                }
            }
        }

        if (chapters.isEmpty()) {
            var idx = 1
            for (section in book.sections) {
                if (!section.linear) continue
                val html = runCatching { book.getSectionText(section) }.getOrNull().orEmpty()
                val doc = Jsoup.parse(html)
                val title = doc.select("h1, h2, title").firstOrNull()?.text()?.trim()?.take(40)?.ifBlank { null }
                    ?: "第 $idx 章"
                doc.select("title, [style*=display:none]").remove()
                val text = LocalBookParser.htmlToText(doc)
                if (text.isNotBlank()) {
                    chapters.add(ParsedChapter(title, text))
                    idx++
                }
            }
        }
        return chapters
    }

    /**
     * 纯 JVM UMD 电子书解析器（遵循 UMD v1 文本规范）。
     * - 魔数：0xDE9A9B89 (LE)
     * - 块结构：'#' (0x23) + uint16 type + uint8 flags + uint8 length + payload
     * - 附加数据块：'$' (0x24) + uint32 checkId + uint32 totalLen(含 9 字节头) + data
     */
    fun parseUmd(filename: String, file: Path): ParsedBook {
        val bytes = Files.readAllBytes(file)
        require(bytes.size >= 16) { "UMD 文件过小" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = buf.int
        require(magic == 0xDE9A9B89.toInt()) { "不是有效的 UMD 电子书文件" }

        val (fileTitle, fileAuthor) = LocalBookParser.extractTitleAndAuthorFromFilename(filename)
        var title: String? = null
        var author: String? = null
        var bookType: String? = null
        var coverBytes: ByteArray? = null
        var contentLength = 0
        var chapterOffsets = IntArray(0)
        val chapterTitles = mutableListOf<String>()
        val fullStream = BoundedByteArrayOutputStream(MAX_UMD_EXPANDED_BYTES, "UMD 解压正文")
        var lastDataKind = 0

        fun readUtf16Le(start: Int, len: Int): String {
            if (len <= 0 || start < 0 || start + len > bytes.size) return ""
            return String(bytes, start, len, StandardCharsets.UTF_16LE).trim('\u0000', ' ', '\r', '\n')
        }

        while (buf.remaining() >= 1) {
            val marker = buf.get().toInt() and 0xFF
            when (marker) {
                0x23 -> { // '#'
                    if (buf.remaining() < 4) break
                    val type = buf.short.toInt() and 0xFFFF
                    buf.get() // flags
                    val totalLen = buf.get().toInt() and 0xFF
                    val payloadLen = (totalLen - 5).coerceAtLeast(0)
                    if (buf.remaining() < payloadLen) break
                    val payloadStart = buf.position()
                    when (type) {
                        0x0001 -> {
                            // UMD header: byte umdType (1 = text, 2 = comic)
                            if (payloadLen >= 1 && (bytes[payloadStart].toInt() and 0xFF) != 1) {
                                error("暂不支持漫画类型 UMD，请转换为 CBZ/PDF 后导入")
                            }
                        }
                        0x0002 -> title = readUtf16Le(payloadStart, payloadLen).ifBlank { title }
                        0x0003 -> author = readUtf16Le(payloadStart, payloadLen).ifBlank { author }
                        0x0007 -> bookType = readUtf16Le(payloadStart, payloadLen).ifBlank { bookType }
                        0x000B -> if (payloadLen >= 4) contentLength = buf.getInt(payloadStart)
                        0x0081 -> lastDataKind = 0x81 // chapter offsets follow in '$'
                        0x0082 -> lastDataKind = 0x82 // cover image follows in '$'
                        0x0083 -> lastDataKind = 0x83 // chapter offsets (alt)
                        0x0084 -> lastDataKind = 0x84 // chapter titles follow in '$'
                        0x000A, 0x000C -> {
                            buf.position(payloadStart + payloadLen)
                            break
                        }
                    }
                    buf.position(payloadStart + payloadLen)
                }
                0x24 -> { // '$'
                    if (buf.remaining() < 8) break
                    buf.int // checkId
                    val totalLen = buf.int
                    val dataLen = (totalLen - 9).coerceAtLeast(0)
                    if (dataLen <= 0 || buf.remaining() < dataLen) break
                    val dataStart = buf.position()
                    when (lastDataKind) {
                        0x83 -> {
                            val count = dataLen / 4
                            val offs = IntArray(count)
                            for (i in 0 until count) {
                                offs[i] = buf.getInt(dataStart + i * 4)
                            }
                            chapterOffsets = offs
                            lastDataKind = 0
                        }
                        0x84 -> {
                            var p = dataStart
                            val end = dataStart + dataLen
                            while (p < end) {
                                val strLen = bytes[p].toInt() and 0xFF
                                p += 1
                                if (p + strLen > end) break
                                chapterTitles.add(readUtf16Le(p, strLen).ifBlank { "第 ${chapterTitles.size + 1} 章" })
                                p += strLen
                            }
                            lastDataKind = 0
                        }
                        0x82 -> {
                            coverBytes = bytes.copyOfRange(dataStart, dataStart + dataLen)
                            lastDataKind = 0
                        }
                        0x81 -> {
                            // End/index marker block, skip
                            lastDataKind = 0
                        }
                        else -> {
                            // Zlib compressed UTF-16LE text chunk: 直接写入有界累计流，超限或损坏立即报错
                            inflateZlibInto(bytes, dataStart, dataLen, fullStream)
                        }
                    }
                    buf.position(dataStart + dataLen)
                }
                else -> {
                    // Unexpected padding/trailing bytes
                    break
                }
            }
        }

        val allContent = fullStream.toByteArray()

        val chapters = mutableListOf<ParsedChapter>()
        if (chapterOffsets.isNotEmpty() && allContent.isNotEmpty()) {
            for (i in chapterOffsets.indices) {
                val start = chapterOffsets[i].coerceIn(0, allContent.size)
                val end = (if (i + 1 < chapterOffsets.size) chapterOffsets[i + 1] else allContent.size)
                    .coerceIn(start, allContent.size)
                val len = (end - start) and -2 // UTF-16LE 2-byte aligned
                val rawText = if (len > 0) String(allContent, start, len, StandardCharsets.UTF_16LE) else ""
                val cleaned = rawText.replace("\u2029", "\n\n").replace("\r\n", "\n").trim()
                val chapterTitle = chapterTitles.getOrNull(i) ?: "第 ${i + 1} 章"
                if (cleaned.isNotEmpty()) {
                    chapters.add(ParsedChapter(chapterTitle, cleaned))
                }
            }
        } else if (allContent.isNotEmpty()) {
            val len = allContent.size and -2
            val text = String(allContent, 0, len, StandardCharsets.UTF_16LE)
                .replace("\u2029", "\n\n")
                .replace("\r\n", "\n")
                .trim()
            if (text.isNotEmpty()) {
                chapters.addAll(LocalBookParser.paginateTextPublic(text))
            }
        }

        val finalTitle = title?.ifBlank { null } ?: fileTitle
        val finalAuthor = author?.ifBlank { null } ?: fileAuthor
        val resolvedCoverBytes: ByteArray
        val resolvedCoverType: String
        if (coverBytes != null && coverBytes.isNotEmpty()) {
            resolvedCoverBytes = coverBytes
            resolvedCoverType = detectImageMime(coverBytes) ?: "image/jpeg"
        } else {
            resolvedCoverBytes = LocalBookParser.generateSvgCover(finalTitle, finalAuthor).toByteArray(StandardCharsets.UTF_8)
            resolvedCoverType = "image/svg+xml"
        }
        val finalChapters = if (chapters.isEmpty()) {
            listOf(ParsedChapter("正文", "本书 UMD 正文为空"))
        } else {
            chapters
        }

        return ParsedBook(
            title = finalTitle,
            author = finalAuthor,
            intro = bookType,
            coverBytes = resolvedCoverBytes,
            coverContentType = resolvedCoverType,
            chapters = finalChapters,
        )
    }

    private fun inflateZlibInto(
        source: ByteArray,
        offset: Int,
        length: Int,
        target: BoundedByteArrayOutputStream,
    ) {
        val inflater = Inflater()
        try {
            inflater.setInput(source, offset, length)
            val buffer = ByteArray(8192)
            var chunkExpanded = 0L
            while (!inflater.finished()) {
                val n = inflater.inflate(buffer)
                if (n <= 0) {
                    if (inflater.needsDictionary()) error("UMD 压缩块需要未知字典")
                    if (inflater.needsInput()) break
                } else {
                    chunkExpanded += n.toLong()
                    if (chunkExpanded > LocalBookFormats.MAX_ZIP_SINGLE_ENTRY_BYTES) {
                        throw IllegalArgumentException("UMD 单块解压超出安全限制")
                    }
                    target.write(buffer, 0, n)
                }
            }
            require(inflater.finished() || chunkExpanded > 0L) { "UMD 正文压缩块损坏或不完整" }
        } finally {
            inflater.end()
        }
    }

    /**
     * 轻量纯 JVM PDF 解析器：
     * 提取文档标题/作者与总页数；正文不强转纯文本，保留原始 PDF 直传 Kindle 与 Web 内嵌阅读。
     */
    fun parsePdf(filename: String, file: Path): ParsedBook {
        val (fileTitle, fileAuthor) = LocalBookParser.extractTitleAndAuthorFromFilename(filename)
        val size = Files.size(file)
        val scanLimit = size.coerceAtMost(24L * 1024 * 1024).toInt()
        val headBytes = ByteArray(scanLimit.coerceAtMost(4 * 1024 * 1024))
        val tailLen = (size - headBytes.size).coerceAtLeast(0L).coerceAtMost(2L * 1024 * 1024).toInt()
        val tailBytes = ByteArray(tailLen)
        Files.newByteChannel(file).use { channel ->
            readChannelFully(channel, ByteBuffer.wrap(headBytes), 0L)
            if (tailLen > 0) {
                readChannelFully(channel, ByteBuffer.wrap(tailBytes), size - tailLen)
            }
        }
        val headText = String(headBytes, Charsets.ISO_8859_1)
        val tailText = if (tailLen > 0) String(tailBytes, Charsets.ISO_8859_1) else ""
        require(headText.take(1024).contains("%PDF-")) { "不是有效的 PDF 文件" }

        val metaText = tailText + "\n" + headText
        val pdfTitle = extractPdfMetadataField(metaText, "Title")
            ?: extractXmpField(metaText, "dc:title")
        val pdfAuthor = extractPdfMetadataField(metaText, "Author")
            ?: extractXmpField(metaText, "dc:creator")

        val pageCount = countPdfPages(file, headText, tailText).coerceAtLeast(1)
        val title = pdfTitle?.trim()?.takeIf { it.isNotEmpty() } ?: fileTitle
        val author = pdfAuthor?.trim()?.takeIf { it.isNotEmpty() } ?: fileAuthor
        val coverSvg = LocalBookParser.generateSvgCover(title, author, badge = "PDF · $pageCount 页")
            .toByteArray(StandardCharsets.UTF_8)

        return ParsedBook(
            title = title,
            author = author,
            intro = "PDF 固定版式文档（共 $pageCount 页）",
            coverBytes = coverSvg,
            coverContentType = "image/svg+xml",
            chapters = listOf(
                ParsedChapter(
                    title = "全书（共 $pageCount 页）",
                    content = "PDF 固定版式文档，共 $pageCount 页。请在 Web PDF 阅读器或 Kindle KOReader 中查看原文件。",
                ),
            ),
            pageCount = pageCount,
        )
    }

    private fun readChannelFully(channel: java.nio.channels.SeekableByteChannel, buf: ByteBuffer, position: Long) {
        channel.position(position)
        while (buf.hasRemaining()) {
            val n = channel.read(buf)
            if (n <= 0) break
        }
    }

    private fun countPdfPages(file: Path, headText: String, tailText: String): Int {
        // 1. 优先从 /Type /Pages 节点中取最大 /Count（PDF 根页面树节点必有 /Count N）
        val pagesRegex = Regex("""/Type\s*/Pages\b[^>]*?/Count\s+(\d+)|/Count\s+(\d+)[^>]*?/Type\s*/Pages\b""")
        var maxCount = 0
        for (source in listOf(tailText, headText)) {
            pagesRegex.findAll(source).forEach { match ->
                val count = (match.groupValues[1].ifEmpty { match.groupValues[2] }).toIntOrNull() ?: 0
                if (count in 1..100_000 && count > maxCount) maxCount = count
            }
        }
        if (maxCount > 0) return maxCount

        // 2. 兼容 PDF 1.5+ /ObjStm 压缩对象流：尝试解压头部/尾部中的 FlateDecode /ObjStm 流查找 /Type /Pages /Count
        for (source in listOf(tailText, headText)) {
            if (source.contains("/ObjStm")) {
                val compressedCount = scanPdfObjStmPageCount(source, pagesRegex)
                if (compressedCount > maxCount) maxCount = compressedCount
            }
        }
        if (maxCount > 0) return maxCount

        // 3. 扫描全文件统计 /Type /Page（非 /Pages）出现次数（分块流式扫描，避免大文件占内存）
        val pageLeafRegex = Regex("""/Type\s*/Page(?![a-zA-Z])""")
        var leafCount = 0
        var overlap = ""
        val buf = ByteArray(256 * 1024)
        Files.newInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                val chunk = overlap + String(buf, 0, n, Charsets.ISO_8859_1)
                leafCount += pageLeafRegex.findAll(chunk).count()
                overlap = chunk.takeLast(24)
            }
        }
        return leafCount.coerceAtLeast(1)
    }

    private fun scanPdfObjStmPageCount(text: String, pagesRegex: Regex): Int {
        var best = 0
        var searchFrom = 0
        var streamsChecked = 0
        while (streamsChecked < 64) {
            val objStmIdx = text.indexOf("/ObjStm", searchFrom)
            if (objStmIdx < 0) break
            val streamMarker = text.indexOf("stream", objStmIdx)
            if (streamMarker < 0) break
            val endMarker = text.indexOf("endstream", streamMarker + 6)
            if (endMarker < 0) break
            searchFrom = endMarker + 9
            streamsChecked++
            var dataStart = streamMarker + 6
            if (dataStart < endMarker && text[dataStart] == '\r') dataStart++
            if (dataStart < endMarker && text[dataStart] == '\n') dataStart++
            if (endMarker <= dataStart || endMarker - dataStart > 4 * 1024 * 1024) continue
            val compressed = text.substring(dataStart, endMarker).toByteArray(Charsets.ISO_8859_1)
            val inflated = runCatching {
                val out = BoundedByteArrayOutputStream(8L * 1024 * 1024, "PDF ObjStm")
                inflateZlibInto(compressed, 0, compressed.size, out)
                String(out.toByteArray(), Charsets.ISO_8859_1)
            }.getOrNull() ?: continue
            pagesRegex.findAll(inflated).forEach { match ->
                val count = (match.groupValues[1].ifEmpty { match.groupValues[2] }).toIntOrNull() ?: 0
                if (count in 1..100_000 && count > best) best = count
            }
        }
        return best
    }

    private fun extractPdfMetadataField(text: String, key: String): String? {
        // 括号字符串：/Title (xxx)
        val parenRegex = Regex("""/$key\s*\(((?:\\.|[^\\)]){1,512})\)""")
        parenRegex.find(text)?.groupValues?.getOrNull(1)?.let { raw ->
            decodePdfLiteralString(raw)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        // 十六进制字符串：/Title <FEFF...>
        val hexRegex = Regex("""/$key\s*<([0-9A-Fa-f\s]{2,1024})>""")
        hexRegex.find(text)?.groupValues?.getOrNull(1)?.let { hex ->
            decodePdfHexString(hex)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    private fun decodePdfLiteralString(raw: String): String? {
        val out = ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                i++
                when (val next = raw[i]) {
                    'n' -> out.write('\n'.code)
                    'r' -> out.write('\r'.code)
                    't' -> out.write('\t'.code)
                    'b' -> out.write('\b'.code)
                    'f' -> out.write(0x0C)
                    '(', ')', '\\' -> out.write(next.code)
                    in '0'..'7' -> {
                        var oct = next - '0'
                        var digits = 1
                        while (digits < 3 && i + 1 < raw.length && raw[i + 1] in '0'..'7') {
                            i++
                            oct = oct * 8 + (raw[i] - '0')
                            digits++
                        }
                        out.write(oct and 0xFF)
                    }
                    '\r', '\n' -> Unit
                    else -> out.write(next.code)
                }
            } else {
                out.write(ch.code and 0xFF)
            }
            i++
        }
        return decodePdfBytes(out.toByteArray())
    }

    private fun decodePdfHexString(rawHex: String): String? {
        val clean = rawHex.filter { !it.isWhitespace() }
        if (clean.isEmpty()) return null
        val padded = if (clean.length % 2 == 1) clean + "0" else clean
        val bytes = ByteArray(padded.length / 2) { idx ->
            padded.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
        }
        return decodePdfBytes(bytes)
    }

    private fun decodePdfBytes(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        return when {
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
                String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
                String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
            bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() ->
                String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
            else -> runCatching {
                LocalBookParser.decodeText(bytes)
            }.getOrElse { String(bytes, Charsets.ISO_8859_1) }
        }.trim('\u0000', ' ', '\r', '\n').takeIf { it.isNotBlank() }
    }

    private fun extractXmpField(text: String, tag: String): String? {
        val regex = Regex("""<$tag\b[^>]*>[\s\S]{0,400}?<rdf:li[^>]*>([^<]{1,256})</rdf:li>""")
        return regex.find(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    /**
     * CBZ / CBR 漫画归档解析器：
     * - 校验并列出归档内所有图片（自然排序），提取第一页作为封面。
     * - 同时提供按页读取单张图片的能力供 Web 漫画阅读器直接浏览。
     */
    fun parseComicArchive(filename: String, file: Path, ext: String): ParsedBook {
        val (fileTitle, fileAuthor) = LocalBookParser.extractTitleAndAuthorFromFilename(filename)
        val entries = listComicImageEntries(file, ext)
        require(entries.isNotEmpty()) { "漫画归档中未找到有效图片（支持 JPG / PNG / WebP / GIF / BMP）" }

        val firstPage = readComicPageBytes(file, ext, 0)
        val coverBytes: ByteArray
        val coverContentType: String
        if (firstPage != null && firstPage.first.isNotEmpty()) {
            coverBytes = firstPage.first
            coverContentType = firstPage.second
        } else {
            coverBytes = LocalBookParser.generateSvgCover(fileTitle, fileAuthor, badge = "${ext.uppercase()} · ${entries.size} 页")
                .toByteArray(StandardCharsets.UTF_8)
            coverContentType = "image/svg+xml"
        }

        return ParsedBook(
            title = fileTitle,
            author = fileAuthor,
            intro = "本地漫画归档（${ext.uppercase()}，共 ${entries.size} 页）",
            coverBytes = coverBytes,
            coverContentType = coverContentType,
            chapters = listOf(
                ParsedChapter(
                    title = "全书（共 ${entries.size} 页）",
                    content = "本地漫画归档，共 ${entries.size} 页。请在 Web 漫画阅读器或 Kindle KOReader 中阅读。",
                ),
            ),
            pageCount = entries.size,
        )
    }

    fun listComicImageEntries(file: Path, ext: String, versionKey: String? = null): List<String> {
        val norm = LocalBookFormats.normalizeExtension(ext) ?: return emptyList()
        val cacheKey = if (!versionKey.isNullOrBlank()) {
            "$norm:$versionKey"
        } else {
            val size = runCatching { Files.size(file) }.getOrDefault(0L)
            val mtime = runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrDefault(0L)
            "$norm:${file.toAbsolutePath().normalize()}:$size:$mtime"
        }
        comicIndexCache[cacheKey]?.let { return it }

        val sorted = if (norm == "cbz" || isZipFile(file)) {
            ZipFile(file.toFile()).use { zip ->
                val list = mutableListOf<String>()
                var count = 0
                val enumeration = zip.entries()
                while (enumeration.hasMoreElements()) {
                    val entry = enumeration.nextElement()
                    count++
                    require(count <= LocalBookFormats.MAX_ZIP_ENTRIES) { "归档条目数超过安全上限" }
                    if (!entry.isDirectory && isComicImageName(entry.name)) {
                        list.add(entry.name)
                    }
                }
                list.sortedWith(NATURAL_PATH_COMPARATOR)
            }
        } else if (norm == "cbr") {
            Archive(file.toFile()).use { archive ->
                val list = mutableListOf<String>()
                var count = 0
                for (header in archive.fileHeaders) {
                    count++
                    require(count <= LocalBookFormats.MAX_ZIP_ENTRIES) { "归档条目数超过安全上限" }
                    val name = header.fileName
                    if (!header.isDirectory && isComicImageName(name)) {
                        list.add(name)
                    }
                }
                list.sortedWith(NATURAL_PATH_COMPARATOR)
            }
        } else {
            emptyList()
        }
        comicIndexCache[cacheKey] = sorted
        return sorted
    }

    fun readComicPageBytes(file: Path, ext: String, pageIndex: Int, versionKey: String? = null): Pair<ByteArray, String>? {
        if (pageIndex < 0) return null
        val entries = listComicImageEntries(file, ext, versionKey)
        val targetName = entries.getOrNull(pageIndex) ?: return null
        val norm = LocalBookFormats.normalizeExtension(ext) ?: return null
        comicExtractSemaphore.acquire()
        return try {
            if (norm == "cbz" || isZipFile(file)) {
                ZipFile(file.toFile()).use { zip ->
                    val entry = zip.getEntry(targetName) ?: return null
                    val bytes = zip.getInputStream(entry).use { readBoundedBytes(it, LocalBookFormats.MAX_ZIP_SINGLE_ENTRY_BYTES) }
                    val mime = detectImageMime(bytes) ?: mimeByImageExt(targetName)
                    bytes to mime
                }
            } else if (norm == "cbr") {
                Archive(file.toFile()).use { archive ->
                    val header = archive.fileHeaders.firstOrNull { it.fileName == targetName } ?: return null
                    val out = BoundedByteArrayOutputStream(LocalBookFormats.MAX_ZIP_SINGLE_ENTRY_BYTES, "单页漫画图片")
                    archive.extractFile(header, out)
                    val bytes = out.toByteArray()
                    val mime = detectImageMime(bytes) ?: mimeByImageExt(targetName)
                    bytes to mime
                }
            } else {
                null
            }
        } finally {
            comicExtractSemaphore.release()
        }
    }

    private fun isZipFile(file: Path): Boolean {
        val header = ByteArray(4)
        Files.newInputStream(file).use { input ->
            if (input.read(header) < 4) return false
        }
        return header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
            ((header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) ||
                (header[2] == 0x05.toByte() && header[3] == 0x06.toByte()))
    }

    private fun isComicImageName(name: String): Boolean {
        val normalized = name.replace('\\', '/')
        if (normalized.startsWith("__MACOSX/") || normalized.contains("/__MACOSX/")) return false
        val base = normalized.substringAfterLast('/')
        if (base.isBlank() || base.startsWith(".")) return false
        val ext = base.substringAfterLast('.', "").lowercase()
        return ext in IMAGE_EXTENSIONS
    }

    private fun mimeByImageExt(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        else -> "image/jpeg"
    }

    fun detectImageMime(bytes: ByteArray): String? {
        if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) {
            return "image/jpeg"
        }
        if (bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) {
            return "image/png"
        }
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            return "image/webp"
        }
        if (bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte()
        ) {
            return "image/gif"
        }
        if (bytes.size >= 2 && bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte()) {
            return "image/bmp"
        }
        return null
    }

    internal fun readBoundedBytes(input: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            require(total <= maxBytes) { "压缩包单文件超出安全大小限制（${maxBytes / 1024 / 1024} MiB）" }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** 自然排序（让 page2.jpg 排在 page10.jpg 前面） */
    private val NATURAL_PATH_COMPARATOR = Comparator<String> { a, b ->
        val la = a.replace('\\', '/').lowercase()
        val lb = b.replace('\\', '/').lowercase()
        var ia = 0
        var ib = 0
        while (ia < la.length && ib < lb.length) {
            val ca = la[ia]
            val cb = lb[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var naEnd = ia
                while (naEnd < la.length && la[naEnd].isDigit()) naEnd++
                var nbEnd = ib
                while (nbEnd < lb.length && lb[nbEnd].isDigit()) nbEnd++
                val sa = la.substring(ia, naEnd).trimStart('0').ifEmpty { "0" }
                val sb = lb.substring(ib, nbEnd).trimStart('0').ifEmpty { "0" }
                if (sa.length != sb.length) return@Comparator sa.length.compareTo(sb.length)
                val cmp = sa.compareTo(sb)
                if (cmp != 0) return@Comparator cmp
                if ((naEnd - ia) != (nbEnd - ib)) return@Comparator (naEnd - ia).compareTo(nbEnd - ib)
                ia = naEnd
                ib = nbEnd
            } else {
                if (ca != cb) return@Comparator ca.compareTo(cb)
                ia++
                ib++
            }
        }
        la.length.compareTo(lb.length)
    }
}
