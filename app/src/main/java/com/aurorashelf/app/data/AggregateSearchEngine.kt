package com.aurorashelf.app.data

import com.aurorashelf.app.core.AuroraCoreManager
import com.aurorashelf.app.core.InstalledPluginInfo
import com.aurorashelf.app.core.UnifiedSourceDomain
import com.aurorashelf.app.core.UnifiedSourceRegistry
import com.aurorashelf.app.core.optNonNullString
import com.aurorashelf.app.model.ContentSourceCatalog
import com.aurorashelf.app.model.VideoItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

data class SiteSearchSectionState(
    val sourceKey: String,
    val sourceName: String,
    val domain: UnifiedSourceDomain,
    val isJsPlugin: Boolean,
    val baseUrl: String,
    val items: List<VideoItem> = emptyList(),
    val page: Int = 0,
    val hasNext: Boolean = false,
    val isLoading: Boolean = false,
    val error: String? = null,
    val needsConfirmation: Boolean = false,
    val blockedCount: Int = 0,
    val declaredDomains: List<String> = emptyList(),
    val confirmationRuleJson: String? = null,
)

/**
 * Aggregate Search 2.0:
 * - Bounded concurrency (`Semaphore(4)`) replacing unbounded broadcast fan-out;
 * - Per-source independent state, pagination (`loadMore`), retry, and confirmation prompt;
 * - Live AuroraCore content-blocker evaluation + source exclusion support.
 */
