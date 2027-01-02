package com.aurorashelf.app.data

import com.aurorashelf.app.data.comic.ComicRepository
import com.aurorashelf.app.data.playback.ResilientOkHttpDataSource
import com.aurorashelf.app.model.ContentSourceCatalog
import com.aurorashelf.app.model.LiveCategory
import com.aurorashelf.app.model.SourceCategory
import com.aurorashelf.app.ui.CoverImageLoader
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class FullSystemSourceProbeTest {

    @Test
    fun probeAllVideoAndComicSourcesConcurrently() = runBlocking(Dispatchers.IO) {
        assumeTrue(System.getenv("RUN_LIVE_SOURCE_TESTS") == "1")

        println("=================================================================")
        println("       AURORA SYSTEM FULL AUDIT: VIDEO & COMIC SOURCES           ")
        println("=================================================================")

        val videoRepo = VideoRepository()
        val resolver = PlaybackResolver()
        val comicRepo = ComicRepository()

        // 1. Concurrently probe all video sources
        println("\n>>> [1/2] PROBING ALL ${ContentSourceCatalog.sources.size} VIDEO SOURCES CONCURRENTLY...")
        val videoResults = coroutineScope {
            ContentSourceCatalog.sources.map { source ->
                async(Dispatchers.IO) {
                    val startMs = System.currentTimeMillis()
                    val firstCat = ContentSourceCatalog.sourceCategories(source.baseUrl).firstOrNull() ?: SourceCategory.FALLBACK
                    try {
                        val feedStartMs = System.currentTimeMillis()
                        val items = withTimeoutOrNull(25000L) {
                            videoRepo.loadFeed(source.baseUrl, firstCat, 1)
                        } ?: return@async VideoProbeResult(
                            name = source.name,
                            baseUrl = source.baseUrl,
                            feedOk = false,
                            itemCount = 0,
                            coverOkCount = 0,
                            coverTestedCount = 0,
                            playbackOk = false,
                            feedMs = System.currentTimeMillis() - feedStartMs,
                            resolveMs = 0L,
                            mediaMs = 0L,
                            detail = "Feed Timeout (>25s)",
                            durationMs = System.currentTimeMillis() - startMs,
                        )
                        val feedMs = System.currentTimeMillis() - feedStartMs

                        var playbackOk = false
                        var playbackMsg = ""
                        var resolveMs = 0L
                        var mediaMs = 0L
                        val coverTargets = items.take(12)
                        val coverResults = coroutineScope {
                            coverTargets.map { item ->
                                async(Dispatchers.IO) {
                                    val url = item.thumbnailUrl?.takeIf { it.isNotBlank() } ?: return@async false
                                    val bytes = withTimeoutOrNull(15_000L) {
                                        CoverImageLoader.load(url, item.pageUrl, item.title)
                                    }
                                    bytes != null && bytes.isNotEmpty() && CoverImageLoader.looksLikeImage(bytes)
                                }
                            }.awaitAll()
                        }
                        val coverOkCount = coverResults.count { it }
                        val coverTestedCount = coverTargets.size
                        val playbackCandidates = items.take(3)
                        if (playbackCandidates.isNotEmpty()) {
                            for (candidate in playbackCandidates) {
                                try {
                                    val resStartMs = System.currentTimeMillis()
                                    val pb = withTimeoutOrNull(25000L) {
                                        resolver.resolve(candidate.pageUrl)
                                    }
                                    resolveMs = System.currentTimeMillis() - resStartMs
                                    if (pb != null && pb.url.isNotBlank()) {
                                        val mediaStartMs = System.currentTimeMillis()
                                        val mediaCheck = withTimeoutOrNull(20000L) {
                                            withContext(Dispatchers.IO) {
                                                verifyPlayableMediaAndFirstSegment(pb)
                                            }
                                        }
                                        mediaMs = System.currentTimeMillis() - mediaStartMs
                                        if (mediaCheck == null) {
                                            playbackMsg = "Media Probe Timeout (>20s) for ${pb.url.take(40)}"
                                        } else if (mediaCheck.isSuccess) {
                                            playbackOk = true
                                            playbackMsg = "${mediaCheck.getOrNull()} (${pb.url.take(36)}...)"
                                            break
                                        } else {
                                            playbackMsg = "Media Fail: ${mediaCheck.exceptionOrNull()?.message}"
                                        }
                                    } else {
                                        playbackMsg = "Playback Timeout / Empty URL"
                                    }
                                } catch (e: Exception) {
                                    playbackMsg = "${e::class.java.simpleName}: ${e.message}"
                                }
                            }
                        } else {
                            playbackMsg = "No items to resolve playback"
                        }

                        VideoProbeResult(
                            name = source.name,
                            baseUrl = source.baseUrl,
                            feedOk = items.isNotEmpty(),
                            itemCount = items.size,
                            coverOkCount = coverOkCount,
                            coverTestedCount = coverTestedCount,
                            playbackOk = playbackOk,
                            feedMs = feedMs,
                            resolveMs = resolveMs,
                            mediaMs = mediaMs,
                            detail = playbackMsg,
                            durationMs = System.currentTimeMillis() - startMs,
                        )
                    } catch (e: Exception) {
                        VideoProbeResult(
                            name = source.name,
                            baseUrl = source.baseUrl,
                            feedOk = false,
                            itemCount = 0,
                            coverOkCount = 0,
                            coverTestedCount = 0,
                            playbackOk = false,
                            feedMs = 0L,
                            resolveMs = 0L,
                            mediaMs = 0L,
                            detail = "Feed Error: ${e::class.java.simpleName}: ${e.message}",
                            durationMs = System.currentTimeMillis() - startMs,
                        )
                    }
                }
            }.awaitAll()
        }

        // 2. Concurrently probe all comic sources
        println("\n>>> [2/2] PROBING ALL ${comicRepo.availableSources.size} COMIC SOURCES CONCURRENTLY...")
        val comicResults = coroutineScope {
            comicRepo.availableSources.map { info ->
                async(Dispatchers.IO) {
                    val startMs = System.currentTimeMillis()
                    if (info.requiresAuthentication) {
                        return@async ComicProbeResult(
                            id = info.id,
                            name = info.name,
                            browseOk = true,
                            itemCount = 0,
                            chapterCount = 0,
                            pageCount = 0,
                            coverOk = true,
                            pageImageOk = true,
                            detail = "Requires Authentication (Picacg API Key / Login flow)",
                            durationMs = System.currentTimeMillis() - startMs,
                        )
                    }
                    val firstCat = info.categories.firstOrNull()?.id ?: ""
                    try {
                        val comics = withTimeoutOrNull(15000L) {
                            comicRepo.browse(info.id, firstCat, 1)
                        } ?: return@async ComicProbeResult(info.id, info.name, false, 0, 0, 0, false, false, "Browse Timeout (>15s)", System.currentTimeMillis() - startMs)

                        var chapterCount = 0
                        var pageCount = 0
                        var coverOk = false
                        var pageImageOk = false
                        var detailMsg = "OK"

                        val first = comics.firstOrNull()
                        if (first != null) {
                            val coverUrl = first.coverUrl?.takeIf { it.isNotBlank() }
                            if (coverUrl != null) {
                                val coverBytes = withTimeoutOrNull(15_000L) {
                                    CoverImageLoader.load(coverUrl, first.coverReferer.orEmpty(), first.title)
                                }
                                coverOk = coverBytes != null && coverBytes.isNotEmpty() && CoverImageLoader.looksLikeImage(coverBytes)
                            }
                            try {
                                val details = withTimeoutOrNull(15000L) {
                                    comicRepo.details(first)
                                }
                                if (details != null) {
                                    chapterCount = details.chapters.size
                                    val firstChapter = details.chapters.firstOrNull()
                                    if (firstChapter != null) {
                                        val pages = withTimeoutOrNull(15000L) {
                                            comicRepo.chapter(first, firstChapter.id)
                                        }
                                        if (pages != null) {
                                            pageCount = pages.size
                                            val firstPage = pages.firstOrNull()
                                            if (firstPage != null) {
                                                pageImageOk = withTimeoutOrNull(15_000L) {
                                                    verifyComicPageImage(firstPage, first.title)
                                                } ?: false
                                                if (!pageImageOk && detailMsg == "OK") {
                                                    detailMsg = "First chapter page image failed decode"
                                                }
                                            }
                                        } else {
                                            detailMsg = "Chapter pages timeout (>15s)"
                                        }
                                    }
                                } else {
                                    detailMsg = "Details timeout (>15s)"
                                }
                            } catch (e: Exception) {
                                detailMsg = "Details/Chapter: ${e::class.java.simpleName}: ${e.message}"
                            }
                            if (!coverOk && detailMsg == "OK") {
                                detailMsg = "Cover image failed decode"
                            }
                        } else {
                            detailMsg = "Empty comic list returned"
                        }

                        ComicProbeResult(
                            id = info.id,
                            name = info.name,
                            browseOk = comics.isNotEmpty(),
                            itemCount = comics.size,
                            chapterCount = chapterCount,
                            pageCount = pageCount,
                            coverOk = coverOk,
                            pageImageOk = pageImageOk,
                            detail = detailMsg,
                            durationMs = System.currentTimeMillis() - startMs,
                        )
                    } catch (e: Exception) {
                        ComicProbeResult(
                            id = info.id,
                            name = info.name,
                            browseOk = false,
                            itemCount = 0,
                            chapterCount = 0,
                            pageCount = 0,
                            coverOk = false,
                            pageImageOk = false,
                            detail = "Browse Error: ${e::class.java.simpleName}: ${e.message}",
                            durationMs = System.currentTimeMillis() - startMs,
                        )
                    }
                }
            }.awaitAll()
        }

        println("\n=================================================================")
        println("                      VIDEO SOURCES REPORT                       ")
        println("=================================================================")
        videoResults.forEachIndexed { i, res ->
            val coversHealthy = res.coverTestedCount > 0 && res.coverOkCount * 10 >= res.coverTestedCount * 9
            val status = when {
                !res.feedOk -> "[FAIL]"
                !coversHealthy -> "[COVER FAIL]"
                res.playbackOk -> "[PASS]"
                else -> "[FEED ONLY]"
            }
            println("%-3d %-12s %-12s Items: %-3d Covers: %2d/%-2d Playback: %-5s (feed=%dms res=%dms media=%dms total=%dms) | %s".format(
                i + 1, res.name, status, res.itemCount, res.coverOkCount, res.coverTestedCount,
                if (res.playbackOk) "OK" else "FAIL", res.feedMs, res.resolveMs, res.mediaMs, res.durationMs, res.detail,
            ))
        }
        val coverFailures = videoResults.filter { it.feedOk && (it.coverTestedCount == 0 || it.coverOkCount * 10 < it.coverTestedCount * 9) }
        val videoFailures = videoResults.filter { !it.feedOk || !it.playbackOk }
        assertTrue(
            "Sources with feed/playback failures: ${videoFailures.joinToString { "${it.name}(${it.detail})" }}",
            videoFailures.isEmpty(),
        )
        assertTrue(
            "Sources with <90% cover success: ${coverFailures.joinToString { "${it.name}(${it.coverOkCount}/${it.coverTestedCount})" }}",
            coverFailures.isEmpty(),
        )

        println("\n=================================================================")
        println("                      COMIC SOURCES REPORT                       ")
        println("=================================================================")
        comicResults.forEachIndexed { i, res ->
            val status = when {
                res.browseOk && res.pageCount > 0 && res.coverOk && res.pageImageOk -> "[PASS]"
                res.browseOk -> "[PARTIAL]"
                else -> "[FAIL]"
            }
            println("%-3d %-12s %-10s Comics: %-3d Chapters: %-3d Pages: %-3d Cover: %-4s PageImg: %-4s (%d ms) | %s".format(
                i + 1, res.name, status, res.itemCount, res.chapterCount, res.pageCount,
                if (res.coverOk) "OK" else "FAIL", if (res.pageImageOk) "OK" else "FAIL",
                res.durationMs, res.detail
            ))
        }
        val guestComicIds = comicRepo.availableSources.filterNot { it.requiresAuthentication }.map { it.id }.toSet()
        val comicFailures = comicResults.filter {
            it.id in guestComicIds && (!it.browseOk || it.pageCount <= 0 || !it.coverOk || !it.pageImageOk)
        }
        assertTrue(
            "Guest comic sources failed: ${comicFailures.joinToString { "${it.name}(${it.detail}, cover=${it.coverOk}, pageImg=${it.pageImageOk})" }}",
            comicFailures.isEmpty(),
        )
        println("=================================================================\n")
    }

    @Test
    fun probeMultiPageInfiniteLoadingAcrossAllVideoSources() = runBlocking(Dispatchers.IO) {
        assumeTrue(System.getenv("RUN_LIVE_SOURCE_TESTS") == "1")

        val videoRepo = VideoRepository()
        println("\n=================================================================")
        println("    AURORA MULTI-PAGE INFINITE LOADING AUDIT (PAGES 1 -> 3)      ")
        println("=================================================================")

        val results = coroutineScope {
            ContentSourceCatalog.sources.map { source ->
                async(Dispatchers.IO) {
                    val startMs = System.currentTimeMillis()
                    val firstCat = ContentSourceCatalog.sourceCategories(source.baseUrl).firstOrNull() ?: SourceCategory.FALLBACK
                    val seen = LinkedHashSet<String>()
                    val pageCounts = mutableListOf<Int>()
                    val cumulativeUnique = mutableListOf<Int>()
                    var errorNote = "OK"
                    for (page in 1..3) {
                        try {
                            val items = withTimeoutOrNull(20_000L) {
                                videoRepo.loadFeed(source.baseUrl, firstCat, page)
                            }
                            if (items == null) {
                                pageCounts += -1
                                cumulativeUnique += seen.size
                                errorNote = "P$page timeout"
                                break
                            }
                            pageCounts += items.size
                            items.forEach { seen += it.id }
                            cumulativeUnique += seen.size
                        } catch (e: Exception) {
                            pageCounts += -1
                            cumulativeUnique += seen.size
                            errorNote = "P$page ${e::class.java.simpleName}: ${e.message?.take(60)}"
                            break
                        }
                    }
                    MultiPageProbeResult(
                        name = source.name,
                        pageCounts = pageCounts,
                        cumulativeUnique = cumulativeUnique,
                        durationMs = System.currentTimeMillis() - startMs,
                        detail = errorNote,
                    )
                }
            }.awaitAll()
        }

        var passedMultiPage = 0
        results.forEachIndexed { idx, res ->
            val p1 = res.cumulativeUnique.getOrElse(0) { 0 }
            val p3 = res.cumulativeUnique.lastOrNull() ?: 0
            val grew = p1 > 0 && p3 > p1
            if (grew) passedMultiPage++
            val status = if (grew) "[GROW]" else if (p1 > 0) "[FLAT]" else "[FAIL]"
            println(
                "%-3d %-12s %-7s Pages=%-14s Unique=%-14s (%d ms) | %s".format(
                    idx + 1,
                    res.name,
                    status,
                    res.pageCounts.joinToString("/"),
                    res.cumulativeUnique.joinToString("->"),
                    res.durationMs,
                    res.detail,
                ),
            )
        }
        println("Multi-page growth: $passedMultiPage / ${results.size} sources")
        assertTrue(
            "Multi-page growth failed for ${results.size - passedMultiPage} source(s)",
            passedMultiPage == results.size,
        )
        println("=================================================================\n")
    }

    @Test
    fun probeLiveStreamRepositoriesWhenOptedIn() = runBlocking(Dispatchers.IO) {
        assumeTrue(System.getenv("RUN_LIVE_SOURCE_TESTS") == "1")
        val stripchatRepo = StripchatLiveRepository()
        val scPage = stripchatRepo.load(LiveCategory.WOMEN, 1)
        assertTrue("Stripchat returned 0 live streams", scPage.items.isNotEmpty())
        val resolver = LiveStreamResolver(verifyConstructedStream = true)
        var resolvedCount = 0
        for (item in scPage.items.take(4)) {
            if (resolver.resolve(item) is LiveStreamResolveResult.Success) {
                resolvedCount++
                break
            }
        }
        println("LIVE_AUDIT stripchat items=${scPage.items.size} verifiedHls=$resolvedCount")
        assertTrue("Stripchat failed to verify any live HLS stream", resolvedCount > 0)

        val hsRepo = HornyStudentsLiveRepository()
        val hsPage = hsRepo.load(LiveCategory.WOMEN, 1)
        println("LIVE_AUDIT hornystudents items=${hsPage.items.size}")
        assertTrue("HornyStudents returned 0 live streams", hsPage.items.isNotEmpty())
    }

    private fun verifyPlayableMediaAndFirstSegment(pb: PlaybackSource): Result<String> = runCatching {
        val isM3u8Url = pb.url.substringBefore('?').lowercase().endsWith(".m3u8") ||
            pb.url.lowercase().contains(".m3u8")
        val probe = ResilientOkHttpDataSource.executeMediaProbe(
            url = pb.url,
            referer = pb.referer,
            extraHeaders = pb.extraHeaders,
            userAgent = VideoRepository.USER_AGENT,
            rangeHeader = if (isM3u8Url) null else "bytes=0-4095",
        )
        require(probe.statusCode in 200..299) { "HTTP ${probe.statusCode} on ${probe.finalUrl}" }
        require(probe.prefixBytes.isNotEmpty()) { "Empty media body on ${probe.finalUrl}" }
        val mime = probe.contentType.lowercase()
        require(!mime.contains("text/html")) { "Got text/html instead of media on ${probe.finalUrl}" }

        val prefixStr = String(probe.prefixBytes, Charsets.UTF_8)
        if (isM3u8Url || mime.contains("mpegurl") || prefixStr.trimStart().startsWith("#EXTM3U")) {
            require(prefixStr.contains("#EXTM3U")) { "Invalid M3U8 manifest on ${probe.finalUrl}" }
            var currentBase = URI(probe.finalUrl)
            var playlistText = prefixStr
            for (depth in 0..2) {
                val nextUri = playlistText.lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    ?: break
                val resolved = currentBase.resolve(nextUri).toString()
                val isSubManifest = resolved.substringBefore('?').lowercase().endsWith(".m3u8") ||
                    resolved.substringBefore('?').lowercase().endsWith(".m3u")
                val segProbe = ResilientOkHttpDataSource.executeMediaProbe(
                    url = resolved,
                    referer = pb.referer,
                    extraHeaders = pb.extraHeaders,
                    userAgent = VideoRepository.USER_AGENT,
                    rangeHeader = if (isSubManifest) null else "bytes=0-2047",
                )
                require(segProbe.statusCode in 200..299) { "HLS child HTTP ${segProbe.statusCode} on $resolved" }
                require(segProbe.prefixBytes.isNotEmpty()) { "HLS child empty on $resolved" }
                if (!isSubManifest) {
                    return@runCatching "HLS OK (manifest+seg ${segProbe.statusCode}/${segProbe.prefixBytes.size}B)"
                }
                currentBase = URI(segProbe.finalUrl)
                playlistText = String(segProbe.prefixBytes, Charsets.UTF_8)
            }
            "HLS OK (manifest ${probe.statusCode})"
        } else {
            "MP4 OK (${probe.statusCode}/${probe.prefixBytes.size}B)"
        }
    }

    data class MultiPageProbeResult(
        val name: String,
        val pageCounts: List<Int>,
        val cumulativeUnique: List<Int>,
        val durationMs: Long,
        val detail: String,
    )

    data class VideoProbeResult(
        val name: String,
        val baseUrl: String,
        val feedOk: Boolean,
        val itemCount: Int,
        val coverOkCount: Int,
        val coverTestedCount: Int,
        val playbackOk: Boolean,
        val feedMs: Long,
        val resolveMs: Long,
        val mediaMs: Long,
        val detail: String,
        val durationMs: Long,
    )

    private suspend fun verifyComicPageImage(
        page: com.aurorashelf.app.model.ComicPage,
        title: String,
    ): Boolean = withContext(Dispatchers.IO) {
        val targetUrl = when {
            page.imageUrl.isNotBlank() -> page.imageUrl
            !page.resolutionUrl.isNullOrBlank() -> {
                val req = okhttp3.Request.Builder()
                    .url(page.resolutionUrl)
                    .header("User-Agent", VideoRepository.USER_AGENT)
                    .apply {
                        if (page.referer.isNotBlank()) header("Referer", page.referer)
                        page.headers.forEach { (k, v) -> header(k, v) }
                    }
                    .build()
                val html = com.aurorashelf.app.data.resilience.AuroraHttpClient.standardClient
                    .newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@withContext false
                        resp.body?.string().orEmpty()
                    }
                org.jsoup.Jsoup.parse(html, page.resolutionUrl)
                    .selectFirst("img#img[src]")?.absUrl("src")
                    .orEmpty()
            }
            else -> ""
        }
        if (targetUrl.isBlank()) return@withContext false

        val referer = page.referer.ifBlank { null }
        val viaLoader = runCatching {
            CoverImageLoader.load(targetUrl, referer.orEmpty(), title)
        }.getOrNull()
        if (viaLoader != null && viaLoader.isNotEmpty() && CoverImageLoader.looksLikeImage(viaLoader)) {
            return@withContext true
        }
        if (page.headers.isNotEmpty()) {
            val req = okhttp3.Request.Builder()
                .url(targetUrl)
                .header("User-Agent", VideoRepository.USER_AGENT)
                .apply {
                    if (!referer.isNullOrBlank()) header("Referer", referer)
                    page.headers.forEach { (k, v) -> header(k, v) }
                }
                .build()
            val directBytes = runCatching {
                com.aurorashelf.app.data.resilience.AuroraHttpClient.standardClient
                    .newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) null else resp.body?.bytes()
                    }
            }.getOrNull()
            if (directBytes != null && directBytes.isNotEmpty()) {
                val decrypted = runCatching {
                    CoverImageLoader.decryptPayloadIfNeeded(directBytes, targetUrl, referer)
                }.getOrDefault(directBytes)
                if (CoverImageLoader.looksLikeImage(decrypted) || CoverImageLoader.looksLikeImage(directBytes)) {
                    return@withContext true
                }
            }
        }
        false
    }

    data class ComicProbeResult(
        val id: String,
        val name: String,
        val browseOk: Boolean,
        val itemCount: Int,
        val chapterCount: Int,
        val pageCount: Int,
        val coverOk: Boolean,
        val pageImageOk: Boolean,
        val detail: String,
        val durationMs: Long,
    )
}
