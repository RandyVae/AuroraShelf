package com.aurorashelf.app.data.comic

import com.aurorashelf.app.model.ComicCategory
import com.aurorashelf.app.model.ComicChapter
import com.aurorashelf.app.model.ComicDetails
import com.aurorashelf.app.model.ComicPage
import com.aurorashelf.app.model.ComicSourceInfo
import com.aurorashelf.app.model.ComicSummary
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

internal class JComicSource : ComicSource {
    override val info = ComicSourceInfo(
        id = SOURCE_ID,
        name = "JComic",
        description = "高清同人志 · 单行本与全彩漫画",
        categories = listOf(
            ComicCategory("最近更新", "最近更新"),
            ComicCategory("全彩", "全彩"),
            ComicCategory("同人", "同人"),
            ComicCategory("單行本", "单行本"),
            ComicCategory("長篇", "长篇"),
            ComicCategory("短篇", "短篇"),
            ComicCategory("WEBTOON", "条漫"),
            ComicCategory("隨機", "随机"),
        ),
    )

    override suspend fun browse(categoryId: String, page: Int): List<ComicSummary> = withContext(Dispatchers.IO) {
        val url = browseUrl(categoryId, page)
        val html = ComicHttp.get(url, defaultHeaders("$BASE_URL/"))
        parseListHtml(html)
    }

    override suspend fun search(query: String, page: Int): List<ComicSummary> = withContext(Dispatchers.IO) {
        val url = searchUrl(query, page) ?: return@withContext emptyList()
        val html = ComicHttp.get(url, defaultHeaders("$BASE_URL/"))
        parseListHtml(html)
    }

    override suspend fun details(comic: ComicSummary): ComicDetails = withContext(Dispatchers.IO) {
        val epsUrl = buildRouteUrl("/eps/", comic.id)
        val epsResp = runCatching { ComicHttp.getResponse(epsUrl, defaultHeaders("$BASE_URL/")) }.getOrNull()
        if (epsResp != null && epsResp.status in 200..299) {
            val parsed = parseDetailsHtml(epsResp.body, comic)
            if (parsed.chapters.isNotEmpty()) return@withContext parsed
        }
        val pageUrl = buildRouteUrl("/page/", comic.id)
        val pageHtml = ComicHttp.get(pageUrl, defaultHeaders(epsUrl))
        parseDetailsHtml(pageHtml, comic, fallbackSingleChapterId = comic.id)
    }

    override suspend fun chapter(comic: ComicSummary, chapterId: String): List<ComicPage> = withContext(Dispatchers.IO) {
        val readerUrl = buildRouteUrl("/page/", chapterId)
        val referer = buildRouteUrl("/eps/", comic.id)
        val html = ComicHttp.get(readerUrl, defaultHeaders(referer))
        parseChapterPagesHtml(html, readerUrl)
    }

    internal fun parseListHtml(html: String): List<ComicSummary> {
        val document = Jsoup.parse(html, BASE_URL)
        val cards = document.select("article.comic-card")
        val rows = document.select("div.row:has(a[href*=/eps/], a[href*=/page/])")
        val candidates = when {
            cards.isNotEmpty() -> cards
            rows.isNotEmpty() -> rows
            else -> document.select("a[href*=/eps/], a[href*=/page/]")
        }
        return candidates.mapNotNull { container ->
            val primaryAnchor = if (container.tagName() == "a") {
                container
            } else {
                container.selectFirst("a[href*=/eps/], a[href*=/page/]")
            } ?: return@mapNotNull null
            val slug = extractComicSlug(primaryAnchor.attr("href")) ?: return@mapNotNull null
            val title = container.selectFirst("p.comic-title, .comic-title")?.text()?.trim()?.ifBlank { null }
                ?: primaryAnchor.attr("title").trim().ifBlank { null }
                ?: slug
            val author = container.selectFirst("a[href*=/author/] button, a[href*=/author/]")?.text()?.trim().orEmpty()
            val tags = container.select("a[href*=/cat/] button, a[href*=/cat/]")
                .map { it.text().trim() }
                .filter(String::isNotBlank)
                .distinct()
            val coverUrl = container.selectFirst("img.comic-thumb, img")?.let(::extractBestImageUrl)
            ComicSummary(
                sourceId = SOURCE_ID,
                id = slug,
                title = title,
                subtitle = author,
                coverUrl = coverUrl,
                tags = tags,
                coverReferer = "$BASE_URL/",
            )
        }.distinctBy(ComicSummary::id)
    }

