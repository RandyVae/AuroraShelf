package com.aurorashelf.app.data

import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import android.util.Log
import com.aurorashelf.app.data.resilience.AuroraHttpClient
import com.aurorashelf.app.data.resilience.SourceHealthRegistry
import com.aurorashelf.app.model.ContentSourceCatalog
import com.aurorashelf.app.model.VideoDetailMetadata
import com.aurorashelf.app.model.VideoItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

data class PlaybackSource(
    val url: String,
    val referer: String,
    val extraHeaders: Map<String, String> = emptyMap(),
    val isWebEmbed: Boolean = false,
)
data class PlaybackEpisode(val number: Int, val label: String, val pageUrl: String)
data class HuavodTokenEntry(
    val token: String,
    val adDurationMs: Long,
    val issuedAtMs: Long,
    val channelKey: String?,
)

/** Reads the media source published inside the page's video element. Never executes remote scripts. */
class PlaybackResolver {
    suspend fun resolveEpisodes(detailUrl: String): List<PlaybackEpisode> = withContext(Dispatchers.IO) {
        val startedAtMs = System.currentTimeMillis()
        require(SourceAddress.resolve(detailUrl, detailUrl) != null) { "视频页面地址无效" }
        val cached = episodeCache.get(detailUrl)
        val episodes = cached ?: (
            if (com.aurorashelf.app.core.PluginSourceBridge.decodePluginUrl(detailUrl) != null) {
                PluginVideoAdapter.resolveEpisodes(detailUrl)
            } else if (ContentSourceCatalog.isBeeg(detailUrl) || ContentSourceCatalog.is134x(detailUrl) || ContentSourceCatalog.isFanvide(detailUrl)) {
                listOf(PlaybackEpisode(1, "正片", detailUrl))
            } else if (ContentSourceCatalog.isHuavod(detailUrl)) {
                val huavodDoc = fetch(detailUrl)
                parseHuavodDetailMetadata(huavodDoc)?.let { meta ->
                    if (meta.hasContent) detailMetadataCache.put(detailUrl, meta)
                }
                val parsedHuavod = parseHuavodEpisodes(huavodDoc, detailUrl)
                // 关键落地：华视详情页解析出剧集的第一时间，后台立即静默预热第 1 集的播放换链！
                parsedHuavod.firstOrNull()?.pageUrl?.let { ep1Url ->
                    prewarmHuavod(ep1Url)
                    prewarmHuavod(detailUrl)
                }
                parsedHuavod
            } else if (ContentSourceCatalog.isHuangguo(detailUrl)) {
                resolveHuangguoEpisodes(detailUrl)
            } else {
                val pageDoc = fetch(detailUrl)
                if (ContentSourceCatalog.is91Dongman(detailUrl)) {
                    parse91DongmanDetailMetadata(pageDoc)?.let { meta ->
                        if (meta.hasContent) detailMetadataCache.put(detailUrl, meta)
                    }
                }
                val parsed = parseEpisodes(pageDoc, detailUrl)
                if (ContentSourceCatalog.is91Dongman(detailUrl)) {
                    parsed.firstOrNull()?.pageUrl?.let { ep1Url ->
                        huavodScope.launch(Dispatchers.IO) {
                            runCatching { resolve(ep1Url) }
                        }
                    }
                }
                parsed
            }
        ).also { parsed ->
            // Failures (empty lists) stay uncached so a transient page error is retried next time.
            if (parsed.isNotEmpty()) episodeCache.put(detailUrl, parsed)
        }
        Log.i(
            TAG,
            "timing episodes ms=${System.currentTimeMillis() - startedAtMs} count=${episodes.size} cache=${cached != null}",
        )
        episodes
    }

    suspend fun resolve(
        pageUrl: String,
        forceRefresh: Boolean = false,
        alternateLineIndex: Int = 0,
    ): PlaybackSource = withContext(Dispatchers.IO) {
        Log.i(TAG, "resolve start host=${runCatching { java.net.URI(pageUrl).host }.getOrNull()} force=$forceRefresh alt=$alternateLineIndex")
        val startedAtMs = System.currentTimeMillis()
        require(SourceAddress.resolve(pageUrl, pageUrl) != null) { "视频页面地址无效" }
        if (forceRefresh) {
            invalidate(pageUrl)
        }
        if (!forceRefresh && alternateLineIndex == 0) {
            val cached = huavodPlaybackCache.get(pageUrl) ?: playbackCache.get(pageUrl)
            if (cached != null) {
                Log.i(TAG, "timing resolve ms=${System.currentTimeMillis() - startedAtMs} cache=hit")
                return@withContext cached
            }
        }
        if (com.aurorashelf.app.core.PluginSourceBridge.decodePluginUrl(pageUrl) != null) {
            return@withContext PluginVideoAdapter.resolvePlayback(pageUrl).also { source ->
                if (!source.isWebEmbed) {
                    playbackCache.put(pageUrl, source)
                }
            }
        }
        if (ContentSourceCatalog.isBeeg(pageUrl)) {
            return@withContext resolveBeeg(pageUrl, startedAtMs)
        }
        if (ContentSourceCatalog.is134x(pageUrl)) {
            return@withContext X134Repository.resolvePlayback(pageUrl).rememberFor(pageUrl, startedAtMs)
        }
        if (ContentSourceCatalog.isFanvide(pageUrl)) {
            return@withContext FanvideRepository.resolvePlayback(pageUrl).rememberFor(pageUrl, startedAtMs)
        }
        if (ContentSourceCatalog.is91Dongman(pageUrl)) {
            return@withContext resolve91Dongman(pageUrl, startedAtMs)
        }
        if (ContentSourceCatalog.isHuavod(pageUrl)) {
            return@withContext resolveHuavod(pageUrl, startedAtMs, forceRefresh = forceRefresh, alternateLineIndex = alternateLineIndex)
        }
        if (ContentSourceCatalog.isHuangguo(pageUrl)) {
            return@withContext resolveHuangguo(pageUrl, startedAtMs)
        }
        if (ContentSourceCatalog.isXVideos(pageUrl)) {
            return@withContext resolveXVideos(pageUrl, startedAtMs)
        }
        if (pageUrl.contains("pornhub.com")) {
            return@withContext resolvePornhub(pageUrl, startedAtMs)
        }
        if (PipePipeBridge.supports(pageUrl)) {
            runCatching { PipePipeBridge.resolve(pageUrl) }.onSuccess { source ->
                Log.i(TAG, "resolve PipePipe source host=${runCatching { URI(source.url).host }.getOrNull()} type=${mediaType(source.url)}")
                return@withContext source.rememberFor(pageUrl, startedAtMs)
            }.onFailure { error ->
                if (!ContentSourceCatalog.isMissAv(pageUrl)) throw error
                Log.w(TAG, "PipePipe resolver failed; using the compatible MissAV page parser", error)
            }
        }
        val page = fetch(pageUrl)
        parse(page)?.let {
            Log.i(TAG, "resolve direct source host=${runCatching { java.net.URI(it.url).host }.getOrNull()} type=${mediaType(it.url)}")
            return@withContext it.rememberFor(pageUrl, startedAtMs)
        }
        val pageText = page.text()
        if (ContentSourceCatalog.is91(pageUrl) && (pageText.contains("游客可以观看") || pageText.contains("仅限登录用户观看"))) {
            throw IOException("91视频站方限制游客仅可观看早于当前窗口的视频，请切换「收藏最多」或「上月最热」分类")
        }

        throw IOException("页面未提供可识别的视频地址，请重试或检查站点是否要求登录")
    }

    /**
     * Warms only the shared 60 s detail-page cache for [pageUrl]. It does not parse a media URL and
     * never requests media data, so a prefetch cannot start playback on its own. Best effort:
     * every failure is swallowed (and only timed in logcat) because prefetching is optional.
     */
    suspend fun prefetchDetail(pageUrl: String) {
        if (pageCache.isFresh(pageUrl)) {
            Log.i(PREFETCH_LOG_TAG, "detail hit=true ms=0")
            return
        }
        val startedAtMs = System.currentTimeMillis()
        try {
            withContext(Dispatchers.IO) { fetch(pageUrl) }
            Log.i(PREFETCH_LOG_TAG, "detail hit=false ms=${System.currentTimeMillis() - startedAtMs}")
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            Log.i(PREFETCH_LOG_TAG, "detail failed ms=${System.currentTimeMillis() - startedAtMs}")
        }
    }

