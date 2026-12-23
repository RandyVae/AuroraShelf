package com.aurorashelf.app.data

import com.aurorashelf.app.data.resilience.AdaptiveHtmlFallbackParser
import com.aurorashelf.app.data.resilience.AuroraHttpClient
import com.aurorashelf.app.data.resilience.SourceHealthRegistry
import com.aurorashelf.app.model.FeedCategory
import com.aurorashelf.app.model.ContentSourceCatalog
import com.aurorashelf.app.model.SourceCategory
import com.aurorashelf.app.model.VideoItem
import com.aurorashelf.app.ui.CoverImageLoader
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

class VideoRepository {
    suspend fun loadFeed(baseUrl: String, category: FeedCategory, page: Int = 1): List<VideoItem> =
        loadFeed(baseUrl, ContentSourceCatalog.category(baseUrl, category), page)

    suspend fun loadFeed(baseUrl: String, category: SourceCategory, page: Int = 1): List<VideoItem> =
        withContext(Dispatchers.IO) {
            require(SourceAddress.error(baseUrl) == null) { "站点地址无效" }
            require(page >= 1) { "页码必须从 1 开始" }
            ContentSourceCatalog.find(baseUrl)?.pluginKey?.let { pluginKey ->
                return@withContext PluginVideoAdapter.loadFeed(pluginKey, category.id, page)
            }
            val legacyCategory = category.legacy ?: FeedCategory.RECENT
            if (ContentSourceCatalog.isBeeg(baseUrl)) {
                return@withContext loadBeegFeed(category, page)
            }
            if (ContentSourceCatalog.is134x(baseUrl)) {
                return@withContext X134Repository.loadFeed(legacyCategory, page)
            }
            if (ContentSourceCatalog.isFanvide(baseUrl)) {
                return@withContext FanvideRepository.loadFeed(category, page)
            }
            if (ContentSourceCatalog.isPipePipe(baseUrl)) {
                // MissAV blocks the extractor's generic desktop request with a challenge page;
                // keep its proven mobile HTML adapter as a transparent fallback with 2x sub-page batching (24 items/page).
                if (!ContentSourceCatalog.isMissAv(baseUrl)) {
                    val pipeItems = PipePipeBridge.loadFeed(baseUrl, category, page)
                    if (page == 1 && pipeItems.isEmpty()) {
                        throw IOException("视频源已连接，但当前分类没有返回视频")
                    }
                    return@withContext pipeItems
                }
                val htmlBatched = runCatching { loadMissAvHtmlFeed(baseUrl, category, page) }
                if (htmlBatched.getOrNull()?.isNotEmpty() == true) {
                    return@withContext htmlBatched.getOrThrow()
                }
                return@withContext PipePipeBridge.loadFeed(baseUrl, category, page)
            }
            if (ContentSourceCatalog.isHuangguo(baseUrl)) {
                val cacheKey = "${category.cacheKey}:$page"
                val cached = huangguoFeedCache[cacheKey]
                if (cached != null && System.currentTimeMillis() - cached.first < 10 * 60 * 1000L) {
                    return@withContext cached.second
                }
                val edgeItems = HuangguoEdgeGateway.fetchFeedById(baseUrl, category.id, page)
                if (edgeItems != null && edgeItems.isNotEmpty()) {
                    huangguoFeedCache[cacheKey] = Pair(System.currentTimeMillis(), edgeItems)
                    return@withContext edgeItems
                }
            }
            val requestUrl = pageUrl(baseUrl, category, page)
            val isHuavodFirstPage = ContentSourceCatalog.isHuavod(baseUrl) && page == 1
            val (document, heroSlides) = if (isHuavodFirstPage) {
                coroutineScope {
                    val heroDeferred = async {
                        runCatching { loadHuavodHeroSlidesCached(baseUrl) }.getOrDefault(emptyList())
                    }
                    val doc = fetchDocument(requestUrl, baseUrl)
                    doc to heroDeferred.await()
                }
            } else {
                val doc = try {
                    fetchDocument(requestUrl, baseUrl)
                } catch (error: HttpStatusException) {
                    // Huangguo ranking pages or end-of-feed numbered URLs return 404,
                    // and deprecated routes such as /ai-huanlian/ return 410 Gone.
                    if (ContentSourceCatalog.isHuangguo(baseUrl) && (error.statusCode == 404 || error.statusCode == 410)) {
                        if (page > 1 && error.statusCode == 404) {
                            // For ranking/recommend tabs where HTML /recommend/{p}/ terminates early,
                            // seamlessly continue from the Edge full catalog so infinite scroll never stalls.
                            if (category.id == "recommend") {
                                val edgeOverflow = HuangguoEdgeGateway.fetchFeedById(baseUrl, "all", page)
                                if (!edgeOverflow.isNullOrEmpty()) return@withContext edgeOverflow
                            }
                            return@withContext emptyList()
                        }
                        val fallbackPath = if (page <= 1) "/original/" else "/original/$page/"
                        val fallbackUrl = URI(baseUrl.trimEnd('/')).resolve(fallbackPath).toString()
                        fetchDocument(fallbackUrl, baseUrl)
                    } else if (page > 1 && error.statusCode == 404 && ContentSourceCatalog.is91Dongman(baseUrl)) {
                        return@withContext emptyList()
                    } else {
                        throw error
                    }
                }
                doc to emptyList()
            }
            val rawRecords = parseDocument(document, baseUrl)
            val records = if (rawRecords.isNotEmpty() || document.html().length < 1_024) {
                rawRecords
            } else {
                AdaptiveHtmlFallbackParser.extractFallbackVideoItems(document, document.location().ifBlank { baseUrl })
            }
            if (page == 1 && records.isEmpty()) {
                throw IOException("页面已打开，但没有识别到视频条目。请检查站点地址或页面结构。")
            }
            if (ContentSourceCatalog.isHuangguo(baseUrl)) {
                val diffRecords = differentiateHuangguoFeed(records, legacyCategory)
                huangguoFeedCache["${category.cacheKey}:$page"] = Pair(System.currentTimeMillis(), diffRecords)
                diffRecords
            } else if (isHuavodFirstPage && heroSlides.isNotEmpty()) {
                enrichHuavodWithHeroSlides(records, heroSlides, legacyCategory)
            } else {
                records
            }
        }

    internal fun differentiateHuangguoFeed(records: List<VideoItem>, category: FeedCategory): List<VideoItem> {
        val (matches, others) = when (category) {
            FeedCategory.MONTHLY_HOT -> {
                records.partition {
                    it.title.contains("漫") || it.title.contains("动漫") || it.title.contains("二次元") ||
                        it.title.contains("画") || it.title.contains("AI漫") || it.pageUrl.contains("manju")
                }
            }
            FeedCategory.FAVORITES -> {
                records.partition {
                    it.title.contains("换脸") || it.title.contains("明星") || it.title.contains("AI换脸") ||
                        it.title.contains("脸") || it.pageUrl.contains("huanlian")
                }
            }
            FeedCategory.ALL -> {
                records.partition {
                    it.title.contains("短剧") || it.title.contains("剧") || it.pageUrl.contains("duanju")
                }
            }
            FeedCategory.RECENT -> {
                records.partition { it.views.contains("最新") || !it.views.contains("热度") }
            }
            else -> records to emptyList()
        }
        return if (matches.isNotEmpty()) matches + others else records
    }

