package io.legado.server

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.jsoup.Jsoup
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class BookMeta(
    val title: String,
    val author: String,
    val intro: String,
)

internal data class ImageAsset(val entryName: String, val mediaType: String)
internal data class EpubBody(val text: String, val images: Map<String, ImageAsset?>)

internal object EpubWriter {
    private const val CHAPTERS_PER_FILE = 128
    private val titleBreak = Regex("\\s+")
    private val chapterTemplate by lazy { asset("chapter.html").decodeToString() }
    private val introTemplate by lazy { asset("intro.html").decodeToString() }
    private val coverTemplate by lazy { asset("cover.html").decodeToString() }
    private val mainCss by lazy { asset("main.css") }
    private val fontsCss by lazy { asset("fonts.css") }
    private val logo by lazy { asset("logo.png") }

    private fun asset(name: String): ByteArray =
        javaClass.getResourceAsStream("/epub/$name")?.use { it.readBytes() }
            ?: throw BookExportException(500, "epub_asset_missing", "EPUB 资源缺失：$name")

    private fun chapterHref(index: Int, kindle: Boolean): String =
        if (kindle) "Text/chunk-${index / CHAPTERS_PER_FILE}.xhtml#chapter-$index"
        else "Text/chapter_$index.html"

    suspend fun write(
        output: Path,
        workspace: Path,
        book: BookMeta,
        chapters: List<Chapter>,
        cover: ImageAsset?,
        metadataDate: String,
        hierarchy: Boolean = false,
        kindleBookId: String? = null,
        readBody: suspend (Int) -> EpubBody,
    ) {
        val kindle = kindleBookId != null
        val identifier = kindleBookId?.let { "urn:legado:$it" } ?: UUID.randomUUID().toString()
        val temporary = Files.createTempFile(output.parent, ".epub-", ".tmp")
        try {
            ZipOutputStream(Files.newOutputStream(temporary)).use { zip ->
                val manifest = StringBuilder()
                val spine = StringBuilder()
                fun entry(name: String, bytes: ByteArray, stored: Boolean = false) {
                    zip.putNextEntry(ZipEntry(name).apply {
                        time = 0
                        if (stored) {
                            method = ZipEntry.STORED
                            size = bytes.size.toLong()
                            compressedSize = size
                            crc = CRC32().apply { update(bytes) }.value
                        }
                    })
                    zip.write(bytes)
                    zip.closeEntry()
                }
                fun resource(id: String, href: String, mediaType: String, bytes: ByteArray, properties: String = "") {
                    val attributes = if (properties.isBlank()) "" else " properties=\"$properties\""
                    manifest.appendLine("""  <item id="$id" href="${xmlEscape(href)}" media-type="${xmlEscape(mediaType)}"$attributes/>""")
                    entry("OEBPS/$href", bytes)
                }
                fun image(id: String, asset: ImageAsset) {
                    val properties = if (kindle && id == "cover") "cover-image" else ""
                    resource(id, asset.entryName, asset.mediaType, Files.readAllBytes(workspace.resolve(asset.entryName)), properties)
                }
                fun page(id: String, href: String, text: String) {
                    resource(id, href, "application/xhtml+xml", text.encodeToByteArray())
                    spine.appendLine("""  <itemref idref="$id"/>""")
                }

                entry("mimetype", "application/epub+zip".encodeToByteArray(), stored = true)
                entry("META-INF/container.xml", """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
 <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>""".encodeToByteArray())
                resource("fonts", "Styles/fonts.css", "text/css", fontsCss)
                resource("main", "Styles/main.css", "text/css", mainCss)
                resource("logo", "Images/logo.png", "image/png", logo)
                cover?.let { image("cover", it) }
                val coverImage = cover?.let {
                    """<div class="pic"><img src="../${it.entryName}" alt="封面" style="width: 100%; height: auto;"/></div>"""
                }.orEmpty()
                page("cover-page", "Text/cover.html", coverTemplate
                    .replace("{cover}", coverImage)
                    .replace("{name}", xmlEscape(book.title))
                    .replace("{author}", xmlEscape(book.author)))
                if (!kindle || book.intro.isNotBlank()) {
                    val intro = book.intro.lineSequence().filter { it.isNotBlank() }
                        .joinToString("") { "<p>${xmlEscape(it.trim())}</p>" }
                    page("intro", "Text/intro.html", introTemplate.replace("{intro}", intro))
                }

                val images = linkedMapOf<String, ImageAsset>()
                val chunkSize = if (kindle) CHAPTERS_PER_FILE else 1
                for (start in chapters.indices step chunkSize) {
                    val sections = StringBuilder()
                    for (index in start until minOf(start + chunkSize, chapters.size)) {
                        currentCoroutineContext().ensureActive()
                        val body = readBody(index)
                        val title = chapters[index].title.replace("🔒", "").ifBlank { "未命名章节" }
                        val heading = xmlEscape(title).replaceFirst(titleBreak, "</span><br />")
                        val label = if (heading.contains("</span>")) """<span class="chapter-sequence-number">$heading""" else heading
                        if (kindle) sections.append("""<section id="chapter-$index">""")
                        sections.append("""<h2 class="head">$label</h2>""")
                        renderBody(sections, body)
                        if (kindle) sections.append("</section>")
                        body.images.values.filterNotNull().forEach { images[it.entryName] = it }
                    }
                    val html = chapterTemplate.replace("{content}", sections.toString())
                    page("chapter_$start", chapterHref(start, kindle).substringBefore('#'), html)
                }
                images.values.sortedBy { it.entryName }.forEachIndexed { index, asset -> image("image_$index", asset) }
                val ncx = buildNcx(identifier, book.title, book.author, chapters, kindle, hierarchy)
                resource("ncx", "toc.ncx", "application/x-dtbncx+xml", ncx.encodeToByteArray())
                if (kindle) {
                    val links = chapters.mapIndexed { index, chapter ->
                        """<li><a href="${chapterHref(index, true)}">${xmlEscape(chapter.title)}</a></li>"""
                    }.joinToString("")
                    val nav = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<head><title>目录</title></head><body><nav epub:type="toc"><ol>$links</ol></nav></body></html>"""
                    resource("nav", "nav.xhtml", "application/xhtml+xml", nav.encodeToByteArray(), "nav")
                }
                val date = Instant.parse(metadataDate).atZone(ZoneId.systemDefault()).toLocalDate()
                val modified = if (kindle) """<meta property="dcterms:modified">$metadataDate</meta>""" else ""
                val version = if (kindle) "3.0" else "2.0"
                val coverMetadata = if (cover == null) "" else """<meta name="cover" content="cover"/>"""
                val idAttributes = if (kindle) "" else " opf:scheme=\"UUID\""
                val authorAttributes = if (kindle) "" else " opf:role=\"aut\" opf:file-as=\"${xmlEscape(book.author)}, \""
                val opf = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="$version" unique-identifier="book-id" xml:lang="zh">
 <metadata xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf">
  <dc:identifier id="book-id"$idAttributes>${xmlEscape(identifier)}</dc:identifier>
  <dc:title>${xmlEscape(book.title)}</dc:title>
  <dc:description>${xmlEscape(book.intro)}</dc:description>
  <dc:publisher>Legado</dc:publisher>
  <dc:creator$authorAttributes>${xmlEscape(book.author)}</dc:creator>
  <dc:language>zh</dc:language>
  <dc:date>$date</dc:date>$modified$coverMetadata
  <meta name="generator" content="Ag2S EpubLib"/>
  <meta name="duokan-body-font" content="DK-SONGTI"/>
 </metadata>
 <manifest>
$manifest </manifest>
 <spine toc="ncx">
$spine </spine>
 <guide><reference type="cover" title="cover" href="Text/cover.html"/></guide>
</package>"""
                entry("OEBPS/content.opf", opf.encodeToByteArray())
            }
            Files.move(temporary, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun renderBody(output: StringBuilder, body: EpubBody) {
        for (line in body.text.lineSequence()) {
            val value = line.trim()
            if (value.isEmpty()) continue
            val standalone = IllustrationMarkup.IMG_TAG.matches(value)
            if (!standalone) output.append("<p>")
            var offset = 0
            for (match in IllustrationMarkup.IMG_TAG.findAll(value)) {
                output.append(xmlEscape(value.substring(offset, match.range.first)))
                val element = Jsoup.parseBodyFragment(match.value).selectFirst("img")
                val alt = xmlEscape(element?.attr("alt").orEmpty())
                val image = body.images[element?.attr("src")?.trim()]
                if (image != null) {
                    if (standalone) output.append("""<div class="duokan-image-single">""")
                    output.append("""<img class="picture-80" src="../${image.entryName}" alt="$alt"/>""")
                    if (standalone) output.append("</div>")
                } else {
                    output.append("<span>").append(alt.ifBlank { "［插图缺失］" }).append("</span>")
                }
                offset = match.range.last + 1
            }
            output.append(xmlEscape(value.substring(offset)))
            if (!standalone) output.append("</p>")
        }
    }

    private fun buildNcx(
        identifier: String,
        bookTitle: String,
        author: String,
        pages: List<Chapter>,
        kindle: Boolean,
        hierarchy: Boolean,
    ): String {
        var playOrder = 0
        fun nextOrder(): Int = ++playOrder
        fun leafNavPoint(title: String, href: String): String {
            val order = nextOrder()
            return """ <navPoint id="nav-point-$order" playOrder="$order" class="chapter"><navLabel><text>${xmlEscape(title)}</text></navLabel><content src="$href"/></navPoint>"""
        }
        val root = StringBuilder()
        if (!kindle) {
            root.append(leafNavPoint("封面", "Text/cover.html")).append('\n')
            root.append(leafNavPoint("内容简介", "Text/intro.html")).append('\n')
        }
        if (!hierarchy) {
            pages.forEachIndexed { index, page ->
                root.append(leafNavPoint(page.title, chapterHref(index, kindle))).append('\n')
            }
        } else {
            var index = 0
            while (index < pages.size) {
                val page = pages[index]
                if (!page.isVolume) {
                    root.append(leafNavPoint(page.title, chapterHref(index, kindle))).append('\n')
                    index++
                    continue
                }
                val volumeOrder = nextOrder()
                val children = StringBuilder()
                var child = index + 1
                while (child < pages.size && !pages[child].isVolume) {
                    val value = pages[child]
                    children.append("  ")
                        .append(leafNavPoint(value.title, chapterHref(child, kindle)))
                        .append('\n')
                    child++
                }
                root.append(""" <navPoint id="nav-point-$volumeOrder" playOrder="$volumeOrder" class="chapter"><navLabel><text>${xmlEscape(page.title)}</text></navLabel><content src="${chapterHref(index, kindle)}"/>
${children.toString().trimEnd()}
 </navPoint>""").append('\n')
                index = child
            }
        }
        val depth = if (hierarchy && pages.any { it.isVolume }) 2 else 1
        return """<?xml version="1.0" encoding="UTF-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
 <head>
  <meta name="dtb:UUID" content="${xmlEscape(identifier)}"/>
  <meta name="dtb:generator" content="Ag2S EpubLib"/>
  <meta name="dtb:depth" content="$depth"/>
  <meta name="dtb:totalPageCount" content="0"/>
  <meta name="dtb:maxPageNumber" content="0"/>
 </head>
 <docTitle><text>${xmlEscape(bookTitle)}</text></docTitle>
 <docAuthor><text>${xmlEscape(author)}, </text></docAuthor>
 <navMap>
${root.toString().trimEnd()}
 </navMap>
</ncx>
"""
    }

    private fun xmlEscape(raw: String): String = buildString(raw.length + 16) {
        var index = 0
        while (index < raw.length) {
            val codePoint = raw.codePointAt(index)
            index += Character.charCount(codePoint)
            val valid = codePoint == 0x09 || codePoint == 0x0A || codePoint == 0x0D ||
                codePoint in 0x20..0xD7FF || codePoint in 0xE000..0xFFFD ||
                codePoint in 0x10000..0x10FFFF
            if (!valid) continue
            when (codePoint) {
                '&'.code -> append("&amp;")
                '<'.code -> append("&lt;")
                '>'.code -> append("&gt;")
                '"'.code -> append("&quot;")
                '\''.code -> append("&apos;")
                else -> appendCodePoint(codePoint)
            }
        }
    }
}
