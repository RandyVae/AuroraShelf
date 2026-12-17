package com.aurorashelf.app.data.playback

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import com.aurorashelf.app.data.PlaybackSource
import com.aurorashelf.app.data.VideoRepository
import com.aurorashelf.app.data.resilience.AuroraHttpClient
import java.io.File
import java.net.URI
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 轻量流媒体极速预缓冲池 + 单槽位热备用 ExoPlayer 实例管理器。
 *
 * 与离线缓存 (`filesDir/offline_media`) 严格物理隔离：本类仅使用 `cacheDir/stream_preload_cache`
 * 的 64 MB LRU 临时缓存，避免触发 Media3 同目录双 SimpleCache 实例冲突。
 */
@OptIn(UnstableApi::class)
internal object StreamPreloadCache {
    private const val TAG = "StreamPreloadCache"
    private const val CACHE_DIR_NAME = "stream_preload_cache"
    private const val MAX_CACHE_BYTES = 64L * 1024L * 1024L
    private const val MP4_PREBUFFER_BYTES = 786_432L // 768 KB moov/head prefix
    private const val HLS_TOTAL_PREBUFFER_BUDGET = 2_621_440L // 2.5 MB cap per HLS video
    private const val RECENT_PREBUFFER_TTL_MS = 180_000L

