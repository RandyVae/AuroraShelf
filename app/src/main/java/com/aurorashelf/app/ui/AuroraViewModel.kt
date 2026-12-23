package com.aurorashelf.app.ui

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aurorashelf.app.core.AuroraCoreManager
import com.aurorashelf.app.core.UnifiedSourceRegistry
import com.aurorashelf.app.data.AggregateSearchEngine
import com.aurorashelf.app.data.AppPreferences
import com.aurorashelf.app.data.PREFETCH_LOG_TAG
import com.aurorashelf.app.data.PlaybackResolver
import com.aurorashelf.app.data.SiteSearchSectionState
import com.aurorashelf.app.data.isPrefetchEnabled
import com.aurorashelf.app.data.playback.StreamPreloadCache
import com.aurorashelf.app.data.VideoRepository
import com.aurorashelf.app.data.SourceAddress
import com.aurorashelf.app.data.resilience.SourceHealthRegistry
import com.aurorashelf.app.data.resilience.SourceSnapshotStore
import com.aurorashelf.app.model.AppDestination
import com.aurorashelf.app.model.ContentSourceCatalog
import com.aurorashelf.app.model.FeedCategory
import com.aurorashelf.app.model.SourceCategory
import com.aurorashelf.app.model.VideoItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import uniffi.aurora_core.FfiTagSuggestion
import uniffi.aurora_core.FfiWorkReference
import java.util.concurrent.ConcurrentHashMap

data class AuroraUiState(
    val destination: AppDestination = AppDestination.HOME,
    val category: SourceCategory = SourceCategory.FALLBACK,
    val videos: List<VideoItem> = emptyList(),
    val allKnownVideos: List<VideoItem> = emptyList(),
    val favoriteIds: Set<String> = emptySet(),
    val historyIds: List<String> = emptyList(),
    val sourceUrl: String = "",
    val query: String = "",
    val searchResults: List<VideoItem> = emptyList(),
    val isSearching: Boolean = false,
    val searchMessage: String? = null,
    /** True when [searchResults] came from a site-wide network search instead of local matching. */
    val isRemoteSearch: Boolean = false,
    val selectedVideo: VideoItem? = null,
    val isSearchOpen: Boolean = false,
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val isLoadingMore: Boolean = false,
    val canLoadMore: Boolean = true,
    val loadMoreError: String? = null,
    val message: String? = null,
)

class AuroraViewModel(application: Application) : AndroidViewModel(application) {
    private val preferences = AppPreferences.get(application)
    private val repository = VideoRepository()
    private val aggregateEngine = AggregateSearchEngine(scope = viewModelScope, maxConcurrency = 4)
    private var refreshJob: Job? = null
    private var loadMoreJob: Job? = null
    private var feedGeneration: Long = 0L
    private var searchJob: Job? = null
    private var searchGeneration: Long = 0L
    private var feedPrewarmJob: Job? = null
    private var visiblePrewarmJob: Job? = null
    private var nextPage = 1
    private val initialSourceUrl = preferences.sourceUrl
    private val initialCategory = ContentSourceCatalog.sourceCategories(initialSourceUrl).let { available ->
        available.firstOrNull { it.legacy == FeedCategory.MONTHLY_HOT }
            ?: available.firstOrNull()
            ?: SourceCategory.FALLBACK
    }
    private val initialSnapshotVideos: List<VideoItem> =
        SourceSnapshotStore.getVideoFeed(initialSourceUrl, initialCategory.cacheKey)?.items
            ?: preferences.cachedFeed()?.takeIf {
                it.sourceUrl == initialSourceUrl &&
                    (it.categoryPath == initialCategory.cacheKey || it.categoryPath == initialCategory.path) &&
                    isFreshFeed(it.savedAtMillis)
            }?.videos.orEmpty()
    private val _uiState = MutableStateFlow(
        AuroraUiState(
            sourceUrl = initialSourceUrl,
            category = initialCategory,
            // Paint the last-known first page immediately; refresh() replaces it silently.
            videos = initialSnapshotVideos,
            favoriteIds = preferences.favoriteIds(),
            historyIds = preferences.historyIds(),
            // Kept synchronous: favorites/history screens must be complete on the first frame,
            // otherwise a freshly started app can briefly show an empty library.
            allKnownVideos = capKnownVideos(initialSnapshotVideos, preferences.savedVideos()),
        ),
    )
    val uiState: StateFlow<AuroraUiState> = _uiState.asStateFlow()

