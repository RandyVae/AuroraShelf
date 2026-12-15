package com.aurorashelf.app.data.comic

import com.aurorashelf.app.model.ComicCategory
import com.aurorashelf.app.model.ComicChapter
import com.aurorashelf.app.model.ComicDetails
import com.aurorashelf.app.model.ComicPage
import com.aurorashelf.app.model.ComicSourceInfo
import com.aurorashelf.app.model.ComicSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup

internal class ManwaComicSource : ComicSource {
    override val info = ComicSourceInfo(
        id = SOURCE_ID,
        name = "漫蛙漫画",
        description = "高清日韩漫画 · 全彩连载实时更新",
        categories = listOf(
            ComicCategory("all", "全部"),
            ComicCategory("rank", "排行榜"),
            ComicCategory("gender:1", "禁漫"),
            ComicCategory("gender:2", "一般向"),
            ComicCategory("gender:0", "BL向"),
            ComicCategory("tag:全彩", "全彩"),
            ComicCategory("tag:韩漫", "韩漫"),
            ComicCategory("tag:日漫", "日漫"),
        ),
    )

    override suspend fun browse(categoryId: String, page: Int): List<ComicSummary> = withContext(Dispatchers.IO) {
        val url = browseUrl(categoryId, page) ?: return@withContext emptyList()
        val html = ComicHttp.get(url, defaultHeaders("$BASE_URL/"))
        parseListHtml(html)
    }

    override suspend fun search(query: String, page: Int): List<ComicSummary> = withContext(Dispatchers.IO) {
        val url = searchUrl(query, page) ?: return@withContext emptyList()
        val html = ComicHttp.get(url, defaultHeaders("$BASE_URL/"))
        parseListHtml(html)
    }

    override suspend fun details(comic: ComicSummary): ComicDetails = withContext(Dispatchers.IO) {
        val url = "$BASE_URL/book/${comic.id}"
        val html = ComicHttp.get(url, defaultHeaders("$BASE_URL/"))
        parseDetailsHtml(html, comic)
    }

    override suspend fun chapter(comic: ComicSummary, chapterId: String): List<ComicPage> = withContext(Dispatchers.IO) {
        val readerUrl = "$BASE_URL/chapter/$chapterId"
        val html = ComicHttp.get(readerUrl, defaultHeaders("$BASE_URL/book/${comic.id}"))
        parseChapterPagesHtml(html, readerUrl)
    }

    internal fun parseListHtml(html: String): List<ComicSummary> {
        val document = Jsoup.parse(html, BASE_URL)
        val seenIds = linkedSetOf<String>()
        val results = mutableListOf<ComicSummary>()

        fun appendFromAnchor(anchor: org.jsoup.nodes.Element, cardRoot: org.jsoup.nodes.Element) {
            val id = BOOK_ID_REGEX.find(anchor.attr("href").trim())?.groupValues?.getOrNull(1) ?: return
            if (!seenIds.add(id)) return

            val title = cardRoot.selectFirst(".manga-list-2-title a, .book-list-info-title, .rank-list-info-title")?.text()?.trim()?.ifBlank { null }
                ?: anchor.attr("title").trim().ifBlank { null }
                ?: cardRoot.selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
                ?: "Comic $id"
            val subtitle = cardRoot.selectFirst(".manga-list-2-tip, .book-list-info-bottom-item, .rank-list-info-right")?.text()?.trim().orEmpty()
            val img = cardRoot.selectFirst("img")
            val rawCover = img?.let { el ->
                listOf("data-original", "data-src", "src")
                    .asSequence()
                    .map { attr -> el.attr(attr).trim() }
                    .firstOrNull { src -> src.isNotBlank() && !isPlaceholderImage(src) }
            }
            val coverUrl = rawCover?.let { ComicHttp.resolve(BASE_URL, it) }

            results += ComicSummary(
                sourceId = SOURCE_ID,
                id = id,
                title = title,
                subtitle = subtitle,
                coverUrl = coverUrl,
                coverReferer = "$BASE_URL/",
            )
        }

        // /booklist cards: ul.manga-list-2 > li
        for (li in document.select("ul.manga-list-2 > li")) {
            val anchor = li.selectFirst("a[href*=/book/]") ?: continue
            appendFromAnchor(anchor, li)
        }
        // /search cards: ul.book-list > li
        for (li in document.select("ul.book-list > li")) {
            val anchor = li.selectFirst("a[href*=/book/]") ?: continue
            appendFromAnchor(anchor, li)
        }
        // /rank cards: ul.rank-list a[href*=/book/]
        for (anchor in document.select("ul.rank-list a[href*=/book/]")) {
            appendFromAnchor(anchor, anchor)
        }
        // Fallback for generic card snippets
        if (results.isEmpty()) {
            for (anchor in document.select("a[href*=/book/]")) {
                appendFromAnchor(anchor, anchor.parent() ?: anchor)
            }
        }
        return results
    }

