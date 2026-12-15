package com.aurorashelf.app.data

import android.content.Context
import android.os.storage.StorageManager
import androidx.core.net.toUri
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import com.aurorashelf.app.data.playback.ResilientHttpDataSourceFactory
import com.aurorashelf.app.model.VideoItem
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class OfflineCacheState {
    RESOLVING,
    QUEUED,
    DOWNLOADING,
    COMPLETED,
    FAILED,
    REMOVING,
}

data class OfflineVideo(
    val id: String,
    val videoId: String,
    val title: String,
    val episodeLabel: String?,
    val pageUrl: String,
    val thumbnailUrl: String?,
    val mediaUrl: String?,
    val state: OfflineCacheState,
    val percentDownloaded: Float = 0f,
    val bytesDownloaded: Long = 0L,
    val contentLength: Long = 0L,
    val referer: String? = null,
    val extraHeaders: Map<String, String> = emptyMap(),
) {
    val isPlayableOffline: Boolean get() = state == OfflineCacheState.COMPLETED && mediaUrl != null

    fun asVideoItem(): VideoItem = VideoItem(
        id = videoId,
        title = if (episodeLabel.isNullOrBlank()) title else "$title · $episodeLabel",
        author = "离线缓存",
        duration = "",
        views = "",
        pageUrl = pageUrl,
        thumbnailUrl = thumbnailUrl,
    )
}

/** Metadata persisted inside the Media3 [DownloadRequest] payload, decoupled from Android types. */
internal data class OfflineMetadata(
    val videoId: String,
    val title: String,
    val episodeLabel: String?,
    val pageUrl: String,
    val thumbnailUrl: String?,
    val referer: String? = null,
    val extraHeaders: Map<String, String> = emptyMap(),
)

/**
 * Pure JSON codec for [OfflineMetadata]. Decoding returns null instead of throwing so a
 * corrupted or truncated payload can only affect its own entry.
 */
internal object OfflineMetadataCodec {
    internal const val DEFAULT_TITLE = "已缓存视频"

    fun encode(metadata: OfflineMetadata): ByteArray = JSONObject().apply {
        put("videoId", metadata.videoId)
        put("title", metadata.title)
        put("episodeLabel", metadata.episodeLabel.orEmpty())
        put("pageUrl", metadata.pageUrl)
        put("thumbnailUrl", metadata.thumbnailUrl.orEmpty())
        put("referer", metadata.referer.orEmpty())
        if (metadata.extraHeaders.isNotEmpty()) {
            put("extraHeaders", JSONObject(metadata.extraHeaders))
        }
    }.toString().toByteArray(Charsets.UTF_8)

    fun decode(bytes: ByteArray): OfflineMetadata? = runCatching {
        val json = JSONObject(bytes.toString(Charsets.UTF_8))
        val headersObj = json.optJSONObject("extraHeaders")
        val decodedHeaders = if (headersObj == null) {
            emptyMap()
        } else {
            buildMap {
                val keys = headersObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = headersObj.optString(key)
                    if (key.isNotBlank() && value.isNotBlank()) {
                        put(key, value)
                    }
                }
            }
        }
        OfflineMetadata(
            videoId = json.optString("videoId"),
            title = json.optString("title", DEFAULT_TITLE),
            episodeLabel = json.optString("episodeLabel").takeIf(String::isNotBlank),
            pageUrl = json.optString("pageUrl"),
            thumbnailUrl = json.optString("thumbnailUrl").takeIf(String::isNotBlank),
            referer = json.optString("referer").takeIf(String::isNotBlank),
            extraHeaders = decodedHeaders,
        )
    }.getOrNull()
}

