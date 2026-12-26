package com.aurorashelf.app.data

import com.aurorashelf.app.core.InstalledPluginInfo
import com.aurorashelf.app.core.PluginSourceBridge
import com.aurorashelf.app.data.forum.ForumFloor
import com.aurorashelf.app.data.forum.ForumPostCache
import com.aurorashelf.app.data.forum.ForumThreadDetail
import com.aurorashelf.app.data.resilience.SourceSnapshotStoreInstance
import com.aurorashelf.app.model.VideoItem
import com.aurorashelf.app.ui.CoverImageLoader
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceOptimizationRegressionTest {

    private fun encryptAesCbc(plain: ByteArray, key: String, iv: String, padding: String): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/$padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key.toByteArray(Charsets.US_ASCII), "AES"),
            IvParameterSpec(iv.toByteArray(Charsets.US_ASCII)),
        )
        return cipher.doFinal(plain)
    }

    @Test
    fun magicByteAesAutoDecryptWorksOnUnknownRotatedHostForBothKeysAndPaddings() {
        val jpegHeader = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(60) { it.toByte() }
        assertTrue(CoverImageLoader.looksLikeImage(jpegHeader))

        val unknownUrl = "https://pic.rotated-unknown-cdn.cn/upload/test.jpg"

        val c1Pkcs5 = encryptAesCbc(jpegHeader, "f5d965df75336270", "97b60394abc2fbe1", "PKCS5Padding")
        assertTrue(CoverImageLoader.isCandidateCiphertext(c1Pkcs5))
        assertTrue(CoverImageLoader.looksLikeImage(CoverImageLoader.decryptPayloadIfNeeded(c1Pkcs5, unknownUrl)))

        val c1NoPad = encryptAesCbc(jpegHeader, "f5d965df75336270", "97b60394abc2fbe1", "NoPadding")
        assertTrue(CoverImageLoader.looksLikeImage(CoverImageLoader.decryptPayloadIfNeeded(c1NoPad, unknownUrl)))

        val c2Pkcs5 = encryptAesCbc(jpegHeader, "my2ecret782ecret", "my2ecret782ecret", "PKCS5Padding")
        assertTrue(CoverImageLoader.looksLikeImage(CoverImageLoader.decryptPayloadIfNeeded(c2Pkcs5, unknownUrl)))

        val c2NoPad = encryptAesCbc(jpegHeader, "my2ecret782ecret", "my2ecret782ecret", "NoPadding")
        assertTrue(CoverImageLoader.looksLikeImage(CoverImageLoader.decryptPayloadIfNeeded(c2NoPad, unknownUrl)))

        val htmlBytes = "<html>403 Forbidden</html>".toByteArray().copyOf(64)
        assertFalse(CoverImageLoader.isCandidateCiphertext(htmlBytes))
        assertTrue(CoverImageLoader.decryptPayloadIfNeeded(htmlBytes, unknownUrl).contentEquals(htmlBytes))

        val jsonBytes = """{"error":"denied"}""".toByteArray().copyOf(64)
        assertFalse(CoverImageLoader.isCandidateCiphertext(jsonBytes))
        assertTrue(CoverImageLoader.decryptPayloadIfNeeded(jsonBytes, unknownUrl).contentEquals(jsonBytes))
    }

    @Test
    fun swrSnapshotStoreL1BenchmarkAndAsyncDiskPersistenceRoundTrip() {
        val tempDir = Files.createTempDirectory("aurora_opt_swr").toFile()
        try {
            val nowMs = AtomicLong(20_000_000L)
            val store = SourceSnapshotStoreInstance(cacheDirProvider = { tempDir }, clock = { nowMs.get() })
            val sample = (1..20).map { i ->
                VideoItem("v$i", "样本视频 $i", "作者", "12:34", "1.2w", "https://huavod.com/voddetail/$i.html")
            }
            store.putVideoFeed("https://huavod.com", "all", sample)
            store.flushForTest()

            // Warm up JVM before timing L1 hit
            repeat(50) { store.getVideoFeed("https://huavod.com", "all") }
            val iterations = 1_000
            val startNs = System.nanoTime()
            repeat(iterations) {
                val hit = store.getVideoFeed("https://huavod.com", "all")
                assertEquals(20, hit?.items?.size)
            }
            val avgUs = (System.nanoTime() - startNs) / 1_000.0 / iterations
            println("[BENCH] SourceSnapshotStore L1 avg=${"%.2f".format(avgUs)}us/read")
            assertTrue("Expected L1 warm read < 500us, got ${avgUs}us", avgUs < 500.0)

            // Reload from a fresh instance to verify async L2 disk persistence
            val coldStore = SourceSnapshotStoreInstance(cacheDirProvider = { tempDir }, clock = { nowMs.get() })
            val diskHit = coldStore.getVideoFeed("https://huavod.com", "all")
            assertNotNull(diskHit)
            assertEquals(20, diskHit!!.items.size)
            assertTrue(diskHit.isFresh)

            store.clearAll()
            assertNull(store.getVideoFeed("https://huavod.com", "all"))
            val afterClearStore = SourceSnapshotStoreInstance(cacheDirProvider = { tempDir }, clock = { nowMs.get() })
            assertNull(afterClearStore.getVideoFeed("https://huavod.com", "all"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun forumPostCacheStoresParsedDetailAndInvalidatesCleanly() {
        ForumPostCache.clear()
        val url = "https://t66y.com/htm_data/2612/7/123456.html"
        val detail = ForumThreadDetail(
            title = "解析缓存测试",
            floors = listOf(ForumFloor(floorNumber = 1, author = "楼主", timestamp = "刚刚", isOp = true, blocks = emptyList())),
            allImageUrls = emptyList(),
            pageLinks = emptyList(),
        )
        ForumPostCache.putDetail(url, detail)
        val hit = ForumPostCache.getDetail(url)
        assertNotNull(hit)
        assertEquals(1, hit!!.floors.size)

        ForumPostCache.remove(url)
        assertNull(ForumPostCache.getDetail(url))

        ForumPostCache.putDetail(url, detail)
        assertNotNull(ForumPostCache.getDetail(url))
        ForumPostCache.clear()
        assertNull(ForumPostCache.getDetail(url))
    }

    @Test
    fun pluginSourceBridgeSnapshotIndexResolvesLongestDomainAndDanbooruHeaders() {
        val danbooru = InstalledPluginInfo(
            key = "danbooru_donmai",
            name = "Danbooru 画廊",
            version = "1.1.0",
            origin = "bundled",
            type = "comic",
            category = "gallery",
            description = "",
            enabled = true,
            domains = listOf("danbooru.donmai.us", "cdn.donmai.us"),
            homepage = "https://danbooru.donmai.us",
            sha256 = "0".repeat(64),
            hasSearch = true,
            hasFeed = true,
            hasDetail = true,
            hasVideos = false,
            hasChapter = true,
            hasSubscriptionUpdates = true,
            imageHeadersJson = """{"User-Agent":"Netgrey/2.22"}""",
            linkPatterns = emptyList(),
            idPattern = "",
            confirmationRuleJson = null,
        )
        val generic = danbooru.copy(
            key = "generic_donmai",
            domains = listOf("donmai.us"),
            imageHeadersJson = """{"Referer":"https://donmai.us/"}""",
        )
        val plugins = listOf(generic, danbooru)

        val headers = PluginSourceBridge.imageHeadersForUrl("https://cdn.donmai.us/original/ab/cd/123.jpg", plugins)
        assertEquals("Netgrey/2.22", headers["User-Agent"])
        assertNull("danbooru must omit Referer", headers["Referer"])
        assertEquals(danbooru.key, PluginSourceBridge.findPlugin("plugin:danbooru_donmai", plugins)?.key)
        assertEquals(2, PluginSourceBridge.enabledComicPlugins(plugins).size)
    }
}
