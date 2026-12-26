package io.legado.server

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * 本地电子书格式定义、魔数校验、体积上限与分发模式规则（唯一事实源）。
 *
 * 约定：
 * - `deliveryMode = "raw_file"`：向 Kindle 直接分发原始上传文件（保留插图、原排版与原目录），
 *   EPUB / MOBI / AZW / AZW3 / PDF / CBZ / CBR 默认启用。
 * - `deliveryMode = "parsed_epub"`：将服务端解析出的文本章节重新打包为干净纯文本 EPUB，
 *   TXT / UMD 必须使用该模式，EPUB / MOBI / AZW / AZW3 可在上传或书籍信息中按需切换。
 */
object LocalBookFormats {
    const val DELIVERY_RAW_FILE = "raw_file"
    const val DELIVERY_PARSED_EPUB = "parsed_epub"

    const val DUPLICATE_SKIP = "skip"
    const val DUPLICATE_REPLACE = "replace"
    const val DUPLICATE_KEEP_BOTH = "keep_both"

    const val MAX_TEXT_BYTES = 50L * 1024 * 1024        // 50 MiB: TXT / UMD
    const val MAX_EBOOK_BYTES = 150L * 1024 * 1024      // 150 MiB: EPUB / MOBI / AZW / AZW3
    const val MAX_FIXED_MEDIA_BYTES = 250L * 1024 * 1024 // 250 MiB: PDF / CBZ / CBR

    /** Zip 解压安全上限（防 Zip Bomb） */
    const val MAX_ZIP_ENTRIES = 10_000
    const val MAX_ZIP_EXPANDED_BYTES = 512L * 1024 * 1024
    const val MAX_ZIP_SINGLE_ENTRY_BYTES = 64L * 1024 * 1024

    val SUPPORTED_EXTENSIONS: Set<String> = setOf(
        "txt", "text", "epub", "mobi", "azw", "azw3", "umd", "pdf", "cbz", "cbr",
    )

    val RAW_DELIVERY_EXTENSIONS: Set<String> = setOf(
        "epub", "mobi", "azw", "azw3", "pdf", "cbz", "cbr",
    )

    val REPACKABLE_EXTENSIONS: Set<String> = setOf(
        "txt", "epub", "mobi", "azw", "azw3", "umd",
    )

    val FIXED_LAYOUT_EXTENSIONS: Set<String> = setOf(
        "pdf", "cbz", "cbr",
    )

    val COMIC_ARCHIVE_EXTENSIONS: Set<String> = setOf(
        "cbz", "cbr",
    )

    const val SUPPORTED_FORMATS_LABEL = "TXT / EPUB / MOBI / AZW3 / UMD / PDF / CBZ / CBR"

    fun normalizeExtension(filenameOrExt: String?): String? {
        if (filenameOrExt.isNullOrBlank()) return null
        val trimmed = filenameOrExt.trim().lowercase()
        val raw = if ('.' in trimmed) trimmed.substringAfterLast('.') else trimmed
        return when (raw) {
            "text" -> "txt"
            in SUPPORTED_EXTENSIONS -> raw
            else -> null
        }
    }

    fun isSupported(filename: String): Boolean = normalizeExtension(filename) != null

    fun supportsRawDelivery(ext: String?): Boolean = normalizeExtension(ext) in RAW_DELIVERY_EXTENSIONS

    fun supportsRepack(ext: String?): Boolean = normalizeExtension(ext) in REPACKABLE_EXTENSIONS

    fun isFixedLayout(ext: String?): Boolean = normalizeExtension(ext) in FIXED_LAYOUT_EXTENSIONS

    fun isComicArchive(ext: String?): Boolean = normalizeExtension(ext) in COMIC_ARCHIVE_EXTENSIONS

    fun defaultDeliveryMode(ext: String?): String =
        if (supportsRawDelivery(ext)) DELIVERY_RAW_FILE else DELIVERY_PARSED_EPUB

    fun resolveDeliveryMode(ext: String?, requested: String?): String {
        val normalizedExt = normalizeExtension(ext)
        val trimmed = requested?.trim()?.lowercase()
        return when {
            trimmed == DELIVERY_PARSED_EPUB && supportsRepack(normalizedExt) -> DELIVERY_PARSED_EPUB
            trimmed == DELIVERY_RAW_FILE && supportsRawDelivery(normalizedExt) -> DELIVERY_RAW_FILE
            else -> defaultDeliveryMode(normalizedExt)
        }
    }

