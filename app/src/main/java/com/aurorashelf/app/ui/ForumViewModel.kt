package com.aurorashelf.app.ui

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aurorashelf.app.data.AppPreferences
import com.aurorashelf.app.data.forum.ForumRepository
import com.aurorashelf.app.data.resilience.SourceSnapshotStore
import com.aurorashelf.app.model.ForumPage
import com.aurorashelf.app.model.ForumPost
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ForumUiState(
    val posts: List<ForumPost> = emptyList(),
    val page: Int = 0,
    val canLoadMore: Boolean = true,
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val unavailableSources: List<String> = emptyList(),
    val error: String? = null,
    val loadMoreError: String? = null,
    val selectedPost: ForumPost? = null,
    val selectedSourceId: String? = null,
    val isSearchOpen: Boolean = false,
    val searchQuery: String = "",
)

class ForumViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = ForumRepository()
    private val preferences = AppPreferences(application)
    private val mutableUiState = MutableStateFlow(ForumUiState(selectedSourceId = preferences.forumSourceId))
    val uiState: StateFlow<ForumUiState> = mutableUiState.asStateFlow()

    private var refreshJob: Job? = null
    private var loadMoreJob: Job? = null
    private var feedGeneration: Long = 0L
    private var prefetchJob: Job? = null
    private var prefetchedPage: Int = 0
    private var prefetchedResult: ForumPage? = null
    private var prefetchedAtMillis: Long = 0L

    /**
     * First visit: paint the 12 h first-page snapshot (if any) instantly, then always refresh.
     * A failed refresh keeps the cached posts visible together with the error message.
     */
    fun ensureLoaded() {
        val state = mutableUiState.value
        if (state.page != 0 || state.isLoading || refreshJob?.isActive == true) return
        val gen = ++feedGeneration
        val isPluginSource = state.selectedSourceId?.startsWith("plugin:") == true
        refreshJob = viewModelScope.launch {
            val boardKey = if (isPluginSource) state.selectedSourceId.orEmpty() else "all"
            val cached = withContext(Dispatchers.IO) {
                SourceSnapshotStore.getForumFeed(boardKey)?.items?.takeIf { it.isNotEmpty() }
                    ?: if (!isPluginSource) preferences.cachedForumFirstPage()?.posts else null
            }
            if (!cached.isNullOrEmpty() && mutableUiState.value.posts.isEmpty()) {
                mutableUiState.update {
                    it.copy(posts = cached, canLoadMore = false, error = null, loadMoreError = null)
                }
                logSafely { Log.i(TAG, "first-screen cache board=$boardKey posts=${cached.size}") }
            }
            performRefresh(gen)
        }
    }

    fun refresh() {
        refreshJob?.cancel()
        loadMoreJob?.cancel()
        prefetchJob?.cancel()
        clearPrefetched()
        val gen = ++feedGeneration
        refreshJob = viewModelScope.launch {
            performRefresh(gen)
        }
    }

    private suspend fun performRefresh(gen: Long) {
        val startedAt = System.currentTimeMillis()
        var loggedFirstResult = false
        mutableUiState.update {
            it.copy(isLoading = it.posts.isEmpty(), isLoadingMore = false, error = null, loadMoreError = null, unavailableSources = emptyList())
        }
        runCatching {
            val activeSourceId = mutableUiState.value.selectedSourceId
            if (activeSourceId != null && activeSourceId.startsWith("plugin:")) {
                val plugin = com.aurorashelf.app.core.PluginSourceBridge.findPlugin(activeSourceId)
                    ?: throw IOException("资讯插件未安装或已停用")
                val posts = com.aurorashelf.app.data.forum.PluginForumSource(plugin).load(1)
                ForumPage(posts = posts, unavailableSources = emptyList(), canLoadMore = posts.size >= 10)
            } else {
                repository.loadProgressively(1) { posts, unavailable, canLoadMore ->
                    if (feedGeneration != gen || posts.isEmpty()) return@loadProgressively
                    if (!loggedFirstResult) {
                        loggedFirstResult = true
                        logSafely {
                            Log.i(TAG, "first-screen network ms=${System.currentTimeMillis() - startedAt} posts=${posts.size}")
                        }
                    }
                    mutableUiState.update {
                        if (feedGeneration != gen) return@update it
                        it.copy(
                            posts = posts,
                            page = 1,
                            canLoadMore = canLoadMore,
                            error = null,
                            loadMoreError = null,
                            unavailableSources = unavailable,
                        )
                    }
                }
            }
        }.onSuccess { page ->
            if (feedGeneration != gen) return@onSuccess
            mutableUiState.update {
                if (feedGeneration != gen) return@update it
                it.copy(
                    posts = page.posts,
                    page = 1,
                    canLoadMore = page.canLoadMore,
                    isLoading = false,
                    error = null,
                    loadMoreError = null,
                    unavailableSources = page.unavailableSources,
                )
            }
            val activeBoard = mutableUiState.value.selectedSourceId
            val isPluginBoard = activeBoard?.startsWith("plugin:") == true
            val boardKey = if (isPluginBoard) activeBoard.orEmpty() else "all"
            if (page.posts.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    SourceSnapshotStore.putForumFeed(boardKey, page.posts)
                }
            }
            if (!isPluginBoard && page.canLoadMore && page.posts.isNotEmpty()) prefetchPage(2)
        }.onFailure { failure ->
            if (feedGeneration == gen) handleFailure(failure)
        }
    }

    fun loadMore() {
        val state = mutableUiState.value
        if (state.isLoading || state.isLoadingMore || !state.canLoadMore || state.page < 1 || refreshJob?.isActive == true) return
        val gen = feedGeneration
        val targetPage = state.page + 1
        loadMoreJob?.cancel()
        loadMoreJob = viewModelScope.launch {
            mutableUiState.update { it.copy(isLoadingMore = true, loadMoreError = null) }
            val activeSourceId = mutableUiState.value.selectedSourceId
            val result = if (activeSourceId != null && activeSourceId.startsWith("plugin:")) {
                runCatching {
                    val plugin = com.aurorashelf.app.core.PluginSourceBridge.findPlugin(activeSourceId)
                        ?: throw IOException("资讯插件未安装或已停用")
                    val posts = com.aurorashelf.app.data.forum.PluginForumSource(plugin).load(targetPage)
                    ForumPage(posts = posts, unavailableSources = emptyList(), canLoadMore = posts.size >= 10)
                }
            } else {
                // Wait for an in-flight prefetch instead of issuing a duplicate network request.
                prefetchJob?.join()
                val prefetched = takeFreshPrefetched(targetPage)
                prefetched?.let { Result.success(it) } ?: runCatching { repository.load(targetPage) }
            }
            result.onSuccess { page ->
                if (feedGeneration != gen) return@onSuccess
                mutableUiState.update { current ->
                    if (feedGeneration != gen) return@update current
                    val existingKeys = current.posts.map { it.sourceId to it.id }.toSet()
                    val newUniquePosts = page.posts.filter { (it.sourceId to it.id) !in existingKeys }
                    current.copy(
                        posts = current.posts + newUniquePosts,
                        page = targetPage,
                        canLoadMore = page.canLoadMore && page.posts.isNotEmpty(),
                        isLoadingMore = false,
                        loadMoreError = null,
                        unavailableSources = page.unavailableSources,
                    )
                }
                val updated = mutableUiState.value
                if (feedGeneration == gen && updated.page == targetPage && updated.canLoadMore && page.posts.isNotEmpty()) {
                    prefetchPage(targetPage + 1)
                }
            }.onFailure { failure ->
                if (failure is CancellationException) return@onFailure
                if (feedGeneration != gen) return@onFailure
                mutableUiState.update { it.copy(isLoadingMore = false, loadMoreError = failure.userMessage()) }
            }
        }
    }

    fun open(post: ForumPost) = mutableUiState.update { it.copy(selectedPost = post) }
    fun closePost() = mutableUiState.update { it.copy(selectedPost = null) }
    fun selectSource(sourceId: String?) {
        val normalized = sourceId?.takeIf(String::isNotBlank)
        preferences.forumSourceId = normalized
        val prev = mutableUiState.value.selectedSourceId
        if (prev == normalized) return
        val switchingPluginBoundary = (prev?.startsWith("plugin:") == true) || (normalized?.startsWith("plugin:") == true)
        if (!switchingPluginBoundary) {
            mutableUiState.update { it.copy(selectedSourceId = normalized) }
            return
        }
        refreshJob?.cancel()
        loadMoreJob?.cancel()
        prefetchJob?.cancel()
        clearPrefetched()
        val gen = ++feedGeneration
        mutableUiState.update {
            it.copy(
                selectedSourceId = normalized,
                posts = emptyList(),
                page = 0,
                canLoadMore = true,
                isLoading = true,
                isLoadingMore = false,
                error = null,
                loadMoreError = null,
            )
        }
        refreshJob = viewModelScope.launch {
            performRefresh(gen)
        }
    }

    fun searchActivePlugin(query: String) {
        val activeSourceId = mutableUiState.value.selectedSourceId ?: return
        if (!activeSourceId.startsWith("plugin:")) return
        val trimmed = query.trim()
        if (trimmed.isBlank()) return
        refreshJob?.cancel()
        loadMoreJob?.cancel()
        val gen = ++feedGeneration
        refreshJob = viewModelScope.launch {
            mutableUiState.update { it.copy(isLoading = true, error = null, searchQuery = trimmed) }
            runCatching {
                val plugin = com.aurorashelf.app.core.PluginSourceBridge.findPlugin(activeSourceId)
                    ?: throw IOException("资讯插件未安装或已停用")
                com.aurorashelf.app.data.forum.PluginForumSource(plugin).search(trimmed, 1)
            }.onSuccess { posts ->
                if (feedGeneration != gen) return@onSuccess
                mutableUiState.update {
                    it.copy(posts = posts, page = 1, canLoadMore = false, isLoading = false, error = null)
                }
            }.onFailure { failure ->
                if (feedGeneration == gen) handleFailure(failure)
            }
        }
    }
    fun setSearchOpen(open: Boolean) = mutableUiState.update {
        it.copy(isSearchOpen = open, searchQuery = if (open) it.searchQuery else "")
    }
    fun updateSearchQuery(query: String) = mutableUiState.update { it.copy(searchQuery = query) }

    /**
     * Prefetch exactly one next page in the background (2 min in-memory TTL). The slot is
     * single-purpose by design: a newer prefetch replaces the previous one.
     */
    private fun prefetchPage(page: Int) {
        if (page <= 1) return
        prefetchJob?.cancel()
        clearPrefetched()
        prefetchJob = viewModelScope.launch {
            runCatching { repository.load(page) }
                .onSuccess { result ->
                    if (result.posts.isEmpty()) return@onSuccess
                    prefetchedPage = page
                    prefetchedResult = result
                    prefetchedAtMillis = System.currentTimeMillis()
                    logSafely { Log.i(TAG, "prefetch page=$page posts=${result.posts.size}") }
                }
                .onFailure { failure ->
                    if (failure is CancellationException) return@onFailure
                    logSafely { Log.i(TAG, "prefetch page=$page failed") }
                }
        }
    }

    private fun takeFreshPrefetched(page: Int): ForumPage? {
        val result = prefetchedResult
        val fresh = result != null && prefetchedPage == page &&
            System.currentTimeMillis() - prefetchedAtMillis <= PREFETCH_TTL_MS
        clearPrefetched()
        return result?.takeIf { fresh }
    }

    private fun clearPrefetched() {
        prefetchedPage = 0
        prefetchedResult = null
        prefetchedAtMillis = 0L
    }

    private fun handleFailure(failure: Throwable) {
        if (failure is CancellationException) return
        mutableUiState.update { it.copy(isLoading = false, isLoadingMore = false, error = failure.userMessage()) }
    }

    private fun logSafely(block: () -> Unit) {
        runCatching(block)
    }

    private fun Throwable.userMessage(): String = when (this) {
        is com.aurorashelf.app.core.PluginActionRequiredException -> message.ifBlank { "该来源需要完成站点验证或登录" }
        is UnknownHostException -> "当前网络无法连接论坛，请检查网络或 DNS 后重试"
        is SocketTimeoutException -> "论坛响应超时，请稍后重试"
        is SSLHandshakeException -> "论坛安全连接失败，请确认系统时间和网络环境"
        is IOException -> com.aurorashelf.app.data.VideoRepository.friendlyLoadErrorMessage(this, "论坛连接失败，请稍后重试")
        else -> "论坛暂时无法加载，请稍后重试"
    }

    private companion object {
        private const val TAG = "ForumViewModel"
        private const val PREFETCH_TTL_MS = 2 * 60 * 1000L
    }
}
