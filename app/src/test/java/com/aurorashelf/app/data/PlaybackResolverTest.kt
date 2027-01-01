package com.aurorashelf.app.data

import androidx.media3.common.PlaybackException
import com.aurorashelf.app.data.playback.ResilientLoadErrorHandlingPolicy
import com.aurorashelf.app.data.playback.ResilientOkHttpDataSource
import com.aurorashelf.app.data.playback.StreamPreloadCache
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.junit.Assert.*
import org.junit.Test

class PlaybackResolverTest {
    @Test fun resolvesDirectSourceWithoutSelectingAdScript() {
        val page = Jsoup.parse("""<script>var ad='https://ads.example/a.mp4'</script><video><source src='/media/a.mp4'></video>""", "https://example.com/watch")
        assertEquals("https://example.com/media/a.mp4", PlaybackResolver().parse(page)?.url)
    }
    @Test fun decodesPublishedSourcePreservingSignedQueryCharacters() {
        val html = "<source src='https://cdn.example/a.mp4?token=a+b&amp;e=123' type='video/mp4'>"
        val encoded = html.map { "%%%02x".format(it.code) }.joinToString("")
        val page = Jsoup.parse("<video><script>document.write(strencode2(\"$encoded\"));</script></video>", "https://example.com/watch")
        assertEquals("https://cdn.example/a.mp4?token=a+b&e=123", PlaybackResolver().parse(page)?.url)
    }
    @Test fun missingOrUnsafeSourceIsNotReplacedWithSampleMedia() {
        listOf("<video></video>", "<video src='javascript:alert(1)'></video>", "<script>strencode2('nothing')</script>").forEach {
            assertNull(PlaybackResolver().parse(Jsoup.parse(it, "https://example.com/watch")))
        }
    }

    @Test fun resolvesHuangguoDataPlaySource() {
        val page = Jsoup.parse(
            "<div id='cyberPlayer' data-play-src='https://cdn.example/episode.m3u8?token=abc'></div>",
            "https://huangguoai.com/video/323/",
        )
        assertEquals("https://cdn.example/episode.m3u8?token=abc", PlaybackResolver().parse(page)?.url)
    }

    @Test fun resolvesHuangguoInitialJsonSource() {
        val page = Jsoup.parse(
            "<script id='videoInitialData' type='application/json'>{\"videoSrc\":\"https://cdn.example/episode.m3u8?x=1\",\"epPlaySrcs\":{\"1\":\"https://cdn.example/episode.m3u8?x=1\"}}</script>",
            "https://huangguoai.com/video/323/",
        )
        assertEquals("https://cdn.example/episode.m3u8?x=1", PlaybackResolver().parse(page)?.url)
    }

    @Test fun ignoresJsonLdLogoAndFindsMediaContentUrl() {
        val page = Jsoup.parse(
            """<script type='application/ld+json'>{"contentUrl":"https://huangguoai.com/static/web/images/logo-huangguo.png"}</script>
               <script type='application/ld+json'>{"contentUrl":"https://cdn.example/episode.m3u8?token=abc"}</script>""",
            "https://huangguoai.com/video/323/",
        )
        assertEquals("https://cdn.example/episode.m3u8?token=abc", PlaybackResolver().parse(page)?.url)
    }

    @Test fun parsesHuangguoEpisodeLinksFromDetailPage() {
        val page = Jsoup.parse(
            """
            <div class="hg-web-detail__ep-grid">
              <a class="is-active" href="/video/117/" data-ep-id="1">01</a>
              <a href="/video/117/ep-2/" data-ep-id="2">02</a>
              <a href="/video/117/ep-3/" data-ep-id="3">03</a>
            </div>
            """.trimIndent(),
            "https://huangguoai.com/detail/117/",
        )

        val episodes = PlaybackResolver().parseEpisodes(page, "https://huangguoai.com/detail/117/")

        assertEquals(listOf(1, 2, 3), episodes.map { it.number })
        assertEquals("https://huangguoai.com/video/117/ep-2/", episodes[1].pageUrl)
    }