    suspend fun search(baseUrl: String, query: String, page: Int = 1): List<VideoItem> =
        withContext(Dispatchers.IO) {
            require(query.isNotBlank()) { "请输入搜索内容" }
            require(page >= 1) { "页码必须从 1 开始" }
            ContentSourceCatalog.find(baseUrl)?.pluginKey?.let { pluginKey ->
                return@withContext PluginVideoAdapter.search(pluginKey, query, page)
            }
            if (ContentSourceCatalog.isHuavod(baseUrl)) {
                return@withContext searchHuavod(baseUrl, query.trim(), page)
            }
            if (ContentSourceCatalog.isBeeg(baseUrl)) {
                return@withContext searchBeeg(query, page)
            }
            if (ContentSourceCatalog.is134x(baseUrl)) {
                return@withContext X134Repository.search(query, page)
            }
            if (ContentSourceCatalog.isFanvide(baseUrl)) {
                return@withContext FanvideRepository.search(query, page)
            }
            if (ContentSourceCatalog.is91Dongman(baseUrl)) {
                val encodedQuery = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
                val searchPath = if (page <= 1) {
                    "/search-result/?q=$encodedQuery"
                } else {
                    "/search-result/?q=$encodedQuery&page=$page"
                }
                val searchUrl = URI("$baseUrl/").resolve(searchPath).toString()
                val document = fetchDocument(searchUrl, baseUrl)
                return@withContext parseDocument(document, baseUrl)
            }
            if (ContentSourceCatalog.isHuangguo(baseUrl)) {
                val edgeResults = HuangguoEdgeGateway.search(baseUrl, query, page)
                if (edgeResults != null && edgeResults.isNotEmpty()) {
                    return@withContext edgeResults
                }
                val encodedQuery = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
                val searchPath = if (page <= 1) "/search?keyword=$encodedQuery" else "/search/video/$encodedQuery/?page=$page"
                val searchUrl = URI("$baseUrl/").resolve(searchPath).toString()
                val document = fetchDocument(searchUrl, baseUrl)
                return@withContext parseDocument(document, baseUrl)
            }
            if (ContentSourceCatalog.is91(baseUrl)) {
                val encodedQuery = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
                val searchPath = if (page <= 1) "/search_result.php?search_id=$encodedQuery" else "/search_result.php?search_id=$encodedQuery&page=$page"
                val searchUrl = URI("$baseUrl/").resolve(searchPath).toString()
                val document = fetchDocument(searchUrl, baseUrl)
                return@withContext parseDocument(document, baseUrl)
            }
            if (!ContentSourceCatalog.isPipePipe(baseUrl)) {
                throw IOException("当前视频源暂不支持联网搜索")
            }
            PipePipeBridge.search(baseUrl, query.trim(), page)
        }

