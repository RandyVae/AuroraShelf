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
    val hasChapter: Boolean,
    val hasSubscriptionUpdates: Boolean,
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

                pendingMirrorsJson?.let { json ->
                    runCatching { engine.applyRemoteMirrors(json) }
                    pendingMirrorsJson = null
                }

                // Seed bundled starter plugins from assets/plugins/sources/index.json
                runCatching {
                    val indexJson = appContext.assets.open("plugins/sources/index.json")
                        .bufferedReader(Charsets.UTF_8)
                        .use { it.readText() }
                    val loader = object : BundledAssetLoader {
                        override fun loadAsset(name: String): ByteArray? = runCatching {
                            appContext.assets.open("plugins/sources/$name").use { it.readBytes() }
                        }.getOrNull()
                    }
                    val seeded = engine.loadBundledPlugins(indexJson, loader)
                    Log.i(TAG, "seeded bundled plugins count=$seeded")
                }.onFailure { err ->
                    Log.w(TAG, "failed to seed bundled plugins", err)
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

    fun checkOfficialUpdates(): Result<Pair<List<PluginUpdateCandidateInfo>, Boolean>> {
        val engine = engineRef ?: return Result.failure(IllegalStateException("AuroraCore 尚未就绪"))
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
                        key = row.optString("key"),
                        name = manifest.optString("name", row.optString("key")),
                        version = row.optString("version"),
                        origin = row.optString("origin"),
                        type = manifest.optString("type", "comic"),
                        category = row.optString("categoryOverride").ifBlank { manifest.optString("category", "other") },
                        description = manifest.optString("description"),
                        enabled = row.optBoolean("enabled", true),
                        domains = List(domainsArr.length()) { idx -> domainsArr.optString(idx) }.filter { it.isNotBlank() },
                        homepage = manifest.optString("homepage"),
                        sha256 = row.optString("sha256"),
                        hasSearch = caps.optBoolean("search", false),
                        hasFeed = caps.optBoolean("feed", false),
                        hasDetail = caps.optBoolean("detail", false),
                        hasVideos = caps.optBoolean("videos", false),
                        hasChapter = caps.optBoolean("chapter", false),
                        hasSubscriptionUpdates = caps.optBoolean("subscriptionUpdates", false),
                        linkPatterns = List(linksArr.length()) { idx -> linksArr.optString(idx) }.filter { it.isNotBlank() },
                        idPattern = manifest.optString("idPattern"),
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
