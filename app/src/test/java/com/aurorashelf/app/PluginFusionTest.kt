package com.aurorashelf.app

import com.aurorashelf.app.core.InstalledPluginInfo
import com.aurorashelf.app.core.PluginSourceBridge
import com.aurorashelf.app.core.UnifiedSourceDomain
import com.aurorashelf.app.data.PluginVideoAdapter
import com.aurorashelf.app.data.comic.PluginComicSource
import com.aurorashelf.app.data.forum.PluginForumSource
import com.aurorashelf.app.model.ForumPost
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginFusionTest {
    private fun fakePlugin(
        key: String,
        type: String,
        category: String = "general",
        homepage: String = "https://example.com",
        domains: List<String> = listOf("example.com"),
        imageHeadersJson: String = "{}",
    ) = InstalledPluginInfo(
        key = key,
        name = key,
        version = "1.0.0",
        origin = "bundled",
        type = type,
        category = category,
        description = "",
        enabled = true,
        domains = domains,
        homepage = homepage,
        sha256 = "",
        hasSearch = true,
        hasFeed = true,
        hasDetail = true,
        hasVideos = type == "video",
        hasChapter = type == "comic",
        hasSubscriptionUpdates = false,
        imageHeadersJson = imageHeadersJson,
        linkPatterns = emptyList(),
        idPattern = "",
        confirmationRuleJson = null,
    )

    @Test
    fun pluginUrlRoundTripHandlesSpecialIds() {
        val encoded = PluginSourceBridge.encodePluginUrl(
            pluginKey = "koreanbj_vod",
            workId = "video/2026 clip #1",
            rawUrl = "https://koreanbj.club/video/1#old",
            homepage = "https://koreanbj.club",
        )
        assertTrue(encoded.startsWith("https://koreanbj.club/video/1#aurora_plugin=koreanbj_vod/"))
        val decoded = PluginSourceBridge.decodePluginUrl(encoded)
        assertEquals("koreanbj_vod" to "video/2026 clip #1", decoded)
        assertNull(PluginSourceBridge.decodePluginUrl("https://huangguoai.com/videos/1"))
    }

    @Test
    fun fortyPluginIndexPartitionsExactlyAcrossNativeModules() {
        val candidates = listOf(
            File("plugins/sources/index.json"),
            File("../plugins/sources/index.json"),
        )
        val indexFile = candidates.firstOrNull { it.exists() }
        assertNotNull("Expected plugins/sources/index.json to exist", indexFile)
        val arr = JSONObject(indexFile!!.readText()).getJSONArray("sources")
        val plugins = buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                add(fakePlugin(key = o.getString("key"), type = o.getString("type"), category = o.getString("category")))
            }
        }
        assertEquals(40, plugins.size)
        assertEquals(11, PluginSourceBridge.enabledVideoPlugins(plugins).size)
        assertEquals(11, PluginSourceBridge.enabledComicPlugins(plugins).size) // 12 total minus ehentai_org
        assertEquals(1, PluginSourceBridge.enabledLivePlugins(plugins).size)
        assertEquals(5, PluginSourceBridge.enabledForumPlugins(plugins).size)
        assertEquals(11, PluginSourceBridge.enabledExtensionPlugins(plugins).size)
        assertFalse(PluginSourceBridge.enabledComicPlugins(plugins).any { it.key == "ehentai_org" })
        assertTrue(PluginSourceBridge.enabledLivePlugins(plugins).any { it.key == "cam4_live" })
        assertTrue(PluginSourceBridge.enabledVideoPlugins(plugins).any { it.key == "koreanbj_vod" })
    }

    @Test
    fun imageHeadersMatchPixivSubdomain() {
        val plugins = listOf(
            fakePlugin(
                key = "pixiv_illust",
                type = "comic",
                category = "illustration",
                homepage = "https://www.pixiv.net",
                domains = listOf("www.pixiv.net", "pixiv.net", "i.pximg.net"),
                imageHeadersJson = """{"Referer":"https://www.pixiv.net/"}""",
            ),
        )
        val headers = PluginSourceBridge.imageHeadersForUrl("https://i.pximg.net/img-original/123.jpg", plugins)
        assertEquals("https://www.pixiv.net/", headers["Referer"])
        assertTrue(PluginSourceBridge.imageHeadersForUrl("https://unrelated.example.org/a.jpg", plugins).isEmpty())
    }

    @Test
    fun comicSingleChapterIdAndDualReturnShapesWork() {
        assertEquals("177013", PluginSourceBridge.resolveSingleChapterId("_", "177013"))
        assertEquals("177013", PluginSourceBridge.resolveSingleChapterId("1", "177013"))
        assertEquals("ch-uuid-42", PluginSourceBridge.resolveSingleChapterId("ch-uuid-42", "manga-1"))

        val wrapped = JSONObject().put(
            "pages",
            JSONArray().put(JSONObject().put("url", "https://i.nhentai.net/galleries/1/1.jpg").put("headers", JSONObject().put("Referer", "https://nhentai.net/"))),
        )
        val parsedWrapped = PluginComicSource.parsePages(wrapped, emptyMap(), "https://nhentai.net/")
        assertEquals(1, parsedWrapped.size)
        assertEquals("https://nhentai.net/", parsedWrapped[0].referer)

        val rawArray = JSONArray().put(JSONObject().put("url", "https://downloads.fanbox.cc/1.png"))
        val parsedArray = PluginComicSource.parsePages(rawArray, mapOf("Referer" to "https://www.fanbox.cc/"), "https://www.fanbox.cc/")
        assertEquals(1, parsedArray.size)
        assertEquals("https://www.fanbox.cc/", parsedArray[0].referer)
    }

    @Test
    fun videoAdapterPicksPreferredStreamAndForumExtractsBlocks() {
        val videoPlugin = fakePlugin("jable", "video", "jav", homepage = "https://jable.tv")
        val streams = JSONArray()
            .put(JSONObject().put("quality", 720).put("url", "https://cdn.example/720.m3u8"))
            .put(JSONObject().put("quality", 1080).put("url", "https://cdn.example/1080.m3u8").put("preferred", true))
        val chosen = PluginVideoAdapter.parseDirectStream(videoPlugin, streams)
        assertNotNull(chosen)
        assertEquals("https://cdn.example/1080.m3u8", chosen!!.url)
        assertFalse(chosen.isWebEmbed)

        val articlePlugin = fakePlugin("cg51_article", "article", "feed", homepage = "https://51cg1.com")
        val post = ForumPost("plugin:cg51_article", "51吃瓜资讯", "123", "标题", "作者", 0, "刚刚", 1L, "https://51cg1.com/archives/123/")
        val detail = PluginForumSource.buildThreadDetail(
            post,
            articlePlugin,
            JSONObject()
                .put("title", "正文标题")
                .put("text", "第一段\n\n第二段")
                .put("images", JSONArray().put("https://img.example/a.jpg")),
        )
        assertEquals("正文标题", detail.title)
        assertEquals(1, detail.allImageUrls.size)
        assertEquals(3, detail.floors.first().blocks.size)
        assertEquals(UnifiedSourceDomain.FORUM, PluginSourceBridge.pluginDomainFor(articlePlugin))
    }
}
