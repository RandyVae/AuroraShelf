package com.aurorashelf.app.data

import com.aurorashelf.app.model.FeedCategory
import com.aurorashelf.app.model.SourceCategory
import com.aurorashelf.app.model.VideoItem
import java.io.IOException
import java.net.URI
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/**
 * Native adapter for https://fans-video.com (`fanvide` — popular, new, tag feeds,
 * client-side `/search` index, and `video.twimg.com` playback without cross-site `Referer`).
 */
internal object FanvideRepository {
    const val BASE_URL = "https://fans-video.com"
    const val SOURCE_ID = "fanvide"
    private const val SEARCH_PAGE_SIZE = 48
    private const val SEARCH_CACHE_TTL_MS = 10 * 60 * 1000L
    private const val PREVIEW_CACHE_MAX = 1024
    private const val MAX_TITLE_LENGTH = 96

    internal data class SearchEntry(
        val item: VideoItem,
        val searchText: String,
    )

    private val TAG_SLUGS = mapOf(
        "tag-big-tits" to "t-f7f4f352",
        "tag-creampie" to "t-3fe20114",
        "tag-amateur" to "t-efc8194a",
        "tag-married" to "t-a3744f95",
        "tag-personal" to "t-2c270423",
        "tag-pov" to "t-b03ff91d",
        "tag-squirt" to "t-9cdef303",
        "tag-ntr" to "t-d589eb80",
        "tag-face" to "t-f56467f2",
        "tag-beauty" to "t-a04d5bfd",
    )