    private val lock = Any()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val preloadScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }

    @Volatile
    private var cache: SimpleCache? = null

    @Volatile
    private var warmPlayer: ExoPlayer? = null

    @Volatile
    var isPlaybackActive: Boolean = false
        private set

    private val inFlightPrebuffers = Collections.synchronizedSet(mutableSetOf<String>())
    private val completedPrebuffers = ConcurrentHashMap<String, Long>()

    fun setPlaybackActive(active: Boolean) {
        isPlaybackActive = active
    }

    fun initialize(context: Context): SimpleCache? = ensureCache(context)

    private fun ensureCache(context: Context): SimpleCache? {
        cache?.let { return it }
        return synchronized(lock) {
            cache?.let { return@synchronized it }
            runCatching {
                val appContext = context.applicationContext
                val dir = File(appContext.cacheDir, CACHE_DIR_NAME)
                val db = StandaloneDatabaseProvider(appContext)
                SimpleCache(dir, LeastRecentlyUsedCacheEvictor(MAX_CACHE_BYTES), db).also {
                    cache = it
                }
            }.onFailure { err ->
                Log.w(TAG, "init SimpleCache skipped/failed: ${err.message}")
            }.getOrNull()
        }
    }

    fun wrapDataSourceFactory(upstream: DataSource.Factory): DataSource.Factory {
        val activeCache = cache ?: return upstream
        return CacheDataSource.Factory()
            .setCache(activeCache)
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    fun hasRecentPrebuffer(streamUrl: String): Boolean {
        val ts = completedPrebuffers[streamUrl] ?: return false
        if (System.currentTimeMillis() - ts > RECENT_PREBUFFER_TTL_MS) {
            completedPrebuffers.remove(streamUrl)
            return false
        }
        return true
    }

    fun warmIdlePlayer(context: Context) {
        val appContext = context.applicationContext
        if (Looper.myLooper() == Looper.getMainLooper()) {
            ensureWarmPlayerOnMain(appContext)
        } else {
            mainHandler.post { ensureWarmPlayerOnMain(appContext) }
        }
    }

    private fun ensureWarmPlayerOnMain(appContext: Context) {
        if (warmPlayer != null) return
        warmPlayer = createConfiguredPlayer(appContext)
    }

    fun acquireWarmPlayer(context: Context): ExoPlayer {
        val appContext = context.applicationContext
        val recycled = warmPlayer
        warmPlayer = null
        return recycled ?: createConfiguredPlayer(appContext)
    }

    private fun createConfiguredPlayer(appContext: Context): ExoPlayer {
        // Tune buffer thresholds so cached bytes paint the first video frame near-instantly
        // (start playback at 250ms, rebuffer at 750ms) while keeping steady 15s..35s forward buffer.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 35_000, 250, 750)
            .build()
        return ExoPlayer.Builder(appContext)
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true,
            )
            .build().apply {
                trackSelectionParameters = trackSelectionParameters.buildUpon()
                    .setPreferredTextLanguages("zh-Hans", "zh", "en")
                    .setSelectUndeterminedTextLanguage(true)
                    .build()
            }
    }

    fun prebufferAsync(context: Context, source: PlaybackSource) {
        val appContext = context.applicationContext
        preloadScope.launch {
            prebuffer(appContext, source)
        }
    }

    suspend fun prebuffer(context: Context, source: PlaybackSource) = withContext(Dispatchers.IO) {
        if (isPlaybackActive || source.url.isBlank() || hasRecentPrebuffer(source.url)) return@withContext
        val activeCache = ensureCache(context) ?: return@withContext
        if (!inFlightPrebuffers.add(source.url)) return@withContext

        try {
            val headers = buildHeaderMap(source)
            val upstreamFactory = ResilientHttpDataSourceFactory(
                userAgent = VideoRepository.USER_AGENT,
                connectTimeoutMs = 10_000,
                readTimeoutMs = 12_000,
            ).apply {
                if (headers.isNotEmpty()) {
                    setDefaultRequestProperties(HashMap(headers))
                }
            }
            val cacheDataSource = CacheDataSource.Factory()
                .setCache(activeCache)
                .setUpstreamDataSourceFactory(upstreamFactory)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .createDataSource()

            if (isLikelyHlsUrl(source.url)) {
                val masterText = runCatching {
                    AuroraHttpClient.fetchText(
                        url = source.url,
                        headers = headers + ("User-Agent" to VideoRepository.USER_AGENT),
                        timeoutMs = 10_000L,
                    )
                }.getOrNull() ?: return@withContext
                val masterBody = masterText.body
                if (!masterBody.contains("#EXT")) return@withContext

                runCatching { cacheRange(cacheDataSource, source.url, C.LENGTH_UNSET.toLong()) }

                val variantUrl = parseFirstVariantPlaylistUrl(masterBody, masterText.finalUrl)
                val (mediaPlaylistBody, mediaBaseUrl) = if (variantUrl != null) {
                    val vResp = runCatching {
                        AuroraHttpClient.fetchText(
                            url = variantUrl,
                            headers = headers + ("User-Agent" to VideoRepository.USER_AGENT),
                            timeoutMs = 10_000L,
                        )
                    }.getOrNull()
                    if (vResp != null && vResp.body.contains("#EXT")) {
                        runCatching { cacheRange(cacheDataSource, variantUrl, C.LENGTH_UNSET.toLong()) }
                        vResp.body to vResp.finalUrl
                    } else {
                        masterBody to masterText.finalUrl
                    }
                } else {
                    masterBody to masterText.finalUrl
                }

                val resources = parseInitialHlsResources(mediaPlaylistBody, mediaBaseUrl, maxSegments = 2)
                var remaining = HLS_TOTAL_PREBUFFER_BUDGET
                for (auxUrl in resources.initAndKeyUrls) {
                    if (isPlaybackActive || remaining <= 0L) break
                    val cap = remaining.coerceAtMost(1_048_576L)
                    runCatching {
                        val written = cacheRange(cacheDataSource, auxUrl, cap)
                        remaining = (remaining - written).coerceAtLeast(0L)
                    }
                }
                for (segUrl in resources.segmentUrls) {
                    if (isPlaybackActive || remaining <= 256_000L) break
                    val segCap = remaining.coerceAtMost(HLS_TOTAL_PREBUFFER_BUDGET)
                    runCatching {
                        val written = cacheRange(cacheDataSource, segUrl, segCap)
                        remaining = (remaining - written).coerceAtLeast(0L)
                    }
                }
                completedPrebuffers[source.url] = System.currentTimeMillis()
            } else {
                // Direct MP4: pull bounded 768 KB prefix (enough for ftyp/moov + opening video chunk)
                runCatching {
                    val written = cacheRange(cacheDataSource, source.url, MP4_PREBUFFER_BYTES)
                    if (written > 0L) {
                        completedPrebuffers[source.url] = System.currentTimeMillis()
                    }
                }
            }
        } catch (_: Exception) {
            // Non-fatal speculative prebuffer
        } finally {
            inFlightPrebuffers.remove(source.url)
        }
    }

    private fun cacheRange(cacheDataSource: CacheDataSource, url: String, maxBytes: Long): Long {
        val spec = DataSpec.Builder()
            .setUri(url)
            .setPosition(0L)
            .setLength(maxBytes)
            .build()
        var bytesCached = 0L
        val buffer = ByteArray(16 * 1024)
        CacheWriter(cacheDataSource, spec, buffer) { _, cached, _ ->
            bytesCached = cached
        }.cache()
        return bytesCached
    }

    private fun buildHeaderMap(source: PlaybackSource): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        if (source.referer.isNotBlank()) {
            headers["Referer"] = source.referer
            runCatching {
                val uri = URI(source.referer)
                val targetHost = URI(source.url).host?.lowercase()
                if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank() && uri.host.lowercase() == targetHost) {
                    val portPart = if (uri.port > 0) ":${uri.port}" else ""
                    headers["Origin"] = "${uri.scheme}://${uri.host}$portPart"
                }
            }
        }
        headers.putAll(source.extraHeaders)
        ResilientOkHttpDataSource.sanitizeRefererHeader(
            headers,
            runCatching { URI(source.url).host }.getOrNull(),
        )
        return headers
    }

    // MARK: - Pure JVM-testable M3U8 & URL helpers (uses java.net.URI, no android.net.Uri)

    internal data class HlsPrebufferResources(
        val initAndKeyUrls: List<String>,
        val segmentUrls: List<String>,
    )

    internal fun isLikelyHlsUrl(url: String): Boolean {
        val lower = url.lowercase()
        val path = runCatching { URI(url).path.orEmpty().lowercase() }.getOrDefault(lower)
        return path.endsWith(".m3u8") || path.endsWith(".m3u") || lower.contains(".m3u8")
    }

    internal fun parseFirstVariantPlaylistUrl(manifest: String, baseUrl: String): String? {
        val baseUri = runCatching { URI(baseUrl) }.getOrNull() ?: return null
        var expectUri = false
        for (rawLine in manifest.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.startsWith("#")) {
                if (trimmed.uppercase().startsWith("#EXT-X-STREAM-INF")) {
                    expectUri = true
                }
                continue
            }
            if (expectUri) {
                expectUri = false
                val resolved = runCatching { baseUri.resolve(trimmed).toString() }.getOrNull()
                if (!resolved.isNullOrBlank()) return resolved
            }
        }
        return null
    }

    internal fun parseInitialHlsResources(
        mediaPlaylist: String,
        baseUrl: String,
        maxSegments: Int = 2,
    ): HlsPrebufferResources {
        val baseUri = runCatching { URI(baseUrl) }.getOrNull() ?: return HlsPrebufferResources(emptyList(), emptyList())
        val initAndKeys = mutableListOf<String>()
        val segments = mutableListOf<String>()
        var hasByteRange = false
        val uriAttrRegex = Regex("""URI="([^"]+)"""")

        for (rawLine in mediaPlaylist.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.startsWith("#")) {
                val upper = trimmed.uppercase()
                if (upper.startsWith("#EXT-X-BYTERANGE")) {
                    hasByteRange = true
                } else if ((upper.startsWith("#EXT-X-KEY") || upper.startsWith("#EXT-X-MAP")) && trimmed.contains("URI=\"")) {
                    val attr = uriAttrRegex.find(trimmed)?.groupValues?.getOrNull(1)
                    if (!attr.isNullOrBlank()) {
                        val resolved = runCatching { baseUri.resolve(attr).toString() }.getOrNull()
                        if (!resolved.isNullOrBlank() && resolved !in initAndKeys) {
                            initAndKeys += resolved
                        }
                    }
                }
                continue
            }
            if (hasByteRange) continue
            val resolved = runCatching { baseUri.resolve(trimmed).toString() }.getOrNull()
            if (!resolved.isNullOrBlank()) {
                segments += resolved
                if (segments.size >= maxSegments) break
            }
        }
        return HlsPrebufferResources(initAndKeyUrls = initAndKeys, segmentUrls = segments)
    }
}
