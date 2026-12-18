package io.legado.server

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.safety.Cleaner
import org.jsoup.safety.Safelist
import java.net.URI

/**
 * RSS 正文 HTML 白名单清理与安全沙箱包装器。
 *
 * Phase 1 在服务端用 Jsoup 白名单剥离脚本、事件处理属性、表单、`iframe`、`object`、`embed`
 * 及危险 URL scheme，并将 `<a>` 与图片资源 (`<img src/srcset>`、`<picture><source srcset>`、
 * `data-src` / `data-original` / `data-lazy-src` / `data-srcset`) 重写为受控代理路径。
 * 最终包装为带严格 CSP 的 `srcdoc` 文档，配合前端空 `sandbox=""` 隔离执行。
 */
object RssHtmlSanitizer {
    private val LAZY_SRC_ATTRS = listOf("data-src", "data-original", "data-lazy-src")
    private val LAZY_SRCSET_ATTRS = listOf("data-srcset")

    private val RSS_SAFELIST: Safelist = Safelist.relaxed()
        .addTags(
            "article", "aside", "details", "figcaption", "figure", "footer", "header",
            "main", "mark", "nav", "picture", "section", "source", "summary", "time", "hr",
        )
        .addAttributes(":all", "class")
        .addAttributes("img", "src", "alt", "title", "width", "height", "srcset", "sizes", "loading")
        .addAttributes("source", "srcset", "sizes", "type", "media")
        .addAttributes("a", "href", "title", "target", "rel")
        .addAttributes("td", "colspan", "rowspan")
        .addAttributes("th", "colspan", "rowspan")
        .removeProtocols("a", "href", "ftp", "mailto")
        .addProtocols("a", "href", "http", "https")
        .addProtocols("img", "src", "http", "https", "data")

    fun sanitizeAndWrap(
        rawHtml: String,
        articleUrl: String,
        loadWithBaseUrl: Boolean,
        customStyle: String?,
        rewriteImageUrl: (String) -> String?,
    ): String {
        val resolveBase = if (loadWithBaseUrl) articleUrl.takeIf { it.isNotBlank() } else null
        val dirty = Jsoup.parse(rawHtml, resolveBase.orEmpty())
        dirty.select("script, style, iframe, frame, frameset, object, embed, applet, form, input, button, textarea, select, meta, link, base, noscript").remove()

        // 1) 在 Cleaner 之前展开受支持白名单内的懒加载属性
        dirty.select("img").forEach { img ->
            val currentSrc = img.attr("src").trim()
            if (currentSrc.isEmpty() || currentSrc.startsWith("data:image/svg", ignoreCase = true) || currentSrc.contains("blank", ignoreCase = true)) {
                val lazy = LAZY_SRC_ATTRS.firstNotNullOfOrNull { attr -> img.attr(attr).trim().takeIf { it.isNotEmpty() } }
                if (lazy != null) img.attr("src", lazy)
            }
            if (img.attr("srcset").isBlank()) {
                val lazySet = LAZY_SRCSET_ATTRS.firstNotNullOfOrNull { attr -> img.attr(attr).trim().takeIf { it.isNotEmpty() } }
                if (lazySet != null) img.attr("srcset", lazySet)
            }
        }
        dirty.select("picture source").forEach { source ->
            if (source.attr("srcset").isBlank()) {
                val lazySet = LAZY_SRCSET_ATTRS.firstNotNullOfOrNull { attr -> source.attr(attr).trim().takeIf { it.isNotEmpty() } }
                if (lazySet != null) source.attr("srcset", lazySet)
            }
        }

        // 2) 解析链接为受许可的绝对地址（loadWithBaseUrl=false 时不按 articleUrl 补全相对路径）
        dirty.select("a[href]").forEach { a ->
            val resolved = resolveHttpUrl(resolveBase, a.attr("href"))
            if (resolved == null) {
                a.removeAttr("href")
            } else {
                a.attr("href", resolved)
            }
        }
        dirty.select("img").forEach { img ->
            val resolved = resolveImageCandidate(resolveBase, img.attr("src"))
            if (resolved == null) {
                img.removeAttr("src")
            } else {
                img.attr("src", resolved)
            }
            val cleanedSet = filterSrcsetUrls(img.attr("srcset"), resolveBase)
            if (cleanedSet == null) img.removeAttr("srcset") else img.attr("srcset", cleanedSet)
        }
        dirty.select("picture source").forEach { srcEl ->
            val cleanedSet = filterSrcsetUrls(srcEl.attr("srcset"), resolveBase)
            if (cleanedSet == null) srcEl.removeAttr("srcset") else srcEl.attr("srcset", cleanedSet)
        }

        // 3) 白名单清理（先于本地代理路径重写执行，防止 Cleaner 用 articleUrl baseUri 改写 `/api/rss/images/...`）
        val cleanDoc: Document = Cleaner(RSS_SAFELIST).clean(dirty)
        cleanDoc.outputSettings().prettyPrint(false)

        // 4) 将清理存活的外部图片重写为受控本地代理路径 `/api/rss/images/{token}`
        cleanDoc.select("img").forEach { img ->
            val src = img.attr("src").trim()
            if (src.isNotEmpty() && !src.startsWith("data:", ignoreCase = true)) {
                val proxied = rewriteImageUrl(src)
                if (proxied != null) img.attr("src", proxied) else img.removeAttr("src")
            }
            rewriteSrcsetAttr(img, rewriteImageUrl)
            if (!img.hasAttr("loading")) img.attr("loading", "lazy")
        }
        cleanDoc.select("picture source").forEach { srcEl ->
            rewriteSrcsetAttr(srcEl, rewriteImageUrl)
        }
        cleanDoc.select("a[href]").forEach { a ->
            a.attr("target", "_blank")
            a.attr("rel", "noopener noreferrer")
        }

        val safeCustomCss = sanitizeCustomCss(customStyle)
        val bodyHtml = cleanDoc.body().html()
        return buildString {
            append("<!doctype html><html><head><meta charset=\"utf-8\">")
            append(
                "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; img-src 'self' data:; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none';\">",
            )
            append("<style>")
            append(DEFAULT_READER_CSS)
            if (safeCustomCss.isNotEmpty()) {
                append('\n')
                append(safeCustomCss)
            }
            append("</style></head><body>")
            append(bodyHtml)
            append("</body></html>")
        }
    }