    @Test fun parsesHuavodEpisodeLinksFromDetailPage() {
        val page = Jsoup.parse(
            """
            <div class="anthology-list-play">
              <a href="/vodplay/196089-1-1.html">20260404(第1期上)</a>
              <a href="/vodplay/196089-1-2.html">20260405(第1期下)</a>
              <a href="/vodplay/196089-1-3.html">20260406(第1期加更)</a>
            </div>
            """.trimIndent(),
            "https://huavod.com/voddetail/196089.html",
        )

        val episodes = PlaybackResolver().parseHuavodEpisodes(page, "https://huavod.com/voddetail/196089.html")

        assertEquals(listOf(1, 2, 3), episodes.map { it.number })
        assertEquals("20260404(第1期上)", episodes[0].label)
        assertEquals("https://huavod.com/vodplay/196089-1-2.html", episodes[1].pageUrl)
    }

    @Test fun parsesHuavodEpisodeLinksFromPlayPageWithDataUrl() {
        val page = Jsoup.parse(
            """
            <ul class="anthology-list-play">
              <li class="anthology-item"><a class="episode-link" href="javascript:void(0)" data-url="/vodplay/132170-1-1.html"><span>第1集</span><em class="play-on"><i></i><i></i></em></a></li>
              <li class="anthology-item"><a class="episode-link" href="javascript:void(0)" data-url="/vodplay/132170-1-2.html"><span>第2集</span><em class="play-on"><i></i><i></i></em></a></li>
              <li class="anthology-item"><a class="episode-link" href="javascript:void(0)" data-url="/vodplay/132170-1-3.html"><span>第3集</span><em class="play-on"><i></i><i></i></em></a></li>
            </ul>
            <ul class="anthology-list-play">
              <li class="anthology-item"><a class="episode-link" href="javascript:void(0)" data-url="/vodplay/132170-2-1.html"><span>第1集</span></a></li>
            </ul>
            """.trimIndent(),
            "https://huavod.com/vodplay/132170-1-1.html",
        )

        val episodes = PlaybackResolver().parseHuavodEpisodes(page, "https://huavod.com/vodplay/132170-1-1.html")

        assertEquals(listOf(1, 2, 3), episodes.map { it.number })
        assertEquals("第1集", episodes[0].label)
        assertEquals("https://huavod.com/vodplay/132170-1-1.html", episodes[0].pageUrl)
        assertEquals("第3集", episodes[2].label)
        assertEquals("https://huavod.com/vodplay/132170-1-3.html", episodes[2].pageUrl)
    }

    @Test fun extractsHuavodEpisodeParamDirectlyWithoutNetworkFetch() {
        val resolver = PlaybackResolver()
        // Detail page maps to first episode 1-1
        assertEquals("204156-1-1", resolver.extractHuavodEpisodeParam("https://huavod.com/voddetail/204156.html"))
        assertEquals("204156-1-1", resolver.extractHuavodEpisodeParam("https://huavod.com/voddetail/204156/"))
        // Explicit play page preserves exact line and episode numbers
        assertEquals("204156-1-2", resolver.extractHuavodEpisodeParam("https://huavod.com/vodplay/204156-1-2.html"))
        assertEquals("35642-2-10", resolver.extractHuavodEpisodeParam("https://huavod.com/vodplay/35642-2-10.html"))
        // Fallback for path split
        assertEquals("100-1-1", resolver.extractHuavodEpisodeParam("/vodplay/100-1-1.html"))
    }

    @Test fun resolvesMissAvEscapedHlsMetadata() {
        val page = Jsoup.parse(
            "<script>const source='https:\\/\\/media.example\\/abc\\/playlist.m3u8?token=123';</script>",
            "https://missav.ws/ja/abc-123",
        )

        assertEquals(
            "https://media.example/abc/playlist.m3u8?token=123",
            PlaybackResolver().parse(page)?.url,
        )
    }

    @Test fun rejectsMissAvImageUrlsAsPlaybackSources() {
        val page = Jsoup.parse(
            "<script>const cover='https://media.example/abc/cover.jpg';</script>",
            "https://missav.ws/ja/abc-123",
        )
        assertNull(PlaybackResolver().parse(page))
    }

    @Test fun cachedValueExpiresAfterTtlUsingInjectedClock() {
        var now = 1_000L
        val cache = CachedValue<String>(ttlMs = 10_000L, maxEntries = 8, clock = { now })
        cache.put("key", "value")

        assertEquals("value", cache.get("key"))
        now += 9_999L
        assertEquals("value", cache.get("key"))
        now += 2L
        assertNull("expired entry must be dropped", cache.get("key"))
        assertEquals(0, cache.size())
    }

