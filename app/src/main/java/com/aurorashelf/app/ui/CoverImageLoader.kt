package com.aurorashelf.app.ui

import android.content.Context
import com.aurorashelf.app.data.VideoRepository
import com.aurorashelf.app.data.resilience.AuroraHttpClient
import com.aurorashelf.app.data.resilience.ResilientDns
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLException
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request

/** Loads normal covers and decrypts Huangguo's public AES-wrapped cover bytes. */
internal object CoverImageLoader {
    private val HUANGGUO_CDN_HOSTS = setOf(
        "pic.cuinhri.cn",
        "pic.zdmhyg.cn",
        "pic.fisawck.cn",
        "pic.qnlycc.cn",
        "new2.qnlycc.cn",
        "new.qnlycc.cn",
        "image.qnlycc.cn",
        "pic.aluxvl.cn",
        "pic.efzstic.cn",
    )
    private val HUANGGUO_WEBP_HOSTS = setOf(
        "pic.qnlycc.cn",
        "new.qnlycc.cn",
        "image.qnlycc.cn",
        "pic.aluxvl.cn",
        "huangguoai.com",
    )
    private val KNOWN_ENCRYPTED_HOSTS = setOf(
        "pic.cuinhri.cn",
        "pic.zdmhyg.cn",
        "pic.fisawck.cn",
        "pic.drleao.cn",
        "pic.qnlycc.cn",
        "new2.qnlycc.cn",
        "new.qnlycc.cn",
        "image.qnlycc.cn",
        "pic.aluxvl.cn",
        "pic.ksfwni.cn",
        "pic.biacea.cn",
        "pic.efzstic.cn",
        "mwappimgs.cc",
    )
    private val KNOWN_ENCRYPTED_SITE_HOSTS = setOf("huangguoai.com", "91dongman.net", "91dongman.com", "manwa.me", "51cg1.com", "heiliao.com")
    private val MANWA_HOST_SET = setOf("mwappimgs.cc", "manwa.me")
    private val HUAVOD_REFERER_HOSTS = listOf(
        "huavod.com",
        "huarenlivewebsite.top",
        "hitv.com",
        "okokserver.com",
        "weserv.nl",
        "hhmage.com",
        "qpic.cn",
        "iqiyipic.com",
        "alicdn.com",
    )
    private val DEAD_COVER_HOSTS = listOf("dbzy.tv", "dbzy5.com")
    private val PLACEHOLDER_COVER_TOKENS = listOf(
        "tv_default_small",
        "tv_default_large",
        "movie_default_small",
        "movie_default_large",
        "/cuphead/movie-static/pics/",
    )
    private val DOUBAN_SMALL_TOKENS = listOf(
        "/view/photo/s_ratio_poster/",
        "/view/photo/m_ratio_poster/",
        "/view/photo/sqxs/",
        "/view/photo/ipst/",
        "/view/photo/thumb/",
        "/view/photo/small/",
    )
    private val DOUBAN_STATIC_COVERS = mapOf(
        "眩晕" to "https://img9.doubanio.com/view/photo/l_ratio_poster/public/p2932533736.jpg",
        "给阿嬷的情书" to "https://img3.doubanio.com/view/photo/l_ratio_poster/public/p2931851430.jpg",
        "地球超新鲜第二季" to "https://img3.doubanio.com/view/photo/l_ratio_poster/public/p2933553320.jpg",
        "地球超新鲜 第二季" to "https://img3.doubanio.com/view/photo/l_ratio_poster/public/p2933553320.jpg",
        "寻梦环游记" to "https://img1.doubanio.com/view/photo/l_ratio_poster/public/p2503997609.jpg",
        "疯狂动物城2" to "https://img9.doubanio.com/view/photo/l_ratio_poster/public/p2928373804.jpg",
        "霜花店" to "https://img9.doubanio.com/view/photo/l_ratio_poster/public/p453856276.jpg",
    )
    private const val DOUBAN_NEGATIVE_SENTINEL = "__NO_DOUBAN_POSTER__"
    private val doubanUrlCache = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
                size > 256
        },
    )
    private val doubanClient: OkHttpClient by lazy {
        AuroraHttpClient.standardClient.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
    private const val HUANGGUO_HOST = "huangguoai.com"
    private const val CRYPTO_PROTOCOL_PATH = "/static/web/js/plugins/crypto-image-protocol.js"
    private const val CRYPTO_WORKER_PATH = "/static/web/js/plugins/crypto-worker.js"
    private const val CONFIG_TTL_MS = 15 * 60 * 1000L
    private val FALLBACK_CONFIG = CryptoConfig(
        mode = "CBC",
        key = "f5d965df75336270".toByteArray(Charsets.US_ASCII),
        iv = "97b60394abc2fbe1".toByteArray(Charsets.US_ASCII),
    )
    private val MANWA_CONFIG = CryptoConfig(
        mode = "CBC",
        key = "my2ecret782ecret".toByteArray(Charsets.US_ASCII),
        iv = "my2ecret782ecret".toByteArray(Charsets.US_ASCII),
        padding = "PKCS5Padding",
    )
    private val CONFIG_LOCK = Any()
    @Volatile private var cachedConfig: CryptoConfig? = null
    @Volatile private var cachedConfigAt = 0L

    /** Process-wide loader installed once by [initialize]; null until the Application starts. */
    @Volatile private var sharedLoader: CoverLoader? = null
    @Volatile private var initialized = false
    private val loaderLock = Any()

    /** Shared OkHttp client: connection pool + HTTP/2 reuse + ResilientDns replace a connection per cover. */
    private val httpClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 96
            maxRequestsPerHost = 16
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .dns(ResilientDns)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectionPool(ConnectionPool(24, 5, TimeUnit.MINUTES))
            .build()
    }

    /**
     * Installs the process-wide two-tier cache. Called once from Application.onCreate; cheap
     * (creates only File/Executor objects, the disk index is built lazily on a background thread).
     */
    fun initialize(context: Context) {
        synchronized(loaderLock) {
            if (initialized) return
            val cacheDirectory = File(context.applicationContext.cacheDir, CoverCache.CACHE_DIRECTORY_NAME)
            sharedLoader = CoverLoader(
                cache = CoverCache(cacheDirectory),
                fetcher = HttpCoverFetcher(),
                imageValidator = { looksLikeImage(it) },
            )
            initialized = true
        }
    }

    internal fun normalizeThumbnailUrl(url: String): String {
        var clean = url.trim()
        if (clean.isEmpty()) return ""
        clean = clean
            .replace("\\/", "/")
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("&amp;", "&")
        if (clean.contains("THUMBNUM")) {
            clean = clean.replace("THUMBNUM", "1")
        }
        if (clean.startsWith("//")) {
            clean = "https:$clean"
        }
        val schemeIdx = clean.indexOf("://")
        if (schemeIdx > 0) {
            val prefix = clean.substring(0, schemeIdx + 3)
            var rest = clean.substring(schemeIdx + 3)
            while (rest.contains("//")) {
                rest = rest.replace("//", "/")
            }
            clean = prefix + rest
        }
        return encodeUnsafeUrlCharacters(clean)
    }

    internal fun encodeUnsafeUrlCharacters(raw: String): String {
        val sb = StringBuilder(raw.length + 16)
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            val charCount = Character.charCount(cp)
            val needsEncode = cp <= 0x20 || cp >= 0x7F || (cp < 0x80 && cp.toChar() in UNSAFE_ASCII_URI_CHARS)
            if (!needsEncode) {
                sb.appendCodePoint(cp)
            } else {
                val bytes = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
                for (b in bytes) {
                    sb.append('%')
                    val v = b.toInt() and 0xFF
                    sb.append(HEX_CHARS[v ushr 4])
                    sb.append(HEX_CHARS[v and 0x0F])
                }
            }
            i += charCount
        }
        return sb.toString()
    }

    internal fun upgradeCoverUrl(url: String): String? {
        val clean = normalizeThumbnailUrl(url)
        if (clean.isEmpty()) return null
        val lower = clean.lowercase(Locale.US)
        if (PLACEHOLDER_COVER_TOKENS.any { lower.contains(it) }) return null
        if (!lower.contains("doubanio.com") && !lower.contains("douban.com")) return clean
        var upgraded = clean
        for (token in DOUBAN_SMALL_TOKENS) {
            if (upgraded.contains(token, ignoreCase = true)) {
                upgraded = upgraded.replace(token, "/view/photo/l_ratio_poster/", ignoreCase = true)
            }
        }
        return upgraded
    }

    internal fun isDeadCoverHost(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return DEAD_COVER_HOSTS.any { lower.contains(it) }
    }

    internal fun quickDoubanLookup(title: String?): String? {
        val clean = normalizeSearchTitle(title.orEmpty())
        if (clean.isEmpty()) return null
        DOUBAN_STATIC_COVERS[title.orEmpty().trim()]?.let { return it }
        DOUBAN_STATIC_COVERS[clean]?.let { return it }
        val cached = doubanUrlCache[clean]
        return cached?.takeUnless { it == DOUBAN_NEGATIVE_SENTINEL }
    }

    private fun normalizeSearchTitle(raw: String): String =
        raw.trim()
            .replace(Regex("""\[[^\]]*\]|\([^)]*\)|【[^】]*】"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    internal fun resolveDoubanPosterUrl(title: String): String? {
        quickDoubanLookup(title)?.let { return it }
        val clean = normalizeSearchTitle(title)
        if (clean.length < 2) return null
        val cached = doubanUrlCache[clean]
        if (cached == DOUBAN_NEGATIVE_SENTINEL) return null
        if (cached != null) return cached

        val encoded = URLEncoder.encode(clean, "UTF-8")
        val request = Request.Builder()
            .url("https://movie.douban.com/j/subject_suggest?q=$encoded")
            .header("User-Agent", VideoRepository.USER_AGENT)
            .header("Referer", "https://movie.douban.com/")
            .header("Accept", "application/json, text/plain, */*")
            .build()
        val resolved = runCatching {
            doubanClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.string().orEmpty()
                if (body.isBlank()) return@use null
                val itemRegex = Regex("""\{[^{}]*"img"\s*:\s*"([^"]+)"[^{}]*\}""")
                val typeRegex = Regex(""""type"\s*:\s*"([^"]+)"""")
                var fallbackUrl: String? = null
                for (match in itemRegex.findAll(body)) {
                    val rawImg = match.groupValues[1].replace("\\/", "/")
                    val candidate = upgradeCoverUrl(rawImg) ?: continue
                    val type = typeRegex.find(match.value)?.groupValues?.getOrNull(1).orEmpty()
                    if (type == "movie" || type == "tv") {
                        return@use candidate
                    }
                    if (fallbackUrl == null) fallbackUrl = candidate
                }
                fallbackUrl
            }
        }.getOrNull()

        doubanUrlCache[clean] = resolved ?: DOUBAN_NEGATIVE_SENTINEL
        return resolved
    }

    /**
     * Synchronous, zero-I/O memory-cache lookup so Compose lists can render cached covers on frame 1
     * without flashing a placeholder/spinner during scroll recycling.
     */
    fun peekMemory(address: String, referer: String = "", title: String? = null): ByteArray? {
        val activeLoader = sharedLoader ?: return null
        val normalized = normalizeThumbnailUrl(address)
        val upgraded = upgradeCoverUrl(normalized)
        val primaryUrl = upgraded ?: normalized
        if (primaryUrl.isNotBlank()) {
            activeLoader.peekMemory(primaryUrl)?.let { return it }
        }
        if (!title.isNullOrBlank() && referer.contains("huavod.com", ignoreCase = true)) {
            quickDoubanLookup(title)?.let { doubanUrl ->
                activeLoader.peekMemory(doubanUrl)?.let { return it }
            }
        }
        return null
    }

    @JvmOverloads
    fun load(
        address: String,
        referer: String,
        title: String? = null,
        forceRefresh: Boolean = false,
    ): ByteArray? {
        val normalized = normalizeThumbnailUrl(address)
        val upgraded = upgradeCoverUrl(normalized)
        val isDeadOrPlaceholder = upgraded == null || isDeadCoverHost(normalized)
        val isHuavodContext = referer.contains("huavod.com", ignoreCase = true)

        if (isDeadOrPlaceholder && isHuavodContext && !title.isNullOrBlank()) {
            resolveDoubanPosterUrl(title)?.let { doubanUrl ->
                loader().load(doubanUrl, "https://movie.douban.com/", forceRefresh = forceRefresh)?.let { return it }
            }
        }

        val primaryUrl = upgraded ?: normalized
        if (primaryUrl.isNotBlank()) {
            loader().load(primaryUrl, referer, forceRefresh = forceRefresh)?.let { return it }
        }

        if (!title.isNullOrBlank() && isHuavodContext) {
            resolveDoubanPosterUrl(title)?.let { doubanUrl ->
                if (doubanUrl != primaryUrl) {
                    loader().load(doubanUrl, "https://movie.douban.com/", forceRefresh = forceRefresh)?.let { return it }
                }
            }
        }
        return null
    }

    private fun loader(): CoverLoader = sharedLoader ?: synchronized(loaderLock) {
        sharedLoader ?: CoverLoader(
            cache = CoverCache(diskDirectory = null),
            fetcher = HttpCoverFetcher(),
            imageValidator = { looksLikeImage(it) },
        ).also { sharedLoader = it }
    }

    internal fun isHuangguoCover(address: String, referer: String? = null): Boolean = runCatching {
        val host = URI(address).host?.lowercase(Locale.US).orEmpty()
        val refererHost = URI(encodeUnsafeUrlCharacters(referer.orEmpty())).host?.lowercase(Locale.US).orEmpty()
        host in HUANGGUO_CDN_HOSTS ||
            host.endsWith(".qnlycc.cn") ||
            host == "qnlycc.cn" ||
            host.endsWith(".aluxvl.cn") ||
            host == "aluxvl.cn" ||
            host.endsWith(".efzstic.cn") ||
            host == "efzstic.cn" ||
            (refererHost == HUANGGUO_HOST && host != HUANGGUO_HOST)
    }.getOrDefault(false)

    internal fun isManwaCover(address: String, referer: String? = null): Boolean = runCatching {
        val host = URI(encodeUnsafeUrlCharacters(address)).host?.lowercase(Locale.US).orEmpty()
        val refererHost = URI(encodeUnsafeUrlCharacters(referer.orEmpty())).host?.lowercase(Locale.US).orEmpty()
        MANWA_HOST_SET.any { target ->
            host == target || host.endsWith(".$target") ||
                refererHost == target || refererHost.endsWith(".$target")
        }
    }.getOrDefault(false)

    internal fun isEncryptedCover(address: String, referer: String? = null): Boolean = runCatching {
        val host = URI(address).host?.lowercase(Locale.US).orEmpty()
        val refererHost = URI(encodeUnsafeUrlCharacters(referer.orEmpty())).host?.lowercase(Locale.US).orEmpty()
        host in KNOWN_ENCRYPTED_HOSTS ||
            host in KNOWN_ENCRYPTED_SITE_HOSTS ||
            refererHost in KNOWN_ENCRYPTED_SITE_HOSTS ||
            host.endsWith(".qnlycc.cn") ||
            host == "qnlycc.cn" ||
            host.endsWith(".aluxvl.cn") ||
            host == "aluxvl.cn" ||
            host.endsWith(".efzstic.cn") ||
            host == "efzstic.cn" ||
            isManwaCover(address, referer) ||
            isHuangguoCover(address, referer)
    }.getOrDefault(false)

    internal fun sanitizeHeaderValue(value: String?): String? {
        val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return trimmed.takeIf { s -> s.all { it in '\u0020'..'\u007E' } }
    }

    internal fun requestOrigin(referer: String): Pair<String, String>? = runCatching {
        val trimmed = referer.trim()
        if (trimmed.isEmpty()) return null
        val encoded = encodeUnsafeUrlCharacters(trimmed)
        val uri = URI(encoded)
        if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) return null
        val origin = "${uri.scheme}://${uri.host}${if (uri.port >= 0) ":${uri.port}" else ""}"
        val asciiOrigin = sanitizeHeaderValue(origin) ?: return null
        val safePage = sanitizeHeaderValue(if (trimmed == encoded) trimmed else uri.toASCIIString()) ?: "$asciiOrigin/"
        safePage to asciiOrigin
    }.getOrNull()

    internal fun isCandidateCiphertext(payload: ByteArray): Boolean {
        if (payload.size < AES_BLOCK_SIZE || payload.size % AES_BLOCK_SIZE != 0) return false
        if (looksLikeImage(payload)) return false
        val b0 = payload[0]
        if (b0 == '<'.code.toByte() || b0 == '{'.code.toByte() || b0 == '['.code.toByte()) return false
        return true
    }

    internal fun decryptPayloadIfNeeded(
        payload: ByteArray,
        address: String,
        referer: String? = null,
    ): ByteArray {
        if (looksLikeImage(payload) || !isCandidateCiphertext(payload)) return payload
        val preferred = when {
            isManwaCover(address, referer) -> listOf(
                MANWA_CONFIG,
                MANWA_CONFIG.copy(padding = "NoPadding"),
                FALLBACK_CONFIG.copy(padding = "PKCS5Padding"),
                FALLBACK_CONFIG,
            )
            isHuangguoCover(address, referer) -> {
                val live = currentConfig(referer.orEmpty())
                listOf(
                    live,
                    FALLBACK_CONFIG.copy(padding = "PKCS5Padding"),
                    FALLBACK_CONFIG,
                    MANWA_CONFIG,
                    MANWA_CONFIG.copy(padding = "NoPadding"),
                )
            }
            else -> listOf(
                FALLBACK_CONFIG.copy(padding = "PKCS5Padding"),
                FALLBACK_CONFIG,
                MANWA_CONFIG,
                MANWA_CONFIG.copy(padding = "NoPadding"),
            )
        }
        for (cfg in preferred) {
            decryptIfNeeded(payload, cfg)?.let { return it }
        }
        return payload
    }

    private fun decryptIfNeeded(payload: ByteArray, config: CryptoConfig): ByteArray? {
        // The CDN can return an ordinary image for cached/legacy covers. Only run AES
        // when the payload is not already a decodable image and has a valid block size.
        if (looksLikeImage(payload)) return payload
        if (payload.isEmpty() || payload.size % AES_BLOCK_SIZE != 0) return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/${config.mode}/${config.padding}")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(config.key, "AES"),
                IvParameterSpec(config.iv),
            )
            cipher.doFinal(payload).takeIf(::looksLikeImage)
        }.getOrNull()
    }

    private fun currentConfig(referer: String): CryptoConfig {
        val now = System.currentTimeMillis()
        cachedConfig?.takeIf { now - cachedConfigAt < CONFIG_TTL_MS }?.let { return it }
        synchronized(CONFIG_LOCK) {
            val secondCheck = System.currentTimeMillis()
            cachedConfig?.takeIf { secondCheck - cachedConfigAt < CONFIG_TTL_MS }?.let { return it }
            val config = fetchConfig(referer) ?: FALLBACK_CONFIG
            cachedConfig = config
            cachedConfigAt = secondCheck
            return config
        }
    }

    private fun fetchConfig(referer: String): CryptoConfig? = runCatching {
        val refererUri = URI(encodeUnsafeUrlCharacters(referer))
        if (refererUri.host?.equals(HUANGGUO_HOST, ignoreCase = true) != true) return null
        val scheme = refererUri.scheme ?: "https"
        val host = refererUri.host ?: return null
        val port = refererUri.port
        val originReferer = "$scheme://$host/"

        fun fetchScript(path: String): String? {
            val endpoint = URI(scheme, refererUri.rawUserInfo, host, port, path, null, null).toURL().toString()
            val request = Request.Builder()
                .url(endpoint)
                .header("Accept-Encoding", "identity")
                .header("User-Agent", VideoRepository.USER_AGENT)
                .header("Referer", originReferer)
                .build()
            return runCatching {
                httpClient.newCall(request).execute().use { response ->
                    if (response.isSuccessful) response.body?.string() else null
                }
            }.getOrNull()
        }

        fetchScript(CRYPTO_PROTOCOL_PATH)?.let(::parseCryptoProtocolConfig)?.let { return@runCatching it }
        fetchScript(CRYPTO_WORKER_PATH)?.let(::parseCryptoConfig)
    }.getOrNull()

    internal fun parseCryptoProtocolConfig(script: String): CryptoConfig? = runCatching {
        if (Regex(""""decryptEnabled"\s*:\s*false""").containsMatchIn(script)) return null
        val keyStr = Regex(""""decryptKey"\s*:\s*"([^"]+)"""").find(script)?.groupValues?.getOrNull(1) ?: return null
        val ivStr = Regex(""""decryptIV"\s*:\s*"([^"]+)"""").find(script)?.groupValues?.getOrNull(1) ?: return null
        val key = keyStr.toByteArray(Charsets.UTF_8)
        val iv = ivStr.toByteArray(Charsets.UTF_8)
        if (key.size !in setOf(16, 24, 32) || iv.size != AES_BLOCK_SIZE) return null
        CryptoConfig("CBC", key, iv)
    }.getOrNull()

    internal fun parseCryptoConfig(script: String): CryptoConfig? = runCatching {
        val mode = SCRIPT_VALUE.find(script, "mode") ?: return null
        val key = decodeScriptValue(SCRIPT_VALUE.find(script, "media_key") ?: return null)
        val iv = decodeScriptValue(SCRIPT_VALUE.find(script, "media_iv") ?: return null)
        if (!mode.equals("CBC", ignoreCase = true) || key.size !in setOf(16, 24, 32) || iv.size != AES_BLOCK_SIZE) {
            return null
        }
        CryptoConfig(mode.uppercase(Locale.US), key, iv)
    }.getOrNull()

    internal fun huangguoWebpUrl(address: String): String? = runCatching {
        val uri = URI(encodeUnsafeUrlCharacters(address))
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return@runCatching null
        if (scheme !in setOf("http", "https") || !uri.rawUserInfo.isNullOrBlank()) return@runCatching null
        val host = uri.host?.lowercase(Locale.US) ?: return@runCatching null
        if (host !in HUANGGUO_WEBP_HOSTS || host == "new2.qnlycc.cn") return@runCatching null
        val path = uri.rawPath.orEmpty()
        if (!path.matches(Regex("""^.*\.(jpe?g|png|bmp)$""", RegexOption.IGNORE_CASE))) return@runCatching null
        if (path.startsWith("/static/", ignoreCase = true)) return@runCatching null
        if (host == HUANGGUO_HOST && path.startsWith("/upload/", ignoreCase = true)) return@runCatching null
        "https://new2.qnlycc.cn$path.webp"
    }.getOrNull()

    internal fun spankBangFallbackUrl(address: String): String? = runCatching {
        val uri = URI(encodeUnsafeUrlCharacters(address))
        val host = uri.host?.lowercase(Locale.US) ?: return@runCatching null
        if (!host.contains("sb-cd.com")) return@runCatching null
        val path = uri.rawPath.orEmpty()
        val replaced = Regex("""/t(\d+)-enh/""").replaceFirst(path, "/t$1/")
        if (replaced == path) return@runCatching null
        URI(uri.scheme, uri.userInfo, host, uri.port, replaced, uri.rawQuery, uri.rawFragment).toString()
    }.getOrNull()

    /** Downloads one cover, keeping the previous UA/Referer/Origin/Accept and AES semantics. */
    private fun download(address: String, referer: String): ByteArray? = runCatching {
        val normalizedAddress = normalizeThumbnailUrl(address)
        val lowerAddr = normalizedAddress.lowercase(Locale.US)
        val lowerRef = referer.lowercase(Locale.US)
        val is91Dongman = lowerRef.contains("91dongman") || lowerAddr.contains("drleao.cn") || lowerAddr.contains("/md-204/")
        val isHuangguo = !is91Dongman && isHuangguoCover(normalizedAddress, referer)
        val webpUrl = huangguoWebpUrl(normalizedAddress)

        if (isHuangguo && webpUrl != null) {
            fetchCoverBytes(webpUrl, referer)?.let { return@runCatching it }
            fetchCoverBytes(normalizedAddress, referer)?.let { return@runCatching it }
        } else {
            fetchCoverBytes(normalizedAddress, referer)?.let { return@runCatching it }
            if (webpUrl != null) {
                fetchCoverBytes(webpUrl, referer)?.let { return@runCatching it }
            }
        }
        spankBangFallbackUrl(normalizedAddress)?.let { fallbackAddress ->
            fetchCoverBytes(fallbackAddress, referer)?.let { return@runCatching it }
        }
        for (fallbackAddress in missAvFallbackUrls(normalizedAddress)) {
            fetchCoverBytes(fallbackAddress, "https://missav.media/")?.let { return@runCatching it }
        }
        null
    }.getOrNull()

    private fun fetchCoverBytes(normalizedAddress: String, referer: String): ByteArray? {
        val lowerAddr = normalizedAddress.lowercase(Locale.US)
        val lowerRef = referer.lowercase(Locale.US)
        val is91DongmanCover = lowerRef.contains("91dongman") || lowerAddr.contains("drleao.cn") || lowerAddr.contains("/md-204/")
        val isManwa = isManwaCover(normalizedAddress, referer)
        val isJcomic = lowerRef.contains("jcomic.net") || lowerAddr.contains("jcomic.net")
        val huangguoCover = !is91DongmanCover && !isManwa && isHuangguoCover(normalizedAddress, referer)
        val encryptedCover = isEncryptedCover(normalizedAddress, referer)
        val cryptoConfig = when {
            isManwa -> MANWA_CONFIG
            huangguoCover -> currentConfig(referer)
            else -> FALLBACK_CONFIG
        }
        val isMissAvCover = isMissAvCoverRequest(normalizedAddress, referer)
        val isDoubanCover = lowerAddr.contains("doubanio.com") || lowerAddr.contains("douban.com")
        val isHuavodCover = !isDoubanCover && (
            HUAVOD_REFERER_HOSTS.any { lowerAddr.contains(it) } ||
                lowerRef.contains("huavod.com")
            )

        val request = Request.Builder()
            .url(normalizedAddress)
            .header("Accept", ACCEPT_HEADER)
            .header("User-Agent", VideoRepository.USER_AGENT)
            .apply {
                if (huangguoCover) {
                    header("Referer", "https://huangguoai.com/")
                    header("Origin", "https://huangguoai.com")
                } else if (isManwa) {
                    header("Referer", "https://manwa.me/")
                } else if (isJcomic) {
                    header("Referer", "https://jcomic.net/")
                } else if (isDoubanCover) {
                    header("Referer", "https://movie.douban.com/")
                } else if (isHuavodCover) {
                    header("Referer", "https://huavod.com/")
                } else if (is91DongmanCover) {
                    header("Referer", "https://91dongman.net/")
                    header("Origin", "https://91dongman.net")
                } else if (lowerRef.contains("xvideos") || lowerAddr.contains("xvideos")) {
                    header("Referer", "https://www.xvideos.com/")
                } else if (isMissAvCover) {
                    header("Referer", "https://missav.media/")
                } else {
                    val pluginHeaders = com.aurorashelf.app.core.PluginSourceBridge.imageHeadersForUrl(normalizedAddress)
                    if (pluginHeaders.isNotEmpty()) {
                        pluginHeaders.forEach { (k, v) ->
                            sanitizeHeaderValue(v)?.let { header(k, it) }
                        }
                    } else {
                        requestOrigin(referer)?.let { (page, _) ->
                            sanitizeHeaderValue(page)?.let { header("Referer", it) }
                        }
                    }
                }
            }
            .build()
        val primaryBytes = executeCoverRequest(request, cryptoConfig, encryptedCover)
        if (primaryBytes != null) return primaryBytes

        val bareRequest = Request.Builder()
            .url(normalizedAddress)
            .header("Accept", ACCEPT_HEADER)
            .header("User-Agent", VideoRepository.USER_AGENT)
            .build()
        return executeCoverRequest(bareRequest, cryptoConfig, encryptedCover)
    }

    private fun executeCoverRequest(
        request: Request,
        cryptoConfig: CryptoConfig,
        encryptedCover: Boolean,
    ): ByteArray? {
        val host = request.url.host
        repeat(2) { attempt ->
            val outcome = runCatching {
                val response = try {
                    httpClient.newCall(request).execute()
                } catch (sslErr: SSLException) {
                    if (!host.equals("bananarey.us", ignoreCase = true)) {
                        AuroraHttpClient.permissiveTlsClient.newCall(request).execute()
                    } else {
                        throw sslErr
                    }
                }
                response.use { resp ->
                    val code = resp.code
                    if (!resp.isSuccessful) {
                        val transient = code == 408 || code == 429 || code in 500..504
                        return@runCatching if (transient) AttemptOutcome.RETRY else AttemptOutcome.FAIL
                    }
                    val bytes = resp.body?.bytes()
                    if (bytes == null || bytes.isEmpty()) {
                        return@runCatching AttemptOutcome.FAIL
                    }
                    if (looksLikeImage(bytes)) {
                        return@runCatching AttemptOutcome.Success(bytes)
                    }
                    val decrypted = if (encryptedCover || isCandidateCiphertext(bytes)) {
                        decryptIfNeeded(bytes, cryptoConfig)
                            ?: decryptIfNeeded(bytes, FALLBACK_CONFIG.copy(padding = "PKCS5Padding"))
                            ?: decryptIfNeeded(bytes, FALLBACK_CONFIG)
                            ?: decryptIfNeeded(bytes, MANWA_CONFIG)
                            ?: decryptIfNeeded(bytes, MANWA_CONFIG.copy(padding = "NoPadding"))
                    } else {
                        null
                    }
                    if (decrypted != null) AttemptOutcome.Success(decrypted) else AttemptOutcome.FAIL
                }
            }.getOrElse { err ->
                if (err is IOException) AttemptOutcome.RETRY else AttemptOutcome.FAIL
            }
            when (outcome) {
                is AttemptOutcome.Success -> return outcome.bytes
                AttemptOutcome.FAIL -> return null
                AttemptOutcome.RETRY -> if (attempt == 0) Thread.sleep(250L)
            }
        }
        return null
    }

    private sealed interface AttemptOutcome {
        data class Success(val bytes: ByteArray) : AttemptOutcome
        data object RETRY : AttemptOutcome
        data object FAIL : AttemptOutcome
    }

    internal fun isMissAvCoverRequest(address: String, referer: String): Boolean {
        val lowerAddr = address.lowercase(Locale.US)
        val lowerRef = referer.lowercase(Locale.US)
        return lowerAddr.contains("fourhoi") ||
            lowerAddr.contains("mrstcdn.store") ||
            lowerAddr.contains("surrit.com") ||
            lowerAddr.contains("missav") ||
            lowerRef.contains("missav")
    }

    internal fun missAvFallbackUrls(address: String): List<String> = runCatching {
        val uri = URI(address)
        val host = uri.host?.lowercase(Locale.US) ?: return@runCatching emptyList()
        val path = uri.rawPath.orEmpty()
        val swappedPath = when {
            path.endsWith("/cover-n.jpg", ignoreCase = true) ->
                path.dropLast("cover-n.jpg".length) + "cover-t.jpg"
            path.endsWith("/cover-t.jpg", ignoreCase = true) ->
                path.dropLast("cover-t.jpg".length) + "cover-n.jpg"
            else -> null
        }

        fun makeUrl(candidateHost: String, candidatePath: String): String =
            URI(uri.scheme, uri.userInfo, candidateHost, uri.port, candidatePath, uri.rawQuery, uri.rawFragment).toString()

        val ordered = LinkedHashSet<String>()
        fun appendUnique(candidate: String) {
            if (candidate != address) {
                ordered.add(candidate)
            }
        }

        when {
            host == "d.surrit.com" || host.endsWith(".surrit.com") || host == "d-surrit.mrstcdn.store" -> {
                appendUnique(makeUrl("fourhoi.com", path))
                appendUnique(makeUrl("fourhoi.mrstcdn.store", path))
                swappedPath?.let {
                    appendUnique(makeUrl("fourhoi.com", it))
                    appendUnique(makeUrl(host, it))
                }
            }
            host == "fourhoi.com" || host.endsWith(".fourhoi.com") -> {
                appendUnique(makeUrl("fourhoi.mrstcdn.store", path))
                appendUnique(makeUrl("d-surrit.mrstcdn.store", path))
                swappedPath?.let {
                    appendUnique(makeUrl(host, it))
                    appendUnique(makeUrl("fourhoi.mrstcdn.store", it))
                }
            }
            host == "fourhoi.mrstcdn.store" -> {
                appendUnique(makeUrl("fourhoi.com", path))
                appendUnique(makeUrl("d-surrit.mrstcdn.store", path))
                swappedPath?.let { appendUnique(makeUrl("fourhoi.com", it)) }
            }
            swappedPath != null -> appendUnique(makeUrl(host, swappedPath))
        }
        ordered.toList()
    }.getOrDefault(emptyList())

    internal fun missAvFallbackUrl(address: String): String? =
        missAvFallbackUrls(address).firstOrNull()

    private fun decodeScriptValue(value: String): ByteArray = value.split('_')
        .map { it.toInt().also { code -> require(code in 0..127) }.toChar() }
        .joinToString("")
        .toByteArray(Charsets.UTF_8)

    internal data class CryptoConfig(
        val mode: String,
        val key: ByteArray,
        val iv: ByteArray,
        val padding: String = "NoPadding",
    )

    private object SCRIPT_VALUE {
        private val pattern = Regex("\\b%s\\s*:\\s*[\\\"']([^\\\"']+)[\\\"']")

        fun find(script: String, name: String): String? = pattern.pattern.format(Regex.escape(name)).toRegex().find(script)?.groupValues?.getOrNull(1)
    }

    internal fun sniffImageMimeType(bytes: ByteArray): String? {
        if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) return "image/jpeg"
        if (bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))) return "image/png"
        if (bytes.size >= 4 && bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte() && bytes[3] == 0x38.toByte()) return "image/gif"
        if (bytes.size >= 12 && bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray()) &&
            bytes.copyOfRange(8, 12).contentEquals("WEBP".toByteArray())) return "image/webp"
        if (isIsoBmffImage(bytes)) return "image/avif"
        return null
    }

    internal fun looksLikeImage(bytes: ByteArray): Boolean = sniffImageMimeType(bytes) != null

    /** AVIF/HEIC/HEIF are ISO-BMFF containers whose first box type is "ftyp" at offset 4. */
    private fun isIsoBmffImage(bytes: ByteArray): Boolean {
        if (bytes.size < ISO_BMFF_HEADER_SIZE) return false
        if (!bytes.copyOfRange(FTYP_BOX_OFFSET, FTYP_BOX_OFFSET + FTYP_BOX_SIZE).contentEquals(FTYP_BOX_TYPE)) return false
        val majorBrand = String(
            bytes,
            MAJOR_BRAND_OFFSET,
            MAJOR_BRAND_SIZE,
            Charsets.US_ASCII,
        ).trimEnd('\u0000')
        return majorBrand in ISO_BMFF_IMAGE_BRANDS
    }

    private const val AES_BLOCK_SIZE = 16
    private const val ISO_BMFF_HEADER_SIZE = 12
    private const val FTYP_BOX_OFFSET = 4
    private const val FTYP_BOX_SIZE = 4
    private const val MAJOR_BRAND_OFFSET = 8
    private const val MAJOR_BRAND_SIZE = 4
    private val FTYP_BOX_TYPE = "ftyp".toByteArray(Charsets.US_ASCII)
    private val ISO_BMFF_IMAGE_BRANDS = setOf("avif", "avis", "miaf", "heic", "heix", "hevc", "hevx", "mif1", "msf1")
    private val UNSAFE_ASCII_URI_CHARS = setOf('<', '>', '"', '{', '}', '|', '\\', '^', '`', '[', ']')
    private const val HEX_CHARS = "0123456789ABCDEF"

    private class HttpCoverFetcher : CoverFetcher {
        override fun fetch(address: String, referer: String): ByteArray? = download(address, referer)
    }
}

