package com.aurorashelf.app.data.forum

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal class CachedPostHtml(val html: String, val fetchedAtMs: Long)
internal class CachedPostDetail(val detail: ForumThreadDetail, val fetchedAtMs: Long)

/**
 * Prefetches and caches rendered post HTML and parsed [ForumThreadDetail] so opening a thread
 * paints immediately with zero Jsoup re-parsing on warm hits. Enforces strict byte/count budgets.
 */
internal object ForumPostCache {
    private const val TAG = "ForumPostCache"
    internal const val MAX_CACHE_BYTES = 8 * 1024 * 1024 // 8 MB total memory budget
    private const val MAX_DETAIL_ENTRIES = 64
    private const val TTL_MS = 30 * 60_000L
    internal const val MIN_HTML_SIZE = 1_024
    internal const val MAX_HTML_SIZE = 512_000 // 512 KB max per post to prevent OOM

    private val lock = Any()
    private var currentBytes = 0
    private val cache = LinkedHashMap<String, CachedPostHtml>(16, 0.75f, true)
    private val detailCache = object : LinkedHashMap<String, CachedPostDetail>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPostDetail>?): Boolean =
            size > MAX_DETAIL_ENTRIES
    }
    private val inFlight = mutableSetOf<String>()

    fun getDetail(url: String): ForumThreadDetail? = synchronized(lock) {
        val entry = detailCache[url] ?: return null
        if (System.currentTimeMillis() - entry.fetchedAtMs > TTL_MS) {
            detailCache.remove(url)
            return null
        }
        entry.detail
    }

    fun putDetail(url: String, detail: ForumThreadDetail) {
        if (detail.floors.isEmpty()) return
        synchronized(lock) {
            detailCache[url] = CachedPostDetail(detail, System.currentTimeMillis())
        }
    }

    fun get(url: String): String? = synchronized(lock) {
        val entry = cache[url] ?: return null
        if (System.currentTimeMillis() - entry.fetchedAtMs > TTL_MS) {
            cache.remove(url)
            currentBytes -= (url.length + entry.html.length) * 2
            return null
        }
        entry.html
    }

    fun put(url: String, html: String) {
        synchronized(lock) {
            if (html.length !in MIN_HTML_SIZE..MAX_HTML_SIZE) return
            val entryBytes = (url.length + html.length) * 2
            val old = cache.put(url, CachedPostHtml(html, System.currentTimeMillis()))
            if (old != null) {
                currentBytes -= (url.length + old.html.length) * 2
            }
            currentBytes += entryBytes
            val iter = cache.entries.iterator()
            while (currentBytes > MAX_CACHE_BYTES && iter.hasNext()) {
                val eldest = iter.next()
                currentBytes -= (eldest.key.length + eldest.value.html.length) * 2
                iter.remove()
            }
        }
    }

    fun clear() = synchronized(lock) {
        cache.clear()
        detailCache.clear()
        currentBytes = 0
    }

    fun remove(url: String) = synchronized(lock) {
        detailCache.remove(url)
        val removed = cache.remove(url)
        if (removed != null) {
            currentBytes = (currentBytes - (url.length + removed.html.length) * 2).coerceAtLeast(0)
        }
    }

    fun sizeBytes(): Int = synchronized(lock) { currentBytes }

    /**
     * Prefetches up to [limit] posts with bounded concurrency so a 20-post warm-up does not
     * flood the forum or saturate the phone connection. Already cached/in-flight URLs are skipped.
     */
    suspend fun prefetchAll(urls: List<String>, limit: Int = 20, concurrency: Int = 3) = withContext(Dispatchers.IO) {
        val targets = urls.distinct().take(limit)
        if (targets.isEmpty()) return@withContext
        val started = System.currentTimeMillis()
        val permits = Semaphore(concurrency)
        val fetched = coroutineScope {
            targets.map { url ->
                async {
                    permits.withPermit { prefetch(url) }
                }
            }.awaitAll().count { it }
        }
        Log.i(TAG, "prefetchBatch queued=${targets.size} fetched=$fetched ms=${System.currentTimeMillis() - started}")
    }

    private suspend fun prefetch(url: String): Boolean = withContext(Dispatchers.IO) {
        if (get(url) != null) return@withContext false
        synchronized(inFlight) {
            if (!inFlight.add(url)) return@withContext false
        }
        try {
            val started = System.currentTimeMillis()
            val document = ForumHttp.fetchDocument(url, mobileLayout = false)
            val html = document.outerHtml()
            put(url, html)
            Log.i(TAG, "prefetch ms=${System.currentTimeMillis() - started} bytes=${html.length}")
            true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.i(TAG, "prefetch failed: ${failure.message}")
            false
        } finally {
            synchronized(inFlight) { inFlight.remove(url) }
        }
    }

}