    @Test fun cachedValueEvictsLeastRecentlyUsedEntries() {
        val cache = CachedValue<String>(ttlMs = 60_000L, maxEntries = 2, clock = { 0L })
        cache.put("a", "1")
        cache.put("b", "2")
        assertEquals("1", cache.get("a")) // touch A so B is least recently used
        cache.put("c", "3")

        assertNull(cache.get("b"))
        assertEquals("1", cache.get("a"))
        assertEquals("3", cache.get("c"))
        assertEquals(2, cache.size())
    }

    @Test fun cachedValueUsesPlaybackCacheParameters() {
        val cache = CachedValue<List<PlaybackEpisode>>(
            ttlMs = PlaybackResolver.CACHE_TTL_MS,
            maxEntries = PlaybackResolver.CACHE_MAX_ENTRIES,
            clock = { 0L },
        )
        val episodes = listOf(PlaybackEpisode(1, "01", "https://example.com/video/1"))
        cache.put("page", episodes)

        assertEquals(episodes, cache.get("page"))
        assertNull(cache.get("other"))
        assertEquals(PlaybackResolver.CACHE_TTL_MS, 10 * 60 * 1000L)
    }

    @Test fun pageFetchCacheReusesDocumentWithinTtlAndExpiresAfterward() {
        var now = 1_000L
        var loads = 0
        val cache = PageFetchCache(ttlMs = 60_000L, maxEntries = 4, clock = { now })
        val load: () -> Document = {
            loads += 1
            Jsoup.parse("<p>load-$loads</p>", "https://example.com/page")
        }

        val first = cache.get("https://example.com/page") { load() }
        val second = cache.get("https://example.com/page") { load() }
        assertSame("same URL within TTL must share the document", first, second)
        assertEquals(1, loads)

        now += 59_999L
        assertSame(first, cache.get("https://example.com/page") { load() })
        assertEquals(1, loads)

        now += 2L
        assertNotSame(first, cache.get("https://example.com/page") { load() })
        assertEquals(2, loads)
        assertEquals(1, cache.size())
    }

    @Test fun pageFetchCacheDoesNotCacheFailures() {
        val cache = PageFetchCache(ttlMs = 60_000L, maxEntries = 4, clock = { 0L })
        var loads = 0
        val failure = IOException("network down")

        val thrown = assertThrows(IOException::class.java) {
            cache.get("https://example.com/page") {
                loads += 1
                throw failure
            }
        }
        assertSame("cached load must surface the original failure", failure, thrown)
        assertEquals(1, loads)
        assertEquals("failed loads must not be cached", 0, cache.size())

        val recovered = cache.get("https://example.com/page") {
            loads += 1
            Jsoup.parse("<p>ok</p>")
        }
        assertEquals("next caller must retry instead of reusing a failure", 2, loads)
        assertEquals(1, cache.size())
        assertEquals("ok", recovered.select("p").text())
    }

    @Test fun pageFetchCacheCoalescesConcurrentLoadsForSameUrl() {
        val cache = PageFetchCache(ttlMs = 60_000L, maxEntries = 4, clock = { 0L })
        val loadStarted = CountDownLatch(1)
        val releaseLoad = CountDownLatch(1)
        val loadCount = AtomicInteger(0)
        val documents = Collections.synchronizedList(mutableListOf<Document>())

        val workers = (1..2).map {
            Thread {
                documents += cache.get("https://example.com/slow") {
                    loadCount.incrementAndGet()
                    loadStarted.countDown()
                    releaseLoad.await(5, TimeUnit.SECONDS)
                    Jsoup.parse("<p>shared</p>")
                }
            }
        }
        workers.forEach { it.start() }
        assertTrue("loader must start", loadStarted.await(5, TimeUnit.SECONDS))
        // Let the second caller join the in-flight fetch before it completes.
        Thread.sleep(100L)
        releaseLoad.countDown()
        workers.forEach { it.join(5_000L) }

        assertEquals("only one fetch may run for a concurrent miss", 1, loadCount.get())
        assertEquals(2, documents.size)
        assertSame("both callers must receive the same document", documents[0], documents[1])
    }

    @Test fun pageFetchCacheEvictsLeastRecentlyUsedEntries() {
        val cache = PageFetchCache(ttlMs = 60_000L, maxEntries = 2, clock = { 0L })
        var loads = 0
        fun load(key: String): Document {
            loads += 1
            return Jsoup.parse("<p>$key</p>")
        }

        cache.get("a") { load("a") }
        cache.get("b") { load("b") }
        cache.get("a") { load("a") } // touch A so B becomes least recently used
        cache.get("c") { load("c") }
        assertEquals(2, cache.size())

        cache.get("b") { load("b") } // B was evicted and must be reloaded (evicts A)
        cache.get("a") { load("a") } // A was evicted by B's insert and must be reloaded
        cache.get("c") { load("c") } // C was evicted by A's insert and must be reloaded
        assertEquals(6, loads)
    }