    val aggregateSections: StateFlow<List<SiteSearchSectionState>> = aggregateEngine.sections
    val excludedSourceKeys: StateFlow<Set<String>> = AuroraCoreManager.aggregateExcluded

    private val _workReferences = MutableStateFlow<List<FfiWorkReference>>(emptyList())
    val workReferences: StateFlow<List<FfiWorkReference>> = _workReferences.asStateFlow()

    private val _tagSuggestions = MutableStateFlow<List<FfiTagSuggestion>>(emptyList())
    val tagSuggestions: StateFlow<List<FfiTagSuggestion>> = _tagSuggestions.asStateFlow()

    private val _revealBlocked = MutableStateFlow(false)
    val revealBlocked: StateFlow<Boolean> = _revealBlocked.asStateFlow()

    private val _searchDomainFilter = MutableStateFlow<com.aurorashelf.app.core.UnifiedSourceDomain?>(null)
    val searchDomainFilter: StateFlow<com.aurorashelf.app.core.UnifiedSourceDomain?> = _searchDomainFilter.asStateFlow()

    private val _searchHistory = MutableStateFlow<List<String>>(emptyList())
    val searchHistory: StateFlow<List<String>> = _searchHistory.asStateFlow()

    init {
        if (initialSnapshotVideos.isNotEmpty()) {
            Log.i("AuroraPerf", "video_swr_init ms=1 count=${initialSnapshotVideos.size}")
        }
        viewModelScope.launch {
            aggregateEngine.sections.collect { sections ->
                val flattened = sections.flatMap { it.items }.distinctBy(VideoItem::id)
                val searching = sections.any { it.isLoading }
                val totalFailed = sections.count { it.error != null }
                val message = when {
                    !searching && sections.isNotEmpty() && flattened.isEmpty() && totalFailed == sections.size ->
                        "全网来源暂不可达，请检查网络或逐源重试"
                    !searching && sections.isNotEmpty() && flattened.isEmpty() ->
                        "全网来源未找到相关内容"
                    else -> null
                }
                _uiState.update { state ->
                    if (!state.isRemoteSearch && !state.isSearching && sections.isEmpty()) {
                        state
                    } else {
                        state.copy(
                            searchResults = flattened,
                            isSearching = searching,
                            isRemoteSearch = sections.isNotEmpty(),
                            allKnownVideos = capKnownVideos(flattened, state.allKnownVideos, preferences.savedVideos()),
                            searchMessage = message,
                        )
                    }
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            _searchHistory.value = AuroraCoreManager.getSearchHistory("all", 15)
        }
        // Warm the covers & playback streams of the cached first page before Compose lays them out.
        prefetchCovers(initialSnapshotVideos)
        prewarmActiveFeed(initialSnapshotVideos)
        refresh()
    }

    /**
     * Downloads the first few covers in parallel off the main thread so the first visible cards can
     * paint instantaneously from cache.
     */
    private fun prefetchCovers(videos: List<VideoItem>) {
        val targets = videos.asSequence()
            .mapNotNull { video -> video.thumbnailUrl?.let { it to video.pageUrl } }
            .distinctBy { it.first }
            .take(COVER_PREFETCH_LIMIT)
            .toList()
        if (targets.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val semaphore = Semaphore(6)
            coroutineScope {
                targets.map { (url, referer) ->
                    async {
                        semaphore.withPermit {
                            runCatching { CoverImageLoader.load(url, referer) }
                        }
                    }
                }.awaitAll()
            }
        }
    }

    /**
     * Warms streams & media prefixes for all 19 video sources:
     * - Huavod: staggered 350ms `/Player/next` `mt` tokens for top 6 + resolve/prebuffer ONLY top 1 (avoids BunnyCDN 428).
     * - All other 18 sources: bounded concurrency=3 resolves top 6 & prebuffers top 3 into 64 MB `StreamPreloadCache`.
     */
    private fun prewarmActiveFeed(videos: List<VideoItem>) {
        val targets = videos.distinctBy(VideoItem::pageUrl).take(STREAM_PREFETCH_LIMIT)
        if (targets.isEmpty()) return
        feedPrewarmJob?.cancel()
        feedPrewarmJob = viewModelScope.launch(Dispatchers.IO) {
            delay(DETAIL_PREFETCH_DELAY_MS)
            val appContext = getApplication<Application>()
            val canPrefetchMedia = isPrefetchEnabled(appContext)
            val resolver = PlaybackResolver()
            val huavodUrls = targets.map(VideoItem::pageUrl).filter(ContentSourceCatalog::isHuavod)

            if (huavodUrls.isNotEmpty()) {
                resolver.prewarmHuavodTokens(huavodUrls, limit = STREAM_PREFETCH_LIMIT)
                if (canPrefetchMedia && !StreamPreloadCache.isPlaybackActive) {
                    runCatching {
                        val leadSource = resolver.resolve(huavodUrls.first())
                        StreamPreloadCache.prebuffer(appContext, leadSource)
                    }
                }
                return@launch
            }

            val semaphore = Semaphore(STREAM_PREFETCH_CONCURRENCY)
            coroutineScope {
                targets.mapIndexed { idx, video ->
                    async {
                        semaphore.withPermit {
                            if (StreamPreloadCache.isPlaybackActive) return@withPermit
                            val resolved = runCatching { resolver.resolve(video.pageUrl) }.getOrNull()
                                ?: return@withPermit
                            if (idx < STREAM_PREBUFFER_LIMIT && canPrefetchMedia && !StreamPreloadCache.isPlaybackActive) {
                                StreamPreloadCache.prebuffer(appContext, resolved)
                            }
                        }
                    }
                }.awaitAll()
            }
        }
    }

    /** Scroll-triggered debounced predictive prewarm for currently visible cards. */
    fun onVisibleVideosChanged(visibleVideos: List<VideoItem>) {
        if (visibleVideos.isEmpty()) return
        val candidates = visibleVideos.distinctBy(VideoItem::pageUrl).take(3)
        visiblePrewarmJob?.cancel()
        visiblePrewarmJob = viewModelScope.launch(Dispatchers.IO) {
            delay(VISIBLE_PREWARM_DEBOUNCE_MS)
            if (StreamPreloadCache.isPlaybackActive) return@launch
            val appContext = getApplication<Application>()
            val canPrefetchMedia = isPrefetchEnabled(appContext)
            val resolver = PlaybackResolver()
            val huavodUrls = candidates.map(VideoItem::pageUrl).filter(ContentSourceCatalog::isHuavod)
            if (huavodUrls.isNotEmpty()) {
                resolver.prewarmHuavodTokens(huavodUrls, limit = 3)
                return@launch
            }
            candidates.forEachIndexed { idx, video ->
                if (StreamPreloadCache.isPlaybackActive) return@launch
                val resolved = runCatching { resolver.resolve(video.pageUrl) }.getOrNull()
                if (idx == 0 && resolved != null && canPrefetchMedia && !StreamPreloadCache.isPlaybackActive) {
                    StreamPreloadCache.prebuffer(appContext, resolved)
                }
            }
        }
    }

    /**
     * Warms the detail pages of the first two feed items shortly after the first page lands, so a
     * tap has a hot 60 s page cache. Honours the prefetch setting and the metered-network policy,
     * runs off the main thread, and never repeats the same page within the cache window.
     */
    private fun prefetchDetails(videos: List<VideoItem>) {
        val targets = videos.asSequence()
            .map(VideoItem::pageUrl)
            .filter(String::isNotBlank)
            .distinct()
            .take(DETAIL_PREFETCH_COUNT)
            .toList()
        if (targets.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            delay(DETAIL_PREFETCH_DELAY_MS)
            val appContext = getApplication<Application>()
            if (!isPrefetchEnabled(appContext)) {
                Log.i(PREFETCH_LOG_TAG, "detail skipped")
                return@launch
            }
            val now = System.currentTimeMillis()
            val freshTargets = targets.filter { pageUrl ->
                now - (recentDetailPrefetches[pageUrl] ?: 0L) > DETAIL_PREFETCH_DEDUPE_MS
            }
            if (freshTargets.isEmpty()) return@launch
            freshTargets.forEach { pageUrl -> recentDetailPrefetches[pageUrl] = now }
            Log.i(PREFETCH_LOG_TAG, "detail start count=${freshTargets.size}")
            val resolver = PlaybackResolver()
            freshTargets.forEach { pageUrl -> resolver.prefetchDetail(pageUrl) }
            Log.i(PREFETCH_LOG_TAG, "detail done count=${freshTargets.size}")
        }
    }

    private fun isFreshFeed(savedAtMillis: Long): Boolean =
        savedAtMillis > 0 && System.currentTimeMillis() - savedAtMillis in 0..FEED_CACHE_TTL_MS

    private fun applyCachedFeed(sourceUrl: String, category: SourceCategory) {
        val startedAt = System.currentTimeMillis()
        val snapshot = SourceSnapshotStore.getVideoFeed(sourceUrl, category.cacheKey)
        val cachedVideos = if (snapshot != null && snapshot.items.isNotEmpty()) {
            snapshot.items
        } else {
            val legacy = preferences.cachedFeed()
            if (legacy != null &&
                legacy.sourceUrl == sourceUrl &&
                (legacy.categoryPath == category.cacheKey || legacy.categoryPath == category.path) &&
                isFreshFeed(legacy.savedAtMillis)
            ) {
                legacy.videos
            } else {
                emptyList()
            }
        }
        if (cachedVideos.isEmpty()) return
        val distinct = deduplicateFeedVideos(cachedVideos)
        prefetchCovers(distinct)
        prewarmActiveFeed(distinct)
        _uiState.update {
            it.copy(
                videos = distinct,
                allKnownVideos = capKnownVideos(distinct, it.allKnownVideos, preferences.savedVideos()),
                canLoadMore = true,
                message = null,
            )
        }
        Log.i("AuroraPerf", "video_swr_hit ms=${System.currentTimeMillis() - startedAt} count=${distinct.size} fresh=${snapshot?.isFresh ?: false}")
    }

    fun selectDestination(destination: AppDestination) {
        _uiState.update { it.copy(destination = destination, isSearchOpen = false, selectedVideo = null) }
    }

    fun selectCategory(category: SourceCategory) {
        if (_uiState.value.category == category) return
        _uiState.update { it.copy(category = category) }
        applyCachedFeed(_uiState.value.sourceUrl, category)
        refresh()
    }

    fun updateQuery(query: String) {
        if (query.isBlank()) {
            searchJob?.cancel()
            searchJob = null
            searchGeneration++
            aggregateEngine.cancel()
            _workReferences.value = emptyList()
            _tagSuggestions.value = emptyList()
            _uiState.update {
                it.copy(
                    query = query,
                    searchResults = emptyList(),
                    isRemoteSearch = false,
                    isSearching = false,
                    searchMessage = null,
                )
            }
        } else {
            val trimmed = query.trim()
            val catalogJson = UnifiedSourceRegistry.catalogJsonForWorkRefs()
            _workReferences.value = AuroraCoreManager.matchWorkReferences(catalogJson, trimmed, "all", false)
            _tagSuggestions.value = AuroraCoreManager.suggestTags(trimmed, 10)
            _uiState.update { it.copy(query = query, searchMessage = null) }
        }
    }

    fun setSearchOpen(isOpen: Boolean) {
        if (!isOpen) {
            searchJob?.cancel()
            searchJob = null
            searchGeneration++
            aggregateEngine.cancel()
            _workReferences.value = emptyList()
            _tagSuggestions.value = emptyList()
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                _searchHistory.value = AuroraCoreManager.getSearchHistory("all", 15)
            }
        }
        _uiState.update {
            it.copy(
                isSearchOpen = isOpen,
                query = if (isOpen) it.query else "",
                searchResults = if (isOpen) it.searchResults else emptyList(),
                isRemoteSearch = if (isOpen) it.isRemoteSearch else false,
                isSearching = if (isOpen) it.isSearching else false,
                searchMessage = null,
            )
        }
    }

    fun search() {
        val targetQuery = _uiState.value.query.trim()
        if (targetQuery.isBlank()) return
        searchJob?.cancel()
        searchGeneration++
        _uiState.update {
            it.copy(
                isSearching = true,
                searchResults = emptyList(),
                isRemoteSearch = true,
                searchMessage = null,
            )
        }
        aggregateEngine.start(
            query = targetQuery,
            domainFilter = _searchDomainFilter.value,
            excludedKeys = excludedSourceKeys.value,
            revealBlocked = _revealBlocked.value,
        )
        viewModelScope.launch(Dispatchers.IO) {
            _searchHistory.value = AuroraCoreManager.getSearchHistory("all", 15)
        }
    }

    fun setSearchDomainFilter(domain: com.aurorashelf.app.core.UnifiedSourceDomain?) {
        if (_searchDomainFilter.value == domain) return
        _searchDomainFilter.value = domain
        if (_uiState.value.query.isNotBlank() && _uiState.value.isRemoteSearch) {
            search()
        }
    }

    fun loadMoreSearchSection(sourceKey: String) {
        aggregateEngine.loadMore(sourceKey, revealBlocked = _revealBlocked.value)
    }

    fun retrySearchSection(sourceKey: String) {
        aggregateEngine.retry(sourceKey, revealBlocked = _revealBlocked.value)
    }

    fun toggleRevealBlocked() {
        val next = !_revealBlocked.value
        _revealBlocked.value = next
        if (_uiState.value.query.isNotBlank() && _uiState.value.isRemoteSearch) {
            search()
        }
    }

    fun toggleExcludedSource(sourceKey: String) {
        val current = excludedSourceKeys.value
        val next = if (sourceKey in current) current - sourceKey else current + sourceKey
        AuroraCoreManager.setAggregateExcluded(next)
        if (_uiState.value.query.isNotBlank() && _uiState.value.isRemoteSearch) {
            search()
        }
    }

    fun clearSearchHistory() {
        AuroraCoreManager.clearSearchHistory("all")
        _searchHistory.value = emptyList()
    }

    fun openWorkReference(ref: FfiWorkReference) {
        val rawKey = ref.sourceKey.removePrefix("plugin:")
        if (ref.sourceKey.startsWith("plugin:")) {
            viewModelScope.launch(Dispatchers.IO) {
                val args = JSONArray().put(JSONObject().put("id", ref.workId)).toString()
                val res = AuroraCoreManager.browsePlugin(rawKey, "detail", args)
                res.onSuccess { wrapper ->
                    val valObj = wrapper.optJSONObject("value")
                    val title = valObj?.optString("title").orEmpty().ifBlank { ref.workId }
                    val url = valObj?.optString("url").orEmpty()
                    val cover = valObj?.optString("cover")
                    val item = VideoItem(
                        id = "plugin:$rawKey:${ref.workId}",
                        title = title,
                        author = rawKey,
                        duration = valObj?.optString("duration").orEmpty(),
                        views = rawKey,
                        pageUrl = url,
                        thumbnailUrl = cover,
                    )
                    if (url.isNotBlank()) {
                        openVideo(item)
                    } else {
                        updateQuery(title)
                        search()
                    }
                }.onFailure {
                    updateQuery(ref.workId)
                    search()
                }
            }
        } else {
            updateQuery(ref.workId)
            search()
        }
    }

    fun openVideo(video: VideoItem) {
        preferences.addToHistory(video.id)
        preferences.saveVideo(video)
        // 关键落地：用户点击卡片进入详情的瞬间，后台立即静默启动华视首集换链倒计时
        if (ContentSourceCatalog.isHuavod(video.pageUrl)) {
            PlaybackResolver().prewarmHuavod(video.pageUrl)
        }
        _uiState.update {
            it.copy(selectedVideo = video, historyIds = preferences.historyIds(), message = null)
        }
    }

    fun closeVideo() {
        _uiState.update { it.copy(selectedVideo = null) }
    }

    fun toggleFavorite(video: VideoItem) {
        preferences.toggleFavorite(video.id)
        preferences.saveVideo(video)
        _uiState.update { it.copy(favoriteIds = preferences.favoriteIds()) }
    }

    fun saveSourceUrl(value: String) {
        if (SourceAddress.error(value) != null) return
        preferences.sourceUrl = value
        val nextSource = preferences.sourceUrl
        val availableCategories = ContentSourceCatalog.sourceCategories(nextSource)
        val previousCategory = _uiState.value.category
        val nextCategory = availableCategories.firstOrNull { it.id == previousCategory.id }
            ?: availableCategories.firstOrNull()
            ?: SourceCategory.FALLBACK
        val preloadedVideos = SourceSnapshotStore.getVideoFeed(nextSource, nextCategory.cacheKey)?.items
            ?.let(::deduplicateFeedVideos)
            .orEmpty()
        _uiState.update {
            it.copy(
                sourceUrl = nextSource,
                category = nextCategory,
                destination = AppDestination.HOME,
                videos = preloadedVideos,
                allKnownVideos = capKnownVideos(preloadedVideos, it.allKnownVideos, preferences.savedVideos()),
                searchResults = emptyList(),
                isRemoteSearch = false,
                canLoadMore = true,
                message = null,
            )
        }
        if (preloadedVideos.isNotEmpty()) {
            prefetchCovers(preloadedVideos)
            Log.i("AuroraPerf", "video_switch_swr_hit source=${ContentSourceCatalog.displayName(nextSource)} count=${preloadedVideos.size}")
        } else {
            applyCachedFeed(nextSource, nextCategory)
        }
        refresh()
    }

    fun refresh() {
        val snapshot = _uiState.value
        refreshJob?.cancel()
        loadMoreJob?.cancel()
        val gen = ++feedGeneration
        nextPage = if (snapshot.videos.isNotEmpty()) 2 else 1
        val startedAt = System.currentTimeMillis()
        refreshJob = viewModelScope.launch {
            _uiState.update {
                // 若当前已有 SWR 缓存内容，保持静默后台刷新而不清空首屏，同时用 isRefreshing 阻断 frame-1 并发翻页竞争
                it.copy(
                    isLoading = it.videos.isEmpty(),
                    isRefreshing = true,
                    isLoadingMore = false,
                    canLoadMore = true,
                    loadMoreError = null,
                    message = null,
                )
            }
            runCatching { repository.loadFeed(snapshot.sourceUrl, snapshot.category, page = 1) }
                .onSuccess { rawVideos ->
                    if (feedGeneration != gen) return@onSuccess
                    val videos = deduplicateFeedVideos(rawVideos)
                    nextPage = 2
                    SourceSnapshotStore.putVideoFeed(snapshot.sourceUrl, snapshot.category.cacheKey, videos)
                    preferences.saveFeedCache(snapshot.sourceUrl, snapshot.category.cacheKey, videos)
                    Log.i(
                        "AuroraPerf",
                        "video_net_load source=${ContentSourceCatalog.displayName(snapshot.sourceUrl)} ms=${System.currentTimeMillis() - startedAt} count=${videos.size} health=${SourceHealthRegistry.telemetrySummary()}",
                    )
                    prefetchCovers(videos)
                    prefetchDetails(videos)
                    prewarmActiveFeed(videos)
                    _uiState.update {
                        it.copy(
                            videos = videos,
                            allKnownVideos = capKnownVideos(videos, it.allKnownVideos, preferences.savedVideos()),
                            isLoading = false,
                            isRefreshing = false,
                            canLoadMore = videos.isNotEmpty(),
                            loadMoreError = null,
                            message = null,
                        )
                    }
                }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    if (feedGeneration != gen) return@onFailure
                    val staleFallback = SourceSnapshotStore.getVideoFeed(snapshot.sourceUrl, snapshot.category.cacheKey)?.items.orEmpty()
                    _uiState.update {
                        val retainedVideos = if (it.videos.isNotEmpty()) it.videos else staleFallback
                        if (retainedVideos.isNotEmpty()) nextPage = nextPage.coerceAtLeast(2)
                        it.copy(
                            videos = retainedVideos,
                            isLoading = false,
                            isRefreshing = false,
                            canLoadMore = retainedVideos.isNotEmpty(),
                            loadMoreError = null,
                            message = if (retainedVideos.isNotEmpty()) null else VideoRepository.friendlyLoadErrorMessage(error, "内容加载失败，请稍后重试。"),
                        )
                    }
                }
        }
    }