class AggregateSearchEngine(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val maxConcurrency: Int = 4,
    private val sourceExecutor: (suspend (sourceKey: String, query: String, page: Int) -> SearchPageResult)? = null,
) {
    data class SearchPageResult(
        val items: List<VideoItem>,
        val hasNext: Boolean,
        val needsConfirmation: Boolean = false,
    )

    private val videoRepository by lazy { VideoRepository() }
    private val semaphore = Semaphore(maxConcurrency.coerceAtLeast(1))
    private var activeJob: Job? = null
    private var generation = 0L

    private val _sections = MutableStateFlow<List<SiteSearchSectionState>>(emptyList())
    val sections: StateFlow<List<SiteSearchSectionState>> = _sections.asStateFlow()

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    private var currentQuery: String = ""

    fun start(
        query: String,
        domainFilter: UnifiedSourceDomain? = null,
        excludedKeys: Set<String> = emptySet(),
        revealBlocked: Boolean = false,
    ) {
        val trimmed = query.trim()
        cancel()
        if (trimmed.isBlank()) {
            _sections.value = emptyList()
            _isSearching.value = false
            return
        }
        currentQuery = trimmed
        val gen = ++generation
        val targets = UnifiedSourceRegistry.allSources()
            .filter { it.enabled }
            .filter { domainFilter == null || it.domain == domainFilter }
            .filter { it.key !in excludedKeys }
            .filter {
                if (domainFilter != null) true
                else it.domain == UnifiedSourceDomain.VIDEO || it.domain == UnifiedSourceDomain.COMIC || it.isJsPlugin
            }

        if (targets.isEmpty()) {
            _sections.value = emptyList()
            _isSearching.value = false
            return
        }

        AuroraCoreManager.recordSearchHistory(domainFilter?.name ?: "all", trimmed)

        _sections.value = targets.map { src ->
            SiteSearchSectionState(
                sourceKey = src.key,
                sourceName = src.name,
                domain = src.domain,
                isJsPlugin = src.isJsPlugin,
                baseUrl = src.baseUrl,
                isLoading = true,
                declaredDomains = src.domains,
                confirmationRuleJson = src.confirmationRuleJson,
            )
        }
        _isSearching.value = true

        activeJob = scope.launch {
            targets.forEach { target ->
                launch {
                    fetchPageForSection(gen, target.key, trimmed, page = 1, revealBlocked = revealBlocked)
                }
            }
        }
    }

    fun loadMore(sourceKey: String, revealBlocked: Boolean = false) {
        val existing = _sections.value.firstOrNull { it.sourceKey == sourceKey } ?: return
        if (existing.isLoading || !existing.hasNext || currentQuery.isBlank()) return
        val gen = generation
        updateSection(sourceKey) { it.copy(isLoading = true, error = null) }
        _isSearching.value = true
        scope.launch {
            fetchPageForSection(gen, sourceKey, currentQuery, page = existing.page + 1, revealBlocked = revealBlocked)
        }
    }

    fun retry(sourceKey: String, revealBlocked: Boolean = false) {
        val existing = _sections.value.firstOrNull { it.sourceKey == sourceKey } ?: return
        if (existing.isLoading || currentQuery.isBlank()) return
        val gen = generation
        updateSection(sourceKey) { it.copy(isLoading = true, error = null, needsConfirmation = false) }
        _isSearching.value = true
        scope.launch {
            fetchPageForSection(gen, sourceKey, currentQuery, page = existing.page.coerceAtLeast(1), revealBlocked = revealBlocked)
        }
    }

    fun cancel() {
        generation++
        activeJob?.cancel()
        activeJob = null
        _isSearching.value = false
    }

    private suspend fun fetchPageForSection(
        gen: Long,
        sourceKey: String,
        query: String,
        page: Int,
        revealBlocked: Boolean,
    ) {
        val outcome = semaphore.withPermit {
            if (gen != generation) return@withPermit null
            runCatching {
                withTimeout(15_000L) {
                    if (sourceExecutor != null) {
                        sourceExecutor.invoke(sourceKey, query, page)
                    } else {
                        executeDefault(sourceKey, query, page)
                    }
                }
            }
        } ?: return

        if (gen != generation) return
        outcome.onSuccess { res ->
            val blockedIds = filterBlockedIds(res.items)
            val visibleNew = if (revealBlocked) res.items else res.items.filterNot { it.id in blockedIds }
            updateSection(sourceKey) { prev ->
                val merged = (prev.items + visibleNew).distinctBy(VideoItem::id)
                prev.copy(
                    items = merged,
                    page = page,
                    hasNext = res.hasNext,
                    isLoading = false,
                    error = null,
                    needsConfirmation = res.needsConfirmation,
                    blockedCount = prev.blockedCount + blockedIds.size,
                )
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            val msg = err.message.orEmpty()
            val needsConfirm = msg.contains("CLOUDFLARE", ignoreCase = true) ||
                msg.contains("CONFIRM_REQUIRED", ignoreCase = true) ||
                msg.contains("LOGIN_REQUIRED", ignoreCase = true) ||
                msg.contains("403")
            updateSection(sourceKey) { prev ->
                prev.copy(
                    isLoading = false,
                    error = if (needsConfirm) "需要完成站点验证或登录" else VideoRepository.friendlyLoadErrorMessage(err, "加载失败"),
                    needsConfirmation = needsConfirm,
                )
            }
        }
        _isSearching.value = _sections.value.any { it.isLoading }
    }

    private suspend fun executeDefault(sourceKey: String, query: String, page: Int): SearchPageResult {
        if (sourceKey.startsWith("native-video:")) {
            val id = sourceKey.removePrefix("native-video:")
            val src = ContentSourceCatalog.sources.firstOrNull { it.id == id }
                ?: return SearchPageResult(emptyList(), false)
            val items = videoRepository.search(src.baseUrl, query, page).map { item ->
                if (!item.views.startsWith(src.name)) item.copy(views = "${src.name} · ${item.views}") else item
            }
            return SearchPageResult(items = items, hasNext = items.size >= 10)
        }
        if (sourceKey.startsWith("native-comic:")) {
            val id = sourceKey.removePrefix("native-comic:")
            val repo = com.aurorashelf.app.data.comic.ComicRepository()
            val items = runCatching { repo.search(id, query, page) }.getOrDefault(emptyList()).map { comic ->
                VideoItem(
                    id = "native-comic:${comic.sourceId}:${comic.id}",
                    title = comic.title,
                    author = comic.subtitle.ifBlank { id },
                    duration = "",
                    views = comic.sourceId,
                    thumbnailUrl = comic.coverUrl,
                    pageUrl = "",
                )
            }
            return SearchPageResult(items = items, hasNext = items.size >= 10)
        }
        if (sourceKey.startsWith("plugin:")) {
            val key = sourceKey.removePrefix("plugin:")
            val args = JSONArray().put(
                JSONObject().apply {
                    put("keyword", query)
                    put("page", page)
                    put("filters", JSONObject())
                },
            ).toString()
            val wrapper = AuroraCoreManager.browsePlugin(key, "search", args).getOrThrow()
            if (!wrapper.optBoolean("ok", false)) {
                throw com.aurorashelf.app.core.PluginSourceBridge.parsePluginError(wrapper, key)
            }
            val value = wrapper.optJSONObject("value") ?: JSONObject()
            val arr = value.optJSONArray("items") ?: JSONArray()
            val pluginInfo: InstalledPluginInfo? = AuroraCoreManager.plugins.value.firstOrNull { it.key == key }
            val items = buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optNonNullString("id")
                    if (id.isBlank()) continue
                    val rawUrl = o.optNonNullString("url")
                    val encodedUrl = com.aurorashelf.app.core.PluginSourceBridge.encodePluginUrl(
                        pluginKey = key,
                        workId = id,
                        rawUrl = rawUrl,
                        homepage = pluginInfo?.homepage.orEmpty(),
                    )
                    add(
                        VideoItem(
                            id = "plugin:$key:$id",
                            title = o.optNonNullString("title", id).ifBlank { id },
                            author = pluginInfo?.name ?: key,
                            duration = o.optNonNullString("duration"),
                            views = o.optNonNullString("subtitle").ifBlank { pluginInfo?.name ?: key },
                            thumbnailUrl = o.optNonNullString("cover").takeIf { it.isNotBlank() },
                            pageUrl = encodedUrl,
                        ),
                    )
                }
            }
            return SearchPageResult(items = items, hasNext = value.optBoolean("hasNext", false))
        }
        return SearchPageResult(emptyList(), false)
    }

    private fun filterBlockedIds(items: List<VideoItem>): Set<String> {
        if (items.isEmpty()) return emptySet()
        val payload = JSONArray().apply {
            items.forEach { v ->
                put(
                    JSONObject().apply {
                        put("id", v.id)
                        put("title", v.title)
                        put("tags", JSONArray())
                        put("authors", JSONArray().put(v.author))
                    },
                )
            }
        }.toString()
        return AuroraCoreManager.blockedIdsForWorks(payload)
    }

    private fun updateSection(sourceKey: String, transform: (SiteSearchSectionState) -> SiteSearchSectionState) {
        _sections.update { list ->
            list.map { if (it.sourceKey == sourceKey) transform(it) else it }
        }
    }
}