    @Test fun pageFetchCacheReportsOnlyFreshEntries() {
        var now = 1_000L
        var loads = 0
        val cache = PageFetchCache(ttlMs = 60_000L, maxEntries = 4, clock = { now })

        assertFalse("nothing cached yet", cache.isFresh("https://example.com/page"))
        cache.get("https://example.com/page") { loads += 1; Jsoup.parse("<p>1</p>") }
        assertTrue("cached document is fresh inside the TTL", cache.isFresh("https://example.com/page"))
        assertEquals(1, loads)
        assertFalse(cache.isFresh("https://example.com/other"))

        now += 60_000L
        assertFalse("expired document is not fresh", cache.isFresh("https://example.com/page"))
        assertEquals(1, loads)
    }

    @Test fun pageFetchCacheUsesSharedPageCacheParameters() {
        assertEquals(60_000L, PlaybackResolver.PAGE_CACHE_TTL_MS)
        assertEquals(16, PlaybackResolver.PAGE_CACHE_MAX_ENTRIES)

        var now = 0L
        val cache = PageFetchCache(
            ttlMs = PlaybackResolver.PAGE_CACHE_TTL_MS,
            maxEntries = PlaybackResolver.PAGE_CACHE_MAX_ENTRIES,
            clock = { now },
        )
        var loads = 0
        cache.get("page") { loads += 1; Jsoup.parse("<p>1</p>") }
        now += PlaybackResolver.PAGE_CACHE_TTL_MS - 1
        cache.get("page") { loads += 1; Jsoup.parse("<p>2</p>") }
        assertEquals(1, loads)
        now += 1
        cache.get("page") { loads += 1; Jsoup.parse("<p>3</p>") }
        assertEquals(2, loads)
    }

    @Test fun resolvesBeegEpisodeAsSingleEpisode() = kotlinx.coroutines.runBlocking {
        val episodes = PlaybackResolver().resolveEpisodes("https://beeg.com/-0714126256274840")
        assertEquals(1, episodes.size)
        assertEquals("正片", episodes.single().label)
        assertEquals("https://beeg.com/-0714126256274840", episodes.single().pageUrl)
    }

    @Test fun differentiateHuangguoFeedFavorsCategorySpecificItems() {
        val vCommon = com.aurorashelf.app.model.VideoItem("1", "通用热剧", "黄果短剧", "--:--", "热度 999", "https://h.com/1", null)
        val vManju = com.aurorashelf.app.model.VideoItem("2", "极品绝色AI漫剧", "黄果短剧", "--:--", "热度 800", "https://h.com/2", null)
        val vHuanlian = com.aurorashelf.app.model.VideoItem("3", "顶流明星AI换脸", "黄果短剧", "--:--", "热度 700", "https://h.com/3", null)

        val repo = VideoRepository()

        // 漫剧分类下，vManju 必须排在通用热剧前面
        val manjuFeed = repo.differentiateHuangguoFeed(listOf(vCommon, vManju), com.aurorashelf.app.model.FeedCategory.MONTHLY_HOT)
        assertEquals("2", manjuFeed.first().id)
        assertEquals("极品绝色AI漫剧", manjuFeed.first().title)

        // 换脸分类下，vHuanlian 必须排在前面
        val huanlianFeed = repo.differentiateHuangguoFeed(listOf(vCommon, vHuanlian), com.aurorashelf.app.model.FeedCategory.FAVORITES)
        assertEquals("3", huanlianFeed.first().id)
        assertEquals("顶流明星AI换脸", huanlianFeed.first().title)
    }

    @Test fun resolvesHuangguoEpisodesViaEdgeGatewayLiveOrMock() = kotlinx.coroutines.runBlocking {
        val resolver = PlaybackResolver()
        val episodes = resolver.resolveEpisodes("https://huangguoai.com/video/117/")
        assertTrue(episodes.isNotEmpty())
        assertEquals(1, episodes.first().number)
        assertEquals("https://huangguoai.com/video/117/", episodes.first().pageUrl)
    }