    /**
     * Resolves and caches the playable source of [pageUrl] ahead of time (used for the next
     * episode) so the real tap hits the shared 2 min playback cache. Best effort: failures are
     * only timed in logcat and never bubble into playback.
     */
    suspend fun prefetchPlayback(pageUrl: String) {
        val startedAtMs = System.currentTimeMillis()
        val alreadyCached = playbackCache.get(pageUrl) != null
        try {
            resolve(pageUrl)
            Log.i(PREFETCH_LOG_TAG, "playback hit=$alreadyCached ms=${System.currentTimeMillis() - startedAtMs}")
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            Log.i(PREFETCH_LOG_TAG, "playback failed ms=${System.currentTimeMillis() - startedAtMs}")
        }
    }

    /**
     * 针对多集剧集的向后滑动窗口预缓存（预热当前集后续 1~2 集播放流）
     */
    suspend fun prefetchSlidingWindow(episodes: List<PlaybackEpisode>, currentNumber: Int, windowSize: Int = 2) {
        val targets = episodes.filter { it.number > currentNumber && it.number <= currentNumber + windowSize }
        for (ep in targets) {
            prefetchPlayback(ep.pageUrl)
        }
    }

    /** Stores a successful resolution in the shared 10-minute cache (failures throw before this). */
    private fun PlaybackSource.rememberFor(pageUrl: String, startedAtMs: Long): PlaybackSource = also {
        playbackCache.put(pageUrl, it)
        Log.i(TAG, "timing resolve ms=${System.currentTimeMillis() - startedAtMs} cache=miss")
    }

    internal suspend fun resolve91Dongman(pageUrl: String, startedAtMs: Long): PlaybackSource {
        val document = fetch(pageUrl)
        val html = document.html()
        val episodeId = document.selectFirst("[data-episode-id]")?.attr("data-episode-id")?.trim()?.takeIf(String::isNotBlank)
            ?: Regex("""data-episode-id=["'](\d+)["']""").find(html)?.groupValues?.getOrNull(1)
        if (episodeId != null) {
            val pageUri = runCatching { URI(pageUrl) }.getOrNull()
            val origin = if (pageUri?.scheme != null && pageUri.host != null) "${pageUri.scheme}://${pageUri.host}" else "https://91dongman.net"
            val apiSource = runCatching {
                val req = okhttp3.Request.Builder()
                    .url("$origin/api/dm/anime/episodes/$episodeId/playback")
                    .post("{}".toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .header("Accept", "application/json")
                    .header("Referer", pageUrl)
                    .header("Origin", origin)
                    .header("User-Agent", VideoRepository.USER_AGENT)
                    .build()
                AuroraHttpClient.standardClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bodyStr = resp.body?.string().orEmpty()
                    val root = org.json.JSONObject(bodyStr)
                    val dataObj = root.optJSONObject("data") ?: return@use null
                    val streamsObj = dataObj.optJSONObject("streams") ?: return@use null
                    val rawStream = streamsObj.optString("main").trim().ifBlank {
                        streamsObj.optString("preview").trim().ifBlank {
                            streamsObj.optString("hevc").trim()
                        }
                    }
                    if (rawStream.isBlank()) return@use null
                    val hdrs = linkedMapOf(
                        "Referer" to "$origin/",
                        "Origin" to origin,
                    )
                    val cdnObj = dataObj.optJSONObject("cdn")
                    if (cdnObj != null && (cdnObj.optBoolean("m3u8Enabled") || cdnObj.optBoolean("otherEnabled"))) {
                        val authKey = cdnObj.optString("authKey").trim()
                        val authVal = cdnObj.optString("authValue").trim()
                        val appVal = cdnObj.optString("app").trim()
                        if (authKey.isNotBlank() && authVal.isNotBlank()) hdrs[authKey] = authVal
                        if (appVal.isNotBlank()) hdrs["x-cdn-app"] = appVal
                    }
                    PlaybackSource(
                        url = cleanHlsUrl(rawStream),
                        referer = "$origin/",
                        extraHeaders = hdrs,
                    )
                }
            }.getOrNull()
            if (apiSource != null) {
                Log.i(TAG, "resolve 91dongman api host=${runCatching { URI(apiSource.url).host }.getOrNull()} type=${mediaType(apiSource.url)}")
                return apiSource.rememberFor(pageUrl, startedAtMs)
            }
        }

        val videoUrlAttr = document.selectFirst("div[data-video-url]")?.attr("data-video-url")?.takeIf(String::isNotBlank)
            ?: Regex("""data-video-url=["']([^"']+)["']""").find(html)?.groupValues?.get(1)
            ?: Regex("""var\s+url\s*=\s*["']([^"']+\.m3u8[^"']*)["']""").find(html)?.groupValues?.get(1)
            ?: document.selectFirst("link[type='application/vnd.apple.mpegurl']")?.attr("href")

        val rawUrl = videoUrlAttr ?: throw IOException("页面未提供 91动漫 视频播放流")
        val cleanUrl = Parser.unescapeEntities(cleanHlsUrl(rawUrl), false)
        val headers = linkedMapOf(
            "Referer" to "https://91dongman.net/",
            "Origin" to "https://91dongman.net",
        )
        val authKeyName = Regex("""data-cdn-auth-key=["']([^"']+)["']""").find(html)?.groupValues?.getOrNull(1)
            ?.takeIf(String::isNotBlank) ?: "x-cdn-auth"
        Regex("""data-cdn-auth-value=["']([^"']+)["']""").find(html)?.groupValues?.getOrNull(1)
            ?.takeIf(String::isNotBlank)
            ?.let { headers[authKeyName] = it }
        Regex("""data-cdn-app=["']([^"']+)["']""").find(html)?.groupValues?.getOrNull(1)
            ?.takeIf(String::isNotBlank)
            ?.let { headers["x-cdn-app"] = it }
        val source = PlaybackSource(
            url = cleanUrl,
            referer = "https://91dongman.net/",
            extraHeaders = headers,
        )
        Log.i(TAG, "resolve 91dongman host=${runCatching { URI(source.url).host }.getOrNull()} type=${mediaType(source.url)}")
        return source.rememberFor(pageUrl, startedAtMs)
    }

    internal suspend fun resolveHuangguoEpisodes(detailUrl: String): List<PlaybackEpisode> {
        val dramaId = Regex("""/(?:video|detail|play)/(\d+)""").find(detailUrl)?.groupValues?.get(1)
        val origin = runCatching {
            val uri = URI(detailUrl)
            if (uri.scheme != null && uri.host != null) "${uri.scheme}://${uri.host}" else HuangguoEdgeGateway.DEFAULT_ORIGIN
        }.getOrDefault(HuangguoEdgeGateway.DEFAULT_ORIGIN)

        if (dramaId != null) {
            val edgeResult = HuangguoEdgeGateway.fetchEpisodesAndFirstPlay(origin, dramaId)
            if (edgeResult != null && edgeResult.first.isNotEmpty()) {
                val firstStream = edgeResult.second
                if (!firstStream.isNullOrBlank()) {
                    val ep1Url = if (detailUrl.contains("/ep-")) "$origin/video/$dramaId/" else detailUrl
                    val source = PlaybackSource(url = cleanHlsUrl(firstStream), referer = "$origin/")
                    playbackCache.put(ep1Url, source)
                    playbackCache.put("$origin/video/$dramaId/", source)
                }
                HuangguoEdgeGateway.cachedDetailMetadata(dramaId)?.let { meta ->
                    if (meta.hasContent) {
                        detailMetadataCache.put(detailUrl, meta)
                        detailMetadataCache.put("$origin/video/$dramaId/", meta)
                    }
                }
                return edgeResult.first
            }
        }
        return parseEpisodes(fetch(detailUrl), detailUrl)
    }