    fun normalizeDuplicateAction(requested: String?): String = when (requested?.trim()?.lowercase()) {
        DUPLICATE_REPLACE -> DUPLICATE_REPLACE
        DUPLICATE_KEEP_BOTH -> DUPLICATE_KEEP_BOTH
        else -> DUPLICATE_SKIP
    }

    fun maxBytesFor(ext: String?): Long = when (normalizeExtension(ext)) {
        "txt", "umd" -> MAX_TEXT_BYTES
        "epub", "mobi", "azw", "azw3" -> MAX_EBOOK_BYTES
        "pdf", "cbz", "cbr" -> MAX_FIXED_MEDIA_BYTES
        else -> MAX_EBOOK_BYTES
    }

    fun mediaTypeFor(ext: String?): String = when (normalizeExtension(ext)) {
        "epub" -> "application/epub+zip"
        "mobi" -> "application/x-mobipocket-ebook"
        "azw" -> "application/vnd.amazon.ebook"
        "azw3" -> "application/vnd.amazon.mobi8-ebook"
        "pdf" -> "application/pdf"
        "cbz" -> "application/vnd.comicbook+zip"
        "cbr" -> "application/vnd.comicbook-rar"
        "umd" -> "application/x-umd"
        "txt" -> "text/plain; charset=utf-8"
        else -> "application/octet-stream"
    }

    /**
     * 校验文件头魔数，防止把错误格式或伪造后缀的文件导入成乱码书籍。
     * 返回 null 表示校验通过，返回非空字符串为可读错误信息。
     */
    fun validateMagicBytes(ext: String, header: ByteArray, totalSize: Long): String? {
        if (totalSize <= 0L || header.isEmpty()) return "文件内容为空"
        val norm = normalizeExtension(ext) ?: return "不支持的格式（仅支持 $SUPPORTED_FORMATS_LABEL）"
        return when (norm) {
            "epub", "cbz" -> {
                val isZip = header.size >= 4 &&
                    header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
                    ((header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) ||
                        (header[2] == 0x05.toByte() && header[3] == 0x06.toByte()))
                if (isZip) null else "文件头不是有效的 ZIP/EPUB 容器（${norm.uppercase()}）"
            }
            "cbr" -> {
                val isRar4 = header.size >= 7 &&
                    header[0] == 0x52.toByte() && header[1] == 0x61.toByte() &&
                    header[2] == 0x72.toByte() && header[3] == 0x21.toByte() &&
                    header[4] == 0x1A.toByte() && header[5] == 0x07.toByte() &&
                    header[6] == 0x00.toByte()
                val isRar5 = header.size >= 8 &&
                    header[0] == 0x52.toByte() && header[1] == 0x61.toByte() &&
                    header[2] == 0x72.toByte() && header[3] == 0x21.toByte() &&
                    header[4] == 0x1A.toByte() && header[5] == 0x07.toByte() &&
                    header[6] == 0x01.toByte() && header[7] == 0x00.toByte()
                val isZipFallback = header.size >= 4 &&
                    header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
                    header[2] == 0x03.toByte() && header[3] == 0x04.toByte()
                if (isRar4 || isRar5 || isZipFallback) null else "文件头不是有效的 RAR 漫画归档（CBR）"
            }
            "pdf" -> {
                // PDF 规范允许 %PDF- 出现在前 1024 字节内
                val limit = header.size.coerceAtMost(1024)
                val prefix = String(header, 0, limit, Charsets.ISO_8859_1)
                if (prefix.contains("%PDF-")) null else "文件头不是有效的 PDF 文档"
            }
            "mobi", "azw", "azw3" -> {
                if (header.size < 68) return "文件过小，不是有效的 MOBI/AZW3 电子书"
                val ident = String(header, 60, 8, Charsets.ISO_8859_1)
                if (ident == "BOOKMOBI" || ident == "TEXtREAd") null
                else "文件头标识不是有效的 MOBI/AZW3 电子书（$ident）"
            }
            "umd" -> {
                val isUmd = header.size >= 4 &&
                    header[0] == 0x89.toByte() && header[1] == 0x9B.toByte() &&
                    header[2] == 0x9A.toByte() && header[3] == 0xDE.toByte()
                if (isUmd) null else "文件头不是有效的 UMD 电子书"
            }
            "txt" -> validateTxtHeader(header)
            else -> "不支持的格式"
        }
    }