    @Test fun resolvesHuangguoStreamViaEdgeGatewayLiveOrMock() = kotlinx.coroutines.runBlocking {
        val resolver = PlaybackResolver()
        val source = resolver.resolve("https://huangguoai.com/video/117/")
        assertTrue(source.url.isNotBlank())
        assertTrue(source.url.contains(".m3u8"))
        assertEquals("https://huangguoai.com/", source.referer)
    }

    @Test fun huavodExtractEpisodeParamMapsDetailAndPlayBidirectionally() {
        val resolver = PlaybackResolver()
        assertEquals("204772-1-1", resolver.extractHuavodEpisodeParam("https://huavod.com/voddetail/204772.html"))
        assertEquals("204772-1-1", resolver.extractHuavodEpisodeParam("https://huavod.com/vodplay/204772-1-1.html"))
        assertEquals("204772-1-2", resolver.extractHuavodEpisodeParam("https://huavod.com/vodplay/204772-1-2.html"))
    }

    @Test fun xvideosPrioritizesHighQualityMp4Stream() = kotlinx.coroutines.runBlocking {
        val resolver = PlaybackResolver()
        val mockHtml = """
            <html>
            <script>
            html5player.setVideoUrlLow('https://mp4-gcore.xvideos-cdn.com/test/mp4_sd.mp4?secure=low');
            html5player.setVideoUrlHigh('https://mp4-gcore.xvideos-cdn.com/test/mp4_sd.mp4?secure=high');
            html5player.setVideoHLS('https://hls-gcore.xvideos-cdn.com/test/hls_low.m3u8');
            </script>
            </html>
        """.trimIndent()
        val highMp4 = Regex("""html5player\.setVideoUrlHigh\('([^']+)'\)""").find(mockHtml)?.groupValues?.get(1)
        assertEquals("https://mp4-gcore.xvideos-cdn.com/test/mp4_sd.mp4?secure=high", highMp4)
    }

    @Test fun missAvResolvesPackedMrstcdnAndRejectsPreviewAndAds() {
        val resolver = PlaybackResolver()
        val page = Jsoup.parse(
            """
            <video src="https://fourhoi.mrstcdn.store/ssis-001/preview.mp4"></video>
            <script>
            eval(function(p,a,c,k,e,d){e=function(c){return c};if(!''.replace(/^/,String)){while(c--){d[c]=k[c]||c}k=[function(e){return d[e]}];e=function(){return'\\w+'};c=1};while(c--){if(k[c]){p=p.replace(new RegExp('\\b'+e(c)+'\\b','g'),k[c])}}return p}('f=\'8://7.6/5-4-3-2-1/e.0\';',16,16,'m3u8|d20308920041|9c38|411c|45a1|0c73d32d|mrstcdn.store|surrit|https|video|720|source1280|480|source842|playlist|source'.split('|'),0,{}))
            </script>
            """.trimIndent(),
            "https://missav.media/cn/ssis-001",
        )
        assertEquals(
            "https://surrit.mrstcdn.store/0c73d32d-45a1-411c-9c38-d20308920041/playlist.m3u8",
            resolver.parse(page)?.url,
        )

        val previewOnlyPage = Jsoup.parse(
            """<video src="https://fourhoi.mrstcdn.store/ssis-001/preview.mp4"></video>""",
            "https://missav.media/cn/ssis-001",
        )
        assertNull(resolver.parse(previewOnlyPage))
    }

    @Test fun huavodParseDetailMetadataExtractsCastIntroYearAreaAndTags() {
        val resolver = PlaybackResolver()
        val doc = Jsoup.parse(
            """
            <html>
              <head>
                <meta name="keywords" content="折月亮,主演:林一 #卢昱晓 #李歌洋 #导演:张博昱" />
              </head>
              <body>
                <div class="slide-info-remarks"><span>2026</span>&nbsp;<span>大陆</span>&nbsp;剧情 爱情</div>
                <div class="detail-info">
                  <li>导演：<a href="/d/1">张博昱</a></li>
                  <li>演员：<a href="/a/1">林一</a> / <a href="/a/2">卢昱晓</a></li>
                </div>
                <div id="height_limit" class="text cor3">社恐少女与天才少年双向奔赴的浪漫故事。请记住本站永久域名 https://huavod.com。</div>
              </body>
            </html>
            """.trimIndent(),
            "https://huavod.com/voddetail/204741.html",
        )
        val meta = resolver.parseHuavodDetailMetadata(doc)
        assertNotNull(meta)
        assertEquals(listOf("张博昱"), meta!!.directors)
        assertEquals(listOf("林一", "卢昱晓"), meta.actors)
        assertEquals("2026", meta.year)
        assertEquals("大陆", meta.area)
        assertEquals(listOf("剧情", "爱情"), meta.tags)
        assertEquals("社恐少女与天才少年双向奔赴的浪漫故事。", meta.synopsis)
    }