    /**
     * 全局搜索：并发跨所有视频源统一搜索同一关键词，聚合结果并按标题相关性与华视优先级排序。
     */
    suspend fun searchAll(query: String): List<VideoItem> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        require(trimmed.isNotBlank()) { "请输入搜索内容" }
        val sources = ContentSourceCatalog.sources
        coroutineScope {
            val deferreds = sources.map { source ->
                async {
                    runCatching {
                        withTimeout(12_000L) {
                            search(source.baseUrl, trimmed, 1)
                        }
                    }.getOrDefault(emptyList()).map { item ->
                        val sourcePrefix = source.name
                        if (!item.views.startsWith(sourcePrefix)) {
                            item.copy(views = "$sourcePrefix · ${item.views}")
                        } else item
                    }
                }
            }
            val perSourceLists = deferreds.awaitAll().filter { it.isNotEmpty() }
            rankSearchResults(interleave(perSourceLists).distinctBy(VideoItem::id), trimmed)
        }
    }

    internal fun rankSearchResults(items: List<VideoItem>, query: String): List<VideoItem> {
        val normalized = query.trim().lowercase()
        if (normalized.isEmpty()) return items
        val tokens = normalized.split(Regex("\\s+")).filter { it.isNotBlank() }
        return items.withIndex().sortedWith(
            compareByDescending<IndexedValue<VideoItem>> { (_, item) ->
                val title = item.title.lowercase()
                var score = when {
                    title == normalized -> 400
                    title.startsWith(normalized) -> 300
                    title.contains(normalized) -> 200
                    tokens.size > 1 && tokens.all { title.contains(it) } -> 150
                    else -> 0
                }
                if (ContentSourceCatalog.isHuavod(item.pageUrl) || item.author == "华视影院") {
                    score += 40
                }
                score
            }.thenBy { it.index },
        ).map { it.value }
    }

    internal suspend fun searchHuavod(baseUrl: String, query: String, page: Int = 1): List<VideoItem> = coroutineScope {
        val encodedQuery = URLEncoder.encode(query, StandardCharsets.UTF_8.name())
        val searchPath = if (page <= 1) {
            "/vodsearch/-------------.html?wd=$encodedQuery"
        } else {
            "/vodsearch/page/$page/wd/$encodedQuery.html"
        }
        val searchUrl = URI("${baseUrl.trimEnd('/')}/").resolve(searchPath).toString()
        val htmlDeferred = async {
            runCatching { parseDocument(fetchDocument(searchUrl, baseUrl), baseUrl) }.getOrDefault(emptyList())
        }
        val suggestDeferred = async {
            if (page > 1) {
                emptyList()
            } else {
                val suggestUrl = URI("${baseUrl.trimEnd('/')}/")
                    .resolve("/index.php/ajax/suggest?mid=1&wd=$encodedQuery&limit=20")
                    .toString()
                runCatching { parseHuavodSuggestJson(fetchJson(suggestUrl), baseUrl) }.getOrDefault(emptyList())
            }
        }

        val htmlItems = htmlDeferred.await()
        val suggestItems = suggestDeferred.await()
        val merged = (htmlItems + suggestItems).distinctBy { it.pageUrl }
        if (merged.isNotEmpty() || page > 1) {
            return@coroutineScope merged
        }
        val fallbackPath = huavodTrendingFallbackPath(query) ?: return@coroutineScope emptyList()
        val fallbackUrl = URI("${baseUrl.trimEnd('/')}/").resolve(fallbackPath).toString()
        runCatching { parseDocument(fetchDocument(fallbackUrl, baseUrl), baseUrl).take(12) }
            .getOrDefault(emptyList())
    }

    internal fun parseHuavodSuggestJson(rawJson: String, baseUrl: String = "https://huavod.com"): List<VideoItem> {
        val trimmed = rawJson.trim()
        if (!trimmed.startsWith("{")) return emptyList()
        val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return emptyList()
        val list = root.optJSONArray("list") ?: return emptyList()
        val base = "${baseUrl.trimEnd('/')}/"
        val items = mutableListOf<VideoItem>()
        for (i in 0 until list.length()) {
            val obj = list.optJSONObject(i) ?: continue
            val vodId = obj.optString("id").trim().ifBlank { obj.optLong("id", 0L).takeIf { it > 0L }?.toString().orEmpty() }
            val title = Parser.unescapeEntities(obj.optString("name"), false).trim()
            if (vodId.isBlank() || title.length < MIN_TITLE_LENGTH) continue
            val pageUrl = URI(base).resolve("/voddetail/$vodId.html").toString()
            val rawPic = obj.optString("pic").trim()
            val resolvedPic = SourceAddress.resolve(base, rawPic)
                ?.takeUnless { CoverImageLoader.isDeadCoverHost(it) }
                ?.let { CoverImageLoader.upgradeCoverUrl(it) }
                ?: CoverImageLoader.quickDoubanLookup(title)
            items += VideoItem(
                id = pageUrl.sha256(),
                title = title,
                author = "华视影院",
                duration = "--:--",
                views = "华视影院 · 精准匹配",
                pageUrl = pageUrl,
                thumbnailUrl = resolvedPic,
            )
        }
        return items
    }

    private fun huavodTrendingFallbackPath(query: String): String? = when (query.trim()) {
        "最新电影", "热门精选", "4K 超清" -> "/vodshow/1.html"
        "热门连续剧" -> "/vodshow/2.html"
        "高分综艺" -> "/vodshow/3.html"
        "热血动漫" -> "/vodshow/4.html"
        "经典港片" -> "/vodshow/1---%E9%A6%99%E6%B8%AF--.html"
        "悬疑惊悚" -> "/vodshow/1---%E6%82%AC%E7%96%91--.html"
        "科幻大片" -> "/vodshow/1---%E7%A7%91%E5%B9%BB--.html"
        else -> null
    }

    internal fun interleave(lists: List<List<VideoItem>>): List<VideoItem> {
        val result = mutableListOf<VideoItem>()
        var maxLen = 0
        for (l in lists) {
            if (l.size > maxLen) maxLen = l.size
        }
        for (i in 0 until maxLen) {
            for (l in lists) {
                if (i < l.size) {
                    result.add(l[i])
                }
            }
        }
        return result
    }

    internal fun pageUrl(baseUrl: String, category: FeedCategory, page: Int): String {
        val categoryUrl = URI("$baseUrl/").resolve(categoryPath(baseUrl, category, page))
        if (ContentSourceCatalog.isHuangguo(baseUrl) || ContentSourceCatalog.isHuavod(baseUrl) || ContentSourceCatalog.isBeeg(baseUrl) || ContentSourceCatalog.is134x(baseUrl) || ContentSourceCatalog.isFanvide(baseUrl) || ContentSourceCatalog.is91Dongman(baseUrl)) return categoryUrl.toString()
        val params = categoryUrl.rawQuery.orEmpty().split('&').filter { it.isNotBlank() }
            .filterNot { it.substringBefore('=').equals("page", ignoreCase = true) }
            .toMutableList()
        if (page > 1) {
            params += "page=$page"
        }
        return URI(
            categoryUrl.scheme,
            categoryUrl.rawUserInfo,
            categoryUrl.host,
            categoryUrl.port,
            categoryUrl.rawPath,
            params.joinToString("&").takeIf { it.isNotBlank() },
            categoryUrl.rawFragment,
        ).toString()
    }

    internal fun pageUrl(baseUrl: String, category: SourceCategory, page: Int): String {
        val rawPath = category.path
        if (!rawPath.isNullOrBlank()) {
            if (ContentSourceCatalog.isHuavod(baseUrl)) {
                val pagedPath = if (page <= 1) rawPath else "${rawPath.removeSuffix(".html")}/page/$page.html"
                return URI("${baseUrl.trimEnd('/')}/").resolve(pagedPath).toString()
            }
            if (ContentSourceCatalog.is91Dongman(baseUrl)) {
                val effectiveBase = if (page > 1 && rawPath.trim('/') == "anime") "/anime/lifan/" else rawPath
                val effectivePage = if (page > 1 && rawPath.trim('/') == "anime") page - 1 else page
                val pagedPath = if (effectivePage <= 1) effectiveBase else "${effectiveBase.trimEnd('/')}/page/$effectivePage/"
                return URI("${baseUrl.trimEnd('/')}/").resolve(pagedPath).toString()
            }
            if (ContentSourceCatalog.isHuangguo(baseUrl)) {
                val pagedPath = if (page <= 1) rawPath else "${rawPath.trimEnd('/')}/$page/"
                return URI("${baseUrl.trimEnd('/')}/").resolve(pagedPath).toString()
            }
        }
        category.legacy?.let { return pageUrl(baseUrl, it, page) }
        val fallbackPath = rawPath ?: category.id
        val categoryUrl = URI("$baseUrl/").resolve(fallbackPath)
        val params = categoryUrl.rawQuery.orEmpty().split('&').filter { it.isNotBlank() }
            .filterNot { it.substringBefore('=').equals("page", ignoreCase = true) }
            .toMutableList()
        if (page > 1) params += "page=$page"
        return URI(
            categoryUrl.scheme,
            categoryUrl.rawUserInfo,
            categoryUrl.host,
            categoryUrl.port,
            categoryUrl.rawPath,
            params.joinToString("&").takeIf { it.isNotBlank() },
            categoryUrl.rawFragment,
        ).toString()
    }

    private suspend fun loadMissAvHtmlFeed(baseUrl: String, category: SourceCategory, page: Int): List<VideoItem> = coroutineScope {
        val route = when (category.kioskId ?: category.id) {
            "release", "popular" -> "/cn/release"
            "chinese-subtitle" -> "/cn/chinese-subtitle"
            "today-hot" -> "/cn/today-hot"
            "weekly-hot" -> "/cn/weekly-hot"
            "monthly-hot" -> "/cn/monthly-hot"
            "uncensored-leak" -> "/cn/uncensored-leak"
            "siro" -> "/cn/siro"
            "fc2" -> "/cn/fc2"
            else -> "/cn/new"
        }
        val subPage1 = (page - 1) * 2 + 1
        val subPage2 = subPage1 + 1
        val url1 = URI("${baseUrl.trimEnd('/')}/").resolve(if (subPage1 <= 1) route else "$route?page=$subPage1").toString()
        val url2 = URI("${baseUrl.trimEnd('/')}/").resolve("$route?page=$subPage2").toString()
        val d1 = async { runCatching { parseDocument(fetchDocument(url1, baseUrl), baseUrl) }.getOrNull() }
        val d2 = async { runCatching { parseDocument(fetchDocument(url2, baseUrl), baseUrl) }.getOrDefault(emptyList()) }
        val p1Items = d1.await() ?: emptyList()
        val merged = (p1Items + d2.await()).distinctBy(VideoItem::pageUrl)
        if (page == 1 && merged.isEmpty()) {
            throw IOException("MissAV 当前分类没有返回视频")
        }
        merged
    }

    private fun categoryPath(baseUrl: String, category: FeedCategory, page: Int): String {
        if (ContentSourceCatalog.is134x(baseUrl)) {
            val basePath = when (category) {
                FeedCategory.CURRENT_HOT -> "/popular"
                FeedCategory.MONTHLY_HOT -> "/featured"
                else -> "/"
            }
            return if (page <= 1) basePath else "$basePath?page=$page"
        }
        if (ContentSourceCatalog.isFanvide(baseUrl)) {
            val categoryId = if (category == FeedCategory.CURRENT_HOT) "new" else "popular"
            return FanvideRepository.feedUrl(categoryId, page)
        }
        if (ContentSourceCatalog.isBeeg(baseUrl)) {
            val tag = when (category) {
                FeedCategory.RECENT -> "index"
                FeedCategory.CURRENT_HOT -> "amateur"
                FeedCategory.MONTHLY_HOT -> "japanese"
                FeedCategory.FAVORITES -> "milf"
                FeedCategory.ALL -> "asian"
                else -> "index"
            }
            val limit = 20
            val offset = (page - 1) * limit
            return "/tag/videos/$tag?limit=$limit&offset=$offset"
        }
        if (ContentSourceCatalog.isHuavod(baseUrl)) {
            val typeId = when (category) {
                FeedCategory.RECENT -> 1
                FeedCategory.CURRENT_HOT -> 2
                FeedCategory.MONTHLY_HOT -> 3
                FeedCategory.FAVORITES -> 4
                FeedCategory.ALL -> 5
                else -> 1
            }
            return if (page <= 1) "/vodshow/$typeId.html" else "/vodshow/$typeId/page/$page.html"
        }
        if (ContentSourceCatalog.is91Dongman(baseUrl)) {
            val path = when (category) {
                FeedCategory.RECENT -> "/anime/lifan/"
                FeedCategory.CURRENT_HOT -> "/anime/3d/"
                FeedCategory.MONTHLY_HOT -> "/anime/ai/"
                FeedCategory.FAVORITES -> "/ranking/"
                FeedCategory.ALL -> "/anime/"
                else -> "/anime/lifan/"
            }
            return if (page <= 1) path else "${path.trimEnd('/')}/page/$page/"
        }
        if (ContentSourceCatalog.isMissAv(baseUrl)) {
            return when (category) {
                FeedCategory.CURRENT_HOT -> "/ja/release"
                else -> "/ja"
            }
        }
        if (!ContentSourceCatalog.isHuangguo(baseUrl)) return category.path
        val path = when (category) {
            FeedCategory.RECENT -> "/newest"
            FeedCategory.CURRENT_HOT -> "/recommend"
            FeedCategory.MONTHLY_HOT -> "/ai-manju/"
            FeedCategory.FAVORITES -> "/ai-huanlian/"
            FeedCategory.ALL -> "/ai-duanju/"
            else -> "/newest"
        }
        return if (page <= 1) path else "${path.trimEnd('/')}/$page/"
    }

    internal fun parseDocument(document: Document, baseUrl: String): List<VideoItem> {
        if (ContentSourceCatalog.is91Dongman(baseUrl)) {
            val dmItems = document.select(
                ".dm-card, .dm-comic-card, .dm-ranking-mobile-row, " +
                    "a.dm-card__media[href*=/anime/], a.dm-ranking-mobile-row__main[href*=/anime/]",
            )
                .asSequence()
                .mapNotNull { it.to91DongmanVideoItem(baseUrl) }
                .distinctBy(VideoItem::pageUrl)
                .toList()
            if (dmItems.isNotEmpty()) return dmItems
        }
        if (ContentSourceCatalog.isHuavod(baseUrl)) {
            val isSearchPage = document.location().contains("/vodsearch", ignoreCase = true) ||
                document.selectFirst(".search-box") != null
            if (isSearchPage) {
                val searchDoc = document.clone().apply {
                    select(".wap-diy-vod-e").remove()
                }
                return searchDoc.select(".search-box, .public-list-box")
                    .asSequence()
                    .mapNotNull { it.toHuavodVideoItem(baseUrl) }
                    .distinctBy(VideoItem::pageUrl)
                    .toList()
            }
            val huavodItems = document.select(".public-list-box")
                .asSequence()
                .mapNotNull { it.toHuavodVideoItem(baseUrl) }
                .distinctBy(VideoItem::pageUrl)
                .toList()
            if (huavodItems.isNotEmpty()) return huavodItems
        }
        if (ContentSourceCatalog.isMissAv(baseUrl)) {
            return document.select("a[href*=/cn/], a[href*=/ja/], a[href*=/en/]")
                .asSequence()
                .mapNotNull { it.toMissAvVideoItem(baseUrl) }
                .distinctBy(VideoItem::pageUrl)
                .toList()
        }
        if (ContentSourceCatalog.isHuangguo(baseUrl)) {
            val cleanDoc = document.clone().apply {
                select("#hg-search-suggest, .hg-search-suggest, template, .hg-card-grid[hidden]").remove()
            }
            val rankItems = cleanDoc.select(".hg-rank-item")
                .asSequence()
                .mapNotNull { it.toRankVideoItem(baseUrl) }
                .distinctBy(VideoItem::id)
                .toList()
            if (rankItems.isNotEmpty()) return rankItems

            val cardElements = cleanDoc.select(".hg-card-grid.is-active .hg-drama-card")
                .ifEmpty { cleanDoc.select(".hg-card-grid .hg-drama-card") }
                .ifEmpty { cleanDoc.select(".hg-drama-card") }
            if (cardElements.isNotEmpty()) {
                val cardItems = cardElements.asSequence()
                    .mapNotNull { card ->
                        val anchor = card.selectFirst("a.hg-drama-card__cover-link[href*=/video/], a.hg-drama-card__cover-link[href*=/detail/]")
                            ?: card.selectFirst("a[href*=/video/]:has(img), a[href*=/detail/]:has(img)")
                            ?: card.selectFirst("a[href*=/video/], a[href*=/detail/]")
                        anchor?.toVideoItem(baseUrl)
                    }
                    .distinctBy(VideoItem::id)
                    .toList()
                if (cardItems.isNotEmpty()) return cardItems
            }

            return cleanDoc.select("a[href*=video], a[href*=detail]")
                .asSequence()
                .mapNotNull { anchor -> anchor.toVideoItem(baseUrl) }
                .distinctBy(VideoItem::id)
                .toList()
        }

        // Huangguo's ranking pages use a different row structure from its card grids.
        // Parse those rows first so the cover anchor and title stay associated with the
        // same item, instead of relying on whichever detail link appears first.
        val rankItems = document.select(".hg-rank-item")
            .asSequence()
            .mapNotNull { it.toRankVideoItem(baseUrl) }
            .distinctBy(VideoItem::pageUrl)
            .toList()
        if (rankItems.isNotEmpty()) return rankItems

        return document.select("a[href*=view_video], a[href*=video], a[href*=detail]")
            .asSequence()
            .mapNotNull { anchor -> anchor.toVideoItem(baseUrl) }
            .distinctBy(VideoItem::pageUrl)
            .toList()
    }

    private suspend fun fetchDocument(requestUrl: String, baseUrl: String): Document {
        val sourceKey = SourceHealthRegistry.sourceKeyForUrl(baseUrl) ?: SourceHealthRegistry.sourceKeyForUrl(requestUrl)
        val candidateUrls = SourceHealthRegistry.expandCandidateUrls(sourceKey, requestUrl)
        val acceptLang = if (ContentSourceCatalog.isMissAv(baseUrl)) "ja,en-US;q=0.8,en;q=0.6" else "zh-CN,zh;q=0.9"
        val is91 = ContentSourceCatalog.is91(baseUrl)

        val headersBuilder: (String) -> Map<String, String> = { target ->
            buildMap {
                put("User-Agent", USER_AGENT)
                put("Accept-Language", acceptLang)
                runCatching { URI(target) }.getOrNull()?.let { u ->
                    put("Referer", "${u.scheme ?: "https"}://${u.authority}/")
                }
                if (is91) {
                    put("Cookie", "language=cn_CN; watch_times=1")
                }
            }
        }

        val result = if (candidateUrls.size > 1) {
            AuroraHttpClient.fetchHedgedText(
                sourceKey = sourceKey,
                candidateUrls = candidateUrls,
                headersBuilder = headersBuilder,
                timeoutMs = REQUEST_TIMEOUT_MS.toLong(),
            )
        } else {
            val single = candidateUrls.first()
            AuroraHttpClient.fetchText(
                url = single,
                sourceKey = sourceKey,
                headers = headersBuilder(single),
                timeoutMs = REQUEST_TIMEOUT_MS.toLong(),
            )
        }
        return Jsoup.parse(result.body, result.finalUrl)
    }

    private fun Element.toMissAvVideoItem(baseUrl: String): VideoItem? {
        val image = select("img")
            .firstOrNull { img ->
                val ref = img.attr("data-src").ifBlank { img.attr("src") }.trim().lowercase()
                ref.isNotEmpty() &&
                    !ref.startsWith("data:image") &&
                    !ref.startsWith("javascript:") &&
                    !ref.contains("/img/flags/")
            } ?: return null
        val pageUrl = SourceAddress.resolve(documentBase(baseUrl), attr("href").trim()) ?: return null
        val pathParts = runCatching { URI(pageUrl).path.trim('/').split('/') }.getOrDefault(emptyList())
        if (pathParts.size != 2 || pathParts.first() !in MISSAV_LANGUAGES || pathParts.last() in MISSAV_RESERVED_PATHS) {
            return null
        }
        val title = image.attr("alt").ifBlank { attr("title") }.ifBlank {
            selectFirst("h1, h2, h3, .my-2, .text-secondary, a[title]")?.text().orEmpty()
        }.trim().let { Parser.unescapeEntities(it, false) }.replace(Regex("\\s+"), " ")
        if (title.length < MIN_TITLE_LENGTH) return null
        val thumbnailReference = image.attr("data-src").ifBlank { image.attr("src") }
            .takeIf { ref ->
                val lower = ref.trim().lowercase()
                lower.isNotEmpty() && !lower.startsWith("data:image") && !lower.contains("/img/flags/")
            } ?: return null
        val thumbnail = SourceAddress.resolve(documentBase(baseUrl), thumbnailReference)?.takeIf(String::isNotBlank)
            ?: return null

        return VideoItem(
            id = pageUrl.sha256(),
            title = title,
            author = "MissAV",
            duration = "--:--",
            views = "MISSPipe 视频源",
            pageUrl = pageUrl,
            thumbnailUrl = thumbnail,
        )
    }

    private fun Element.to91DongmanVideoItem(baseUrl: String): VideoItem? {
        val anchor = if (tagName() == "a") this else selectFirst("a[href*=/anime/]") ?: return null
        val href = anchor.attr("href").trim()
        val pageUrl = SourceAddress.resolve(documentBase(baseUrl), href) ?: return null
        val container = if (tagName() == "a") parent() ?: this else this
        val title = container.selectFirst(
            ".dm-card__title h3, .dm-ranking-mobile-row__title, h3, a[title]",
        )?.text()?.trim()?.takeIf(String::isNotBlank)
            ?: anchor.attr("title").trim().takeIf(String::isNotBlank)
            ?: anchor.selectFirst("img")?.attr("alt")?.trim()?.takeIf(String::isNotBlank)
            ?: return null
        val img = container.selectFirst("img[data-src], img[src]") ?: anchor.selectFirst("img[data-src], img[src]")
        val thumbnail = img?.let {
            val rawDataSrc = it.attr("data-src").trim()
            val rawSrc = it.attr("src").trim()
            val reference = rawDataSrc.takeIf { s -> s.isNotBlank() && !s.contains("placeholder") }
                ?: rawSrc.takeIf { s -> s.isNotBlank() && !s.startsWith("data:") && !s.contains("placeholder") }
                ?: ""
            SourceAddress.resolve(documentBase(baseUrl), reference)
        }?.takeIf(String::isNotBlank)
        val duration = container.selectFirst(".dm-card__duration span, .dm-ranking-mobile-row__duration")?.text()?.trim() ?: "--:--"
        val views = container.selectFirst(".dm-card__views span, .dm-ranking-mobile-row__meta")?.text()?.trim() ?: "热播中"
        val author = container.selectFirst(".dm-card__badge, .dm-ranking-mobile-row__badge, .dm-chip")?.text()?.trim() ?: "91动漫"
        val id = Regex("/anime/[^/]+/(\\d+)").find(pageUrl)?.groupValues?.get(1) ?: pageUrl.hashCode().toString()
        return VideoItem(
            id = id,
            title = Parser.unescapeEntities(title, false),
            author = author,
            duration = duration,
            views = views,
            pageUrl = pageUrl,
            thumbnailUrl = thumbnail,
        )
    }

    private fun Element.toHuavodVideoItem(baseUrl: String): VideoItem? {
        val link = selectFirst("a[href*=/voddetail/]") ?: return null
        val href = link.attr("href").trim()
        val pageUrl = SourceAddress.resolve(documentBase(baseUrl), href) ?: return null
        val image = link.selectFirst("img") ?: selectFirst("img")
        val title = selectFirst(".thumb-txt a, .thumb-txt")?.text().orEmpty()
            .ifBlank { link.attr("title") }
            .ifBlank { selectFirst(".time-title")?.text().orEmpty() }
            .ifBlank { image?.attr("alt").orEmpty().removeSuffix("封面图").removeSuffix("海报") }
            .trim()
            .let { Parser.unescapeEntities(it, false) }
            .replace(Regex("\\s+"), " ")
        if (title.length < MIN_TITLE_LENGTH) return null

        val rawThumbnail = image?.let {
            val reference = it.attr("data-src")
                .ifBlank { it.attr("data-original") }
                .ifBlank { it.attr("src") }
            SourceAddress.resolve(documentBase(baseUrl), Parser.unescapeEntities(reference, false))
        }?.takeIf(String::isNotBlank)

        val upgradedThumbnail = rawThumbnail
            ?.takeUnless { CoverImageLoader.isDeadCoverHost(it) }
            ?.let { CoverImageLoader.upgradeCoverUrl(it) }
        val thumbnail = upgradedThumbnail ?: CoverImageLoader.quickDoubanLookup(title)

        val badgeText = selectFirst(".public-list-prb")?.text()?.trim().orEmpty()
        val score = (selectFirst(".public-list-prb .ft4") ?: selectFirst("i.ft4, span.ft4"))
            ?.text()
            ?.trim()
            ?.takeIf { it.matches(Regex("""^\d+(?:\.\d+)?$""")) }
        val tag = selectFirst(".public-prt")?.text()?.trim()?.takeIf(String::isNotBlank)
        val elseMeta = selectFirst(".thumb-else")?.text()?.trim()?.takeIf(String::isNotBlank)
        val views = score?.let { "评分 $it" }
            ?: tag
            ?: elseMeta
            ?: badgeText.takeIf(String::isNotBlank)
            ?: "全网热播"
        val duration = if (score == null && badgeText.isNotBlank()) badgeText else "--:--"

        return VideoItem(
            id = pageUrl.sha256(),
            title = title,
            author = "华视影院",
            duration = duration,
            views = views,
            pageUrl = pageUrl,
            thumbnailUrl = thumbnail,
        )
    }

    internal data class HuavodHeroSlide(
        val vodId: String,
        val pageUrl: String,
        val title: String,
        val categoryLabel: String,
        val bannerUrl: String,
    )

    private suspend fun loadHuavodHeroSlidesCached(baseUrl: String): List<HuavodHeroSlide> {
        val now = System.currentTimeMillis()
        val cached = huavodHeroCache
        if (cached != null && now - cached.first < HUAVOD_HERO_CACHE_TTL_MS && cached.second.isNotEmpty()) {
            return cached.second
        }
        val homeUrl = SourceAddress.resolve("${baseUrl.trimEnd('/')}/", "/") ?: "https://huavod.com/"
        val homeDoc = fetchDocument(homeUrl, baseUrl)
        val slides = parseHuavodHeroSlides(homeDoc, baseUrl)
        if (slides.isNotEmpty()) {
            huavodHeroCache = now to slides
        }
        return slides
    }

    internal fun parseHuavodHeroSlides(document: Document, baseUrl: String): List<HuavodHeroSlide> {
        val slides = mutableListOf<HuavodHeroSlide>()
        val seenVodIds = mutableSetOf<String>()
        for (slideEl in document.select(".swiper-slide")) {
            if (slideEl.selectFirst(".slide-time-img3--ad") != null) continue
            val link = slideEl.selectFirst("a[href*=/voddetail/]") ?: continue
            val href = link.attr("href").trim()
            if (href.contains("/advertiser", ignoreCase = true)) continue
            val vodId = HUAVOD_VOD_ID_REGEX.find(href)?.groupValues?.getOrNull(1) ?: continue
            val bannerEl = slideEl.selectFirst(".slide-time-img3:not(.slide-time-img3--ad)") ?: continue
            val style = bannerEl.attr("style")
            val rawBgUrl = CSS_BG_URL_REGEX.find(style)?.groupValues?.getOrNull(1)
                ?.let { Parser.unescapeEntities(it, false) }
                ?.trim('"', '\'', ' ')
                ?.takeIf(String::isNotBlank)
                ?: continue
            val resolvedBanner = SourceAddress.resolve(slideEl.documentBase(baseUrl), rawBgUrl) ?: continue
            if (resolvedBanner.contains("tv_default", ignoreCase = true) ||
                resolvedBanner.contains("/advertiser", ignoreCase = true)
            ) {
                continue
            }
            val bannerUrl = CoverImageLoader.upgradeCoverUrl(resolvedBanner) ?: resolvedBanner
            val slideTitle = slideEl.selectFirst(".slide-info-title")?.text()?.trim()
                ?.ifBlank { link.attr("title").trim() }
                ?.let { Parser.unescapeEntities(it, false) }
                ?.takeIf(String::isNotBlank)
                ?: "热门影视 $vodId"
            val categoryLabel = slideEl.selectFirst(".slide-info-type span")?.text()?.trim().orEmpty()
            if (seenVodIds.add(vodId)) {
                val pageUrl = SourceAddress.resolve(slideEl.documentBase(baseUrl), href)
                    ?: "https://huavod.com/voddetail/$vodId.html"
                slides += HuavodHeroSlide(
                    vodId = vodId,
                    pageUrl = pageUrl,
                    title = slideTitle,
                    categoryLabel = categoryLabel,
                    bannerUrl = bannerUrl,
                )
            }
        }
        return slides
    }

    internal fun enrichHuavodWithHeroSlides(
        records: List<VideoItem>,
        slides: List<HuavodHeroSlide>,
        category: FeedCategory,
    ): List<VideoItem> {
        if (slides.isEmpty()) return records
        val slideByVodId = slides.associateBy { it.vodId }
        val cardByVodId = records.mapNotNull { item ->
            val vodId = HUAVOD_VOD_ID_REGEX.find(item.pageUrl)?.groupValues?.getOrNull(1) ?: return@mapNotNull null
            vodId to item
        }.toMap()

        val enrichedRecords = records.map { item ->
            val vodId = HUAVOD_VOD_ID_REGEX.find(item.pageUrl)?.groupValues?.getOrNull(1)
            val heroBanner = vodId?.let { slideByVodId[it]?.bannerUrl }
            if (heroBanner != null) item.copy(heroThumbnailUrl = heroBanner) else item
        }

        val matchingSlides = slides.filter { slide ->
            val label = slide.categoryLabel
            when (category) {
                FeedCategory.RECENT -> label.contains("电影") || label.isBlank()
                FeedCategory.CURRENT_HOT -> label.contains("剧") && !label.contains("短剧")
                FeedCategory.MONTHLY_HOT -> label.contains("综艺")
                FeedCategory.FAVORITES -> label.contains("动漫")
                FeedCategory.ALL -> label.contains("短剧")
                else -> false
            }
        }.ifEmpty {
            if (category == FeedCategory.RECENT) slides else emptyList()
        }

        if (matchingSlides.isEmpty()) return enrichedRecords

        val promotedIds = mutableSetOf<String>()
        val promotedItems = matchingSlides.take(5).mapNotNull { slide ->
            if (!promotedIds.add(slide.vodId)) return@mapNotNull null
            val matched = cardByVodId[slide.vodId]
            if (matched != null) {
                matched.copy(heroThumbnailUrl = slide.bannerUrl)
            } else {
                VideoItem(
                    id = slide.pageUrl.sha256(),
                    title = slide.title,
                    author = "华视影院",
                    duration = "--:--",
                    views = slide.categoryLabel.ifBlank { "精选推荐" },
                    pageUrl = slide.pageUrl,
                    thumbnailUrl = CoverImageLoader.quickDoubanLookup(slide.title) ?: slide.bannerUrl,
                    heroThumbnailUrl = slide.bannerUrl,
                )
            }
        }
        if (promotedItems.isEmpty()) return enrichedRecords
        val remaining = enrichedRecords.filterNot { item ->
            val vodId = HUAVOD_VOD_ID_REGEX.find(item.pageUrl)?.groupValues?.getOrNull(1)
            vodId != null && promotedIds.contains(vodId)
        }
        return promotedItems + remaining
    }

    private fun Element.toRankVideoItem(baseUrl: String): VideoItem? {
        val cover = selectFirst("a.hg-rank-item__cover") ?: return null
        val href = cover.attr("href").trim()
        val pageUrl = SourceAddress.resolve(documentBase(baseUrl), href) ?: return null
        val image = cover.selectFirst("img")
        val title = selectFirst(".hg-rank-item__title")?.text().orEmpty()
            .ifBlank { image?.attr("alt").orEmpty() }
            .trim()
            .let { Parser.unescapeEntities(it, false) }
            .replace(Regex("\\s+"), " ")
        if (title.length < MIN_TITLE_LENGTH) return null

        val thumbnail = image?.let {
            val reference = it.attr("data-src").ifBlank { it.attr("src") }
            SourceAddress.resolve(documentBase(baseUrl), reference)
        }?.takeIf(String::isNotBlank)
        val heat = selectFirst(".hg-rank-item__heat-value, .hg-rank-metric-value")?.text()
            ?.trim()
            ?.takeIf(String::isNotBlank)

        return VideoItem(
            id = if (ContentSourceCatalog.isHuangguo(baseUrl)) huangguoCanonicalId(pageUrl) else pageUrl.sha256(),
            title = title,
            author = "黄果榜单",
            duration = "--:--",
            views = heat?.let { "热度 $it" } ?: "榜单更新中",
            pageUrl = pageUrl,
            thumbnailUrl = thumbnail,
        )
    }

    private fun Element.toVideoItem(baseUrl: String): VideoItem? {
        val href = attr("href").trim()
        if (href.isBlank()) return null

        val image = selectFirst("img") ?: parent()?.selectFirst("img")
        // Generic pagination/navigation links also contain "video" on the source site.
        // Keep fallback site compatibility, but never turn a text-only navigation link into a card.
        if (!href.contains("view_video", ignoreCase = true) && image == null) return null
        val title = selectFirst(".video-title, .vname, .vcap .vci, .vcap, .hg-drama-card__title")?.text().orEmpty()
            .ifBlank { attr("title") }
            .ifBlank { image?.attr("alt").orEmpty() }
            .ifBlank {
                if (ContentSourceCatalog.is91(baseUrl)) {
                    clone().apply { select(".thumb-overlay, .duration, .hd-text-icon, .original-text-icon").remove() }.text()
                } else {
                    text()
                }
            }
            .trim()
            .let { Parser.unescapeEntities(it, false) }
            .replace(Regex("\\s+"), " ")
        if (title.length < MIN_TITLE_LENGTH) return null

        val contextText = parent()?.text().orEmpty()
        val dramaEpisode = parent()?.selectFirst(".hg-drama-card__episode")?.text()?.trim()
            ?: parent()?.parent()?.selectFirst(".hg-drama-card__episode")?.text()?.trim()
        val dramaScore = parent()?.selectFirst(".hg-drama-card__score")?.text()?.trim()
            ?: parent()?.parent()?.selectFirst(".hg-drama-card__score")?.text()?.trim()

        val duration = selectFirst(".duration, .hg-drama-card__duration")?.text()?.trim()
            ?: dramaEpisode
            ?: DURATION_REGEX.find(contextText)?.value ?: "--:--"
        val author = AUTHOR_REGEX.find(contextText)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            .ifBlank { if (ContentSourceCatalog.isHuangguo(baseUrl)) "黄果短剧" else "匿名作者" }
        val views = dramaScore?.let { "评分 $it" }
            ?: VIEWS_REGEX.find(contextText)?.groupValues?.getOrNull(1)?.trim()?.let { "热度 $it" }
            ?: if (ContentSourceCatalog.isHuangguo(baseUrl)) "精选短剧" else "热度更新中"
        val pageUrl = SourceAddress.resolve(documentBase(baseUrl), href) ?: return null
        val thumbnail = image?.let {
            val reference = it.attr("data-src").ifBlank { it.attr("src") }
            SourceAddress.resolve(documentBase(baseUrl), reference)
        }?.takeIf(String::isNotBlank)

        return VideoItem(
            id = if (ContentSourceCatalog.isHuangguo(baseUrl)) huangguoCanonicalId(pageUrl) else pageUrl.sha256(),
            title = title,
            author = author,
            duration = duration,
            views = views,
            pageUrl = pageUrl,
            thumbnailUrl = thumbnail,
        )
    }

    private suspend fun loadBeegFeed(category: SourceCategory, page: Int): List<VideoItem> = withContext(Dispatchers.IO) {
        val tag = category.path?.takeIf(String::isNotBlank) ?: when (category.legacy) {
            FeedCategory.RECENT -> "index"
            FeedCategory.CURRENT_HOT -> "amateur"
            FeedCategory.MONTHLY_HOT -> "japanese"
            FeedCategory.FAVORITES -> "milf"
            FeedCategory.ALL -> "asian"
            else -> category.id.ifBlank { "index" }
        }
        val limit = 48
        val offset = (page - 1) * limit
        val url = "https://store.externulls.com/tag/videos/$tag?limit=$limit&offset=$offset"
        val jsonText = try {
            fetchJson(url)
        } catch (error: HttpStatusException) {
            if (page > 1 && (error.statusCode == 404 || error.statusCode == 400)) return@withContext emptyList()
            throw error
        }
        val records = parseBeegJson(jsonText, ContentSourceCatalog.BEEG_BASE_URL)
        if (page == 1 && records.isEmpty()) {
            throw IOException("视频源已连接，但当前分类没有返回视频")
        }
        records
    }

    private suspend fun searchBeeg(query: String, page: Int): List<VideoItem> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        val candidateTags = listOf(
            trimmed.replace(Regex("\\s+"), ""),
            trimmed.split(Regex("\\s+")).firstOrNull().orEmpty(),
        ).filter { it.isNotBlank() }.distinct()

        val limit = 20
        val offset = (page - 1) * limit
        for (tag in candidateTags) {
            val url = "https://store.externulls.com/tag/videos/$tag?limit=$limit&offset=$offset"
            val records = runCatching {
                val jsonText = fetchJson(url)
                parseBeegJson(jsonText, ContentSourceCatalog.BEEG_BASE_URL)
            }.getOrDefault(emptyList())
            if (records.isNotEmpty()) return@withContext records
        }
        emptyList()
    }

    internal fun parseBeegJson(jsonText: String, baseUrl: String): List<VideoItem> {
        val array = runCatching { JSONArray(jsonText) }.getOrNull() ?: return emptyList()
        val items = mutableListOf<VideoItem>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            obj.toBeegVideoItem(baseUrl)?.let { items.add(it) }
        }
        return items.distinctBy(VideoItem::pageUrl)
    }

    private fun JSONObject.toBeegVideoItem(baseUrl: String): VideoItem? {
        val fileObj = optJSONObject("file") ?: return null
        val fileId = fileObj.optLong("id", 0L).takeIf { it > 0 } ?: return null
        val durationSec = fileObj.optInt("fl_duration", 0)
        val durationStr = if (durationSec > 0) {
            val m = durationSec / 60
            val s = durationSec % 60
            String.format(java.util.Locale.US, "%02d:%02d", m, s)
        } else "--:--"

        var title = "Beeg Video"
        val dataArr = fileObj.optJSONArray("data")
        if (dataArr != null) {
            for (i in 0 until dataArr.length()) {
                val d = dataArr.optJSONObject(i)
                if (d?.optString("cd_column") == "sf_name") {
                    val value = d.optString("cd_value").trim()
                    if (value.isNotBlank()) {
                        title = value
                        break
                    }
                }
            }
        }
        title = Parser.unescapeEntities(title, false)

        var author = "Beeg"
        val tagsArr = optJSONArray("tags")
        if (tagsArr != null && tagsArr.length() > 0) {
            for (i in 0 until tagsArr.length()) {
                val tag = tagsArr.optJSONObject(i)
                if (tag != null && (tag.optBoolean("is_owner", false) || tag.optBoolean("is_person", false))) {
                    val name = tag.optString("tg_name").trim()
                    if (name.isNotBlank()) {
                        author = name
                        break
                    }
                }
            }
            if (author == "Beeg") {
                val firstName = tagsArr.optJSONObject(0)?.optString("tg_name")?.trim().orEmpty()
                if (firstName.isNotBlank()) author = firstName
            }
        }

        val factsArr = optJSONArray("fc_facts")
        val viewsCount = factsArr?.optJSONObject(0)?.optLong("fc_st_views", 0L) ?: 0L
        val viewsStr = if (viewsCount >= 10000) {
            String.format(java.util.Locale.US, "%.1f萬次播放", viewsCount / 10000.0)
        } else if (viewsCount > 0) {
            "$viewsCount 次播放"
        } else "Beeg 視頻源"

        val thumbOffset = factsArr?.optJSONObject(0)?.optJSONArray("fc_thumbs")?.optInt(0, 0) ?: 0
        val thumbUrl = "https://thumbs.externulls.com/videos/$fileId/$thumbOffset.webp"
        val pageUrl = "https://beeg.com/-0$fileId"

        return VideoItem(
            id = fileId.toString(),
            title = title,
            author = author,
            duration = durationStr,
            views = viewsStr,
            pageUrl = pageUrl,
            thumbnailUrl = thumbUrl,
        )
    }

    private fun fetchJson(requestUrl: String): String {
        return AuroraHttpClient.fetchText(
            url = requestUrl,
            sourceKey = SourceHealthRegistry.sourceKeyForUrl(requestUrl),
            headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "application/json, text/plain, */*",
            ),
            timeoutMs = REQUEST_TIMEOUT_MS.toLong(),
            learnRedirectMirror = false,
        ).body
    }

    companion object {
        private val huangguoFeedCache = java.util.Collections.synchronizedMap(
            object : LinkedHashMap<String, Pair<Long, List<VideoItem>>>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, List<VideoItem>>>?): Boolean =
                    size > 64
            },
        )
        @Volatile private var huavodHeroCache: Pair<Long, List<HuavodHeroSlide>>? = null
        private const val HUAVOD_HERO_CACHE_TTL_MS = 10 * 60 * 1000L
        private val HUAVOD_VOD_ID_REGEX = Regex("""/voddetail/(\d+)\.html""")
        private val CSS_BG_URL_REGEX = Regex("""background-image\s*:\s*url\((?:['"]|&quot;|&#39;)?([^)'"]+)(?:['"]|&quot;|&#39;)?\)""", RegexOption.IGNORE_CASE)
        private const val REQUEST_TIMEOUT_MS = 15_000
        private const val MIN_TITLE_LENGTH = 2
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 Chrome/139 Mobile Safari/537.36"
        private val DURATION_REGEX = Regex("\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b")
        private val AUTHOR_REGEX = Regex("(?:作者|上传者)[:：]\\s*([^\\s·|]+)")
        private val VIEWS_REGEX = Regex("(?:热度|观看|播放)[:：]?\\s*([\\d,.万]+)")
        private val HUANGGUO_DRAMA_ID_REGEX = Regex("/(?:video|detail)/(\\d+)")

        internal fun huangguoCanonicalId(pageUrl: String): String {
            val dramaId = HUANGGUO_DRAMA_ID_REGEX.find(pageUrl)?.groupValues?.getOrNull(1)
            return if (!dramaId.isNullOrBlank()) "hg-$dramaId" else pageUrl.sha256()
        }
        private val MISSAV_LANGUAGES = setOf("cn", "ja", "en")
        private val MISSAV_RESERVED_PATHS = setOf(
            "popular", "recommended", "new", "release", "search", "vip",
            "chinese-subtitle", "uncensored-leak", "english-subtitle",
            "today-hot", "weekly-hot", "monthly-hot",
            "siro", "luxu", "gana", "maan", "scute", "ara",
            "fc2", "heyzo", "tokyohot", "1pondo", "caribbeancom", "caribbeancompr",
            "10musume", "pacopacomama", "gachinco", "xxxav", "marriedslash",
            "naughty4610", "naughty0930", "madou", "twav", "furuke", "klive", "clive",
            "saved", "playlists", "history", "contact", "ads", "terms", "privacy",
            "upload", "articles", "login", "register", "forgot-password",
            "genres", "actresses", "makers", "labels", "series", "ranking", "vr",
        )

        private fun String.sha256(): String = MessageDigest.getInstance("SHA-256")
            .digest(toByteArray())
            .take(12)
            .joinToString("") { "%02x".format(it) }

        internal fun friendlyLoadErrorMessage(error: Throwable, fallback: String = "内容加载失败，请稍后重试。"): String {
            val raw = error.message?.trim().orEmpty()
            val lower = raw.lowercase()
            return when {
                error is java.net.UnknownHostException ||
                    lower.contains("unable to resolve host") ||
                    lower.contains("unknownhost") ||
                    lower.contains("nxdomain") ->
                    "当前节点无法解析该源域名，请检查网络或代理设置后切换可用数据源"
                lower.contains("connection closed") ||
                    lower.contains("unexpected end of stream") ||
                    lower.contains("eofexception") ||
                    lower.contains("connection reset") ||
                    lower.contains("broken pipe") ->
                    "源站连接被意外中断（可能域名暂不可用或被防火墙拦截），请稍后重试或切换其他数据源"
                error is java.net.SocketTimeoutException || lower.contains("timeout") ->
                    "请求源站超时，请检查当前网络线路后重试"
                error is javax.net.ssl.SSLException || lower.contains("ssl") || lower.contains("handshake") ->
                    "与源站建立安全连接失败（TLS 握手异常），请确认网络代理或系统时间"
                lower.contains("http error fetching url") && lower.contains("status=404") ->
                    "目标页面或栏目已失效（HTTP 404），请尝试切换分类或更换数据源"
                lower.contains("http error fetching url") && lower.contains("status=403") ->
                    "源站拒绝访问（HTTP 403 / 触发防护验证），请稍后重试或切换其他源"
                raw.isBlank() -> fallback
                else -> raw
            }
        }
    }

    private fun Element.documentBase(fallback: String): String = baseUri().ifBlank { "$fallback/" }

    private fun isHuangguoHost(baseUrl: String): Boolean = ContentSourceCatalog.isHuangguo(baseUrl)
}