    internal suspend fun resolveHuangguo(pageUrl: String, startedAtMs: Long): PlaybackSource {
        val pageUri = runCatching { URI(pageUrl) }.getOrNull()
        val origin = if (pageUri?.scheme != null && pageUri.host != null) {
            "${pageUri.scheme}://${pageUri.host}"
        } else {
            HuangguoEdgeGateway.DEFAULT_ORIGIN
        }
        val dramaId = Regex("""/(?:video|detail|play)/(\d+)""").find(pageUrl)?.groupValues?.get(1)
        val episodeNum = Regex("""/ep-(\d+)""").find(pageUrl)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""[?&]ep=(\d+)""").find(pageUrl)?.groupValues?.get(1)?.toIntOrNull()
            ?: 1

        if (dramaId != null) {
            // Delegate to HuangguoEdgeGateway (pooled OkHttp POST /playback -> /play fallback, preserving CDN auth headers)
            val edgePlayback = HuangguoEdgeGateway.fetchEpisodePlayback(origin, dramaId, episodeNum)
            if (edgePlayback != null && edgePlayback.url.isNotBlank()) {
                val cleanUrl = cleanHlsUrl(edgePlayback.url)
                val source = PlaybackSource(
                    url = cleanUrl,
                    referer = "$origin/",
                    extraHeaders = edgePlayback.extraHeaders,
                )
                Log.i(TAG, "resolve huangguo edge host=${runCatching { URI(source.url).host }.getOrNull()} type=${mediaType(source.url)} headers=${source.extraHeaders.keys}")
                return source.rememberFor(pageUrl, startedAtMs)
            }
        }

        val page = fetch(pageUrl)
        parse(page)?.let {
            return it.rememberFor(pageUrl, startedAtMs)
        }
        for (element in page.select("a.hg-web-detail__play[href], a[href*=/video/]")) {
            val playbackUrl = SourceAddress.resolve(page.baseUri(), element.attr("href")) ?: continue
            val parsed = parse(fetch(playbackUrl))
            if (parsed != null) {
                return parsed.copy(referer = playbackUrl).rememberFor(pageUrl, startedAtMs)
            }
        }

        throw IOException("无法获取黄果短剧播放流")
    }

    private fun mediaType(url: String): String = when {
        url.substringBefore('?').lowercase().endsWith(".m3u8") ||
            url.contains(".m3u8", ignoreCase = true) ||
            url.contains("%2Em3u8", ignoreCase = true) ||
            url.contains("/api/hls", ignoreCase = true) -> "hls"
        url.substringBefore('?').lowercase().endsWith(".mp4") -> "mp4"
        else -> "unknown"
    }

    private fun isMediaUrl(url: String): Boolean {
        if (isAdOrPreviewUrl(url)) return false
        val path = runCatching { java.net.URI(url).path.orEmpty().lowercase() }.getOrDefault("")
        return MEDIA_EXTENSIONS.any(path::endsWith)
    }

    private fun isAdOrPreviewUrl(url: String): Boolean {
        val parsed = runCatching { URI(url) }.getOrNull()
        val host = parsed?.host?.lowercase(Locale.US).orEmpty()
        val path = parsed?.path?.lowercase(Locale.US) ?: url.lowercase(Locale.US)
        if (path.contains("/preview") ||
            path.contains("/vast") ||
            path.contains("/preroll") ||
            path.contains("/ads/") ||
            path.contains("/ad_vast") ||
            path.contains("_ad.") ||
            path.contains("-ad.")
        ) {
            return true
        }
        return BLOCKED_AD_HOSTS.any { adHost -> host == adHost || host.endsWith(".$adHost") }
    }

    internal fun parse(page: Document): PlaybackSource? {
        val pageLocation = page.location().ifBlank { page.baseUri() }
        // MissAV pages wrap the real HLS stream inside packed JS while secondary
        // preview <video> elements may reference teaser clips; prioritize HLS extraction first.
        if (ContentSourceCatalog.isMissAv(pageLocation)) {
            extractMissAvHls(page.html())?.let {
                return PlaybackSource(it, pageLocation)
            }
        }
        for (video in page.select("video")) {
            val references = mutableListOf(video.attr("src"))
            references += video.select("source[src]").map { it.attr("src") }
            // The observed site uses strencode2 = JavaScript unescape to write a <source> tag.
            // Limit decoding to scripts inside <video>, so ad scripts are not selected as content.
            for (script in video.select("script")) {
                ENCODED_SOURCE.findAll(script.data()).forEach { match ->
                    val html = unescape(match.groupValues[1])
                    references += Jsoup.parseBodyFragment(html).select("source[src]").map { it.attr("src") }
                }
            }
            references.firstNotNullOfOrNull { ref ->
                SourceAddress.resolve(page.baseUri(), ref)?.takeUnless(::isAdOrPreviewUrl)
            }?.let {
                return PlaybackSource(normalizeMediaStreamUrl(it), pageLocation)
            }
        }
        val dataAttributes = page.select("[data-play-src], [data-video-src], [data-video-url]")
            .asSequence()
            .map { element ->
                element.attr("data-play-src").ifBlank {
                    element.attr("data-video-src").ifBlank { element.attr("data-video-url") }
                }
            }
        dataAttributes.firstNotNullOfOrNull { ref ->
            SourceAddress.resolve(page.baseUri(), ref)?.takeUnless(::isAdOrPreviewUrl)
        }?.let {
            return PlaybackSource(normalizeMediaStreamUrl(it), pageLocation)
        }

        page.select("script#videoInitialData[type=application/json], script[type=application/json]")
            .asSequence()
            .flatMap { script ->
                val data = script.data()
                val directSources = sequenceOf("videoSrc", "previewSrc").flatMap { key ->
                    JSON_STRING.findAll(data).filter { it.groupValues[1] == key }.map { decodeJson(it.groupValues[2]) }
                }
                val episodeBlock = JSON_EPISODES.find(data)?.groupValues?.get(1).orEmpty()
                directSources + JSON_STRING.findAll(episodeBlock).map { decodeJson(it.groupValues[2]) }
            }
            .firstNotNullOfOrNull { ref ->
                SourceAddress.resolve(page.baseUri(), ref)?.takeUnless(::isAdOrPreviewUrl)
            }?.let {
                return PlaybackSource(it, pageLocation)
            }

        page.select("script[type=application/ld+json]")
            .asSequence()
            .flatMap { script -> JSON_STRING.findAll(script.data()).filter { it.groupValues[1] == "contentUrl" }.map { decodeJson(it.groupValues[2]) } }
            // JSON-LD also publishes the site's logo as contentUrl. Only accept
            // media-like paths here so an image can never become the player source.
            .firstNotNullOfOrNull { reference ->
                SourceAddress.resolve(page.baseUri(), reference)?.takeIf(::isMediaUrl)
            }?.let {
                return PlaybackSource(it, pageLocation)
            }

        return null
    }

    internal fun extractMissAvHls(html: String): String? {
        DIRECT_HLS.find(cleanHlsUrl(html))?.value?.takeIf(::isValidHlsUrl)?.let { return it }
        ENCODED_HLS.find(html)?.value?.let { encoded ->
            runCatching { URLDecoder.decode(encoded, StandardCharsets.UTF_8.name()) }
                .getOrDefault(encoded)
                .let(::cleanHlsUrl)
                .takeIf(::isValidHlsUrl)
                ?.let { return it }
        }

        val unpacked = unpackPackedScripts(html)
        if (unpacked.isNotEmpty()) {
            DIRECT_HLS.findAll(cleanHlsUrl(unpacked))
                .map { it.value }
                .firstOrNull(::isValidHlsUrl)
                ?.let { return it }
        }

        val packed = PACKED_HLS.find(html)?.groupValues?.getOrNull(1) ?: return null
        val parts = packed.split('|').asReversed()
        for (index in 0..parts.size - 8) {
            if (parts[index] !in setOf("http", "https")) continue
            for (hostParts in 2..4) {
                val uuidStart = index + hostParts + 1
                if (uuidStart + 4 >= parts.size) break
                val hostSegments = (1..hostParts).map { parts[index + it] }
                if (hostSegments.any { it.isBlank() }) continue
                val uuidSegments = parts.subList(uuidStart, uuidStart + 5)
                if (uuidSegments.any { it.length < 4 }) continue
                val candidate = "${parts[index]}://${hostSegments.joinToString(".")}/${uuidSegments.joinToString("-")}/playlist.m3u8"
                if (isValidHlsUrl(candidate)) return candidate
            }
        }
        return null
    }

    internal fun normalizeMediaStreamUrl(rawUrl: String): String {
        val schemeIdx = rawUrl.indexOf("://")
        if (schemeIdx <= 0) return rawUrl
        val prefix = rawUrl.substring(0, schemeIdx + 3)
        val rest = rawUrl.substring(schemeIdx + 3)
        val queryIdx = rest.indexOfAny(charArrayOf('?', '#'))
        val authorityAndPath = if (queryIdx >= 0) rest.substring(0, queryIdx) else rest
        val suffix = if (queryIdx >= 0) rest.substring(queryIdx) else ""
        val collapsed = authorityAndPath.replace(Regex("/{2,}"), "/")
        return prefix + collapsed + suffix
    }

    private fun unpackPackedScripts(html: String): String {
        val matches = PACKED_EVAL.findAll(html)
        val sb = StringBuilder()
        for (match in matches) {
            val radix = match.groupValues.getOrNull(2)?.toIntOrNull() ?: continue
            val tokenCount = match.groupValues.getOrNull(3)?.toIntOrNull() ?: continue
            if (radix !in 2..62 || tokenCount <= 0 || tokenCount > 2_000) continue
            val payload = unescapeJsLiteral(match.groupValues[1])
            val dict = unescapeJsLiteral(match.groupValues[4]).split('|')
            val tokenMap = HashMap<String, String>(dict.size)
            val limit = minOf(tokenCount, dict.size)
            for (idx in 0 until limit) {
                val value = dict[idx]
                if (value.isNotEmpty()) {
                    tokenMap[encodeRadix(idx, radix)] = value
                }
            }
            if (tokenMap.isEmpty()) continue
            val decoded = WORD_TOKEN.replace(payload) { wordMatch ->
                tokenMap[wordMatch.value] ?: wordMatch.value
            }
            sb.append(decoded).append('\n')
        }
        return sb.toString()
    }

    private fun encodeRadix(value: Int, radix: Int): String {
        if (radix <= 36) return value.toString(radix)
        val prefix = if (value < radix) "" else encodeRadix(value / radix, radix)
        val rem = value % radix
        val digit = if (rem > 35) (rem + 29).toChar() else Character.forDigit(rem, 36)
        return prefix + digit
    }

    private fun unescapeJsLiteral(value: String): String = value
        .replace("\\'", "'")
        .replace("\\\"", "\"")
        .replace("\\/", "/")
        .replace("\\\\", "\\")
        .replace("\\n", "\n")
        .replace("\\r", "\r")

    private fun cleanHlsUrl(value: String): String = value
        .replace("\\/", "/")
        .replace("\\u002F", "/", ignoreCase = true)
        .replace("\\u0026", "&", ignoreCase = true)
        .replace("&amp;", "&")

    private fun isValidHlsUrl(value: String): Boolean = runCatching {
        if (isAdOrPreviewUrl(value)) return@runCatching false
        val uri = URI(value)
        uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.path.lowercase().endsWith(".m3u8")
    }.getOrDefault(false)

    internal fun parseEpisodes(page: Document, fallbackBaseUrl: String = page.baseUri()): List<PlaybackEpisode> {
        val base = page.baseUri().ifBlank { fallbackBaseUrl }
        val dmEpisodes = page.select("a[data-episode-item][href]")
            .mapIndexedNotNull { idx, element ->
                val number = (element.attr("data-episode-index").toIntOrNull() ?: idx) + 1
                val address = SourceAddress.resolve(base, element.attr("href")) ?: return@mapIndexedNotNull null
                val rawLabel = element.selectFirst(".dm-episode-name, .dm-episode-modal-card__title")?.text()?.trim()
                    .orEmpty()
                PlaybackEpisode(number, rawLabel.ifBlank { "第 ${number} 话" }, address)
            }
            .distinctBy { it.number }
            .sortedBy { it.number }
        if (dmEpisodes.isNotEmpty()) return dmEpisodes

        return page.select(".hg-web-detail__ep-grid a[data-ep-id], .hg-web-play__ep[data-ep-id]")
            .asSequence()
            .mapNotNull { element ->
                val number = element.attr("data-ep-id").toIntOrNull() ?: return@mapNotNull null
                val address = SourceAddress.resolve(page.baseUri().ifBlank { fallbackBaseUrl }, element.attr("href"))
                    ?: return@mapNotNull null
                PlaybackEpisode(number, element.text().trim().ifBlank { "%02d".format(number) }, address)
            }
            .distinctBy { it.number }
            .sortedBy { it.number }
            .toList()
    }

    internal fun parseHuavodEpisodes(page: Document, fallbackBaseUrl: String = page.baseUri()): List<PlaybackEpisode> {
        val matches = page.select("a[href*=/vodplay/], a[data-url*=/vodplay/]")
        val seenNids = mutableSetOf<Int>()
        var primarySid: String? = null
        val result = mutableListOf<PlaybackEpisode>()
        var fallbackIndex = 1
        for (element in matches) {
            val href = element.attr("data-url").ifBlank { element.attr("href") }.trim()
            val address = SourceAddress.resolve(page.baseUri().ifBlank { fallbackBaseUrl }, href) ?: continue
            val parts = href.substringBefore(".html").split('-')
            val sid = parts.getOrNull(1) ?: "1"
            val nid = parts.getOrNull(2)?.toIntOrNull() ?: fallbackIndex
            if (primarySid == null) {
                primarySid = sid
            }
            if (sid == primarySid && seenNids.add(nid)) {
                val spanText = element.selectFirst("span")?.text()?.trim().orEmpty()
                val rawText = if (spanText.isNotBlank()) spanText else element.ownText().trim().ifBlank { element.text().trim() }
                val label = rawText.ifBlank { "第${nid}集" }
                result += PlaybackEpisode(nid, label, address)
                fallbackIndex++
            }
        }
        return result.sortedBy { it.number }
    }

    suspend fun resolveDetails(video: VideoItem): VideoDetailMetadata? = withContext(Dispatchers.IO) {
        val pageUrl = video.pageUrl
        detailMetadataCache.get(pageUrl)?.let { return@withContext it }
        val canonicalUrl = canonicalDetailUrl(pageUrl)
        if (canonicalUrl != null) {
            detailMetadataCache.get(canonicalUrl)?.let {
                detailMetadataCache.put(pageUrl, it)
                return@withContext it
            }
        }

        val resolved: VideoDetailMetadata? = runCatching {
            when {
                ContentSourceCatalog.isHuavod(pageUrl) -> {
                    val target = canonicalUrl ?: pageUrl
                    parseHuavodDetailMetadata(fetch(target))
                }
                ContentSourceCatalog.isHuangguo(pageUrl) -> {
                    val dramaId = Regex("""/(?:video|detail|play)/(\d+)""").find(pageUrl)?.groupValues?.getOrNull(1)
                    if (dramaId != null) {
                        val origin = runCatching {
                            val uri = URI(pageUrl)
                            if (uri.scheme != null && uri.host != null) "${uri.scheme}://${uri.host}" else HuangguoEdgeGateway.DEFAULT_ORIGIN
                        }.getOrDefault(HuangguoEdgeGateway.DEFAULT_ORIGIN)
                        HuangguoEdgeGateway.fetchDetails(origin, dramaId)
                    } else {
                        null
                    }
                }
                ContentSourceCatalog.is91Dongman(pageUrl) -> {
                    parse91DongmanDetailMetadata(fetch(pageUrl))
                }
                ContentSourceCatalog.isPipePipe(pageUrl) -> {
                    PipePipeBridge.getDetailMetadata(pageUrl)
                }
                else -> null
            }
        }.getOrNull()

        if (resolved != null && resolved.hasContent) {
            detailMetadataCache.put(pageUrl, resolved)
            if (canonicalUrl != null) detailMetadataCache.put(canonicalUrl, resolved)
        }
        resolved
    }

    internal fun parseHuavodPlayLines(
        page: Document,
        vodId: String,
        targetNid: Int,
        fallbackBaseUrl: String = page.baseUri(),
    ): List<String> {
        val matches = page.select("a[href*=/vodplay/], a[data-url*=/vodplay/]")
        val bySid = LinkedHashMap<String, MutableList<Pair<Int, String>>>()
        for (element in matches) {
            val href = element.attr("data-url").ifBlank { element.attr("href") }.trim()
            val address = SourceAddress.resolve(page.baseUri().ifBlank { fallbackBaseUrl }, href) ?: continue
            val parts = href.substringBefore(".html").split('-')
            val epVodId = parts.getOrNull(0)?.substringAfterLast('/')
            if (epVodId != vodId) continue
            val sid = parts.getOrNull(1) ?: "1"
            val nid = parts.getOrNull(2)?.toIntOrNull() ?: 1
            bySid.getOrPut(sid) { mutableListOf() }.add(nid to address)
        }
        val lines = mutableListOf<String>()
        for (entries in bySid.values) {
            val matched = entries.firstOrNull { it.first == targetNid }?.second ?: entries.firstOrNull()?.second
            if (matched != null && matched !in lines) {
                lines += matched
            }
        }
        return lines
    }

    internal fun invalidate(pageUrl: String) {
        val keys = buildSet {
            add(pageUrl)
            extractHuavodEpisodeParam(pageUrl)?.let { ep ->
                add("https://huavod.com/vodplay/$ep.html")
                val vodId = ep.substringBefore('-')
                if (vodId.isNotEmpty()) {
                    add("https://huavod.com/voddetail/$vodId.html")
                }
                huavodTokenCache.remove(ep)
            }
            canonicalDetailUrl(pageUrl)?.let(::add)
        }
        keys.forEach {
            huavodPlaybackCache.remove(it)
            playbackCache.remove(it)
        }
    }

    internal fun canonicalDetailUrl(pageUrl: String): String? {
        if (ContentSourceCatalog.isHuavod(pageUrl)) {
            val id = Regex("""/vod(?:play|detail)/(\d+)""").find(pageUrl)?.groupValues?.getOrNull(1)
            if (id != null) return "https://huavod.com/voddetail/$id.html"
        } else if (ContentSourceCatalog.isHuangguo(pageUrl)) {
            val id = Regex("""/(?:video|detail|play)/(\d+)""").find(pageUrl)?.groupValues?.getOrNull(1)
            if (id != null) return "https://huangguoai.com/video/$id/"
        }
        return null
    }

    internal fun parseHuavodDetailMetadata(page: Document): VideoDetailMetadata? {
        val directors = mutableListOf<String>()
        val actors = mutableListOf<String>()
        val tags = mutableListOf<String>()
        var year: String? = null
        var area: String? = null

        val infoRows = page.select(".detail-info li, .detail-info p, .detail-info div")
        for (row in infoRows) {
            val text = row.text().replace('\u00a0', ' ').trim()
            if (text.isEmpty() || text.length > 500) continue
            val colonIdx = text.indexOfAny(charArrayOf(':', '：'))
            if (colonIdx <= 0) continue
            val label = text.substring(0, colonIdx).trim()
            if (label.length > 10) continue
            val isDirector = label.contains("导演") || label.contains("监制")
            val isActor = label.contains("演员") || label.contains("主演") || label.contains("声优") || label.contains("嘉宾")
            if (!isDirector && !isActor) continue

            val linkNames = row.select("a").map { it.text().trim() }.filter(::isValidPersonName)
            val valueNames = if (linkNames.isNotEmpty()) {
                linkNames
            } else {
                splitPeopleTokens(text.substring(colonIdx + 1))
            }
            if (isDirector) {
                valueNames.forEach { if (it !in directors) directors += it }
            }
            if (isActor) {
                valueNames.forEach { if (it !in actors) actors += it }
            }
        }

        // Fallback via meta keywords ("片名,主演:林一 #卢昱晓 ... #导演:张博昱")
        if (directors.isEmpty() || actors.isEmpty()) {
            val keywords = page.selectFirst("meta[name=keywords]")?.attr("content").orEmpty()
            if (keywords.isNotBlank()) {
                var inActorSegment = false
                for (rawPart in keywords.split('#')) {
                    val part = rawPart.trim()
                    val actorMatch = Regex("""^(?:主演|演员)\s*[:：]\s*(.+)$""").find(part)
                    val directorMatch = Regex("""^导演\s*[:：]\s*(.+)$""").find(part)
                    val firstColonActor = Regex("""(?:主演|演员)\s*[:：]\s*(.+)$""").find(part)
                    when {
                        actorMatch != null || (firstColonActor != null && part.contains(',')) -> {
                            inActorSegment = true
                            val rawVal = (actorMatch ?: firstColonActor)!!.groupValues[1]
                            splitPeopleTokens(rawVal).forEach { if (it !in actors) actors += it }
                        }
                        directorMatch != null -> {
                            inActorSegment = false
                            splitPeopleTokens(directorMatch.groupValues[1]).forEach { if (it !in directors) directors += it }
                        }
                        inActorSegment -> {
                            val token = part.substringBefore(',').trim()
                            if (isValidPersonName(token) && token !in actors) actors += token
                        }
                    }
                }
            }
        }

        val areaSet = setOf(
            "大陆", "中国大陆", "中国香港", "中国台湾", "香港", "台湾", "美国", "日本", "韩国",
            "英国", "法国", "泰国", "印度", "德国", "俄罗斯", "意大利", "西班牙", "加拿大",
            "澳大利亚", "欧美", "日韩", "国产", "内地", "港台", "其他",
        )
        val remarksText = page.select(".slide-info-remarks, .detail-info .gen")
            .text()
            .replace('\u00a0', ' ')
            .trim()
        if (remarksText.isNotBlank()) {
            for (token in remarksText.split(Regex("""[\s/·|]+"""))) {
                val clean = token.trim()
                if (clean.isEmpty()) continue
                when {
                    clean.matches(Regex("""^(19\d{2}|20\d{2})$""")) -> {
                        if (year == null) year = clean
                    }
                    areaSet.contains(clean) -> {
                        if (area == null) area = clean
                    }
                    clean.uppercase(Locale.US) !in setOf("HD", "TC", "TS", "BD", "高清", "更新", "完结", "全集") -> {
                        if (clean.length <= 16 && clean !in tags) tags += clean
                    }
                }
            }
        }

        val rawSynopsis = page.selectFirst("#height_limit, .text.cor3, .vod_content")
            ?.text()
            ?.replace('\u00a0', ' ')
            ?.trim()
            .orEmpty()
        val synopsis = cleanSynopsisText(rawSynopsis)

        val meta = VideoDetailMetadata(
            actors = actors.take(24),
            directors = directors.take(8),
            year = year.orEmpty(),
            area = area.orEmpty(),
            tags = tags.take(10),
            synopsis = synopsis.orEmpty(),
        )
        return if (meta.hasContent) meta else null
    }

    internal fun parse91DongmanDetailMetadata(page: Document): VideoDetailMetadata? {
        val tags = page.select(".dm-tag")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(10)
        val rawDesc = page.selectFirst(".dm-detail__desc")?.text()?.trim()
            ?: page.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?: ""
        val synopsis = cleanSynopsisText(rawDesc).orEmpty()
        val meta = VideoDetailMetadata(
            actors = emptyList(),
            directors = emptyList(),
            tags = tags,
            synopsis = synopsis,
        )
        return if (meta.hasContent) meta else null
    }

    private fun splitPeopleTokens(raw: String): List<String> = raw
        .split(Regex("""[/,，、|;]"""))
        .map { it.trim() }
        .filter(::isValidPersonName)

    private fun isValidPersonName(token: String): Boolean {
        if (token.isBlank() || token.length > 32) return false
        return token !in setOf("未知", "暂无", "内详", "其它", "其他", "N/A", "-", "--")
    }

    internal fun cleanSynopsisText(raw: String): String? {
        var text = Parser.unescapeEntities(raw, false)
            .replace(Regex("""^(?:简介|剧情简介|内容简介)\s*[:：]?\s*"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        text = text
            .replace(Regex("""请记住本站[^。！\n]*[。！]?"""), "")
            .replace(Regex("""华视影院(?:官方网站|永久域名|备用域名)[^。！\n]*[。！]?"""), "")
            .replace(Regex("""https?://\S+"""), "")
            .replace(Regex("""&(?:[a-zA-Z]{1,10}|#\d{1,6}|#x[0-9a-fA-F]{1,6})?$"""), "")
            .trim()
        if (text.isBlank() || text in setOf("暂无", "暂无简介", "未知")) return null
        return text
    }

