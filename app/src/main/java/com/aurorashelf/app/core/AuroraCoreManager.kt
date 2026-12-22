package com.aurorashelf.app.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.aurorashelf.app.BuildConfig
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import uniffi.aurora_core.AuroraCoreEngine
import uniffi.aurora_core.BundledAssetLoader
import uniffi.aurora_core.FfiTagSuggestion
import uniffi.aurora_core.FfiWorkReference

data class InstalledPluginInfo(
    val key: String,
    val name: String,
    val version: String,
    val origin: String,
    val type: String,
    val category: String,
    val description: String,
    val enabled: Boolean,
    val domains: List<String>,
    val homepage: String,
    val sha256: String,
    val hasSearch: Boolean,
    val hasFeed: Boolean,
    val hasDetail: Boolean,
    val hasVideos: Boolean,
    val hasWebVideo: Boolean = false,
    val hasChapter: Boolean,
    val hasSubscriptionUpdates: Boolean,
    val hasMetadataSearch: Boolean = false,
    val hasRankings: Boolean = false,
    val hasReverseSearch: Boolean = false,
    val hasTextChapter: Boolean = false,
    val hasOnlineGame: Boolean = false,
    val hasGameResources: Boolean = false,
    val hasAlbum: Boolean = false,
    val metadataOnly: Boolean = false,
    val reverseSearchOnly: Boolean = false,
    val rankingsJson: String = "[]",
    val feedsJson: String = "[]",
    val subscriptionDimensionsJson: String = "[]",
    val settingsSchemaJson: String = "[]",
    val imageHeadersJson: String = "{}",
    val linkPatterns: List<String>,
    val idPattern: String,
    val confirmationRuleJson: String?,
)

data class PluginUpdateCandidateInfo(
    val key: String,
    val name: String,
    val currentVersion: String,
    val newVersion: String,
    val sha256: String,
    val downloadUrls: List<String>,
    val channel: String,
    val withdrawn: Boolean,
    val compatible: Boolean,
)

data class ThirdPartyRepoEntry(
    val key: String,
    val name: String,
    val version: String,
    val description: String,
    val sha256: String,
    val url: String,
)

internal fun JSONObject.optNonNullString(key: String, fallback: String = ""): String =
    if (isNull(key)) fallback else optString(key, fallback)

/**
 * Thread-safe Android host manager for the clean-room Rust `AuroraCoreEngine`.
 * Initializes asynchronously off the main thread so cold start stays instant.
 */
object AuroraCoreManager {
    private const val TAG = "AuroraCoreManager"
    private const val KEYSTORE_ALIAS = "aurora_core_master_key_v1"
    private const val KEY_PREFS = "aurora_core_key_store"
    private const val KEY_BLOB = "wrapped_device_key_v1"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var engineRef: AuroraCoreEngine? = null

    @Volatile
    private var appContextRef: Context? = null

    @Volatile
    private var pendingMirrorsJson: String? = null

    private val _isReady = MutableStateFlow(false)
    val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    private val _plugins = MutableStateFlow<List<InstalledPluginInfo>>(emptyList())
    val plugins: StateFlow<List<InstalledPluginInfo>> = _plugins.asStateFlow()

    private val _adultConfirmed = MutableStateFlow(false)
    val adultConfirmed: StateFlow<Boolean> = _adultConfirmed.asStateFlow()

    private val _aggregateExcluded = MutableStateFlow<Set<String>>(emptySet())
    val aggregateExcluded: StateFlow<Set<String>> = _aggregateExcluded.asStateFlow()

    private val _updateCount = MutableStateFlow(0)
    val updateCount: StateFlow<Int> = _updateCount.asStateFlow()