    internal fun parseDetailsHtml(html: String, comic: ComicSummary): ComicDetails {
        val document = Jsoup.parse(html, BASE_URL)
        val title = document.selectFirst("h1.detail-main-info-title, p.detail-main-info-title, h1")
            ?.text()?.trim()?.ifBlank { comic.title } ?: comic.title
        val author = document.selectFirst(".detail-main-info-author .detail-main-info-value")
            ?.text()?.trim()?.ifBlank { comic.subtitle } ?: comic.subtitle
        val description = document.selectFirst(".detail-desc, p.detail-desc, .detail-main-info-content")
            ?.text()?.trim().orEmpty()
        val tags = document.select(".detail-main-info-tag, .detail-main-info-class a")
            .map { it.text().trim() }
            .filter(String::isNotBlank)
            .distinct()
        val coverUrl = comic.coverUrl ?: document.selectFirst(".detail-main-cover img")?.let { img ->
            listOf("data-original", "data-src", "src")
                .asSequence()
                .map { img.attr(it).trim() }
                .firstOrNull { it.isNotBlank() && !isPlaceholderImage(it) }
                ?.let { ComicHttp.resolve(BASE_URL, it) }
        }

        val chapterAnchors = document.select("#detail-list-select a[href*=/chapter/]")
            .let { if (it.isNotEmpty()) it else document.select("a[href*=/chapter/]") }
        val seenChapters = linkedSetOf<String>()
        val chapters = chapterAnchors.mapNotNull { anchor ->
            val chapterId = CHAPTER_ID_REGEX.find(anchor.attr("href").trim())?.groupValues?.getOrNull(1)
                ?: return@mapNotNull null
            val rawTitle = anchor.text().trim().ifBlank { anchor.attr("title").trim() }
            if (rawTitle == "开始阅读" && chapterAnchors.size > 1) return@mapNotNull null
            if (!seenChapters.add(chapterId)) return@mapNotNull null
            ComicChapter(
                id = chapterId,
                title = rawTitle.ifBlank { "第 $chapterId 话" },
            )
        }

        return ComicDetails(
            comic = comic.copy(
                title = title,
                subtitle = author,
                coverUrl = coverUrl,
                tags = tags.ifEmpty { comic.tags },
                coverReferer = "$BASE_URL/",
            ),
            description = description,
            chapters = chapters,
        )
    }

    internal fun parseChapterPagesHtml(html: String, readerUrl: String): List<ComicPage> {
        val document = Jsoup.parse(html, BASE_URL)
        val primary = document.select("img.content-img, img[data-r-src]")
        val candidates = if (primary.isNotEmpty()) primary else document.select("div.view-main-1 img, #cp_img img")
        val seen = linkedSetOf<String>()
        return candidates.mapNotNull { img ->
            val rawSrc = listOf("data-r-src", "data-original", "data-src", "src")
                .asSequence()
                .map { img.attr(it).trim() }
                .firstOrNull { src -> src.isNotBlank() && !isPlaceholderImage(src) }
                ?: return@mapNotNull null
            val resolved = ComicHttp.resolve(BASE_URL, rawSrc) ?: return@mapNotNull null
            if (!seen.add(resolved)) return@mapNotNull null
            ComicPage(
                imageUrl = resolved,
                referer = readerUrl,
            )
        }
    }

    private fun defaultHeaders(referer: String) = mapOf("Referer" to referer)

    companion object {
        internal const val SOURCE_ID = "manwa"
        internal const val BASE_URL = "https://manwa.me"
        private val BOOK_ID_REGEX = Regex("/book/(\\d+)")
        private val CHAPTER_ID_REGEX = Regex("/chapter/(\\d+)")

        internal fun browseUrl(categoryId: String, page: Int): String? {
            val normalizedPage = page.coerceAtLeast(1)
            val cat = categoryId.trim()
            return when {
                cat == "rank" -> if (normalizedPage <= 1) "$BASE_URL/rank" else null
                cat.startsWith("gender:") -> {
                    val gender = cat.removePrefix("gender:")
                    "$BASE_URL/booklist?gender=$gender&page=$normalizedPage"
                }
                cat.startsWith("tag:") -> {
                    val tag = ComicHttp.encode(cat.removePrefix("tag:"))
                    "$BASE_URL/booklist?tag=$tag&page=$normalizedPage"
                }
                else -> "$BASE_URL/booklist?page=$normalizedPage"
            }
        }

        internal fun searchUrl(query: String, page: Int): String? {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return null
            val encoded = ComicHttp.encode(trimmed)
            return if (page <= 1) "$BASE_URL/search?keyword=$encoded" else "$BASE_URL/search?keyword=$encoded&page=$page"
        }

        private fun isPlaceholderImage(url: String): Boolean {
            val lower = url.lowercase()
            return lower.contains("imagecover3.jpg") ||
                lower.contains("imagecover_s.png") ||
                lower.contains("cover-placeholder") ||
                lower.contains("head_logo") ||
                lower.contains("pv.gif") ||
                lower.contains("loading.gif") ||
                lower.endsWith("nopic.gif")
        }
    }
}