    internal suspend fun resolveXVideos(pageUrl: String, startedAtMs: Long): PlaybackSource = withContext(Dispatchers.IO) {
        val cleanUrl = pageUrl.replace("/THUMBNUM/", "/0/")
        val html = try {
            AuroraHttpClient.fetchText(
                url = cleanUrl,
                headers = mapOf(
                    "User-Agent" to VideoRepository.USER_AGENT,
                    "Referer" to "https://www.xvideos.com/",
                ),
                timeoutMs = 15_000L,
            ).body
        } catch (e: Exception) {
            throw IOException("無法加載 XVideos 播放頁: ${e.message}", e)
        }

        // 1. 優先 MP4 原畫直鏈（setVideoUrlHigh）
        val highMp4 = Regex("""html5player\.setVideoUrlHigh\('([^']+)'\)""").find(html)?.groupValues?.get(1)
        if (!highMp4.isNullOrBlank()) {
            return@withContext PlaybackSource(highMp4, referer = "https://www.xvideos.com/").rememberFor(pageUrl, startedAtMs)
        }

        // 2. 次選 MP4 標清直鏈（setVideoUrlLow）
        val lowMp4 = Regex("""html5player\.setVideoUrlLow\('([^']+)'\)""").find(html)?.groupValues?.get(1)
        if (!lowMp4.isNullOrBlank()) {
            return@withContext PlaybackSource(lowMp4, referer = "https://www.xvideos.com/").rememberFor(pageUrl, startedAtMs)
        }

        // 3. 兜底提取靜態 HTML 無腳本降級標籤
        val staticMp4 = Regex("""<div id="html5video_base"[^>]*>.*?<a\s+href="([^"]+\.mp4[^"]*)"""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)
        if (!staticMp4.isNullOrBlank()) {
            return@withContext PlaybackSource(staticMp4, referer = "https://www.xvideos.com/").rememberFor(pageUrl, startedAtMs)
        }

        // 4. 最後備用 HLS 流
        val hls = Regex("""html5player\.setVideoHLS\('([^']+)'\)""").find(html)?.groupValues?.get(1)
        if (!hls.isNullOrBlank()) {
            return@withContext PlaybackSource(hls, referer = "https://www.xvideos.com/").rememberFor(pageUrl, startedAtMs)
        }

        throw IOException("未找到 XVideos 播放流")
    }

