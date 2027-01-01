package com.aurorashelf.app.ui

import java.nio.file.Files
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class CoverImageLoaderTest {
    @Test
    fun recognizesCurrentAndLegacyHuangguoCoverHosts() {
        assertTrue(CoverImageLoader.isHuangguoCover("https://pic.zdmhyg.cn/upload/cover.jpg?auth_key=1"))
        assertTrue(CoverImageLoader.isHuangguoCover("https://pic.cuinhri.cn/upload/cover.jpg"))
        assertTrue(CoverImageLoader.isHuangguoCover("https://pic.fisawck.cn/upload_01/upload/cover.jpg?auth_key=1"))
        assertFalse(CoverImageLoader.isHuangguoCover("https://example.com/cover.jpg"))
    }

    @Test
    fun recognizesRotatedPicCdnOnlyForHuangguoReferer() {
        val currentCdn = "https://pic.rotated-example.cn/upload/cover.jpg"
        assertTrue(CoverImageLoader.isHuangguoCover(currentCdn, "https://huangguoai.com/detail/117/"))
        assertFalse(CoverImageLoader.isHuangguoCover(currentCdn, "https://example.com/video/1"))
    }

    @Test
    fun derivesRefererAndOriginForCoverRequests() {
        assertEquals(
            "https://example.com/video/1" to "https://example.com",
            CoverImageLoader.requestOrigin("https://example.com/video/1"),
        )
        assertEquals(
            "https://example.com:8443/video/1" to "https://example.com:8443",
            CoverImageLoader.requestOrigin("https://example.com:8443/video/1"),
        )
        assertNull(CoverImageLoader.requestOrigin("javascript:alert(1)"))
    }

    @Test
    fun parsesThePublicCryptoWorkerConfiguration() {
        val config = CoverImageLoader.parseCryptoConfig(
            """
            const i0 = {
                mode: "CBC",
                media_key: "102_53_100_57_54_53_100_102_55_53_51_51_54_50_55_48",
                media_iv: "57_55_98_54_48_51_57_52_97_98_99_50_102_98_101_49"
            };
            """.trimIndent(),
        )

        requireNotNull(config)
        assertEquals("CBC", config.mode)
        assertArrayEquals("f5d965df75336270".toByteArray(), config.key)
        assertArrayEquals("97b60394abc2fbe1".toByteArray(), config.iv)
    }

    @Test
    fun rejectsUnsupportedOrMalformedCryptoWorkerConfiguration() {
        assertNull(
            CoverImageLoader.parseCryptoConfig(
                "mode: 'CTR', media_key: '1_2_3', media_iv: '1_2_3'",
            ),
        )
        assertNull(CoverImageLoader.parseCryptoConfig("mode: 'CBC', media_key: 'not_numbers', media_iv: '1_2'"))
    }

    @Test
    fun recognizesAvifAndHeicIsoBmffImages() {
        for (brand in listOf("avif", "avis", "heic", "heix", "hevc", "hevx", "mif1", "msf1")) {
            assertTrue("major brand $brand should be treated as an image", CoverImageLoader.looksLikeImage(isoBmffImage(brand)))
        }
    }

    @Test
    fun rejectsCiphertextAndNonImageIsoBmff() {
        // Fixed seed keeps the sample deterministic while still being opaque AES-like bytes.
        val ciphertext = ByteArray(16).also { Random(20260910L).nextBytes(it) }
        assertFalse("AES ciphertext must not be treated as an image", CoverImageLoader.looksLikeImage(ciphertext))
        assertFalse("MP4 isom brand is not an image brand", CoverImageLoader.looksLikeImage(isoBmffImage("isom")))
        assertFalse("truncated ftyp box is not a complete image", CoverImageLoader.looksLikeImage(isoBmffImage("avif").copyOf(8)))
    }

    @Test
    fun memoryCacheHitSkipsTheNetworkFetcher() {
        val calls = AtomicInteger()
        val loader = newLoader(
            cache = CoverCache(diskDirectory = null),
            fetcher = CoverFetcher { _, _ ->
                calls.incrementAndGet()
                jpegBytes()
            },
        )

        assertArrayEquals(jpegBytes(), requireNotNull(loader.load(COVER_URL, PAGE_URL)))
        assertArrayEquals(jpegBytes(), requireNotNull(loader.load(COVER_URL, PAGE_URL)))
        assertEquals(1, calls.get())
    }

    @Test
    fun singleFlightCollapsesConcurrentRequestsIntoOneFetch() {
        val calls = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ready = CountDownLatch(4)
        val loader = newLoader(
            cache = CoverCache(diskDirectory = null),
            fetcher = CoverFetcher { _, _ ->
                calls.incrementAndGet()
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                jpegBytes()
            },
        )
        val results = java.util.Collections.synchronizedList(mutableListOf<ByteArray?>())
        val threads = (1..4).map {
            Thread {
                ready.countDown()
                ready.await(5, TimeUnit.SECONDS)
                results.add(loader.load(COVER_URL, PAGE_URL))
            }.apply { start() }
        }

        assertTrue("fetcher should start", started.await(5, TimeUnit.SECONDS))
        Thread.sleep(100)
        release.countDown()
        threads.forEach { it.join(5_000) }

        assertEquals("concurrent loads must share one fetch", 1L, calls.get().toLong())
        assertEquals(4, results.size)
        results.forEach { assertArrayEquals(jpegBytes(), requireNotNull(it)) }
    }

    @Test
    fun failedFetchIsNegativeCachedForSixtySeconds() {
        var now = 1_000L
        val calls = AtomicInteger()
        val loader = CoverLoader(
            cache = CoverCache(diskDirectory = null),
            fetcher = CoverFetcher { _, _ ->
                calls.incrementAndGet()
                null
            },
            imageValidator = { CoverImageLoader.looksLikeImage(it) },
            clock = { now },
            negativeTtlMs = 60_000L,
        )

        assertNull(loader.load(COVER_URL, PAGE_URL))
        assertEquals(1, calls.get())
        assertNull(loader.load(COVER_URL, PAGE_URL))
        assertEquals("failures are negative-cached for 60 s", 1L, calls.get().toLong())

        now += 60_001L
        assertNull(loader.load(COVER_URL, PAGE_URL))
        assertEquals("negative cache must expire", 2L, calls.get().toLong())
    }

    @Test
    fun corruptedDiskEntryIsRefetched() {
        val directory = Files.createTempDirectory("cover-loader").toFile()
        try {
            val cache = CoverCache(
                diskDirectory = directory,
                ioExecutor = { command -> command.run() },
            )
            val diskFile = requireNotNull(cache.diskFileFor(COVER_URL))
            requireNotNull(diskFile.parentFile).mkdirs()
            diskFile.writeBytes(byteArrayOf(0x00, 0x01, 0x02))

            val calls = AtomicInteger()
            val loader = newLoader(
                cache = cache,
                fetcher = CoverFetcher { _, _ ->
                    calls.incrementAndGet()
                    jpegBytes()
                },
            )

            assertArrayEquals(jpegBytes(), requireNotNull(loader.load(COVER_URL, PAGE_URL)))
            assertEquals("corrupted disk entry must be replaced by a fetch", 1L, calls.get().toLong())
            assertArrayEquals(jpegBytes(), requireNotNull(loader.load(COVER_URL, PAGE_URL)))
            assertEquals(1L, calls.get().toLong())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun normalizesXvideosThumbnumPlaceholder() {
        assertEquals(
            "https://thumb-cdn77.xvideos-cdn.com/uuid/6/xv_1_t.jpg",
            CoverImageLoader.normalizeThumbnailUrl("https://thumb-cdn77.xvideos-cdn.com/uuid/6/xv_THUMBNUM_t.jpg"),
        )
        assertEquals(
            "https://example.com/cover.jpg",
            CoverImageLoader.normalizeThumbnailUrl("https://example.com/cover.jpg"),
        )
    }

    @Test
    fun recognizesGifAndMiafImages() {
        val gifBytes = byteArrayOf('G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte())
        assertTrue("GIF89a must be recognized as image", CoverImageLoader.looksLikeImage(gifBytes))
        assertTrue("MIAF brand must be recognized as image", CoverImageLoader.looksLikeImage(isoBmffImage("miaf")))
    }

    @Test
    fun recognizes91DongmanAndPicDrleaoEncryptedCovers() {
        assertTrue(CoverImageLoader.isEncryptedCover("https://pic.drleao.cn/md-204/cover.jpg"))
        assertTrue(CoverImageLoader.isEncryptedCover("https://pic.drleao.cn/upload/xiao/cover.jpg", "https://91dongman.net/anime/lifan/8863/"))
        assertTrue(CoverImageLoader.isEncryptedCover("https://91dongman.net/static/cover.jpg"))
    }

    @Test
    fun upgradesDoubanPosterUrlsAndFiltersPlaceholders() {
        assertEquals(
            "https://img9.doubanio.com/view/photo/l_ratio_poster/public/p2932533736.jpg",
            CoverImageLoader.upgradeCoverUrl("https://img9.doubanio.com/view/photo/s_ratio_poster/public/p2932533736.jpg"),
        )
        assertEquals(
            "https://img3.doubanio.com/view/photo/l_ratio_poster/public/p2931851430.jpg",
            CoverImageLoader.upgradeCoverUrl("https://img3.doubanio.com/view/photo/m_ratio_poster/public/p2931851430.jpg"),
        )
        assertEquals(
            null,
            CoverImageLoader.upgradeCoverUrl("https://img1.doubanio.com/cuphead/movie-static/pics/tv_default_small.png"),
        )
        assertTrue(CoverImageLoader.isDeadCoverHost("https://dbzy.tv/upload/vod/1.jpg"))
        assertTrue(CoverImageLoader.isDeadCoverHost("https://dbzy5.com/upload/vod/2.jpg"))
    }

    @Test
    fun encodesNonAsciiReferersAndSanitizesHeaderValues() {
        val koreanPage = "https://kissjav.li/video/941919/윤서준-Korean-Porn-【VIP】/"
        val derived = requireNotNull(CoverImageLoader.requestOrigin(koreanPage))
        assertEquals("https://kissjav.li", derived.second)
        assertTrue(
            "Referer must be ASCII-safe for OkHttp headers: ${derived.first}",
            derived.first.all { it in '\u0020'..'\u007E' },
        )
        assertEquals(
            "https://kissjav.li/video/941919/%EC%9C%A4%EC%84%9C%EC%A4%80-Korean-Porn-%E3%80%90VIP%E3%80%91/",
            derived.first,
        )
        assertNull(CoverImageLoader.sanitizeHeaderValue("https://example.com/한글"))
        assertEquals("https://example.com/ok", CoverImageLoader.sanitizeHeaderValue("https://example.com/ok"))
    }

    @Test
    fun normalizesEscapedSlashesSpacesAndNonAsciiInCoverUrls() {
        assertEquals(
            "https://ohentai.org/video_data/Episode%202/cover%20image.png",
            CoverImageLoader.normalizeThumbnailUrl("https://ohentai.org/video_data\\/Episode 2//cover image.png&amp;v=1")
                .substringBefore("&v=1"),
        )
        assertEquals(
            "https://assets6.cdnhop.com/contents/1.jpg",
            CoverImageLoader.normalizeThumbnailUrl("//assets6.cdnhop.com/contents/1.jpg"),
        )
    }

    @Test
    fun buildsHuangguoWebpGatewayUrlsAndParsesProtocolJs() {
        assertEquals(
            "https://new2.qnlycc.cn/upload_01/upload/20261201/2026120118220788246.jpeg.webp",
            CoverImageLoader.huangguoWebpUrl(
                "https://pic.qnlycc.cn/upload_01/upload/20261201/2026120118220788246.jpeg?auth_key=1796179942-0-0-abc",
            ),
        )
        assertNull(CoverImageLoader.huangguoWebpUrl("https://huangguoai.com/static/web/images/cover-placeholder.png"))
        assertNull(CoverImageLoader.huangguoWebpUrl("https://huangguoai.com/upload/local.jpg"))
        assertNull(CoverImageLoader.huangguoWebpUrl("https://new2.qnlycc.cn/upload_01/a.jpeg.webp"))
        assertTrue(CoverImageLoader.isHuangguoCover("https://pic.qnlycc.cn/upload_01/a.jpeg"))
        assertTrue(CoverImageLoader.isEncryptedCover("https://pic.qnlycc.cn/md-204/a.jpg"))
        assertTrue(CoverImageLoader.isHuangguoCover("https://pic.efzstic.cn/upload_01/upload/20270101/cover.jpeg"))
        assertTrue(CoverImageLoader.isEncryptedCover("https://pic.efzstic.cn/upload_01/upload/20270101/cover.jpeg"))

        val protocolJs = """
            window.CryptoImageProtocol = Object.freeze({"decryptEnabled": true, "decryptKey": "f5d965df75336270", "decryptIV": "97b60394abc2fbe1"})
        """.trimIndent()
        val cfg = requireNotNull(CoverImageLoader.parseCryptoProtocolConfig(protocolJs))
        assertEquals("CBC", cfg.mode)
        assertArrayEquals("f5d965df75336270".toByteArray(), cfg.key)
        assertArrayEquals("97b60394abc2fbe1".toByteArray(), cfg.iv)
    }

    @Test
    fun buildsSpankBangNonEnhancedFallbackUrl() {
        assertEquals(
            "https://tbi.sb-cd.com/t/17056112/5e/74/w:300/t6/anna-s-anal-secret-perverse.jpg",
            CoverImageLoader.spankBangFallbackUrl(
                "https://tbi.sb-cd.com/t/17056112/5e/74/w:300/t6-enh/anna-s-anal-secret-perverse.jpg",
            ),
        )
        assertNull(CoverImageLoader.spankBangFallbackUrl("https://example.com/t6-enh/cover.jpg"))
    }

    @Test
    fun forceRefreshBypassesNegativeCache() {
        var now = 1_000L
        val calls = AtomicInteger()
        val loader = CoverLoader(
            cache = CoverCache(diskDirectory = null),
            fetcher = CoverFetcher { _, _ ->
                if (calls.incrementAndGet() == 1) null else jpegBytes()
            },
            imageValidator = { CoverImageLoader.looksLikeImage(it) },
            clock = { now },
            negativeTtlMs = 60_000L,
        )

        assertNull(loader.load(COVER_URL, PAGE_URL))
        assertNull(loader.load(COVER_URL, PAGE_URL))
        assertEquals(1, calls.get())

        assertArrayEquals(jpegBytes(), requireNotNull(loader.load(COVER_URL, PAGE_URL, forceRefresh = true)))
        assertEquals(2, calls.get())
    }

    @Test
    fun missAvSurritFallsBackToFourhoiAndRecognizesSurritReferer() {
        val surritUrl = "https://d.surrit.com/migd-555/cover-t.jpg"
        val fallbacks = CoverImageLoader.missAvFallbackUrls(surritUrl)
        assertEquals("https://fourhoi.com/migd-555/cover-t.jpg", fallbacks.firstOrNull())
        assertTrue(fallbacks.contains("https://fourhoi.mrstcdn.store/migd-555/cover-t.jpg"))
        assertTrue(CoverImageLoader.isMissAvCoverRequest(surritUrl, "https://missav.ws/dm98/cn/migd-555"))
    }

    @Test
    fun decryptsManwaAesCbcWebpPayloadAndSniffsMimeType() {
        val plainWebp = "RIFF\u0018\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.US_ASCII) + ByteArray(8)
        val secretBytes = "my2ecret782ecret".toByteArray(Charsets.US_ASCII)
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(secretBytes, "AES"),
            javax.crypto.spec.IvParameterSpec(secretBytes),
        )
        val encrypted = cipher.doFinal(plainWebp)

        assertTrue(CoverImageLoader.isEncryptedCover("https://mwappimgs.cc/static/upload3/book/id/1/2/a.webp", "https://manwa.me/chapter/2"))
        val decrypted = CoverImageLoader.decryptPayloadIfNeeded(
            encrypted,
            "https://mwappimgs.cc/static/upload3/book/id/1/2/a.webp",
            "https://manwa.me/chapter/2",
        )
        assertArrayEquals(plainWebp, decrypted)
        assertEquals("image/webp", CoverImageLoader.sniffImageMimeType(decrypted))
    }

    private fun newLoader(cache: CoverCache, fetcher: CoverFetcher): CoverLoader = CoverLoader(
        cache = cache,
        fetcher = fetcher,
        imageValidator = { CoverImageLoader.looksLikeImage(it) },
    )

    private fun jpegBytes(): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x10, 0x20, 0x30)

    private fun isoBmffImage(majorBrand: String): ByteArray =
        byteArrayOf(0, 0, 0, 0x20) + "ftyp".toByteArray() + majorBrand.toByteArray() + ByteArray(20)

    private companion object {
        const val COVER_URL = "https://pic.example.com/upload/cover.jpg"
        const val PAGE_URL = "https://example.com/video/1"
    }
}