    internal fun parseDetailsHtml(
        html: String,
        comic: ComicSummary,
        fallbackSingleChapterId: String = comic.id,
    ): ComicDetails {
        val document = Jsoup.parse(html, BASE_URL)
        val title = document.selectFirst("p.comic-title, h1, h2")?.text()?.trim()?.ifBlank { comic.title } ?: comic.title
        val author = document.selectFirst("a[href*=/author/] button, a[href*=/author/]")?.text()?.trim()?.ifBlank { comic.subtitle }
            ?: comic.subtitle
        val tags = document.select("a[href*=/cat/] button, a[href*=/cat/]")
            .map { it.text().trim() }
            .filter(String::isNotBlank)
            .distinct()
        val coverUrl = comic.coverUrl ?: document.selectFirst("img.comic-thumb")?.let(::extractBestImageUrl)

        data class RawChapter(val id: String, val title: String, val hasButton: Boolean)

        val rawChapters = document.select("a[href*=/page/]").mapNotNull { anchor ->
            val subPath = extractPageSubPath(anchor.attr("href")) ?: return@mapNotNull null
            val button = anchor.selectFirst("button")
            val isExplicit = button != null || anchor.hasClass("chip")
            val label = button?.text()?.trim()?.ifBlank { null }
                ?: anchor.ownText().trim().ifBlank { null }
                ?: anchor.text().trim().ifBlank { null }
                ?: (if (isExplicit) null else "全一话")
            if (isExplicit && label.isNullOrBlank()) return@mapNotNull null
            RawChapter(id = subPath, title = label ?: "全一话", hasButton = isExplicit)
        }

        val hasExplicitChapterButtons = rawChapters.any { it.hasButton }
        val filtered = if (hasExplicitChapterButtons) {
            rawChapters.filter { it.hasButton }
        } else {
            rawChapters
        }

        val chapters = filtered
            .distinctBy { it.id }
            .map { ComicChapter(id = it.id, title = it.title) }
            .ifEmpty { listOf(ComicChapter(id = fallbackSingleChapterId, title = "全一话")) }

        return ComicDetails(
            comic = comic.copy(
                title = title,
                subtitle = author,
                coverUrl = coverUrl,
                tags = tags.ifEmpty { comic.tags },
                coverReferer = "$BASE_URL/",
            ),
            description = tags.joinToString(" · "),
            chapters = chapters,
        )
    }

    internal fun parseChapterPagesHtml(html: String, readerUrl: String): List<ComicPage> {
        val document = Jsoup.parse(html, BASE_URL)
        val primary = document.select("img.jcomic-img")
        val nextReader = document.select("div.reader-pages img, div.reader-page img")
        val imgs = when {
            primary.isNotEmpty() -> primary
            nextReader.isNotEmpty() -> nextReader
            else -> document.select("img.comic-thumb, div.comic-page img, main img[src*=jcomic.net]")
        }
        val seen = linkedSetOf<String>()
        return imgs.mapNotNull { img ->
            val src = extractBestImageUrl(img) ?: return@mapNotNull null
            val lower = src.lowercase()
            if (lower.endsWith("logo.png") || lower.contains("placeholder")) return@mapNotNull null
            if (!seen.add(src)) return@mapNotNull null
            ComicPage(
                imageUrl = src,
                referer = readerUrl,
            )
        }
    }