/** Application-scoped Media3 download store shared by downloads and playback. */
@OptIn(UnstableApi::class)
class OfflineCacheManager private constructor(context: Context) {
    private val applicationContext = context.applicationContext
    private val databaseProvider = StandaloneDatabaseProvider(applicationContext)
    val cache = SimpleCache(
        File(applicationContext.filesDir, CACHE_DIRECTORY),
        NoOpCacheEvictor(),
        databaseProvider,
    )
    private val refererByUri = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 512
        },
    )
    private val refererByPrefix = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 256
        },
    )
    private val refererByHost = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 128
        },
    )
    private val headersByUri = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, Map<String, String>>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?): Boolean = size > 512
        },
    )
    private val headersByPrefix = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, Map<String, String>>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?): Boolean = size > 256
        },
    )
    private val headersByHost = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, Map<String, String>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?): Boolean = size > 128
        },
    )

    private fun registerRequestHeaders(
        mediaUrl: String?,
        referer: String?,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val url = mediaUrl?.takeIf { it.isNotBlank() } ?: return
        val prefix = streamPrefixFor(url)
        val host = runCatching { url.toUri().host?.lowercase() }.getOrNull()?.takeIf { it.isNotBlank() }
        val ref = referer?.takeIf { it.isNotBlank() }
        if (ref != null) {
            refererByUri[url] = ref
            if (prefix != null) refererByPrefix[prefix] = ref
            if (host != null && !refererByHost.containsKey(host)) refererByHost[host] = ref
        }
        if (extraHeaders.isNotEmpty()) {
            headersByUri[url] = extraHeaders
            if (prefix != null) headersByPrefix[prefix] = extraHeaders
            if (host != null && !headersByHost.containsKey(host)) headersByHost[host] = extraHeaders
        }
    }

    private val upstreamFactory = ResilientHttpDataSourceFactory(
        userAgent = VideoRepository.USER_AGENT,
        connectTimeoutMs = 15_000,
        readTimeoutMs = 30_000,
    )

    private val downloadDataSourceFactory = ResolvingDataSource.Factory(upstreamFactory) { dataSpec ->
        val uriStr = dataSpec.uri.toString()
        val prefix = streamPrefixFor(uriStr)
        val host = dataSpec.uri.host?.lowercase()
        val ref = refererByUri[uriStr]
            ?: prefix?.let { refererByPrefix[it] }
            ?: host?.let { refererByHost[it] }
        val extra = headersByUri[uriStr]
            ?: prefix?.let { headersByPrefix[it] }
            ?: host?.let { headersByHost[it] }
            ?: emptyMap()
        if (ref.isNullOrBlank() && extra.isEmpty()) {
            dataSpec
        } else {
            val origin = ref?.let { r ->
                runCatching {
                    val parsed = r.toUri()
                    if (!parsed.scheme.isNullOrBlank() && !parsed.host.isNullOrBlank()) {
                        "${parsed.scheme}://${parsed.host}"
                    } else {
                        null
                    }
                }.getOrNull()
            }
            val merged = buildMap {
                putAll(dataSpec.httpRequestHeaders)
                extra.forEach { (k, v) -> putIfAbsent(k, v) }
                if (!ref.isNullOrBlank()) {
                    putIfAbsent("Referer", ref)
                }
                if (origin != null) {
                    putIfAbsent("Origin", origin)
                }
            }
            dataSpec.withAdditionalHeaders(merged)
        }
    }
    private val downloadExecutor = Executors.newFixedThreadPool(2)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val transientEntries = ConcurrentHashMap<String, OfflineVideo>()
    private val resolveJobs = ConcurrentHashMap<String, Job>()
    private val refreshDirty = java.util.concurrent.atomic.AtomicBoolean(false)
    private var refreshJob: Job? = null

    val downloadManager = DownloadManager(
        applicationContext,
        databaseProvider,
        cache,
        downloadDataSourceFactory,
        downloadExecutor,
    ).apply {
        maxParallelDownloads = 2
        minRetryCount = 3
    }

    private val _entries = MutableStateFlow<List<OfflineVideo>>(emptyList())
    val entries: StateFlow<List<OfflineVideo>> = _entries.asStateFlow()

    init {
        downloadManager.addListener(object : DownloadManager.Listener {
            override fun onInitialized(downloadManager: DownloadManager) = requestRefresh()

            override fun onDownloadChanged(
                downloadManager: DownloadManager,
                download: Download,
                finalException: Exception?,
            ) {
                val currentTransient = transientEntries[download.request.id]
                if (currentTransient == null || currentTransient.state != OfflineCacheState.RESOLVING) {
                    transientEntries.remove(download.request.id)
                }
                requestRefresh()
            }

            override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) {
                val currentTransient = transientEntries[download.request.id]
                if (currentTransient == null || currentTransient.state != OfflineCacheState.RESOLVING) {
                    transientEntries.remove(download.request.id)
                }
                requestRefresh()
            }
        })
        val initialEntries = readIndexedEntries()
        _entries.value = initialEntries
            .sortedByDescending { it.state == OfflineCacheState.DOWNLOADING || it.state == OfflineCacheState.RESOLVING }
        downloadManager.resumeDownloads()
        scope.launch {
            while (isActive) {
                if (_entries.value.any { it.state == OfflineCacheState.DOWNLOADING }) requestRefresh()
                delay(PROGRESS_REFRESH_MS)
            }
        }
    }

    fun hasSufficientDiskSpace(): Boolean {
        val fallbackSpace = runCatching { applicationContext.filesDir.usableSpace }.getOrDefault(0L)
        val usable = runCatching {
            val storageManager = applicationContext.getSystemService(StorageManager::class.java)
            if (storageManager != null) {
                storageManager.getAllocatableBytes(
                    storageManager.getUuidForPath(applicationContext.filesDir),
                )
            } else {
                fallbackSpace
            }
        }.getOrDefault(fallbackSpace)
        return usable >= MIN_USABLE_DISK_SPACE_BYTES
    }

    fun enqueue(video: VideoItem, pageUrl: String, episodeLabel: String?) {
        val id = idFor(pageUrl)
        // A retried entry replaces its previous resolver; never let both add a download.
        resolveJobs.remove(id)?.cancel()
        val pending = OfflineVideo(
            id = id,
            videoId = video.id,
            title = video.title,
            episodeLabel = episodeLabel,
            pageUrl = pageUrl,
            thumbnailUrl = video.thumbnailUrl,
            mediaUrl = null,
            state = OfflineCacheState.RESOLVING,
        )
        if (!hasSufficientDiskSpace()) {
            transientEntries[id] = pending.copy(state = OfflineCacheState.FAILED)
            publishWithTransient()
            return
        }
        transientEntries[id] = pending
        publishWithTransient()
        val resolveJob = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                runCatching { withContext(Dispatchers.IO) { PlaybackResolver().resolve(pageUrl) } }
                    .onSuccess { source ->
                        // remove(id)/clearAll() may have run while this coroutine was suspended.
                        // Re-check cancellation and the pending entry before scheduling the
                        // download, so a deleted task can never come back as a download item.
                        coroutineContext.ensureActive()
                        if (!shouldAcceptResolvedDownload(id, transientEntries.keys)) return@onSuccess
                        if (!hasSufficientDiskSpace()) {
                            transientEntries[id] = pending.copy(state = OfflineCacheState.FAILED)
                            publishWithTransient()
                            return@onSuccess
                        }
                        val metadata = OfflineMetadata(
                            videoId = video.id,
                            title = video.title,
                            episodeLabel = episodeLabel,
                            pageUrl = pageUrl,
                            thumbnailUrl = video.thumbnailUrl,
                            referer = source.referer,
                            extraHeaders = source.extraHeaders,
                        )
                        registerRequestHeaders(source.url, metadata.referer, metadata.extraHeaders)
                        transientEntries.remove(id)
                        val request = DownloadRequest.Builder(id, source.url.toUri())
                            .setMimeType(mimeType(source.url))
                            .setData(OfflineMetadataCodec.encode(metadata))
                            .apply {
                                if (mimeType(source.url) != MimeTypes.APPLICATION_M3U8) {
                                    setCustomCacheKey(id)
                                }
                            }
                            .build()
                        downloadManager.addDownload(request)
                        downloadManager.resumeDownloads()
                    }
                    .onFailure { failure ->
                        // Cancellation is expected when the user deletes or clears the entry.
                        if (failure is CancellationException) return@onFailure
                        // A newer enqueue for the same id owns the transient entry now.
                        if (transientEntries[id] !== pending) return@onFailure
                        transientEntries[id] = pending.copy(state = OfflineCacheState.FAILED)
                        publishWithTransient()
                    }
            } finally {
                // Remove only our own entry: a retry may already have registered a new job.
                if (self != null) resolveJobs.remove(id, self)
            }
        }
        resolveJobs[id] = resolveJob
        resolveJob.start()
    }

    fun remove(id: String) {
        // Cancel the resolver first; a completed resolve must not resurrect this download.
        resolveJobs.remove(id)?.cancel()
        transientEntries.remove(id)
        downloadManager.removeDownload(id)
        requestRefresh()
    }

    fun retry(entry: OfflineVideo) {
        enqueue(
            video = VideoItem(
                id = entry.videoId,
                title = entry.title,
                author = "离线缓存",
                duration = "",
                views = "",
                pageUrl = entry.pageUrl,
                thumbnailUrl = entry.thumbnailUrl,
            ),
            pageUrl = entry.pageUrl,
            episodeLabel = entry.episodeLabel,
        )
    }

    fun clearAll() {
        // Cancel every pending resolver so none of them can add a download afterwards.
        resolveJobs.values.forEach { it.cancel() }
        resolveJobs.clear()
        transientEntries.clear()
        downloadManager.removeAllDownloads()
        requestRefresh()
    }

    fun playbackDataSourceFactory(upstream: DataSource.Factory): DataSource.Factory =
        CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstream)
            // Only explicit downloads may write, so browsing cannot silently consume storage.
            .setCacheWriteDataSinkFactory(null)

    fun completedFor(pageUrl: String): OfflineVideo? =
        _entries.value.firstOrNull { it.pageUrl == pageUrl && it.isPlayableOffline }

    private fun requestRefresh() {
        refreshDirty.set(true)
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch {
            while (refreshDirty.compareAndSet(true, false)) {
                val indexed = withContext(Dispatchers.IO) { readIndexedEntries() }
                _entries.value = (indexed + transientEntries.values)
                    .distinctBy(OfflineVideo::id)
                    .sortedByDescending { it.state == OfflineCacheState.DOWNLOADING || it.state == OfflineCacheState.RESOLVING }
            }
        }
    }

    private fun publishWithTransient() {
        _entries.value = (_entries.value.filterNot { transientEntries.containsKey(it.id) } + transientEntries.values)
            .sortedByDescending { it.state == OfflineCacheState.DOWNLOADING || it.state == OfflineCacheState.RESOLVING }
    }

    private fun readIndexedEntries(): List<OfflineVideo> {
        return runCatching {
            buildList {
                downloadManager.downloadIndex.getDownloads().use { cursor ->
                    while (cursor.moveToNext()) {
                        // Corrupt metadata must drop only its own entry, not the whole index.
                        runCatching { cursor.download.toOfflineVideo() }
                            .getOrNull()
                            ?.let { entry -> add(entry) }
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun Download.toOfflineVideo(): OfflineVideo {
        // Corrupt metadata must only lose the descriptive fields, never the whole entry.
        val metadata = OfflineMetadataCodec.decode(request.data)
        val mediaUrlStr = request.uri.toString()
        val effectiveReferer = resolveEffectiveOfflineReferer(
            mediaUrl = mediaUrlStr,
            pageUrl = metadata?.pageUrl,
            storedReferer = metadata?.referer,
        )
        registerRequestHeaders(
            mediaUrl = mediaUrlStr,
            referer = effectiveReferer,
            extraHeaders = metadata?.extraHeaders.orEmpty(),
        )
        return OfflineVideo(
            id = request.id,
            videoId = metadata?.videoId?.takeIf(String::isNotBlank) ?: request.id,
            title = metadata?.title?.takeIf(String::isNotBlank) ?: OfflineMetadataCodec.DEFAULT_TITLE,
            episodeLabel = metadata?.episodeLabel,
            pageUrl = metadata?.pageUrl.orEmpty(),
            thumbnailUrl = metadata?.thumbnailUrl,
            mediaUrl = mediaUrlStr,
            state = when (state) {
                Download.STATE_QUEUED, Download.STATE_STOPPED -> OfflineCacheState.QUEUED
                Download.STATE_DOWNLOADING, Download.STATE_RESTARTING -> OfflineCacheState.DOWNLOADING
                Download.STATE_COMPLETED -> OfflineCacheState.COMPLETED
                Download.STATE_FAILED -> OfflineCacheState.FAILED
                Download.STATE_REMOVING -> OfflineCacheState.REMOVING
                else -> OfflineCacheState.FAILED
            },
            percentDownloaded = percentDownloaded.takeIf { it >= 0f } ?: 0f,
            bytesDownloaded = bytesDownloaded,
            contentLength = contentLength.coerceAtLeast(0L),
            referer = effectiveReferer,
            extraHeaders = metadata?.extraHeaders.orEmpty(),
        )
    }

    companion object {
        private const val CACHE_DIRECTORY = "offline_media"
        private const val PROGRESS_REFRESH_MS = 750L
        internal const val MIN_USABLE_DISK_SPACE_BYTES = 500L * 1024 * 1024 // 500 MB minimum free storage
        @Volatile private var instance: OfflineCacheManager? = null

        fun get(context: Context): OfflineCacheManager = instance ?: synchronized(this) {
            instance ?: OfflineCacheManager(context).also { instance = it }
        }

        fun idFor(pageUrl: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(pageUrl.toByteArray(Charsets.UTF_8))
            return "offline-" + digest.take(16).joinToString("") { "%02x".format(it) }
        }

        /**
         * A resolved download is scheduled only while its transient entry is still pending.
         * Extracted as a pure predicate so the remove/clearAll semantics stay unit-testable.
         */
        internal fun shouldAcceptResolvedDownload(id: String, pendingIds: Set<String>): Boolean =
            id in pendingIds

        internal fun resolveEffectiveOfflineReferer(
            mediaUrl: String,
            pageUrl: String?,
            storedReferer: String?,
        ): String? {
            storedReferer?.takeIf { it.isNotBlank() }?.let { return it }
            if (pageUrl != null && com.aurorashelf.app.model.ContentSourceCatalog.isFanvide(pageUrl)) {
                return null
            }
            val mediaHost = runCatching { java.net.URI(mediaUrl).host?.lowercase() }.getOrNull().orEmpty()
            if (mediaHost == "twimg.com" || mediaHost.endsWith(".twimg.com")) {
                return null
            }
            return pageUrl?.takeIf { it.isNotBlank() }
        }

        internal fun streamPrefixFor(url: String): String? {
            val clean = url.substringBefore('?').substringBefore('#')
            val slash = clean.lastIndexOf('/')
            return if (slash > "https://".length) clean.substring(0, slash) else null
        }

        private fun mimeType(url: String): String? = when {
            url.substringBefore('?').lowercase().endsWith(".m3u8") ||
                url.contains(".m3u8", ignoreCase = true) ||
                url.contains("%2Em3u8", ignoreCase = true) ||
                url.contains("/api/hls", ignoreCase = true) -> MimeTypes.APPLICATION_M3U8
            url.substringBefore('?').lowercase().endsWith(".mp4") -> MimeTypes.VIDEO_MP4
            else -> null
        }
    }
}