    private val SLUG_FROM_HREF = Regex("""(?:^|/|(?:\.\./)+)v/([^/?#]+)""")

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val previewCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
                size > PREVIEW_CACHE_MAX
        },
    )

    @Volatile
    private var cachedSearchIndex: Pair<Long, List<SearchEntry>>? = null
    private val searchLock = Any()

    internal fun feedUrl(categoryId: String, page: Int): String {
        val safePage = page.coerceAtLeast(1)
        val normalized = categoryId.trim().lowercase(Locale.US)
        val tagSlug = TAG_SLUGS[normalized]
        if (tagSlug != null) {
            return if (safePage <= 1) "$BASE_URL/tag/$tagSlug" else "$BASE_URL/tag/$tagSlug-$safePage"
        }
        return when (normalized) {
            "new", "current_hot" -> if (safePage <= 1) "$BASE_URL/new" else "$BASE_URL/new-$safePage"
            else -> if (safePage <= 1) "$BASE_URL/" else "$BASE_URL/popular-$safePage"
        }
    }

    suspend fun loadFeed(category: SourceCategory, page: Int): List<VideoItem> = withContext(Dispatchers.IO) {
        val safePage = page.coerceAtLeast(1)
        val effectiveId = when {
            category.id in TAG_SLUGS || category.id == "popular" || category.id == "new" -> category.id
            category.legacy == FeedCategory.CURRENT_HOT -> "new"
            else -> "popular"
        }
        val url = feedUrl(effectiveId, safePage)
        val (statusCode, html) = fetchHtml(url, referer = "$BASE_URL/")
        if (statusCode == 404 && safePage > 1) {
            return@withContext emptyList()
        }
        if (statusCode !in 200..299) {
            throw IOException("fanvide 请求失败（HTTP $statusCode）")
        }
        val items = parseFeedHtml(html, url)
        if (safePage == 1 && items.isEmpty()) {
            throw IOException("fanvide 视频源已连接，但当前分类没有返回视频")
        }
        items
    }

    suspend fun search(query: String, page: Int): List<VideoItem> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        require(trimmed.isNotBlank()) { "请输入搜索内容" }
        val entries = loadSearchIndex()
        filterSearchEntries(entries, trimmed, page.coerceAtLeast(1))
    }

    suspend fun resolvePlayback(pageUrl: String): PlaybackSource = withContext(Dispatchers.IO) {
        val canonicalUrl = canonicalVideoUrl(pageUrl) ?: pageUrl
        val slug = extractSlug(canonicalUrl)
        val (statusCode, html) = fetchHtml(canonicalUrl, referer = "$BASE_URL/")
        if (statusCode in 200..299) {
            val stream = extractStreamUrl(html, canonicalUrl)
            if (!stream.isNullOrBlank()) {
                // Critical: video.twimg.com rejects cross-site Referer with HTTP 403 Unauthorized.
                return@withContext PlaybackSource(url = stream, referer = "")
            }
        }
        val fallbackPreview = slug?.let { previewCache[it] }
        if (!fallbackPreview.isNullOrBlank()) {
            return@withContext PlaybackSource(url = fallbackPreview, referer = "")
        }
        if (statusCode !in 200..299) {
            throw IOException("fanvide 详情页加载失败（HTTP $statusCode）")
        }
        throw IOException("无法解析 fanvide 视频播放地址")
    }

    internal fun parseFeedHtml(html: String, baseUrl: String = BASE_URL): List<VideoItem> =
        parseSearchEntries(html, baseUrl).map { it.item }

    internal fun parseSearchHtml(html: String, query: String, page: Int): List<VideoItem> =
        filterSearchEntries(parseSearchEntries(html, "$BASE_URL/search"), query, page)

    internal fun extractStreamUrl(detailHtml: String, baseUrl: String = BASE_URL): String? {
        val document = Jsoup.parse(detailHtml, baseUrl)
        val candidates = listOf(
            document.selectFirst(".player[data-src]")?.attr("data-src"),
            document.selectFirst("video source[src]")?.attr("src"),
            document.selectFirst("video[src]")?.attr("src"),
        )
        return candidates.firstNotNullOfOrNull { raw ->
            val trimmed = raw?.trim()?.takeIf { it.isNotBlank() } ?: return@firstNotNullOfOrNull null
            SourceAddress.resolve(baseUrl, trimmed)
        }
    }

    internal fun canonicalVideoUrl(rawUrl: String): String? {
        val slug = extractSlug(rawUrl) ?: return null
        return "$BASE_URL/v/$slug"
    }

    internal fun extractSlug(rawUrl: String): String? {
        val match = SLUG_FROM_HREF.find(rawUrl.trim()) ?: return null
        return match.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun loadSearchIndex(): List<SearchEntry> {
        val now = System.currentTimeMillis()
        cachedSearchIndex?.let { (loadedAt, entries) ->
            if (now - loadedAt < SEARCH_CACHE_TTL_MS && entries.isNotEmpty()) {
                return entries
            }
        }
        synchronized(searchLock) {
            val freshNow = System.currentTimeMillis()
            cachedSearchIndex?.let { (loadedAt, entries) ->
                if (freshNow - loadedAt < SEARCH_CACHE_TTL_MS && entries.isNotEmpty()) {
                    return entries
                }
            }
            val searchUrl = "$BASE_URL/search"
            val (statusCode, html) = fetchHtml(searchUrl, referer = "$BASE_URL/")
            if (statusCode !in 200..299) {
                throw IOException("fanvide 搜索页加载失败（HTTP $statusCode）")
            }
            val parsed = parseSearchEntries(html, searchUrl)
            if (parsed.isNotEmpty()) {
                cachedSearchIndex = freshNow to parsed
            }
            return parsed
        }
    }

    private fun parseSearchEntries(html: String, baseUrl: String): List<SearchEntry> {
        val document = Jsoup.parse(html, baseUrl)
        val seenIds = LinkedHashSet<String>()
        val entries = ArrayList<SearchEntry>()
        for (card in document.select("a.card[href]")) {
            val entry = parseCardElement(card, baseUrl) ?: continue
            if (seenIds.add(entry.item.id)) {
                entries += entry
            }
        }
        return entries
    }

    private fun parseCardElement(card: Element, baseUrl: String): SearchEntry? {
        val rawHref = card.attr("href").trim()
        val resolvedHref = runCatching {
            val abs = card.absUrl("href").trim()
            if (abs.isNotBlank()) abs else URI(baseUrl).resolve(rawHref).toString()
        }.getOrDefault(rawHref)
        val slug = extractSlug(rawHref) ?: extractSlug(resolvedHref) ?: return null
        val pageUrl = "$BASE_URL/v/$slug"
        val itemId = "$SOURCE_ID-$slug"

        val author = card.selectFirst(".cn")?.text()?.trim().orEmpty()
        val views = card.selectFirst(".vb")?.text()?.trim().orEmpty()
        val img = card.selectFirst("img")
        val thumb = img?.let {
            val abs = it.absUrl("src").trim()
            if (abs.startsWith("http")) abs else SourceAddress.resolve(baseUrl, it.attr("src"))
        }?.takeIf { it.isNotBlank() }

        val preview = card.attr("data-pv").trim()
            .takeIf { it.startsWith("http://") || it.startsWith("https://") }
        if (preview != null) {
            previewCache[slug] = preview
        }

        val dataK = card.attr("data-k").replace(Regex("""\s+"""), " ").trim()
        val title = buildCardTitle(dataK = dataK, author = author, slug = slug)
        val searchText = listOf(dataK, author, title, slug)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .lowercase(Locale.ROOT)

        return SearchEntry(
            item = VideoItem(
                id = itemId,
                title = title,
                author = author.ifBlank { "fanvide" },
                duration = "",
                views = views.ifBlank { "fanvide" },
                pageUrl = pageUrl,
                thumbnailUrl = thumb,
                heroThumbnailUrl = thumb,
            ),
            searchText = searchText,
        )
    }

    private fun buildCardTitle(dataK: String, author: String, slug: String): String {
        var cleaned = dataK
        if (author.isNotBlank() && cleaned.startsWith(author)) {
            cleaned = cleaned.removePrefix(author).trim()
        }
        if (cleaned.isBlank()) {
            cleaned = author.ifBlank { "fanvide $slug" }
        }
        return if (cleaned.length <= MAX_TITLE_LENGTH) {
            cleaned
        } else {
            cleaned.take(MAX_TITLE_LENGTH - 1).trimEnd() + "…"
        }
    }

    private fun filterSearchEntries(entries: List<SearchEntry>, query: String, page: Int): List<VideoItem> {
        val tokens = query.trim().lowercase(Locale.ROOT)
            .split(Regex("""\s+"""))
            .filter { it.isNotBlank() }
        if (tokens.isEmpty()) return emptyList()
        val matches = entries
            .asSequence()
            .filter { entry -> tokens.all { token -> entry.searchText.contains(token) } }
            .map { it.item }
            .toList()
        val fromIndex = (page.coerceAtLeast(1) - 1) * SEARCH_PAGE_SIZE
        if (fromIndex >= matches.size) return emptyList()
        val toIndex = (fromIndex + SEARCH_PAGE_SIZE).coerceAtMost(matches.size)
        return matches.subList(fromIndex, toIndex)
    }

    private fun fetchHtml(url: String, referer: String): Pair<Int, String> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", VideoRepository.USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "ja-JP,ja;q=0.9,en-US;q=0.8")
            .header("Referer", referer)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            return response.code to (response.body?.string().orEmpty())
        }
    }
}