    @Test fun huavodParseDetailMetadataHandlesSlashSpansAndMultipleActors() {
        val resolver = PlaybackResolver()
        val doc = Jsoup.parse(
            """
            <div class="detail-info">
              <div class="slide-info hide"><strong class="r6">导演 :</strong><a href="/d/1">杨龙</a></div>
              <div class="slide-info hide"><strong class="r6">演员 :</strong><a href="/a/1">田曦薇</a><span class="slash">/</span><a href="/a/2">闫桉</a><span class="slash">/</span><a href="/a/3">王一楠</a><span class="slash">/</span><a href="/a/4">林一</a></div>
            </div>
            """.trimIndent(),
            "https://huavod.com/voddetail/204173.html",
        )
        val meta = resolver.parseHuavodDetailMetadata(doc)
        assertNotNull(meta)
        assertEquals(listOf("杨龙"), meta!!.directors)
        assertEquals(listOf("田曦薇", "闫桉", "王一楠", "林一"), meta.actors)
    }

    @Test fun cleanSynopsisTextStripsDanglingEntitiesAndUnescapes() {
        val resolver = PlaybackResolver()
        assertEquals("急诊科：靠推演看穿生死绝症", resolver.cleanSynopsisText("急诊科：靠推演看穿生死绝症&"))
        assertEquals("内容测试", resolver.cleanSynopsisText("剧情简介：内容测试&hellip"))
        assertEquals("A & B", resolver.cleanSynopsisText("A &amp; B请记住本站永久域名 huavod.com。"))
    }

    @Test fun parseHuavodPlayLinesExtractsDistinctServerLinesForTargetEpisode() {
        val html = """
            <div>
              <a href="/vodplay/204173-1-1.html">第01集</a>
              <a href="/vodplay/204173-1-2.html">第02集</a>
              <a data-url="/vodplay/204173-2-1.html">第01集</a>
              <a data-url="/vodplay/204173-2-2.html">第02集</a>
              <a href="/vodplay/204173-3-1.html">第01集</a>
              <a href="/vodplay/999999-1-2.html">无关视频</a>
            </div>
        """.trimIndent()
        val doc = Jsoup.parse(html, "https://huavod.com/voddetail/204173.html")
        val lines = PlaybackResolver().parseHuavodPlayLines(doc, vodId = "204173", targetNid = 2)
        assertEquals(
            listOf(
                "https://huavod.com/vodplay/204173-1-2.html",
                "https://huavod.com/vodplay/204173-2-2.html",
                "https://huavod.com/vodplay/204173-3-1.html",
            ),
            lines,
        )
    }