    fun loadMore() {
        val snapshot = _uiState.value
        if (snapshot.isLoading || snapshot.isRefreshing || snapshot.isLoadingMore || !snapshot.canLoadMore || refreshJob?.isActive == true) return
        val gen = feedGeneration
        val startPage = nextPage.coerceAtLeast(2)
        loadMoreJob?.cancel()
        loadMoreJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingMore = true, loadMoreError = null, message = null) }
            runCatching {
                var requestedPage = startPage
                var overlapRetries = 0
                var lastRawSize = 0
                var collectedNew: List<VideoItem> = emptyList()
                // Tolerate up to MAX_CONSECUTIVE_OVERLAP_PAGES consecutive overlapping pages (e.g. pinned
                // or rolling hot videos) so infinite scroll never terminates prematurely after 1 duplicate page.
                while (overlapRetries < MAX_CONSECUTIVE_OVERLAP_PAGES) {
                    val pageVideos = repository.loadFeed(snapshot.sourceUrl, snapshot.category, page = requestedPage)
                    lastRawSize = pageVideos.size
                    if (pageVideos.isEmpty()) {
                        break
                    }
                    val currentExisting = _uiState.value.videos
                    val fresh = distinctNewVideos(currentExisting, pageVideos)
                    if (fresh.isNotEmpty()) {
                        collectedNew = fresh
                        nextPage = requestedPage + 1
                        break
                    }
                    requestedPage++
                    nextPage = requestedPage
                    overlapRetries++
                }
                Triple(collectedNew, lastRawSize, requestedPage)
            }.onSuccess { (newVideos, lastRawSize, _) ->
                if (feedGeneration != gen) return@onSuccess
                if (newVideos.isNotEmpty()) {
                    prefetchCovers(newVideos)
                }
                _uiState.update { current ->
                    if (feedGeneration != gen) return@update current
                    if (newVideos.isEmpty()) {
                        return@update current.copy(
                            isLoadingMore = false,
                            canLoadMore = false,
                            loadMoreError = null,
                            message = null,
                        )
                    }
                    val dedupedNew = distinctNewVideos(current.videos, newVideos)
                    current.copy(
                        videos = current.videos + dedupedNew,
                        allKnownVideos = capKnownVideos(dedupedNew, current.allKnownVideos, preferences.savedVideos()),
                        isLoadingMore = false,
                        canLoadMore = lastRawSize > 0,
                        loadMoreError = null,
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                if (feedGeneration != gen) return@onFailure
                _uiState.update {
                    it.copy(
                        isLoadingMore = false,
                        loadMoreError = VideoRepository.friendlyLoadErrorMessage(error, "加载更多失败，点击重试"),
                    )
                }
            }
        }
    }


    companion object {
        /** First-page snapshot older than this is not worth painting. */
        internal const val FEED_CACHE_TTL_MS = 24 * 60 * 60 * 1000L

        /** How many above-the-fold covers to warm before the first layout pass. */
        private const val COVER_PREFETCH_LIMIT = 8

        /** How many leading feed items get a detail-page warm-up after the first page loads. */
        private const val DETAIL_PREFETCH_COUNT = 2

        /** Let the first frame and cover work finish before spending network on prefetch. */
        private const val DETAIL_PREFETCH_DELAY_MS = 150L
        private const val VISIBLE_PREWARM_DEBOUNCE_MS = 180L
        private const val STREAM_PREFETCH_LIMIT = 6
        private const val STREAM_PREBUFFER_LIMIT = 3
        private const val STREAM_PREFETCH_CONCURRENCY = 3

        /** One detail prefetch per page per cache window keeps repeated refreshes cheap. */
        private const val DETAIL_PREFETCH_DEDUPE_MS = 60_000L
        private const val MAX_KNOWN_VIDEOS = 2_000
        internal const val MAX_CONSECUTIVE_OVERLAP_PAGES = 3

        /** Process-wide de-duplication for detail-page prefetches triggered by feed refreshes. */
        private val recentDetailPrefetches = java.util.Collections.synchronizedMap(
            object : LinkedHashMap<String, Long>(64, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
                    size > 256
            },
        )

        internal fun capKnownVideos(
            primary: List<VideoItem>,
            existing: List<VideoItem>,
            pinnedSaved: List<VideoItem> = emptyList(),
        ): List<VideoItem> {
            val savedFirst = pinnedSaved.distinctBy(VideoItem::id)
            val rest = (primary + existing).distinctBy(VideoItem::id)
                .filterNot { candidate -> savedFirst.any { it.id == candidate.id } }
            return (savedFirst + rest).take(MAX_KNOWN_VIDEOS.coerceAtLeast(savedFirst.size))
        }

        /** Local search only: network results are already matched by the site search endpoint. */
        internal fun localSearchMatches(query: String, videos: List<VideoItem>): List<VideoItem> =
            videos.asSequence()
                .filter {
                    it.title.contains(query, ignoreCase = true) || it.author.contains(query, ignoreCase = true)
                }
                .distinctBy(VideoItem::id)
                .toList()

        internal fun normalizedVideoKey(pageUrl: String): String =
            pageUrl.trim().trimEnd('/').lowercase()

        internal fun deduplicateFeedVideos(videos: List<VideoItem>): List<VideoItem> {
            val seenIds = HashSet<String>(videos.size)
            val seenUrls = HashSet<String>(videos.size)
            return buildList(videos.size) {
                for (video in videos) {
                    val urlKey = normalizedVideoKey(video.pageUrl)
                    if (seenIds.add(video.id) && (urlKey.isBlank() || seenUrls.add(urlKey))) {
                        add(video)
                    }
                }
            }
        }

        internal fun distinctNewVideos(
            existing: List<VideoItem>,
            incoming: List<VideoItem>,
        ): List<VideoItem> {
            val existingIds = existing.asSequence().map(VideoItem::id).toHashSet()
            val existingUrls = existing.asSequence()
                .map { normalizedVideoKey(it.pageUrl) }
                .filter(String::isNotBlank)
                .toHashSet()
            return deduplicateFeedVideos(incoming).filter { candidate ->
                val urlKey = normalizedVideoKey(candidate.pageUrl)
                candidate.id !in existingIds && (urlKey.isBlank() || urlKey !in existingUrls)
            }
        }
    }
}