    private fun extractBestImageUrl(img: Element): String? {
        val candidates = listOfNotNull(
            img.attr("data-fallback").trim().takeIf { it.isNotBlank() },
            extractOnerrorFallback(img.attr("onerror")),
            img.attr("data-src").trim().takeIf { it.isNotBlank() },
            img.attr("src").trim().takeIf { it.isNotBlank() },
        )
        for (raw in candidates) {
            val resolved = ComicHttp.resolve(BASE_URL, raw) ?: continue
            if (resolved.startsWith("http://") || resolved.startsWith("https://")) {
                return resolved
            }
        }
        return null
    }

    private fun defaultHeaders(referer: String) = mapOf(
        "Cookie" to VERIFIED_COOKIE,
        "Referer" to referer,
    )

    companion object {
        internal const val SOURCE_ID = "jcomic"
        internal const val BASE_URL = "https://jcomic.net"
        private const val VERIFIED_COOKIE = "jcomic_access=verified_user"
        private val ONERROR_FALLBACK_REGEX = Regex("""this\.src\s*=\s*['"]([^'"]+)['"]""")

        internal fun browseUrl(categoryId: String, page: Int): String {
            val cat = categoryId.trim().ifBlank { "最近更新" }
            val safeCat = encodeSegment(cat)
            return if (page <= 1) "$BASE_URL/cat/$safeCat" else "$BASE_URL/cat/$safeCat/$page"
        }

        internal fun searchUrl(query: String, page: Int): String? {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return null
            val safeQuery = encodeSegment(trimmed)
            return if (page <= 1) "$BASE_URL/search/$safeQuery" else "$BASE_URL/search/$safeQuery/$page"
        }

        internal fun buildRouteUrl(routePrefix: String, subPath: String): String {
            val prefix = if (routePrefix.endsWith("/")) routePrefix else "$routePrefix/"
            return "$BASE_URL$prefix${encodePathSegments(subPath)}"
        }

        internal fun extractOnerrorFallback(onerror: String): String? {
            if (onerror.isBlank()) return null
            val unescaped = Parser.unescapeEntities(onerror, false)
            val rawUrl = ONERROR_FALLBACK_REGEX.find(unescaped)?.groupValues?.getOrNull(1)?.trim() ?: return null
            return rawUrl.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        }

        internal fun extractComicSlug(href: String): String? {
            val path = extractPath(href)
            val raw = when {
                path.startsWith("/eps/") -> path.removePrefix("/eps/")
                path.startsWith("/page/") -> path.removePrefix("/page/")
                else -> return null
            }
            return decodePercentSafe(raw).trim('/').ifBlank { null }
        }

        internal fun extractPageSubPath(href: String): String? {
            val path = extractPath(href)
            if (!path.startsWith("/page/")) return null
            val raw = path.removePrefix("/page/").trim('/')
            if (raw.isBlank()) return null
            return decodePercentSafe(raw)
        }

        private fun extractPath(href: String): String {
            val trimmed = href.trim()
            if (trimmed.isEmpty()) return ""
            return runCatching { URI(trimmed).rawPath }.getOrNull()
                ?: trimmed.substringBefore('#').substringBefore('?').let { withoutQuery ->
                    if (withoutQuery.startsWith("http")) {
                        withoutQuery.substringAfter("://", "").substringAfter('/', "")
                            .let { if (it.isEmpty()) "/" else "/$it" }
                    } else {
                        withoutQuery
                    }
                }
        }

        internal fun decodePercentSafe(raw: String): String {
            if (!raw.contains('%')) return raw
            return runCatching {
                URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8.name())
            }.getOrDefault(raw)
        }

        internal fun encodeSegment(value: String): String =
            URLEncoder.encode(decodePercentSafe(value), StandardCharsets.UTF_8.name())
                .replace("+", "%20")

        internal fun encodePathSegments(subPath: String): String =
            subPath.trim('/').split('/').filter { it.isNotEmpty() }.joinToString("/") { encodeSegment(it) }
    }
}