    fun initialize(context: Context) {
        if (engineRef != null) return
        val appContext = context.applicationContext
        appContextRef = appContext
        scope.launch {
            runCatching {
                val deviceKey = loadOrCreateDeviceKey(appContext)
                val dataDir = File(appContext.filesDir, "aurora_core").apply { mkdirs() }
                val engine = AuroraCoreEngine.open(
                    dataDir = dataDir.absolutePath,
                    deviceKey = deviceKey,
                    appVersion = BuildConfig.VERSION_NAME,
                )
                engineRef = engine
                syncSystemProxy(engine)

                pendingMirrorsJson?.let { json ->
                    runCatching { engine.applyRemoteMirrors(json) }
                    pendingMirrorsJson = null
                }

                // Seed all 3 script channels (sources, metadata, reverse-search)
                for (channel in listOf("sources", "metadata", "reverse-search")) {
                    runCatching {
                        val indexJson = appContext.assets.open("plugins/$channel/index.json")
                            .bufferedReader(Charsets.UTF_8)
                            .use { it.readText() }
                        val loader = object : BundledAssetLoader {
                            override fun loadAsset(name: String): ByteArray? = runCatching {
                                appContext.assets.open("plugins/$channel/$name").use { it.readBytes() }
                            }.getOrNull()
                        }
                        val seeded = engine.loadBundledChannel(channel, indexJson, loader)
                        Log.i(TAG, "seeded bundled channel=$channel count=$seeded")
                    }.onFailure { err ->
                        Log.w(TAG, "failed to seed bundled channel=$channel", err)
                    }
                }

                // Load bundled tag translation dictionary
                runCatching {
                    val dictJson = appContext.assets.open("plugins/tag-translations/zh-Hans-core.json")
                        .bufferedReader(Charsets.UTF_8)
                        .use { it.readText() }
                    val loaded = engine.loadTagDictionary(dictJson)
                    Log.i(TAG, "loaded tag dictionary entries=$loaded")
                }.onFailure { err ->
                    Log.w(TAG, "failed to load tag dictionary", err)
                }

                _adultConfirmed.value = engine.isAdultConfirmed()
                _aggregateExcluded.value = engine.getAggregateExcluded().toSet()
                refreshPluginsInternal(engine)
                _isReady.value = true
                Log.i(TAG, "AuroraCore initialized cleanly")
            }.onFailure { err ->
                Log.e(TAG, "AuroraCore init failed", err)
            }
        }
    }

    fun engineOrNull(): AuroraCoreEngine? = engineRef

    fun applyRemoteMirrors(mirrorsJson: String) {
        val engine = engineRef
        if (engine == null) {
            pendingMirrorsJson = mirrorsJson
            return
        }
        runCatching { engine.applyRemoteMirrors(mirrorsJson) }
    }

    fun refreshPlugins() {
        val engine = engineRef ?: return
        scope.launch { refreshPluginsInternal(engine) }
    }

    private fun refreshPluginsInternal(engine: AuroraCoreEngine) {
        runCatching {
            val raw = engine.listPlugins()
            _plugins.value = parseInstalledPlugins(raw)
        }.onFailure { err ->
            Log.w(TAG, "listPlugins failed", err)
        }
    }

    fun setPluginEnabled(key: String, enabled: Boolean) {
        val engine = engineRef ?: return
        scope.launch {
            runCatching {
                engine.setPluginEnabled(key, enabled)
                refreshPluginsInternal(engine)
            }
        }
    }