    internal suspend fun resolvePornhub(pageUrl: String, startedAtMs: Long): PlaybackSource = withContext(Dispatchers.IO) {
        val html = try {
            AuroraHttpClient.fetchText(
                url = pageUrl,
                headers = mapOf(
                    "User-Agent" to VideoRepository.USER_AGENT,
                    "Referer" to "https://jp.pornhub.com/",
                    "Accept-Language" to "ja,en-US;q=0.8,en;q=0.6",
                    "Cookie" to "age_verified=1; has_access=1; accessAgeDisclaimerPH=1; platform=mobile; cookieConsent=3",
                ),
                timeoutMs = 15_000L,
            ).body
        } catch (e: Exception) {
            throw IOException("無法加載 Pornhub 播放頁: ${e.message}", e)
        }

        // 1. 提取 mediaDefinitions 中的高畫質 HLS 直鏈
        val mediaDefRegex = Regex(""""videoUrl"\s*:\s*"([^"]+)"""")
        val streamCandidates = mediaDefRegex.findAll(html)
            .map { it.groupValues[1].replace("\\/", "/") }
            .filter { it.contains(".m3u8") || it.contains(".mp4") }
            .toList()

        val hlsStream = streamCandidates.firstOrNull { it.contains("1080P") }
            ?: streamCandidates.firstOrNull { it.contains("720P") }
            ?: streamCandidates.firstOrNull { it.contains(".m3u8") }
            ?: streamCandidates.firstOrNull()

        if (hlsStream != null) {
            return@withContext PlaybackSource(hlsStream, referer = pageUrl).rememberFor(pageUrl, startedAtMs)
        }

        // 2. 備用：若頁面未直接內嵌 mediaDefinitions，嘗試回退 PipePipe
        if (PipePipeBridge.supports(pageUrl)) {
            runCatching { PipePipeBridge.resolve(pageUrl) }.getOrNull()?.let {
                return@withContext it.rememberFor(pageUrl, startedAtMs)
            }
        }

        throw IOException("未找到 Pornhub 播放流")
    }

    internal suspend fun resolveBeeg(pageUrl: String, startedAtMs: Long): PlaybackSource = withContext(Dispatchers.IO) {
        val fileId = Regex("""(?:beeg\.com/(?:-0?|video/)?|/|^)(\d+)""").find(pageUrl)?.groupValues?.get(1)
            ?: throw IOException("無法從鏈接中識別 Beeg 視頻 ID: $pageUrl")

        val endpoint = "https://store.externulls.com/video/play_url/$fileId"
        val playPath = try {
            AuroraHttpClient.fetchText(
                url = endpoint,
                headers = mapOf("User-Agent" to VideoRepository.USER_AGENT),
                timeoutMs = 15_000L,
            ).body.trim()
        } catch (e: Exception) {
            throw IOException("請求 Beeg 播放地址失敗: ${e.message}", e)
        }

        if (playPath.isBlank() || (playPath.startsWith("{") && playPath.contains("error"))) {
            throw IOException("Beeg 未返回有效的視頻流地址")
        }

        val masterUrl = "https://video.beeg.com/" + playPath.removePrefix("/")
        PlaybackSource(masterUrl, referer = "https://beeg.com/").rememberFor(pageUrl, startedAtMs)
    }

    internal fun extractHuavodEpisodeParam(pageUrl: String): String? {
        val vodPlayMatch = Regex("""/vodplay/(\d+-\d+-\d+)""").find(pageUrl)
        if (vodPlayMatch != null) return vodPlayMatch.groupValues[1]
        val vodDetailMatch = Regex("""/voddetail/(\d+)""").find(pageUrl)
        if (vodDetailMatch != null) return "${vodDetailMatch.groupValues[1]}-1-1"
        val path = runCatching { URI(pageUrl).path }.getOrNull() ?: pageUrl
        val parts = path.substringAfterLast('/').substringBefore(".html").split('-')
        return if (parts.size >= 3) "${parts[0]}-${parts[1]}-${parts[2]}" else null
    }

    internal suspend fun resolveHuavod(
        pageUrl: String,
        startedAtMs: Long,
        forceRefresh: Boolean = false,
        alternateLineIndex: Int = 0,
    ): PlaybackSource = withContext(Dispatchers.IO) {
        val baseEpisodeParam = extractHuavodEpisodeParam(pageUrl)
            ?: runCatching {
                val detailDoc = fetch(pageUrl)
                parseHuavodEpisodes(detailDoc, pageUrl).firstOrNull()?.pageUrl?.let { extractHuavodEpisodeParam(it) }
            }.getOrNull() ?: throw IOException("无法识别影片集数编号")

        val resolvedTargetUrl = if (alternateLineIndex > 0) {
            val parts = baseEpisodeParam.split('-')
            val vodId = parts.getOrNull(0).orEmpty()
            val nid = parts.getOrNull(2)?.toIntOrNull() ?: 1
            val lines = if (vodId.isNotEmpty()) {
                runCatching {
                    val detailUrl = "https://huavod.com/voddetail/$vodId.html"
                    parseHuavodPlayLines(fetch(detailUrl), vodId, nid, detailUrl)
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            lines.getOrNull(alternateLineIndex) ?: "https://huavod.com/vodplay/$baseEpisodeParam.html"
        } else {
            pageUrl
        }
        val episodeParam = extractHuavodEpisodeParam(resolvedTargetUrl) ?: baseEpisodeParam

        val canonicalPlayUrl = "https://huavod.com/vodplay/$episodeParam.html"
        if (!forceRefresh && alternateLineIndex == 0) {
            val cached = huavodPlaybackCache.get(pageUrl)
                ?: huavodPlaybackCache.get(canonicalPlayUrl)
                ?: playbackCache.get(pageUrl)
                ?: playbackCache.get(canonicalPlayUrl)
            if (cached != null) {
                Log.i(TAG, "huavod cache hit for $pageUrl in ${System.currentTimeMillis() - startedAtMs}ms")
                return@withContext cached
            }
        }

        // Single-flight deduplication: atomically coalesce concurrent resolution (e.g. prewarm + click)
        val inFlightKey = if (forceRefresh || alternateLineIndex > 0) "$episodeParam#r$alternateLineIndex" else episodeParam
        val existing = huavodInFlight[inFlightKey]
        if (!forceRefresh && existing != null && existing.isActive) {
            Log.i(TAG, "huavod joining in-flight resolution for $inFlightKey")
            return@withContext existing.await().rememberHuavod(pageUrl, canonicalPlayUrl, startedAtMs)
        }

        val created = huavodScope.async(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            executeHuavodResolution(resolvedTargetUrl, canonicalPlayUrl, episodeParam, startedAtMs)
        }
        val active = huavodInFlight.putIfAbsent(inFlightKey, created)
        val targetDeferred = if (!forceRefresh && active != null && active.isActive) {
            created.cancel()
            active
        } else {
            huavodInFlight[inFlightKey] = created
            created.start()
            created
        }
        try {
            targetDeferred.await().rememberHuavod(pageUrl, canonicalPlayUrl, startedAtMs)
        } finally {
            if (targetDeferred === created) {
                huavodInFlight.remove(inFlightKey, created)
            }
        }
    }

    private suspend fun executeHuavodResolution(
        pageUrl: String,
        canonicalPlayUrl: String,
        episodeParam: String,
        startedAtMs: Long,
    ): PlaybackSource {
        // Atomically check out any prewarmed token (`mt` is single-use and must not remain in cache while waiting).
        val cachedToken = huavodTokenCache.removeAndGet(episodeParam)
        val (token, adDurationMs, issuedAtMs, channelKey) = cachedToken ?: fetchHuavodNextEntry(episodeParam)

        // Direct fast path: if channelKey is not BunnyCDN, play immediately without waiting!
        if (!channelKey.isNullOrBlank() && !channelKey.contains("b-cdn.net") && (channelKey.endsWith(".m3u8") || channelKey.contains(".m3u8"))) {
            Log.i(TAG, "huavod direct channel_key fast path: $channelKey")
            return PlaybackSource(channelKey, "https://huavod.com/")
        }

        val resolveUrl = "https://huavod.com/Player/resolveUrl"
        var currentToken = token
        var currentAdDurationMs = adDurationMs
        var currentIssuedAtMs = issuedAtMs
        var lastResp = ""

        for (attempt in 1..2) {
            val remainingWaitMs = huavodRemainingWaitMs(currentAdDurationMs, currentIssuedAtMs)
            if (remainingWaitMs > 0L) {
                Log.i(TAG, "huavod waiting countdown: ${remainingWaitMs}ms (total ${currentAdDurationMs}ms, attempt=$attempt)")
                delay(remainingWaitMs)
            }

            val resolveResp = try {
                AuroraHttpClient.fetchText(
                    url = resolveUrl,
                    method = "POST",
                    bodyText = "token=${URLEncoder.encode(currentToken, StandardCharsets.UTF_8.name())}",
                    headers = mapOf(
                        "User-Agent" to VideoRepository.USER_AGENT,
                        "Referer" to "https://huavod.com/Player/ec?episode=$episodeParam",
                        "Origin" to "https://huavod.com",
                        "X-Requested-With" to "XMLHttpRequest",
                        "Content-Type" to "application/x-www-form-urlencoded",
                    ),
                    timeoutMs = 15_000L,
                ).body
            } finally {
                // `mt` is single-use on the server (fresh -> consumed); never keep a consumed token in cache.
                huavodTokenCache.remove(episodeParam)
            }
            lastResp = resolveResp

            val directUrl = Regex(""""url"\s*:\s*"([^"]+)"""").find(resolveResp)?.groupValues?.get(1)?.replace("\\/", "/")
            if (!directUrl.isNullOrBlank()) {
                return PlaybackSource(directUrl, "https://huavod.com/")
            }

            val isTooEarly = resolveResp.contains("too_early", ignoreCase = true) ||
                resolveResp.contains("too early", ignoreCase = true)
            if (attempt == 1 && isTooEarly) {
                Log.w(TAG, "huavod resolveUrl returned too_early; retrying once with fresh token")
                delay(750L)
                val refreshed = fetchHuavodNextEntry(episodeParam)
                if (!refreshed.channelKey.isNullOrBlank() &&
                    !refreshed.channelKey.contains("b-cdn.net") &&
                    refreshed.channelKey.contains(".m3u8")
                ) {
                    return PlaybackSource(refreshed.channelKey, "https://huavod.com/")
                }
                currentToken = refreshed.token
                currentAdDurationMs = refreshed.adDurationMs
                currentIssuedAtMs = refreshed.issuedAtMs
                continue
            }
            break
        }

        throw IOException("未能解析到播放直链${if (lastResp.contains("too_early", ignoreCase = true) || lastResp.contains("too early", ignoreCase = true)) "（服务端倒计时未结束）" else ""}")
    }

    private fun PlaybackSource.rememberHuavod(pageUrl: String, canonicalPlayUrl: String, startedAtMs: Long): PlaybackSource = also {
        val ttlOverride = if (it.url.contains("/link/penny-", ignoreCase = true)) HUAVOD_PENNY_CACHE_TTL_MS else null
        huavodPlaybackCache.put(pageUrl, it, ttlOverride)
        huavodPlaybackCache.put(canonicalPlayUrl, it, ttlOverride)
        playbackCache.put(pageUrl, it, ttlOverride)
        playbackCache.put(canonicalPlayUrl, it, ttlOverride)
        // 若为第 1 集，同时将对应的 voddetail URL 注入双级缓存
        val detailMatch = Regex("""/vodplay/(\d+)-1-1""").find(canonicalPlayUrl)
            ?: Regex("""/vodplay/(\d+)-1-1""").find(pageUrl)
        if (detailMatch != null) {
            val detailUrl = "https://huavod.com/voddetail/${detailMatch.groupValues[1]}.html"
            huavodPlaybackCache.put(detailUrl, it, ttlOverride)
            playbackCache.put(detailUrl, it, ttlOverride)
        }
        Log.i(TAG, "huavod resolved & cached for $pageUrl ($canonicalPlayUrl) in ${System.currentTimeMillis() - startedAtMs}ms")
    }

    private fun fetchHuavodNextEntry(episodeParam: String): HuavodTokenEntry {
        val nextUrl = "https://huavod.com/Player/next?episode=$episodeParam"
        val responseText = AuroraHttpClient.fetchText(
            url = nextUrl,
            headers = mapOf(
                "User-Agent" to VideoRepository.USER_AGENT,
                "Referer" to "https://huavod.com/Player/ec?episode=$episodeParam",
                "Accept" to "application/json",
            ),
            timeoutMs = 15_000L,
        ).body
        val mt = Regex(""""mt"\s*:\s*"([^"]+)"""").find(responseText)?.groupValues?.get(1)
            ?: throw IOException("未能获取播放令牌")
        val adMs = Regex(""""ad_duration_ms"\s*:\s*(\d+)""").find(responseText)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val ck = Regex(""""channel_key"\s*:\s*"([^"]+)"""").find(responseText)?.groupValues?.get(1)?.replace("\\/", "/")
        return HuavodTokenEntry(mt, adMs, System.currentTimeMillis(), ck)
    }

    fun prewarmHuavodTokens(pageUrls: List<String>, limit: Int = 12) {
        val episodes = pageUrls.asSequence()
            .filter { ContentSourceCatalog.isHuavod(it) }
            .mapNotNull(::extractHuavodEpisodeParam)
            .distinct()
            .take(limit)
            .toList()
        if (episodes.isEmpty()) return
        huavodTokenWarmJob?.cancel()
        huavodTokenWarmJob = huavodScope.launch {
            val permits = kotlinx.coroutines.sync.Semaphore(2)
            coroutineScope {
                episodes.mapIndexed { idx, ep ->
                    async {
                        if (idx > 0) delay(120L * idx.coerceAtMost(6))
                        if (huavodTokenCache.get(ep) != null) return@async
                        permits.withPermit {
                            if (huavodTokenCache.get(ep) != null) return@withPermit
                            runCatching {
                                val entry = fetchHuavodNextEntry(ep)
                                huavodTokenCache.put(ep, entry, HUAVOD_TOKEN_CACHE_TTL_MS)
                            }
                        }
                    }
                }.awaitAll()
            }
        }
    }

    fun prewarmHuavod(pageUrl: String) {
        val episodeParam = extractHuavodEpisodeParam(pageUrl) ?: return
        val canonicalPlayUrl = "https://huavod.com/vodplay/$episodeParam.html"
        if (huavodPlaybackCache.get(pageUrl) != null || huavodPlaybackCache.get(canonicalPlayUrl) != null) return
        if (huavodInFlight.containsKey(episodeParam)) return

        huavodScope.launch(Dispatchers.IO) {
            runCatching {
                resolveHuavod(pageUrl, System.currentTimeMillis())
            }.onSuccess { source ->
                Log.i(TAG, "huavod prewarm ready for $episodeParam -> ${source.url.take(50)}")
            }.onFailure { e ->
                Log.w(TAG, "huavod prewarm failed for $episodeParam: ${e.message}")
            }
        }
    }

    private suspend fun fetch(url: String): Document {
        val startedAtMs = System.currentTimeMillis()
        var fetched = false
        val headers = buildMap {
            put("User-Agent", VideoRepository.USER_AGENT)
            if (ContentSourceCatalog.is91(url)) {
                put("Cookie", "language=cn_CN; watch_times=1")
                put("Accept-Language", "zh-CN,zh;q=0.9")
            }
        }
        val document = pageCache.getAsync(url) {
            fetched = true
            withContext(Dispatchers.IO) {
                AuroraHttpClient.fetchDocument(
                    url = url,
                    sourceKey = SourceHealthRegistry.sourceKeyForUrl(url),
                    headers = headers,
                    timeoutMs = 15_000L,
                )
            }
        }
        Log.i(
            TAG,
            "timing page fetch ms=${System.currentTimeMillis() - startedAtMs} host=${runCatching { URI(url).host }.getOrNull()} fetched=$fetched",
        )
        return document
    }

    companion object {
        private const val TAG = "PlaybackResolver"
        internal const val CACHE_TTL_MS = 10 * 60 * 1000L
        internal const val CACHE_MAX_ENTRIES = 64
        internal const val PAGE_CACHE_TTL_MS = 60 * 1000L
        internal const val PAGE_CACHE_MAX_ENTRIES = 16
        // Media URLs can carry short-lived signatures; refresh them more eagerly than episode lists.
        private const val PLAYBACK_CACHE_TTL_MS = 2 * 60 * 1000L
        internal const val HUAVOD_PLAYBACK_CACHE_TTL_MS = 2 * 60 * 60 * 1000L // 2 hours for reusable fast-path channel URLs
        private const val HUAVOD_PENNY_CACHE_TTL_MS = 90 * 1000L // 90s for disposable/IP-bound /link/penny- URLs
        private const val HUAVOD_TOKEN_CACHE_TTL_MS = 150 * 1000L // 150s for pre-issued /Player/next mt tokens
        // Detail-page documents are shared by resolve() and resolveEpisodes() across resolver
        // instances, so one video open fetches the HTML at most once instead of twice.
        private val pageCache = PageFetchCache(PAGE_CACHE_TTL_MS, PAGE_CACHE_MAX_ENTRIES)
        private val playbackCache = CachedValue<PlaybackSource>(PLAYBACK_CACHE_TTL_MS, CACHE_MAX_ENTRIES)
        private val huavodPlaybackCache = CachedValue<PlaybackSource>(HUAVOD_PLAYBACK_CACHE_TTL_MS, CACHE_MAX_ENTRIES)
        private val episodeCache = CachedValue<List<PlaybackEpisode>>(CACHE_TTL_MS, CACHE_MAX_ENTRIES)
        private val detailMetadataCache = CachedValue<VideoDetailMetadata>(CACHE_TTL_MS, CACHE_MAX_ENTRIES)
        private val huavodTokenCache = CachedValue<HuavodTokenEntry>(HUAVOD_TOKEN_CACHE_TTL_MS, CACHE_MAX_ENTRIES)
        private val huavodInFlight = ConcurrentHashMap<String, Deferred<PlaybackSource>>()
        private val huavodScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        @Volatile
        private var huavodTokenWarmJob: kotlinx.coroutines.Job? = null

        internal fun huavodRemainingWaitMs(
            adDurationMs: Long,
            issuedAtMs: Long,
            nowMs: Long = System.currentTimeMillis(),
            safetyBufferMs: Long = 1_200L,
        ): Long {
            val elapsedMs = (nowMs - issuedAtMs).coerceAtLeast(0L)
            val targetWaitMs = (adDurationMs.coerceAtLeast(0L) + safetyBufferMs.coerceAtLeast(0L))
            return (targetWaitMs - elapsedMs).coerceAtLeast(0L)
        }

        internal fun cacheHuavodTokenForTest(episodeParam: String, entry: HuavodTokenEntry) {
            huavodTokenCache.put(episodeParam, entry, HUAVOD_TOKEN_CACHE_TTL_MS)
        }

        internal fun consumeHuavodTokenForTest(episodeParam: String): HuavodTokenEntry? =
            huavodTokenCache.removeAndGet(episodeParam)

        internal fun clearHuavodTokensForTest() {
            huavodTokenCache.clear()
        }
        private val ENCODED_SOURCE = Regex("""strencode2\(\s*["']([^"']+)["']\s*\)""")
        private val ESCAPE = Regex("%u([0-9a-fA-F]{4})|%([0-9a-fA-F]{2})")
        internal val JSON_STRING = Regex(""""([^"\\]+)"\s*:\s*"([^"\\]*+(?:\\.[^"\\]*+)*+)"""")
        private val JSON_EPISODES = Regex("""\"epPlaySrcs\"\s*:\s*\{(.*?)\}""", setOf(RegexOption.DOT_MATCHES_ALL))
        private val MEDIA_EXTENSIONS = setOf(".m3u8", ".mp4", ".m4v", ".webm", ".mov", ".mkv", ".ts")
        private val BLOCKED_AD_HOSTS = setOf(
            "tsyndicate.com", "exoclick.com", "realsrv.com", "magsrv.com",
            "trafficjunky.net", "trafficjunky.com", "juicyads.com", "popads.net",
            "doubleclick.net", "googlesyndication.com", "biomanos.org", "benchform.org",
            "myavlive.com", "chaturbate.com", "stripchat.com", "livejasmin.com",
            "bongacams.com", "adserver.com", "adsco.re",
        )
        private val DIRECT_HLS = Regex("""https?://[^\"'\s<>]+?\.m3u8[^\"'\s<>]*""", RegexOption.IGNORE_CASE)
        private val ENCODED_HLS = Regex("""https?%3A(?:%2F){2}[^\"'\s<>]+?\.m3u8[^\"'\s<>]*""", RegexOption.IGNORE_CASE)
        private val PACKED_HLS = Regex("""'m3u8(.*?)video""", RegexOption.DOT_MATCHES_ALL)
        private val PACKED_EVAL = Regex(
            """eval\(function\(p,a,c,k,e,d\)\{.*?\}\('((?:\\.|[^'])*)',\s*(\d+),\s*(\d+),\s*'((?:\\.|[^'])*)'\.split\(['"]\|['"]\)(?:,[^)]*)?\)\)""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        private val WORD_TOKEN = Regex("""\b([0-9A-Za-z]+)\b""")
        private fun unescape(value: String): String = ESCAPE.replace(value) {
            it.groupValues[1].ifBlank { it.groupValues[2] }.toInt(16).toChar().toString()
        }
        private fun decodeJson(value: String): String = value
            .replace(Regex("\\\\u([0-9a-fA-F]{4})")) { it.groupValues[1].toInt(16).toChar().toString() }
            .replace("\\&", "&")
            .replace("\\/", "/")
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
    }
}

/**
 * Tiny thread-safe TTL + LRU cache used for playback resolution results.
 * Failures are never stored by callers, so only successful values live here.
 */
internal class CachedValue<V>(
    private val ttlMs: Long,
    private val maxEntries: Int,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Entry<T>(val value: T, val expiresAtMs: Long)

    private val entries = LinkedHashMap<String, Entry<V>>(16, 0.75f, true)
    private val lock = Any()

    fun get(key: String): V? = synchronized(lock) {
        val entry = entries[key]
        when {
            entry == null -> null
            entry.expiresAtMs <= clock() -> {
                entries.remove(key)
                null
            }
            else -> entry.value
        }
    }

    fun put(key: String, value: V, ttlOverrideMs: Long? = null) = synchronized(lock) {
        entries[key] = Entry(value, clock() + (ttlOverrideMs ?: ttlMs))
        val iterator = entries.entries.iterator()
        while (entries.size > maxEntries && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
        }
    }

    fun remove(key: String) {
        synchronized(lock) { entries.remove(key) }
    }

    /** Atomically removes and returns [key] if present and non-expired (single-use checkout). */
    fun removeAndGet(key: String): V? = synchronized(lock) {
        val entry = entries.remove(key) ?: return@synchronized null
        if (entry.expiresAtMs <= clock()) null else entry.value
    }

    fun clear() = synchronized(lock) {
        entries.clear()
    }

    internal fun size(): Int = synchronized(lock) { entries.size }
}

/**
 * Short-lived, thread-safe cache for detail-page documents shared by
 * [PlaybackResolver.resolve] and [PlaybackResolver.resolveEpisodes].
 *
 * Concurrent misses for the same URL are coalesced into a single fetch (single-flight), and only
 * successful documents are cached; a failed load is always retried by the next caller. The class
 * has no Android dependencies and an injectable clock so it can be unit tested on the JVM.
 */
internal class PageFetchCache(
    private val ttlMs: Long,
    private val maxEntries: Int,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(val document: Document, val expiresAtMs: Long)

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private val inFlight = HashMap<String, FutureTask<Document>>()
    private val asyncInFlight = HashMap<String, CompletableDeferred<Document>>()

    /**
     * Coroutine single-flight fetch: suspends joining callers without blocking carrier threads.
     */
    suspend fun getAsync(url: String, load: suspend () -> Document): Document {
        var ownsLoad = false
        val deferred: CompletableDeferred<Document>
        synchronized(lock) {
            val entry = entries[url]
            if (entry != null) {
                if (entry.expiresAtMs > clock()) return entry.document
                entries.remove(url)
            }
            val pending = asyncInFlight[url]
            if (pending != null) {
                deferred = pending
            } else {
                val created = CompletableDeferred<Document>()
                asyncInFlight[url] = created
                deferred = created
                ownsLoad = true
            }
        }
        if (!ownsLoad) {
            return deferred.await()
        }
        return try {
            val document = load()
            store(url, document)
            deferred.complete(document)
            document
        } catch (failure: Throwable) {
            deferred.completeExceptionally(failure)
            throw failure
        } finally {
            synchronized(lock) {
                asyncInFlight.remove(url, deferred)
            }
        }
    }

    fun get(url: String, load: () -> Document): Document {
        var ownsLoad = false
        val task: FutureTask<Document>
        synchronized(lock) {
            val entry = entries[url]
            if (entry != null) {
                if (entry.expiresAtMs > clock()) return entry.document
                entries.remove(url)
            }
            val pending = inFlight[url]
            if (pending != null) {
                task = pending
            } else {
                val created = FutureTask(load)
                inFlight[url] = created
                task = created
                ownsLoad = true
            }
        }
        if (ownsLoad) task.run()
        return try {
            val document = task.get()
            if (ownsLoad) store(url, document)
            document
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("页面加载被中断", interrupted)
        } finally {
            if (ownsLoad) synchronized(lock) { inFlight.remove(url) }
        }
    }

    private fun store(url: String, document: Document) {
        synchronized(lock) {
            entries[url] = Entry(document, clock() + ttlMs)
            val iterator = entries.entries.iterator()
            while (entries.size > maxEntries && iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
    }

    /** True while a non-expired document is cached for [url]; never triggers a fetch. */
    internal fun isFresh(url: String): Boolean = synchronized(lock) {
        val entry = entries[url] ?: return@synchronized false
        if (entry.expiresAtMs > clock()) {
            true
        } else {
            entries.remove(url)
            false
        }
    }

    internal fun size(): Int = synchronized(lock) { entries.size }
}