    @Test fun resilientHttpRetryPolicyHandles428And2004ErrorsWithoutRetrying403Or404() {
        assertTrue(ResilientOkHttpDataSource.isInlineRetryableHttpStatus(428))
        assertTrue(ResilientOkHttpDataSource.isInlineRetryableHttpStatus(429))
        assertTrue(ResilientOkHttpDataSource.isInlineRetryableHttpStatus(408))
        assertTrue(ResilientOkHttpDataSource.isInlineRetryableHttpStatus(503))
        assertFalse(ResilientOkHttpDataSource.isInlineRetryableHttpStatus(403))
        assertFalse(ResilientOkHttpDataSource.isInlineRetryableHttpStatus(404))

        assertTrue(ResilientLoadErrorHandlingPolicy.isPolicyRetryableHttpStatus(428))
        assertTrue(ResilientLoadErrorHandlingPolicy.isPolicyRetryableHttpStatus(502))
        assertFalse(ResilientLoadErrorHandlingPolicy.isPolicyRetryableHttpStatus(403))
        assertFalse(ResilientLoadErrorHandlingPolicy.isPolicyRetryableHttpStatus(404))

        assertTrue(ResilientLoadErrorHandlingPolicy.isRecoverablePlayerErrorCode(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
        assertTrue(ResilientLoadErrorHandlingPolicy.isRecoverablePlayerErrorCode(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        assertTrue(ResilientLoadErrorHandlingPolicy.isRecoverablePlayerErrorCode(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
    }

    @Test fun cachedValueTtlOverrideExpiresShortLivedPennyTokenBeforeDefaultTtl() {
        var now = 1_000L
        val cache = CachedValue<String>(ttlMs = 100_000L, maxEntries = 8, clock = { now })
        cache.put("penny", "https://huavod.com/link/penny-1.m3u8", ttlOverrideMs = 5_000L)
        cache.put("fast", "https://bfikuncdn.com/stream.m3u8")

        now = 5_999L
        assertEquals("https://huavod.com/link/penny-1.m3u8", cache.get("penny"))
        assertEquals("https://bfikuncdn.com/stream.m3u8", cache.get("fast"))

        now = 6_000L
        assertNull(cache.get("penny"))
        assertEquals("https://bfikuncdn.com/stream.m3u8", cache.get("fast"))
    }

    @Test fun resilientHttpStripsNonTwitterRefererForTwimgAndBlankReferer() {
        val twimgHeaders = mutableMapOf(
            "Referer" to "https://fans-video.com/v/Retsu_dao-2100529102017212564",
            "User-Agent" to "Test",
        )
        ResilientOkHttpDataSource.sanitizeRefererHeader(twimgHeaders, "video.twimg.com")
        assertFalse(twimgHeaders.containsKey("Referer"))

        val allowedTwitterHeaders = mutableMapOf(
            "Referer" to "https://x.com/",
        )
        ResilientOkHttpDataSource.sanitizeRefererHeader(allowedTwitterHeaders, "video.twimg.com")
        assertEquals("https://x.com/", allowedTwitterHeaders["Referer"])

        val blankHeaders = mutableMapOf("Referer" to "   ")
        ResilientOkHttpDataSource.sanitizeRefererHeader(blankHeaders, "cdn.example.com")
        assertFalse(blankHeaders.containsKey("Referer"))

        assertNull(
            OfflineCacheManager.resolveEffectiveOfflineReferer(
                mediaUrl = "https://video.twimg.com/amplify_video/1/vid/test.mp4",
                pageUrl = "https://fans-video.com/v/demo-1",
                storedReferer = "",
            ),
        )
    }

    @Test fun missAvPackedScriptUnpacksCSurritEmptyDictSlot() {
        val resolver = PlaybackResolver()
        // Dictionary slot 12 ('c') is empty string so Dean Edwards leaves literal 'c' -> c-surrit.mrstcdn.store
        val page = Jsoup.parse(
            """
            <script>
            eval(function(p,a,c,k,e,d){e=function(c){return c};if(!''.replace(/^/,String)){while(c--){d[c]=k[c]||c}k=[function(e){return d[e]}];e=function(){return'\\w+'};c=1};while(c--){if(k[c]){p=p.replace(new RegExp('\\b'+e(c)+'\\b','g'),k[c])}}return p}('f=\'8://c-7.6/5-4-3-2-1/e.0\';',16,16,'m3u8|d20308920041|9c38|411c|45a1|0c73d32d|mrstcdn.store|surrit|https|video|720|source1280||source842|playlist|source'.split('|'),0,{}))
            </script>
            """.trimIndent(),
            "https://missav.media/cn/ssis-002",
        )
        assertEquals(
            "https://c-surrit.mrstcdn.store/0c73d32d-45a1-411c-9c38-d20308920041/playlist.m3u8",
            resolver.parse(page)?.url,
        )
    }

    @Test fun normalizeMediaStreamUrlCollapsesDoubleSlashesAfterHost() {
        val resolver = PlaybackResolver()
        assertEquals(
            "https://la.btc620.com/mp43/613655.mp4?st=abc&e=123",
            resolver.normalizeMediaStreamUrl("https://la.btc620.com//mp43/613655.mp4?st=abc&e=123"),
        )
    }

    @Test fun huavodTokenSingleUseConsumeAndRemainingWaitCalculation() {
        PlaybackResolver.clearHuavodTokensForTest()
        val ep = "777666-1-1"
        PlaybackResolver.cacheHuavodTokenForTest(
            ep,
            HuavodTokenEntry(
                token = "mt_once",
                adDurationMs = 8_000L,
                issuedAtMs = 10_000L,
                channelKey = null,
            ),
        )
        val first = PlaybackResolver.consumeHuavodTokenForTest(ep)
        assertNotNull(first)
        assertEquals("mt_once", first?.token)
        assertNull(PlaybackResolver.consumeHuavodTokenForTest(ep))

        assertEquals(
            4_200L,
            PlaybackResolver.huavodRemainingWaitMs(
                adDurationMs = 8_000L,
                issuedAtMs = 10_000L,
                nowMs = 15_000L,
            ),
        )
        assertEquals(
            0L,
            PlaybackResolver.huavodRemainingWaitMs(
                adDurationMs = 8_000L,
                issuedAtMs = 10_000L,
                nowMs = 20_000L,
            ),
        )
        PlaybackResolver.clearHuavodTokensForTest()
    }

    @Test fun streamPreloadCacheParsesVariantsInitAndByteRangeSafely() {
        assertTrue(StreamPreloadCache.isLikelyHlsUrl("https://cdn.example.com/v/master.m3u8?t=1"))
        assertFalse(StreamPreloadCache.isLikelyHlsUrl("https://cdn.example.com/v/video.mp4"))

        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1200000
            720p/index.m3u8
        """.trimIndent()
        assertEquals(
            "https://cdn.example.com/v/720p/index.m3u8",
            StreamPreloadCache.parseFirstVariantPlaylistUrl(master, "https://cdn.example.com/v/master.m3u8"),
        )

        val media = """
            #EXTM3U
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
            #EXTINF:4.0,
            seg0.ts
            #EXTINF:4.0,
            seg1.ts
            #EXTINF:4.0,
            seg2.ts
        """.trimIndent()
        val res = StreamPreloadCache.parseInitialHlsResources(media, "https://cdn.example.com/v/720p/index.m3u8", maxSegments = 2)
        assertEquals(
            listOf("https://cdn.example.com/v/720p/init.mp4", "https://cdn.example.com/v/720p/key.bin"),
            res.initAndKeyUrls,
        )
        assertEquals(
            listOf("https://cdn.example.com/v/720p/seg0.ts", "https://cdn.example.com/v/720p/seg1.ts"),
            res.segmentUrls,
        )

        val byteRangeMedia = """
            #EXTM3U
            #EXTINF:4.0,
            #EXT-X-BYTERANGE:1000@0
            full.mp4
        """.trimIndent()
        val byteRangeRes = StreamPreloadCache.parseInitialHlsResources(byteRangeMedia, "https://cdn.example.com/v/index.m3u8")
        assertTrue(byteRangeRes.segmentUrls.isEmpty())
    }

    @Test fun huangguoPlaybackPreservesCdnAuthHeadersAndRejectsWaf202() {
        val originalClient = HuangguoEdgeGateway.client
        try {
            val okJson = """
                {
                  "data": {
                    "cdn": {
                      "authKey": "x-cdn-auth",
                      "authValue": "abc123token",
                      "app": "150"
                    },
                    "streams": {
                      "main": "https://yd-lphu-hls.bustvg.cn/videos5/demo/demo.m3u8?auth_key=123-0-0-xyz"
                    }
                  }
                }
            """.trimIndent()
            HuangguoEdgeGateway.client = okhttp3.OkHttpClient.Builder()
                .addInterceptor { chain ->
                    okhttp3.Response.Builder()
                        .request(chain.request())
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(okJson.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()
            val ok = HuangguoEdgeGateway.fetchEpisodePlayback("https://huangguoai.com", "22158", 1)
            assertNotNull(ok)
            assertEquals("https://yd-lphu-hls.bustvg.cn/videos5/demo/demo.m3u8?auth_key=123-0-0-xyz", ok!!.url)
            assertEquals("abc123token", ok.extraHeaders["x-cdn-auth"])
            assertEquals("150", ok.extraHeaders["x-cdn-app"])

            // HTTP 202 AWS WAF challenge must be rejected instead of treated as 2xx success
            HuangguoEdgeGateway.client = okhttp3.OkHttpClient.Builder()
                .addInterceptor { chain ->
                    okhttp3.Response.Builder()
                        .request(chain.request())
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(202)
                        .message("Accepted")
                        .header("x-amzn-waf-action", "challenge")
                        .body("".toResponseBody("text/html".toMediaType()))
                        .build()
                }
                .build()
            assertNull(HuangguoEdgeGateway.fetchEpisodePlayback("https://huangguoai.com", "22158", 1))
            assertNull(HuangguoEdgeGateway.executeEdgeRequest("https://huangguoai.com", "GET", "/api/videos?page=1"))
        } finally {
            HuangguoEdgeGateway.client = originalClient
        }
    }
}
