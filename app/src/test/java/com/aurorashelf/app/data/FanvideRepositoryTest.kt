package com.aurorashelf.app.data

import com.aurorashelf.app.model.ContentSourceCatalog
import com.aurorashelf.app.model.SourceCategory
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class FanvideRepositoryTest {
    @Test
    fun buildsExpectedFeedAndTagUrls() {
        assertEquals("https://fans-video.com/", FanvideRepository.feedUrl("popular", 1))
        assertEquals("https://fans-video.com/popular-2", FanvideRepository.feedUrl("popular", 2))
        assertEquals("https://fans-video.com/new", FanvideRepository.feedUrl("new", 1))
        assertEquals("https://fans-video.com/new-3", FanvideRepository.feedUrl("new", 3))
        assertEquals("https://fans-video.com/tag/t-f7f4f352", FanvideRepository.feedUrl("tag-big-tits", 1))
        assertEquals("https://fans-video.com/tag/t-efc8194a-2", FanvideRepository.feedUrl("tag-amateur", 2))
    }

    @Test
    fun parsesFeedCardsStrippingCreatorPrefixAndResolvingRelativePaths() {
        val html = """
            <div class="grid">
              <a class="card" href="../v/Retsu_dao-2100529102017212564"
                 data-k="烈 【本編完全顔出し】キスして手繋いでるだけで 素人 ハメ撮り"
                 data-pv="https://video.twimg.com/amplify_video/210/vid/640x360/p.mp4">
                <div class="th">
                  <img src="https://pbs.twimg.com/amplify_video_thumb/210/img/thumb.jpg" alt="烈">
                  <span class="vb"><svg viewBox="0 0 24 24"></svg>910万</span>
                </div>
                <div class="m"><span class="cn">烈</span></div>
              </a>
              <a class="card" href="v/pipipi_xo-2124128241749463201"
                 data-k="りお♡ りお様専用のドM男"
                 data-pv="https://video.twimg.com/amplify_video/212/vid/320x568/p2.mp4">
                <div class="th">
                  <img src="https://pbs.twimg.com/amplify_video_thumb/212/img/thumb2.jpg" alt="りお♡">
                  <span class="vb">206.4万</span>
                </div>
                <div class="m"><span class="cn">りお♡</span></div>
              </a>
            </div>
        """.trimIndent()

        val items = FanvideRepository.parseFeedHtml(html, "https://fans-video.com/tag/t-efc8194a")
        assertEquals(2, items.size)
        assertEquals("fanvide-Retsu_dao-2100529102017212564", items[0].id)
        assertEquals("烈", items[0].author)
        assertEquals("910万", items[0].views)
        assertEquals("https://fans-video.com/v/Retsu_dao-2100529102017212564", items[0].pageUrl)
        assertEquals("https://pbs.twimg.com/amplify_video_thumb/210/img/thumb.jpg", items[0].thumbnailUrl)
        assertFalse(items[0].title.startsWith("烈 "))
        assertTrue(items[0].title.contains("本編完全顔出し"))

        assertEquals("https://fans-video.com/v/pipipi_xo-2124128241749463201", items[1].pageUrl)
        assertEquals("りお様専用のドM男", items[1].title)
    }

    @Test
    fun filtersSearchHtmlAndExtractsDetailStream() {
        val searchHtml = """
            <div id="results">
              <a class="card" href="v/a-1" data-k="Alice 素人 NTR"><img src="https://pbs.twimg.com/1.jpg"><span class="vb">10万</span><span class="cn">Alice</span></a>
              <a class="card" href="v/b-2" data-k="Bob 巨乳"><img src="https://pbs.twimg.com/2.jpg"><span class="vb">20万</span><span class="cn">Bob</span></a>
            </div>
        """.trimIndent()
        val matched = FanvideRepository.parseSearchHtml(searchHtml, "ntr 素人", 1)
        assertEquals(listOf("fanvide-a-1"), matched.map { it.id })

        val mp4Detail = """
            <div class="player" data-src="https://video.twimg.com/amplify_video/1/vid/avc1/1920x1080/full.mp4?tag=29"></div>
        """.trimIndent()
        assertEquals(
            "https://video.twimg.com/amplify_video/1/vid/avc1/1920x1080/full.mp4?tag=29",
            FanvideRepository.extractStreamUrl(mp4Detail),
        )

        val hlsDetail = """
            <div class="player" data-src="https://video.twimg.com/amplify_video/1/pl/master.m3u8"></div>
        """.trimIndent()
        assertEquals(
            "https://video.twimg.com/amplify_video/1/pl/master.m3u8",
            FanvideRepository.extractStreamUrl(hlsDetail),
        )
    }

    @Test
    fun liveEndpointsLoadFeedPaginationSearchAndPlayWithoutRefererWhenOptedIn() = runBlocking {
        assumeTrue(System.getenv("RUN_LIVE_SOURCE_TESTS") == "1")

        val categories = ContentSourceCatalog.sourceCategories(ContentSourceCatalog.FANVIDE_BASE_URL)
        val popular = FanvideRepository.loadFeed(categories.first(), 1)
        val popularP2 = FanvideRepository.loadFeed(categories.first(), 2)
        val newer = FanvideRepository.loadFeed(SourceCategory("new", "最新", path = "/new"), 1)
        val searched = FanvideRepository.search("素人", 1)

        assertTrue(popular.size >= 24)
        assertTrue(popularP2.isNotEmpty())
        assertTrue(popular.map { it.id }.intersect(popularP2.map { it.id }.toSet()).isEmpty())
        assertTrue(newer.isNotEmpty())
        assertTrue(searched.isNotEmpty())

        val source = FanvideRepository.resolvePlayback(popular.first().pageUrl)
        assertEquals("", source.referer)
        assertTrue(source.url.startsWith("https://"))

        val conn = (URL(source.url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Range", "bytes=0-255")
            setRequestProperty("User-Agent", VideoRepository.USER_AGENT)
            connectTimeout = 15_000
            readTimeout = 15_000
        }
        try {
            val code = conn.responseCode
            assertTrue("Expected 2xx from video.twimg.com without Referer, got $code", code in 200..299)
        } finally {
            conn.disconnect()
        }
    }
}