    private fun filterSrcsetUrls(raw: String, baseUrl: String?): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val candidates = trimmed.split(',').mapNotNull { part ->
            val tokens = part.trim().split(Regex("\\s+"), limit = 2)
            val candidateUrl = tokens.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val resolved = resolveHttpUrl(baseUrl, candidateUrl) ?: return@mapNotNull null
            val descriptor = tokens.getOrNull(1)?.takeIf { it.isNotBlank() }
            if (descriptor != null) "$resolved $descriptor" else resolved
        }
        return candidates.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    private fun rewriteSrcsetAttr(el: Element, rewriteImageUrl: (String) -> String?) {
        val raw = el.attr("srcset").trim()
        if (raw.isEmpty()) return
        val candidates = raw.split(',').mapNotNull { part ->
            val tokens = part.trim().split(Regex("\\s+"), limit = 2)
            val candidateUrl = tokens.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val proxied = rewriteImageUrl(candidateUrl) ?: return@mapNotNull null
            val descriptor = tokens.getOrNull(1)?.takeIf { it.isNotBlank() }
            if (descriptor != null) "$proxied $descriptor" else proxied
        }
        if (candidates.isEmpty()) el.removeAttr("srcset") else el.attr("srcset", candidates.joinToString(", "))
    }

    private fun resolveHttpUrl(baseUrl: String?, raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        if (lower.startsWith("javascript:") || lower.startsWith("vbscript:") || lower.startsWith("data:")) {
            return null
        }
        val uri = if (baseUrl.isNullOrBlank()) {
            runCatching { URI(trimmed) }.getOrNull()
        } else {
            runCatching { URI(baseUrl).resolve(trimmed) }.getOrNull()
        } ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        return if (scheme == "http" || scheme == "https") uri.toString() else null
    }

    private fun resolveImageCandidate(baseUrl: String?, raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("data:image/", ignoreCase = true) && !trimmed.startsWith("data:image/svg", ignoreCase = true)) {
            return trimmed
        }
        return resolveHttpUrl(baseUrl, trimmed)
    }

    private fun sanitizeCustomCss(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw
            .replace(Regex("</?style[^>]*>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("@import[^;]*;?", RegexOption.IGNORE_CASE), "")
            .replace(Regex("expression\\s*\\([^)]*\\)", RegexOption.IGNORE_CASE), "")
            .replace(Regex("-moz-binding\\s*:[^;]*;?", RegexOption.IGNORE_CASE), "")
            .replace(Regex("url\\s*\\([^)]*\\)", RegexOption.IGNORE_CASE), "none")
            .take(32_768)
    }

    private const val DEFAULT_READER_CSS = """
html, body {
  margin: 0;
  padding: 0;
  background: transparent;
  color: #1f1f1f;
  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "Noto Sans SC", sans-serif;
  font-size: 16px;
  line-height: 1.75;
  word-break: break-word;
}
body { padding: 16px 20px 32px; max-width: 780px; margin: 0 auto; }
img, video { max-width: 100%; height: auto; border-radius: 8px; }
pre, code { max-width: 100%; overflow-x: auto; }
pre { background: rgba(0,0,0,.05); padding: 12px; border-radius: 8px; }
blockquote { margin: 12px 0; padding: 4px 14px; border-left: 3px solid #6750a4; opacity: 0.9; }
a { color: #0b57d0; text-decoration: underline; }
table { border-collapse: collapse; max-width: 100%; overflow-x: auto; display: block; }
th, td { border: 1px solid rgba(0,0,0,.15); padding: 6px 10px; }
@media (prefers-color-scheme: dark) {
  body { color: #e5e2e6; }
  a { color: #a8c7fa; }
  pre { background: rgba(255,255,255,.08); }
  th, td { border-color: rgba(255,255,255,.18); }
}
"""
}