/** Fetches cover bytes; injectable so the cache/single-flight logic is testable on the JVM. */
internal fun interface CoverFetcher {
    fun fetch(address: String, referer: String): ByteArray?
}

/**
 * Memory -> disk -> single-flight network loader with a 60 s in-memory negative cache for failures.
 *
 * Bytes are only cached when [imageValidator] accepts them: a truncated/foreign disk file is
 * dropped, and an HTTP-200 error page from a misbehaving CDN is passed to Coil as before but not
 * stored, so the UI retry path can still download a fresh copy. Failures are cached for
 * [negativeTtlMs] only, never forever; successful images have no artificial expiry.
 */
internal class CoverLoader(
    private val cache: CoverCache,
    private val fetcher: CoverFetcher,
    private val imageValidator: (ByteArray) -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    private val negativeTtlMs: Long = NEGATIVE_CACHE_TTL_MS,
) {
    private val flights = ConcurrentHashMap<String, Flight>()
    private val negativeUntil = ConcurrentHashMap<String, Long>()

    fun peekMemory(address: String): ByteArray? = cache.memoryGet(address)

    fun load(address: String, referer: String, forceRefresh: Boolean = false): ByteArray? {
        cache.memoryGet(address)?.let { return it }

        if (forceRefresh) {
            negativeUntil.remove(address)
        } else {
            val now = clock()
            negativeUntil[address]?.let { blockedUntil ->
                if (blockedUntil > now) return null
                negativeUntil.remove(address, blockedUntil)
            }
        }

        cache.diskGet(address)?.let { bytes ->
            if (imageValidator(bytes)) {
                cache.memoryPut(address, bytes)
                return bytes
            }
            // Corrupted/foreign file on disk: drop it and fall through to the network.
            cache.invalidate(address)
        }

        val flight = Flight()
        val inFlight = flights.putIfAbsent(address, flight)
        if (inFlight != null) {
            inFlight.await()
            return inFlight.result
        }
        var result: ByteArray? = null
        try {
            val fetched = runCatching { fetcher.fetch(address, referer) }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
            result = fetched
            if (fetched != null) {
                negativeUntil.remove(address)
                // Never persist HTTP error bodies or unknown formats: keeps the retry path honest.
                if (imageValidator(fetched)) runCatching { cache.put(address, fetched) }
            } else {
                rememberNegative(address)
            }
        } finally {
            flight.result = result
            flights.remove(address, flight)
            flight.complete()
        }
        return result
    }

    private fun rememberNegative(address: String) {
        negativeUntil[address] = clock() + negativeTtlMs
        if (negativeUntil.size <= NEGATIVE_CACHE_MAX_ENTRIES) return
        val now = clock()
        for ((key, blockedUntil) in negativeUntil) {
            if (blockedUntil <= now) negativeUntil.remove(key, blockedUntil)
        }
        // Burst of failures inside one TTL window must not grow the map without bound.
        if (negativeUntil.size > NEGATIVE_CACHE_MAX_ENTRIES * 2) negativeUntil.clear()
    }

    private class Flight {
        private val latch = CountDownLatch(1)
        @Volatile var result: ByteArray? = null
        fun await() = latch.await()
        fun complete() = latch.countDown()
    }
}

private const val NEGATIVE_CACHE_TTL_MS = 60_000L
private const val NEGATIVE_CACHE_MAX_ENTRIES = 512
private const val ACCEPT_HEADER = "image/webp,image/apng,image/jpeg,image/png,image/*,*/*;q=0.8"