    fun savePluginSettings(key: String, settingsJson: String): Result<Unit> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        return runCatching { engine.savePluginSettings(key, settingsJson) }
    }

    fun getPluginSettings(key: String): String {
        val engine = engineRef ?: return "{}"
        return runCatching { engine.getPluginSettings(key) }.getOrDefault("{}")
    }

    fun importSiteCookies(key: String, siteUrl: String, cookieHeader: String): Result<Unit> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        val rawKey = key.removePrefix("plugin:")
        return runCatching { engine.importSiteCookies(rawKey, siteUrl, cookieHeader) }
    }

    fun clearSiteCookies(key: String): Result<Unit> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        val rawKey = key.removePrefix("plugin:")
        return runCatching { engine.clearSiteCookies(rawKey) }
    }

    fun setAdultConfirmed(confirmed: Boolean) {
        val engine = engineRef ?: return
        runCatching {
            engine.setAdultConfirmed(confirmed)
            _adultConfirmed.value = confirmed
        }
    }

    fun ageConfirmationCheckScript(): String? {
        val engine = engineRef ?: return null
        return runCatching {
            JSONObject(engine.ageConfirmationScripts()).optString("checkAndSubmit").takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    fun detectSystemProxyUrl(): String? {
        fun formatHost(raw: String): String =
            if (raw.contains(':') && !raw.startsWith('[')) "[$raw]" else raw

        val ctx = appContextRef
        if (ctx != null) {
            runCatching {
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                val proxy = cm?.defaultProxy
                val host = proxy?.host?.trim().orEmpty()
                val port = proxy?.port ?: -1
                if (host.isNotEmpty() && port in 1..65535) {
                    return "http://${formatHost(host)}:$port"
                }
            }
        }
        for (prefix in listOf("https", "http")) {
            val host = System.getProperty("$prefix.proxyHost")?.trim().orEmpty()
            val port = System.getProperty("$prefix.proxyPort")?.trim()?.toIntOrNull() ?: -1
            if (host.isNotEmpty() && port in 1..65535) {
                return "http://${formatHost(host)}:$port"
            }
        }
        return null
    }

    private fun syncSystemProxy(engine: AuroraCoreEngine) {
        runCatching { engine.setRuntimeProxy(detectSystemProxyUrl()) }
    }

    fun getManualProxy(): String =
        engineRef?.let { runCatching { it.getNetworkProxy() }.getOrNull() }.orEmpty()

    fun setManualProxy(proxyUrl: String?): Result<Unit> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        val clean = proxyUrl?.trim()?.takeIf { it.isNotEmpty() }
        return runCatching { engine.setNetworkProxy(clean) }
    }

    fun checkOfficialUpdates(): Result<Pair<List<PluginUpdateCandidateInfo>, Boolean>> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        syncSystemProxy(engine)
        return runCatching {
            val doc = JSONObject(engine.checkPluginUpdates())
            val incomplete = doc.optBoolean("incomplete", true)
            val arr = doc.optJSONArray("candidates") ?: JSONArray()
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val urlsArr = o.optJSONArray("downloadUrls") ?: JSONArray()
                    val urls = List(urlsArr.length()) { idx -> urlsArr.optString(idx) }.filter { it.isNotBlank() }
                    add(
                        PluginUpdateCandidateInfo(
                            key = o.optString("key"),
                            name = o.optString("name"),
                            currentVersion = o.optString("currentVersion"),
                            newVersion = o.optString("newVersion"),
                            sha256 = o.optString("sha256"),
                            downloadUrls = urls,
                            channel = o.optString("channel"),
                            withdrawn = o.optBoolean("withdrawn", false),
                            compatible = o.optBoolean("compatible", false),
                        ),
                    )
                }
            }
            _updateCount.value = list.count { it.compatible && !it.withdrawn }
            list to incomplete
        }
    }

    fun fetchThirdPartyRepo(repoUrl: String): Result<List<ThirdPartyRepoEntry>> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        syncSystemProxy(engine)
        return runCatching {
            val arr = JSONArray(engine.fetchThirdPartyRepository(repoUrl))
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val url = o.optString("url")
                    if (url.isBlank()) continue
                    add(
                        ThirdPartyRepoEntry(
                            key = o.optString("key"),
                            name = o.optString("name"),
                            version = o.optString("version"),
                            description = o.optString("description"),
                            sha256 = o.optString("sha256"),
                            url = url,
                        ),
                    )
                }
            }
        }
    }

    fun previewAndInstall(
        urls: List<String>,
        expectedSha256: String?,
        repositoryUrl: String?,
        origin: String,
    ): Result<String> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        syncSystemProxy(engine)
        return runCatching {
            val preview = JSONObject(engine.previewPluginUrl(urls, expectedSha256, repositoryUrl, origin))
            if (!preview.optBoolean("compatible", false)) {
                throw IllegalStateException("该插件不兼容当前客户端版本 (${BuildConfig.VERSION_NAME})")
            }
            val token = preview.getString("previewToken")
            engine.installPreviewedPlugin(token)
            refreshPluginsInternal(engine)
            "${preview.optString("name")} v${preview.optString("version")}"
        }
    }

    fun uninstallPlugin(key: String, markWithdrawn: Boolean): Result<Unit> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        return runCatching {
            engine.uninstallPlugin(key, markWithdrawn)
            refreshPluginsInternal(engine)
        }
    }

    fun browsePlugin(key: String, method: String, argsJson: String): Result<JSONObject> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        syncSystemProxy(engine)
        return runCatching { JSONObject(engine.browsePlugin(key, method, argsJson)) }
    }

    fun matchWorkReferences(catalogJson: String, query: String, domain: String, linksOnly: Boolean): List<FfiWorkReference> {
        val engine = engineRef ?: return emptyList()
        return runCatching { engine.matchWorkReferences(catalogJson, query, domain, linksOnly) }.getOrDefault(emptyList())
    }

    fun suggestTags(query: String, limit: Int = 12): List<FfiTagSuggestion> {
        val engine = engineRef ?: return emptyList()
        if (query.isBlank()) return emptyList()
        return runCatching { engine.suggestTags(query, limit.toUInt()) }.getOrDefault(emptyList())
    }

    fun getBlockRulesJson(): String {
        val engine = engineRef ?: return "{}"
        return runCatching { engine.getBlockRules() }.getOrDefault("{}")
    }

    fun saveBlockRulesJson(json: String): Result<Unit> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        return runCatching { engine.saveBlockRules(json) }
    }

    fun blockedIdsForWorks(worksJson: String): Set<String> {
        val engine = engineRef ?: return emptySet()
        return runCatching {
            val out = JSONObject(engine.filterWorksJson(worksJson))
            val arr = out.optJSONArray("blockedIds") ?: return@runCatching emptySet()
            buildSet {
                for (i in 0 until arr.length()) add(arr.optString(i))
            }
        }.getOrDefault(emptySet())
    }

    fun getAggregateExcluded(): Set<String> = _aggregateExcluded.value

    fun setAggregateExcluded(keys: Set<String>) {
        val engine = engineRef ?: return
        runCatching {
            engine.setAggregateExcluded(keys.sorted())
            _aggregateExcluded.value = keys
        }
    }

    fun recordSearchHistory(bucket: String, keyword: String) {
        val engine = engineRef ?: return
        scope.launch { runCatching { engine.recordSearchHistory(bucket, keyword) } }
    }

    fun getSearchHistory(bucket: String, limit: Int = 15): List<String> {
        val engine = engineRef ?: return emptyList()
        return runCatching { engine.getSearchHistory(bucket, limit.toUInt()) }.getOrDefault(emptyList())
    }

    fun clearSearchHistory(bucket: String) {
        val engine = engineRef ?: return
        scope.launch { runCatching { engine.clearSearchHistory(bucket) } }
    }

    // ---- Phase 2–4: Subscriptions & Series Tracking ----

    fun upsertSubscription(source: String, dimension: String, target: String, label: String, notify: Boolean): Result<String> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        return runCatching { engine.upsertSubscription(source, dimension, target, label, notify) }
    }

    fun listSubscriptionsJson(): String =
        engineRef?.let { runCatching { it.listSubscriptionsJson() }.getOrNull() } ?: "[]"

    fun setSubscriptionFlags(identity: String, enabled: Boolean, notify: Boolean): Result<Unit> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        return runCatching { engine.setSubscriptionFlags(identity, enabled, notify) }
    }

    fun deleteSubscription(identity: String): Result<Unit> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        return runCatching { engine.deleteSubscription(identity) }
    }

    fun runDueSubscriptions(forceAll: Boolean = true, intervalMinutes: Int = 60, workerId: String = "android-ui"): Result<JSONObject> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        syncSystemProxy(engine)
        return runCatching { JSONObject(engine.runDueSubscriptionsJson(forceAll, intervalMinutes.toUInt(), workerId)) }
    }

    fun listSubscriptionEventsJson(unreadOnly: Boolean = false, limit: Int = 60, beforeMs: Long = 0L): String =
        engineRef?.let { runCatching { it.listSubscriptionEventsJson(unreadOnly, limit.toUInt(), beforeMs) }.getOrNull() } ?: "[]"

    fun unreadSubscriptionCount(): Int =
        engineRef?.let { runCatching { it.unreadSubscriptionCount().toInt() }.getOrDefault(0) } ?: 0

    fun markSubscriptionEventRead(eventKey: String) {
        engineRef?.let { runCatching { it.markSubscriptionEventRead(eventKey) } }
    }

    fun markAllSubscriptionEventsRead() {
        engineRef?.let { runCatching { it.markAllSubscriptionEventsRead() } }
    }

    fun popUndeliveredNotificationsJson(limit: Int = 10): String =
        engineRef?.let { runCatching { it.popUndeliveredNotificationsJson(limit.toUInt()) }.getOrNull() } ?: "[]"

    fun upsertLibraryTrack(
        sourceKey: String,
        workId: String,
        title: String,
        coverUrl: String,
        mediaKind: String,
        knownChapterCount: Long,
        latestChapterId: String,
        latestChapterTitle: String,
        autoCache: Boolean,
    ): Result<String> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        return runCatching {
            engine.upsertLibraryTrack(
                sourceKey, workId, title, coverUrl, mediaKind,
                knownChapterCount, latestChapterId, latestChapterTitle, autoCache,
            )
        }
    }

    fun listLibraryTracksJson(): String =
        engineRef?.let { runCatching { it.listLibraryTracksJson() }.getOrNull() } ?: "[]"

    fun removeLibraryTrack(trackKey: String) {
        engineRef?.let { runCatching { it.removeLibraryTrack(trackKey) } }
    }

    fun markLibraryTrackRead(trackKey: String) {
        engineRef?.let { runCatching { it.markLibraryTrackRead(trackKey) } }
    }

    fun setLibraryTrackAutoCache(trackKey: String, autoCache: Boolean) {
        engineRef?.let { runCatching { it.setLibraryTrackAutoCache(trackKey, autoCache) } }
    }

    // ---- Phase 2: Multi-Engine Reverse Search (with EXIF-stripped JPEG resize) ----

    fun stripExifAndEncodeJpegBase64(context: Context, uri: android.net.Uri, maxEdge: Int = 1280): Result<String> = runCatching {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException("无法读取图片")
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > maxEdge * 2 || bounds.outHeight / sample > maxEdge * 2) sample *= 2
        val rawBmp = android.graphics.BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            android.graphics.BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: throw IllegalStateException("图片解码失败")
        val scale = minOf(1f, maxEdge.toFloat() / maxOf(rawBmp.width, rawBmp.height).coerceAtLeast(1))
        val scaled = if (scale < 1f) {
            android.graphics.Bitmap.createScaledBitmap(
                rawBmp, (rawBmp.width * scale).toInt().coerceAtLeast(1), (rawBmp.height * scale).toInt().coerceAtLeast(1), true,
            )
        } else {
            rawBmp
        }
        val out = java.io.ByteArrayOutputStream()
        scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 86, out)
        if (scaled !== rawBmp) scaled.recycle()
        rawBmp.recycle()
        Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    fun runReverseSearchAllJson(imageBase64: String, mimeType: String = "image/jpeg"): Result<JSONArray> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        syncSystemProxy(engine)
        return runCatching { JSONArray(engine.runReverseSearchAllJson(imageBase64, mimeType)) }
    }

    // ---- Phase 3 & 4: HLS / Lyrics / Novels / Tavern / Downloads / CBZ / PDF / `.ngbak` ----

    fun parseHlsMediaPlaylistJson(baseUrl: String, m3u8Text: String): String =
        engineRef?.let { runCatching { it.parseHlsMediaPlaylistJson(baseUrl, m3u8Text) }.getOrNull() } ?: "{}"

    fun parseTimedLyricsJson(rawText: String): String =
        engineRef?.let { runCatching { it.parseTimedLyricsJson(rawText) }.getOrNull() } ?: "[]"

    fun saveNovelProgress(
        sourceKey: String, workId: String, title: String, chapterId: String,
        chapterTitle: String, chapterIndex: Long, charOffset: Long,
    ) {
        engineRef?.let {
            runCatching { it.saveNovelProgress(sourceKey, workId, title, chapterId, chapterTitle, chapterIndex, charOffset) }
        }
    }

    fun listRecentNovelsJson(limit: Int = 30): String =
        engineRef?.let { runCatching { it.listRecentNovelsJson(limit.toUInt()) }.getOrNull() } ?: "[]"

    fun addNovelBookmark(
        workKey: String, chapterId: String, chapterTitle: String,
        charOffset: Long, snippet: String, note: String,
    ): Result<String> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        return runCatching { engine.addNovelBookmark(workKey, chapterId, chapterTitle, charOffset, snippet, note) }
    }

    fun listNovelBookmarksJson(workKey: String? = null): String =
        engineRef?.let { runCatching { it.listNovelBookmarksJson(workKey) }.getOrNull() } ?: "[]"

    fun deleteNovelBookmark(bookmarkId: String) {
        engineRef?.let { runCatching { it.deleteNovelBookmark(bookmarkId) } }
    }

    fun importTavernCardBytes(cardIdHint: String, rawBytes: ByteArray): Result<JSONObject> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        return runCatching { JSONObject(engine.importTavernCardBytes(cardIdHint, rawBytes)) }
    }

    fun listTavernCardsJson(): String =
        engineRef?.let { runCatching { it.listTavernCardsJson() }.getOrNull() } ?: "[]"

    fun deleteTavernCard(cardId: String) {
        engineRef?.let { runCatching { it.deleteTavernCard(cardId) } }
    }

    fun saveTavernSession(sessionId: String, cardId: String, title: String, userName: String, messagesJson: String) {
        engineRef?.let { runCatching { it.saveTavernSession(sessionId, cardId, title, userName, messagesJson) } }
    }

    fun listTavernSessionsJson(cardId: String? = null): String =
        engineRef?.let { runCatching { it.listTavernSessionsJson(cardId) }.getOrNull() } ?: "[]"

    fun deleteTavernSession(sessionId: String) {
        engineRef?.let { runCatching { it.deleteTavernSession(sessionId) } }
    }

    fun buildTavernPromptJson(cardJson: String, historyJson: String, userName: String, maxChars: Int = 16000): Result<String> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        return runCatching { engine.buildTavernPromptJson(cardJson, historyJson, userName, maxChars.toUInt()) }
    }

    fun getDownloadConcurrency(): Triple<Int, Int, Int> {
        val raw = engineRef?.let { runCatching { it.getDownloadConcurrencyJson() }.getOrNull() } ?: "{}"
        val o = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        return Triple(
            o.optInt("maxActiveSites", 3).coerceIn(1, 8),
            o.optInt("maxTasksPerSite", 2).coerceIn(1, 8),
            o.optInt("maxPagesPerComic", 4).coerceIn(1, 8),
        )
    }

    fun setDownloadConcurrency(sites: Int, tasksPerSite: Int, pagesPerComic: Int) {
        engineRef?.let {
            runCatching { it.setDownloadConcurrency(sites.toUInt(), tasksPerSite.toUInt(), pagesPerComic.toUInt()) }
        }
    }

    fun exportCbz(pagePaths: List<String>, comicInfoXml: String, outputPath: String): Result<Long> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        return runCatching { engine.exportCbzFromFiles(pagePaths, comicInfoXml, outputPath).toLong() }
    }

    fun importCbz(cbzPath: String, destDir: String): Result<JSONObject> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        return runCatching { JSONObject(engine.importCbzToDir(cbzPath, destDir)) }
    }

    fun exportPdfFromImages(imagePaths: List<String>, outputFile: File): Result<Long> = runCatching {
        val pdf = android.graphics.pdf.PdfDocument()
        try {
            imagePaths.forEachIndexed { idx, path ->
                val bmp = android.graphics.BitmapFactory.decodeFile(path) ?: return@forEachIndexed
                val pageInfo = android.graphics.pdf.PdfDocument.PageInfo.Builder(bmp.width.coerceAtLeast(1), bmp.height.coerceAtLeast(1), idx + 1).create()
                val page = pdf.startPage(pageInfo)
                page.canvas.drawBitmap(bmp, 0f, 0f, null)
                pdf.finishPage(page)
                bmp.recycle()
            }
            outputFile.outputStream().use { pdf.writeTo(it) }
            outputFile.length()
        } finally {
            pdf.close()
        }
    }

    fun exportNgbakBytes(passphrase: String, includeCookies: Boolean, hostPayloadJson: String = "{}"): Result<ByteArray> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        return runCatching { engine.exportNgbakBytes(passphrase, includeCookies, hostPayloadJson) }
    }

    fun importNgbakBytes(blob: ByteArray, passphrase: String, merge: Boolean): Result<JSONObject> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
        return runCatching { JSONObject(engine.importNgbakBytes(blob, passphrase, merge)) }
    }

    fun uploadCloudBackup(bearerToken: String, ngbakBytes: ByteArray): Result<JSONObject> = runCatching {
        val client = OkHttpClient.Builder().build()
        val body = ngbakBytes.toRequestBody("application/json; charset=utf-8".toMediaType())
        val req = Request.Builder()
            .url("https://bananarey.us/api/backup/cloud")
            .header("Authorization", "Bearer $bearerToken")
            .put(body)
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException("云端备份上传失败 HTTP ${resp.code}")
            JSONObject(raw)
        }
    }

    fun downloadCloudBackup(bearerToken: String): Result<ByteArray> = runCatching {
        val client = OkHttpClient.Builder().build()
        val req = Request.Builder()
            .url("https://bananarey.us/api/backup/cloud")
            .header("Authorization", "Bearer $bearerToken")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("云端备份拉取失败 HTTP ${resp.code}")
            resp.body?.bytes() ?: throw IllegalStateException("空响应")
        }
    }

    fun deleteCloudBackup(bearerToken: String): Result<Unit> = runCatching {
        val client = OkHttpClient.Builder().build()
        val req = Request.Builder()
            .url("https://bananarey.us/api/backup/cloud")
            .header("Authorization", "Bearer $bearerToken")
            .delete()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("云端备份删除失败 HTTP ${resp.code}")
        }
    }

    fun callOpenAiCompatibleChat(endpointUrl: String, apiKey: String, model: String, messagesJson: String): Result<String> = runCatching {
        require(endpointUrl.startsWith("https://", ignoreCase = true)) { "仅允许 HTTPS 接口地址" }
        val payload = JSONObject()
            .put("model", model.ifBlank { "gpt-4o-mini" })
            .put("messages", JSONArray(messagesJson))
            .put("stream", false)
        val client = OkHttpClient.Builder().build()
        val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val req = Request.Builder()
            .url(endpointUrl)
            .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey") }
            .post(body)
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException("模型接口返回 HTTP ${resp.code}")
            val json = JSONObject(raw)
            json.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                ?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("模型返回内容为空")
        }
    }

    private fun parseInstalledPlugins(rawJson: String): List<InstalledPluginInfo> {
        val arr = JSONArray(rawJson)
        return buildList {
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val manifest = runCatching { JSONObject(row.optString("manifestJson", "{}")) }.getOrDefault(JSONObject())
                val caps = manifest.optJSONObject("capabilities") ?: JSONObject()
                val domainsArr = manifest.optJSONArray("domains") ?: JSONArray()
                val linksArr = manifest.optJSONArray("linkPatterns") ?: JSONArray()
                val confObj = manifest.optJSONObject("network")?.optJSONObject("confirmation")
                add(
                    InstalledPluginInfo(
                        key = row.optNonNullString("key"),
                        name = manifest.optNonNullString("name", row.optNonNullString("key")),
                        version = row.optNonNullString("version"),
                        origin = row.optNonNullString("origin"),
                        type = manifest.optNonNullString("type", "comic"),
                        category = row.optNonNullString("categoryOverride").ifBlank { manifest.optNonNullString("category", "other") },
                        description = manifest.optNonNullString("description"),
                        enabled = row.optBoolean("enabled", true),
                        domains = List(domainsArr.length()) { idx -> domainsArr.optString(idx) }.filter { it.isNotBlank() && it != "null" },
                        homepage = manifest.optNonNullString("homepage"),
                        sha256 = row.optNonNullString("sha256"),
                        hasSearch = caps.optBoolean("search", false),
                        hasFeed = caps.optBoolean("feed", false),
                        hasDetail = caps.optBoolean("detail", false),
                        hasVideos = caps.optBoolean("videos", false),
                        hasWebVideo = caps.optBoolean("webVideo", false),
                        hasChapter = caps.optBoolean("chapter", false),
                        hasSubscriptionUpdates = caps.optBoolean("subscriptionUpdates", false),
                        hasMetadataSearch = caps.optBoolean("metadataSearch", false),
                        hasRankings = caps.optBoolean("rankings", false),
                        hasReverseSearch = caps.optBoolean("reverseSearch", false),
                        hasTextChapter = caps.optBoolean("textChapter", false),
                        hasOnlineGame = caps.optBoolean("onlineGame", false),
                        hasGameResources = caps.optBoolean("gameResources", false),
                        hasAlbum = caps.optBoolean("album", false),
                        metadataOnly = manifest.optBoolean("metadataOnly", false),
                        reverseSearchOnly = manifest.optBoolean("reverseSearchOnly", false),
                        rankingsJson = (manifest.optJSONArray("rankings") ?: JSONArray()).toString(),
                        feedsJson = (manifest.optJSONArray("feeds") ?: JSONArray()).toString(),
                        subscriptionDimensionsJson = (manifest.optJSONObject("updateSubscriptions")?.optJSONArray("dimensions") ?: JSONArray()).toString(),
                        settingsSchemaJson = (manifest.optJSONArray("settings") ?: JSONArray()).toString(),
                        imageHeadersJson = (manifest.optJSONObject("imageHeaders") ?: JSONObject()).toString(),
                        linkPatterns = List(linksArr.length()) { idx -> linksArr.optString(idx) }.filter { it.isNotBlank() && it != "null" },
                        idPattern = manifest.optNonNullString("idPattern"),
                        confirmationRuleJson = confObj?.toString(),
                    ),
                )
            }
        }
    }

    private fun loadOrCreateDeviceKey(context: Context): ByteArray {
        val prefs = context.getSharedPreferences(KEY_PREFS, Context.MODE_PRIVATE)
        val masterKey = getOrCreateKeystoreKey()
        val stored = prefs.getString(KEY_BLOB, null)
        if (!stored.isNullOrBlank()) {
            val decoded = Base64.decode(stored, Base64.NO_WRAP)
            if (decoded.size > 12) {
                val iv = decoded.copyOfRange(0, 12)
                val ct = decoded.copyOfRange(12, decoded.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(128, iv))
                val rawKey = runCatching { cipher.doFinal(ct) }.getOrNull()
                if (rawKey != null && rawKey.size == 32) return rawKey
            }
        }
        val freshKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, masterKey)
        val iv = cipher.iv
        val ct = cipher.doFinal(freshKey)
        val blob = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, blob, 0, iv.size)
        System.arraycopy(ct, 0, blob, iv.size, ct.size)
        prefs.edit().putString(KEY_BLOB, Base64.encodeToString(blob, Base64.NO_WRAP)).apply()
        return freshKey
    }

    private fun getOrCreateKeystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return kg.generateKey()
    }
}