    private fun validateTxtHeader(header: ByteArray): String? {
        // UTF-16 BOM 直接放行
        if (header.size >= 2) {
            val b0 = header[0].toInt() and 0xFF
            val b1 = header[1].toInt() and 0xFF
            if ((b0 == 0xFE && b1 == 0xFF) || (b0 == 0xFF && b1 == 0xFE)) return null
        }
        if (header.size >= 4) {
            if (header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() && header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) {
                return "该文件实际为 ZIP/压缩包，请勿按 TXT 导入"
            }
            if (header[0] == 0x25.toByte() && header[1] == 0x50.toByte() && header[2] == 0x44.toByte() && header[3] == 0x46.toByte()) {
                return "该文件实际为 PDF，请使用 .pdf 扩展名导入"
            }
            if (header[0] == 0x89.toByte() && header[1] == 0x50.toByte() && header[2] == 0x4E.toByte() && header[3] == 0x47.toByte()) {
                return "该文件实际为 PNG 图片，不是纯文本电子书"
            }
            if (header[0] == 0x7F.toByte() && header[1] == 0x45.toByte() && header[2] == 0x4C.toByte() && header[3] == 0x46.toByte()) {
                return "该文件为二进制可执行文件，不是纯文本电子书"
            }
        }
        if (header.size >= 3 &&
            header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte() && header[2] == 0xFF.toByte()
        ) {
            return "该文件实际为 JPEG 图片，不是纯文本电子书"
        }
        val sampleLen = header.size.coerceAtMost(4096)
        var nulCount = 0
        for (i in 0 until sampleLen) {
            if (header[i] == 0.toByte()) nulCount++
        }
        // 非 UTF-16 BOM 的文本文件若包含大量 NUL 字节，基本是二进制文件
        if (nulCount > 4 && nulCount * 10 > sampleLen) {
            return "检测到二进制内容，不能按 TXT 导入"
        }
        return null
    }

    private val STRICT_BOOK_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")

    fun isValidBookId(bookId: String?): Boolean =
        !bookId.isNullOrBlank() && STRICT_BOOK_ID_REGEX.matches(bookId)

    /**
     * 在 `local_books` 目录定位 `<bookId>.<ext>` 原始文件。
     * 先按已知 ext 精确匹配，找不到再扫 `<bookId>.*`。
     * 严格校验规范化路径归属目录且拒绝符号链接。
     */
    fun findLocalBookFile(localBooksDirectory: Path, bookId: String, preferredExt: String? = null): Path? {
        if (!isValidBookId(bookId)) return null
        val root = localBooksDirectory.toAbsolutePath().normalize()
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return null

        fun safeRegular(candidate: Path): Path? {
            val normalized = candidate.toAbsolutePath().normalize()
            if (!normalized.startsWith(root)) return null
            if (!Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) return null
            return normalized
        }

        val normExt = normalizeExtension(preferredExt)
        if (normExt != null) {
            safeRegular(root.resolve("$bookId.$normExt"))?.let { return it }
            if (normExt == "txt") {
                safeRegular(root.resolve("$bookId.text"))?.let { return it }
            }
        }
        return Files.list(root).use { stream ->
            stream.filter { path ->
                val name = path.fileName.toString()
                name.startsWith("$bookId.") &&
                    !name.endsWith(".rollback") &&
                    !name.endsWith(".tmp") &&
                    safeRegular(path) != null
            }.findFirst().orElse(null)
        }?.toAbsolutePath()?.normalize()
    }

    /** 从 `local://<bookId>` 严格提取合法 `bookId`（拒绝额外路径段与非法字符）。 */
    fun extractBookId(bookUrl: String): String? {
        if (!bookUrl.startsWith("local://")) return null
        val id = bookUrl.removePrefix("local://")
        if ('/' in id || '\\' in id) return null
        return id.takeIf(::isValidBookId)
    }
}
