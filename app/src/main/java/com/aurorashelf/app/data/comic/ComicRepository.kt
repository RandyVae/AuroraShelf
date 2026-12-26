package com.aurorashelf.app.data.comic

import com.aurorashelf.app.model.ComicDetails
import com.aurorashelf.app.model.ComicPage
import com.aurorashelf.app.model.ComicSourceInfo
import com.aurorashelf.app.model.ComicSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout

class ComicRepository internal constructor(
    private val builtInSources: List<ComicSource>,
    private val includePluginSources: Boolean = false,
) {
    constructor() : this(EmptyComicAuthStore)

    internal constructor(authStore: ComicAuthStore) : this(
        builtInSources = listOf(
            KomiicComicSource(),
            BaoziComicSource(),
            CopyComicSource(),
            // 2026-12-02 暂时下架 ikmmh（爱看漫）：上游 psl.2cycomic.com 持续 HTTP 502 / TLS EOF
            PicacgComicSource(authStore),
            EhentaiComicSource(),
            JmComicSource(),
            EightMusesComicSource(),
            GedeComixComicSource(),
            Dongman91ComicSource(),
            JComicSource(),
            ManwaComicSource(),
        ),
        includePluginSources = true,
    )

    private class TimedCacheEntry<V>(val value: V, val savedAtMs: Long)

    private val detailsCache = object : LinkedHashMap<String, TimedCacheEntry<ComicDetails>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TimedCacheEntry<ComicDetails>>?): Boolean = size > CACHE_MAX_ENTRIES
    }
    private val chapterCache = object : LinkedHashMap<String, TimedCacheEntry<List<ComicPage>>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TimedCacheEntry<List<ComicPage>>>?): Boolean = size > CACHE_MAX_ENTRIES
    }
    private val inFlightChapters = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<List<ComicPage>>>()

    private fun allSources(): List<ComicSource> =
        if (!includePluginSources) {
            builtInSources
        } else {
            builtInSources + com.aurorashelf.app.core.PluginSourceBridge.enabledComicPlugins().map(::PluginComicSource)
        }

    val nativeSources: List<ComicSourceInfo> get() = builtInSources.map(ComicSource::info)

    val availableSources: List<ComicSourceInfo> get() = allSources().map(ComicSource::info)

    suspend fun browse(sourceId: String, categoryId: String, page: Int): List<ComicSummary> =
        source(sourceId).browse(categoryId, page)

    suspend fun search(sourceId: String, query: String, page: Int): List<ComicSummary> =
        source(sourceId).search(query.trim(), page)

    suspend fun details(comic: ComicSummary): ComicDetails {
        val useCache = shouldCacheChapter(comic.sourceId)
        val key = "${comic.sourceId}:${comic.id}"
        if (useCache) {
            synchronized(detailsCache) {
                val entry = detailsCache[key]
                if (entry != null) {
                    if (System.currentTimeMillis() - entry.savedAtMs <= CACHE_TTL_MS) {
                        return entry.value
                    }
                    detailsCache.remove(key)
                }
            }
        }
        val fetched = withTimeout(DETAILS_TIMEOUT_MS) { source(comic.sourceId).details(comic) }
        if (useCache && fetched.chapters.isNotEmpty()) {
            synchronized(detailsCache) {
                detailsCache[key] = TimedCacheEntry(fetched, System.currentTimeMillis())
            }
        }
        return fetched
    }

    fun getCachedChapter(comic: ComicSummary, chapterId: String): List<ComicPage>? {
        if (!shouldCacheChapter(comic.sourceId)) return null
        val key = "${comic.sourceId}:${comic.id}:$chapterId"
        return synchronized(chapterCache) {
            val entry = chapterCache[key] ?: return null
            if (System.currentTimeMillis() - entry.savedAtMs <= CACHE_TTL_MS) {
                entry.value
            } else {
                chapterCache.remove(key)
                null
            }
        }
    }

    suspend fun prewarmChapter(comic: ComicSummary, chapterId: String): List<ComicPage> = coroutineScope {
        if (!shouldCacheChapter(comic.sourceId)) return@coroutineScope emptyList()
        val key = "${comic.sourceId}:${comic.id}:$chapterId"
        getCachedChapter(comic, chapterId)?.takeIf { it.isNotEmpty() }?.let { return@coroutineScope it }
        lateinit var deferred: kotlinx.coroutines.Deferred<List<ComicPage>>
        deferred = async(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val pages = withTimeout(CHAPTER_TIMEOUT_MS) {
                    source(comic.sourceId).chapter(comic, chapterId)
                }
                if (pages.isNotEmpty()) {
                    synchronized(chapterCache) {
                        chapterCache[key] = TimedCacheEntry(pages, System.currentTimeMillis())
                    }
                }
                pages
            } finally {
                inFlightChapters.remove(key, deferred)
            }
        }
        val winner = inFlightChapters.putIfAbsent(key, deferred)
        if (winner == null) {
            deferred.start()
            runCatching { deferred.await() }.getOrDefault(emptyList())
        } else {
            deferred.cancel()
            runCatching { winner.await() }.getOrDefault(emptyList())
        }
    }

    suspend fun chapter(comic: ComicSummary, chapterId: String): List<ComicPage> {
        val useCache = shouldCacheChapter(comic.sourceId)
        val key = "${comic.sourceId}:${comic.id}:$chapterId"
        if (useCache) {
            getCachedChapter(comic, chapterId)?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        inFlightChapters[key]?.takeIf { it.isActive }?.let { ongoing ->
            return try {
                withTimeout(CHAPTER_TIMEOUT_MS) { ongoing.await() }
            } catch (error: Throwable) {
                inFlightChapters.remove(key, ongoing)
                ongoing.cancel()
                throw error
            }
        }
        val pages = withTimeout(CHAPTER_TIMEOUT_MS) {
            source(comic.sourceId).chapter(comic, chapterId)
        }
        if (useCache && pages.isNotEmpty()) {
            synchronized(chapterCache) {
                chapterCache[key] = TimedCacheEntry(pages, System.currentTimeMillis())
            }
        }
        return pages
    }

    private fun shouldCacheChapter(sourceId: String): Boolean = sourceId != JComicSource.SOURCE_ID

    private companion object {
        const val DETAILS_TIMEOUT_MS = 16_000L
        const val CHAPTER_TIMEOUT_MS = 18_000L
        const val CACHE_MAX_ENTRIES = 64
        const val CACHE_TTL_MS = 10L * 60L * 1000L
    }

    fun isAuthenticationRequired(sourceId: String): Boolean = source(sourceId) is AuthenticatedComicSource

    fun isAuthenticated(sourceId: String): Boolean =
        (source(sourceId) as? AuthenticatedComicSource)?.isAuthenticated ?: true

    suspend fun authenticate(sourceId: String, account: String, password: String) {
        val authenticatedSource = source(sourceId) as? AuthenticatedComicSource
            ?: error("该漫画源不需要账号授权")
        authenticatedSource.authenticate(account, password)
    }

    fun signOut(sourceId: String) {
        (source(sourceId) as? AuthenticatedComicSource)?.signOut()
    }

    private fun source(id: String): ComicSource = allSources().find { it.info.id == id }
        ?: error("未知漫画源：$id")
}
