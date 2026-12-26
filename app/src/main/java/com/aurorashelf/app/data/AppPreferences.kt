package com.aurorashelf.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.aurorashelf.app.model.ComicSummary
import com.aurorashelf.app.model.ContentSourceCatalog
import com.aurorashelf.app.model.ForumPost
import com.aurorashelf.app.model.LiveItem
import com.aurorashelf.app.model.VideoItem
import java.net.URI
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class ThemeMode(val storageKey: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "浅色模式"),
    DARK("dark", "深色模式");

    companion object {
        fun fromStorage(raw: String?): ThemeMode =
            entries.firstOrNull { it.storageKey.equals(raw?.trim(), ignoreCase = true) } ?: SYSTEM
    }
}

class AppPreferences internal constructor(
    private val preferences: SharedPreferences,
    private val sharedThemeFlow: MutableStateFlow<ThemeMode>? = null,
) {
    constructor(context: Context) : this(
        preferences = context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
        sharedThemeFlow = globalThemeModeFlow(context.applicationContext),
    )

    private val localThemeFlow = MutableStateFlow(
        ThemeMode.fromStorage(preferences.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.storageKey)),
    )

    val themeModeFlow: StateFlow<ThemeMode>
        get() = (sharedThemeFlow ?: localThemeFlow).asStateFlow()

    @Volatile
    private var lastSavedVideosJson: String? = null

    @Volatile
    private var lastSavedVideosList: List<VideoItem> = emptyList()

    private val progressLock = Any()

    fun cachedFeed(): CachedFeed? = runCatching {
        decodeFeedCache(preferences.getString(KEY_FEED_CACHE, "").orEmpty())
    }.getOrNull()

    /**
     * Persist the last successfully loaded first page so the next cold start can paint
     * immediately instead of waiting for the network.
     */
    fun saveFeedCache(sourceUrl: String, categoryPath: String, videos: List<VideoItem>) {
        val feed = CachedFeed(
            sourceUrl = normalizeBaseUrl(sourceUrl),
            categoryPath = categoryPath,
            videos = videos.distinctBy(VideoItem::id).take(MAX_FEED_CACHE_ITEMS),
            savedAtMillis = System.currentTimeMillis(),
        )
        preferences.edit { putString(KEY_FEED_CACHE, encodeFeedCache(feed)) }
    }

    /** Forum first-page snapshot for instant first paint; ignored when older than 12 h. */
    fun cachedForumFirstPage(): CachedForum? = runCatching {
        decodeForumCache(preferences.getString(KEY_FORUM_CACHE, "").orEmpty())
    }.getOrNull()?.takeIf { isForumCacheFresh(it.savedAtMillis) }

    /**
     * Persist the last successfully loaded first forum page. The next visit paints it immediately
     * and then refreshes from the network; a failed refresh keeps the snapshot on screen.
     */
    fun saveForumFirstPage(posts: List<ForumPost>) {
        val retained = posts
            .filter { it.sourceId.isNotBlank() && it.id.isNotBlank() }
            .distinctBy { it.sourceId to it.id }
            .take(MAX_FORUM_CACHE_ITEMS)
        if (retained.isEmpty()) return
        val cache = CachedForum(posts = retained, savedAtMillis = System.currentTimeMillis())
        preferences.edit { putString(KEY_FORUM_CACHE, encodeForumCache(cache)) }
    }

    /** Comic first-page snapshot for instant first paint; ignored when older than 12 h. */
    fun cachedComicFeed(sourceId: String, categoryId: String): CachedComic? = runCatching {
        decodeComicCache(preferences.getString(KEY_COMIC_CACHE, "").orEmpty())
    }.getOrNull()?.takeIf {
        it.sourceId == sourceId && it.categoryId == categoryId && isComicCacheFresh(it.savedAtMillis)
    }

    fun saveComicFeed(sourceId: String, categoryId: String, comics: List<ComicSummary>) {
        val retained = comics.distinctBy { it.sourceId to it.id }.take(MAX_COMIC_CACHE_ITEMS)
        if (retained.isEmpty()) return
        val cache = CachedComic(sourceId, categoryId, retained, System.currentTimeMillis())
        preferences.edit { putString(KEY_COMIC_CACHE, encodeComicCache(cache)) }
    }

    /** Live streams first-page snapshot for instant first paint; ignored when older than 12 h. */
    fun cachedLiveFeed(sourceId: String, category: String): CachedLive? = runCatching {
        decodeLiveCache(preferences.getString(KEY_LIVE_CACHE, "").orEmpty())
    }.getOrNull()?.takeIf {
        it.sourceId == sourceId && it.category == category && isLiveCacheFresh(it.savedAtMillis)
    }

    fun saveLiveFeed(sourceId: String, category: String, items: List<LiveItem>) {
        val retained = items.distinctBy(LiveItem::id).take(MAX_LIVE_CACHE_ITEMS)
        if (retained.isEmpty()) return
        val cache = CachedLive(sourceId, category, retained, System.currentTimeMillis())
        preferences.edit { putString(KEY_LIVE_CACHE, encodeLiveCache(cache)) }
    }

    /** Removes legacy single-slot feed JSON blobs from SharedPreferences after SourceSnapshotStore is active. */
    fun pruneLegacyFeedBlobsIfMigrated() {
        val hasAny = preferences.contains(KEY_FEED_CACHE) ||
            preferences.contains(KEY_FORUM_CACHE) ||
            preferences.contains(KEY_COMIC_CACHE) ||
            preferences.contains(KEY_LIVE_CACHE)
        if (!hasAny) return
        preferences.edit {
            remove(KEY_FEED_CACHE)
            remove(KEY_FORUM_CACHE)
            remove(KEY_COMIC_CACHE)
            remove(KEY_LIVE_CACHE)
        }
    }

    fun savedVideos(): List<VideoItem> = runCatching {
        val raw = preferences.getString("saved_videos", "[]").orEmpty()
        if (raw == lastSavedVideosJson) {
            return@runCatching lastSavedVideosList
        }
        decodeSavedVideos(raw).also { decoded ->
            lastSavedVideosJson = raw
            lastSavedVideosList = decoded
        }
    }.getOrElse {
        android.util.Log.w("AppPreferences", "Saved library could not be decoded", it)
        emptyList()
    }

    fun saveVideo(video: VideoItem) {
        if (video.id.startsWith("demo-")) return
        val retainedIds = favoriteIds() + historyIds()
        val records = (listOf(video) + savedVideos())
            .distinctBy { compositeVideoKey(it) }
            .filter { matchesVideoKey(retainedIds, it) }
        persistSavedVideoList(records)
    }

    private fun persistSavedVideoList(records: List<VideoItem>) {
        val array = JSONArray()
        records.forEach { item ->
            array.put(JSONObject().apply {
                put("id", item.id); put("title", item.title); put("author", item.author)
                put("duration", item.duration); put("views", item.views); put("pageUrl", item.pageUrl)
                put("thumbnailUrl", item.thumbnailUrl.orEmpty())
            })
        }
        val encoded = array.toString()
        lastSavedVideosJson = encoded
        lastSavedVideosList = records
        preferences.edit { putString("saved_videos", encoded) }
    }

    var sourceUrl: String
        // Migrate the old default or empty-address demo setting to the latest default source without erasing favorites/history.
        get() {
            val raw = preferences.getString(KEY_SOURCE_URL, null)
            if (raw.isNullOrBlank()) {
                return DEFAULT_SOURCE
            }
            return normalizeBaseUrl(raw).ifBlank { DEFAULT_SOURCE }
        }
        set(value) = preferences.edit { putString(KEY_SOURCE_URL, normalizeBaseUrl(value).ifBlank { DEFAULT_SOURCE }) }

    var comicSourceId: String
        get() = preferences.getString(KEY_COMIC_SOURCE_ID, DEFAULT_COMIC_SOURCE_ID)
            ?.takeIf(String::isNotBlank)
            ?: DEFAULT_COMIC_SOURCE_ID
        set(value) = preferences.edit {
            putString(KEY_COMIC_SOURCE_ID, value.takeIf(String::isNotBlank) ?: DEFAULT_COMIC_SOURCE_ID)
        }

    var liveSourceId: String
        get() = preferences.getString(KEY_LIVE_SOURCE_ID, DEFAULT_LIVE_SOURCE_ID)
            ?.takeIf(String::isNotBlank)
            ?: DEFAULT_LIVE_SOURCE_ID
        set(value) = preferences.edit {
            putString(KEY_LIVE_SOURCE_ID, value.takeIf(String::isNotBlank) ?: DEFAULT_LIVE_SOURCE_ID)
        }

    var forumSourceId: String?
        get() = preferences.getString(KEY_FORUM_SOURCE_ID, null)?.takeIf(String::isNotBlank)
        set(value) = preferences.edit {
            if (value.isNullOrBlank()) remove(KEY_FORUM_SOURCE_ID) else putString(KEY_FORUM_SOURCE_ID, value)
        }

    /** Whether the player may warm detail pages / the next episode address on unmetered networks. */
    var videoPreloadEnabled: Boolean
        get() = preferences.getBoolean(KEY_VIDEO_PRELOAD_ENABLED, true)
        set(value) = preferences.edit { putBoolean(KEY_VIDEO_PRELOAD_ENABLED, value) }

    /** Whether the cinematic launch intro plays on a cold start. */
    var introAnimationEnabled: Boolean
        get() = preferences.getBoolean(KEY_INTRO_ANIMATION_ENABLED, true)
        set(value) = preferences.edit {
            putBoolean(KEY_INTRO_ANIMATION_ENABLED, value)
            putBoolean(KEY_INTRO_USER_CONFIGURED, true)
        }

    val isIntroExplicitlyConfigured: Boolean
        get() = preferences.getBoolean(KEY_INTRO_USER_CONFIGURED, false)

    var introHasPlayedOnce: Boolean
        get() = preferences.getBoolean(KEY_INTRO_PLAYED_ONCE, false)
        set(value) = preferences.edit { putBoolean(KEY_INTRO_PLAYED_ONCE, value) }

    /** Whether the launch intro plays its original synthesized sound design. */
    var introSoundEnabled: Boolean
        get() = preferences.getBoolean(KEY_INTRO_SOUND_ENABLED, true)
        set(value) = preferences.edit { putBoolean(KEY_INTRO_SOUND_ENABLED, value) }

    var themeMode: ThemeMode
        get() = ThemeMode.fromStorage(preferences.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.storageKey))
        set(value) {
            preferences.edit { putString(KEY_THEME_MODE, value.storageKey) }
            localThemeFlow.value = value
            sharedThemeFlow?.value = value
        }

    fun favoriteIds(): Set<String> =
        preferences.getStringSet(KEY_FAVORITES, emptySet()).orEmpty().filterNot { it.startsWith("demo-") }.toSet()

    fun toggleFavorite(id: String) {
        val updated = favoriteIds().toMutableSet()
        val added = updated.add(id)
        if (!added) updated.remove(id)
        preferences.edit { putStringSet(KEY_FAVORITES, updated) }
        if (!added) {
            val retained = updated + historyIds()
            val existing = savedVideos()
            val pruned = existing.filter { matchesVideoKey(retained, it) }
            if (pruned.size != existing.size) {
                persistSavedVideoList(pruned)
            }
        }
    }

    fun removeFavorite(id: String) {
        val updated = favoriteIds().toMutableSet()
        if (updated.remove(id)) {
            preferences.edit { putStringSet(KEY_FAVORITES, updated) }
            val retained = updated + historyIds()
            val existing = savedVideos()
            val pruned = existing.filter { matchesVideoKey(retained, it) }
            if (pruned.size != existing.size) {
                persistSavedVideoList(pruned)
            }
        }
    }

    fun historyIds(): List<String> =
        preferences.getString(KEY_HISTORY, "")
            .orEmpty()
            .lineSequence()
            .filter(String::isNotBlank)
            .filterNot { it.startsWith("demo-") }
            .toList()

    fun addToHistory(id: String) {
        val updated = buildList {
            add(id)
            addAll(historyIds().filterNot { it == id })
        }.take(MAX_HISTORY)
        preferences.edit { putString(KEY_HISTORY, updated.joinToString("\n")) }
    }

    fun savePlaybackProgress(videoKey: String, positionMs: Long, durationMs: Long = 0L) {
        val key = videoKey.trim()
        if (key.isEmpty()) return
        synchronized(progressLock) {
            val map = decodePlaybackProgress(preferences.getString(KEY_PLAYBACK_PROGRESS, "").orEmpty())
            val completed = durationMs > 0L && positionMs >= (durationMs * 95L / 100L)
            if (positionMs < 2_000L || completed) {
                if (map.remove(key) != null) {
                    preferences.edit { putString(KEY_PLAYBACK_PROGRESS, encodePlaybackProgress(map)) }
                }
                return
            }
            map.remove(key)
            map[key] = positionMs
            while (map.size > MAX_PLAYBACK_PROGRESS_ITEMS) {
                val eldest = map.keys.firstOrNull() ?: break
                map.remove(eldest)
            }
            preferences.edit { putString(KEY_PLAYBACK_PROGRESS, encodePlaybackProgress(map)) }
        }
    }

    fun getPlaybackProgress(videoKey: String): Long {
        val key = videoKey.trim()
        if (key.isEmpty()) return 0L
        return synchronized(progressLock) {
            val map = decodePlaybackProgress(preferences.getString(KEY_PLAYBACK_PROGRESS, "").orEmpty())
            map[key]?.coerceAtLeast(0L) ?: 0L
        }
    }

    companion object {
        // Read from the supplied APK's address dialog; HTTPS verified on 2026-09-05.
        const val DEFAULT_SOURCE = ContentSourceCatalog.DEFAULT_BASE_URL
        const val DEFAULT_COMIC_SOURCE_ID = "jm"
        const val DEFAULT_LIVE_SOURCE_ID = "stripchat"
        private const val PREFERENCES_NAME = "aurora_shelf"
        private const val KEY_SOURCE_URL = "source_url"
        private const val KEY_COMIC_SOURCE_ID = "comic_source_id"
        private const val KEY_LIVE_SOURCE_ID = "live_source_id"
        private const val KEY_FORUM_SOURCE_ID = "forum_source_id"
        private const val KEY_FAVORITES = "favorite_ids"
        private const val KEY_HISTORY = "history_ids"
        private const val KEY_FEED_CACHE = "feed_cache"
        private const val KEY_FORUM_CACHE = "forum_cache"
        private const val KEY_COMIC_CACHE = "comic_cache"
        private const val KEY_LIVE_CACHE = "live_cache"
        private const val KEY_VIDEO_PRELOAD_ENABLED = "video_preload_enabled"
        private const val KEY_INTRO_ANIMATION_ENABLED = "intro_animation_enabled"
        private const val KEY_INTRO_USER_CONFIGURED = "intro_user_configured"
        private const val KEY_INTRO_PLAYED_ONCE = "intro_has_played_once"
        private const val KEY_INTRO_SOUND_ENABLED = "intro_sound_enabled"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_PLAYBACK_PROGRESS = "playback_progress_ms"
        private const val MAX_HISTORY = 50
        internal const val MAX_PLAYBACK_PROGRESS_ITEMS = 200
        internal const val MAX_FEED_CACHE_ITEMS = 30
        internal const val MAX_FORUM_CACHE_ITEMS = 120
        internal const val MAX_COMIC_CACHE_ITEMS = 30
        internal const val MAX_LIVE_CACHE_ITEMS = 30
        internal const val FORUM_CACHE_TTL_MS = 12 * 60 * 60 * 1000L
        internal const val COMIC_CACHE_TTL_MS = 12 * 60 * 60 * 1000L
        internal const val LIVE_CACHE_TTL_MS = 12 * 60 * 60 * 1000L

        @Volatile private var instance: AppPreferences? = null
        @Volatile private var processThemeFlow: MutableStateFlow<ThemeMode>? = null

        private fun globalThemeModeFlow(appContext: Context): MutableStateFlow<ThemeMode> =
            processThemeFlow ?: synchronized(this) {
                processThemeFlow ?: run {
                    val prefs = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
                    val initial = ThemeMode.fromStorage(prefs.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.storageKey))
                    MutableStateFlow(initial).also { processThemeFlow = it }
                }
            }

        fun get(context: Context): AppPreferences = instance ?: synchronized(this) {
            instance ?: AppPreferences(context.applicationContext).also { instance = it }
        }

        fun normalizeBaseUrl(value: String): String = value.trim().trimEnd('/')

        fun compositeVideoKey(video: VideoItem): String {
            val host = runCatching { URI(video.pageUrl).host?.lowercase()?.removePrefix("www.") }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
            return if (host != null) "$host::${video.id}" else video.id
        }

        fun playbackProgressKey(video: VideoItem, episodeUrl: String? = null): String {
            val ep = episodeUrl?.trim()?.takeIf { it.isNotBlank() }
            return ep ?: video.pageUrl.trim().ifBlank { compositeVideoKey(video) }
        }

        fun matchesVideoKey(storedIds: Collection<String>, video: VideoItem): Boolean {
            if (video.id in storedIds) return true
            return compositeVideoKey(video) in storedIds
        }
    }
}

internal fun encodePlaybackProgress(entries: Map<String, Long>): String = JSONArray().apply {
    entries.forEach { (key, posMs) ->
        if (key.isNotBlank() && posMs > 0L) {
            put(JSONObject().put("k", key).put("p", posMs))
        }
    }
}.toString()

internal fun decodePlaybackProgress(json: String): LinkedHashMap<String, Long> {
    val out = LinkedHashMap<String, Long>()
    if (json.isBlank()) return out
    val arr = runCatching { JSONArray(json) }.getOrNull() ?: return out
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val key = obj.optString("k").trim()
        val pos = obj.optLong("p", 0L)
        if (key.isNotBlank() && pos > 0L) {
            out.remove(key)
            out[key] = pos
        }
    }
    while (out.size > AppPreferences.MAX_PLAYBACK_PROGRESS_ITEMS) {
        val eldest = out.keys.firstOrNull() ?: break
        out.remove(eldest)
    }
    return out
}

/**
 * Last successfully loaded first page, kept only for instant first paint. Always followed by a
 * network refresh, and ignored when the source or category no longer matches.
 */
data class CachedFeed(
    val sourceUrl: String,
    val categoryPath: String,
    val videos: List<VideoItem>,
    val savedAtMillis: Long,
)

/** Last successfully loaded first forum page (both sources merged), used for instant first paint. */
data class CachedForum(
    val posts: List<ForumPost>,
    val savedAtMillis: Long,
)

/** True while [savedAtMillis] is a positive timestamp no older than the 12 h forum cache TTL. */
internal fun isForumCacheFresh(
    savedAtMillis: Long,
    nowMillis: Long = System.currentTimeMillis(),
): Boolean = savedAtMillis > 0 && nowMillis - savedAtMillis in 0L..AppPreferences.FORUM_CACHE_TTL_MS

internal fun encodeFeedCache(feed: CachedFeed): String = JSONObject().apply {
    put("version", 1)
    put("sourceUrl", feed.sourceUrl)
    put("categoryPath", feed.categoryPath)
    put("savedAt", feed.savedAtMillis)
    put(
        "videos",
        JSONArray().apply {
            feed.videos.forEach { item ->
                put(JSONObject().apply {
                    put("id", item.id); put("title", item.title); put("author", item.author)
                    put("duration", item.duration); put("views", item.views); put("pageUrl", item.pageUrl)
                    put("thumbnailUrl", item.thumbnailUrl.orEmpty())
                })
            }
        },
    )
}.toString()

/**
 * Decodes a cached feed defensively: a malformed record is skipped, invalid URLs and demo
 * entries are dropped, and any structurally invalid payload returns null.
 */
internal fun decodeFeedCache(json: String): CachedFeed? = runCatching {
    if (json.isBlank()) return null
    val payload = JSONObject(json)
    val sourceUrl = AppPreferences.normalizeBaseUrl(payload.optString("sourceUrl"))
    val categoryPath = payload.optString("categoryPath").trim()
    if (sourceUrl.isBlank() || categoryPath.isBlank()) return null
    val array = payload.optJSONArray("videos") ?: return null
    val videos = (0 until array.length()).mapNotNull { index ->
        runCatching {
            val item = array.getJSONObject(index)
            VideoItem(
                id = item.getString("id"), title = item.getString("title"),
                author = item.getString("author"), duration = item.getString("duration"),
                views = item.getString("views"), pageUrl = item.getString("pageUrl"),
                thumbnailUrl = item.optString("thumbnailUrl").takeIf(String::isNotBlank),
            )
        }.getOrNull()
    }
        .filter { !it.id.startsWith("demo-") && SourceAddress.resolve(it.pageUrl, it.pageUrl) != null }
        .distinctBy(VideoItem::id)
        .take(AppPreferences.MAX_FEED_CACHE_ITEMS)
    if (videos.isEmpty()) return null
    CachedFeed(
        sourceUrl = sourceUrl,
        categoryPath = categoryPath,
        videos = videos,
        savedAtMillis = payload.optLong("savedAt", 0L),
    )
}.getOrNull()

internal fun encodeForumCache(cache: CachedForum): String = JSONObject().apply {
    put("version", 1)
    put("savedAt", cache.savedAtMillis)
    put(
        "posts",
        JSONArray().apply {
            cache.posts.forEach { post ->
                put(JSONObject().apply {
                    put("sourceId", post.sourceId); put("sourceName", post.sourceName)
                    put("id", post.id); put("title", post.title); put("author", post.author)
                    put("replyCount", post.replyCount); put("updatedLabel", post.updatedLabel)
                    put("updatedEpochSeconds", post.updatedEpochSeconds); put("url", post.url)
                })
            }
        },
    )
}.toString()

/**
 * Decodes a cached forum first page defensively: records missing required fields or with an
 * unusable URL are skipped, duplicates are dropped, and invalid payloads return null.
 */
internal fun decodeForumCache(json: String): CachedForum? = runCatching {
    if (json.isBlank()) return null
    val payload = JSONObject(json)
    val array = payload.optJSONArray("posts") ?: return null
    val posts = (0 until array.length()).mapNotNull { index ->
        runCatching { decodeForumPost(array.getJSONObject(index)) }.getOrNull()
    }
        .filter { SourceAddress.resolve(it.url, it.url) != null }
        .distinctBy { it.sourceId to it.id }
        .take(AppPreferences.MAX_FORUM_CACHE_ITEMS)
    if (posts.isEmpty()) return null
    CachedForum(posts = posts, savedAtMillis = payload.optLong("savedAt", 0L))
}.getOrNull()

/** One forum post record; returns null instead of throwing when required fields are unusable. */
private fun decodeForumPost(item: JSONObject): ForumPost? {
    val sourceId = item.optString("sourceId").takeIf(String::isNotBlank) ?: return null
    val id = item.optString("id").takeIf(String::isNotBlank) ?: return null
    val title = item.optString("title").takeIf(String::isNotBlank) ?: return null
    val url = item.optString("url")
    if (url.isBlank()) return null
    return ForumPost(
        sourceId = sourceId,
        sourceName = item.optString("sourceName").ifBlank { sourceId },
        id = id,
        title = title,
        author = item.optString("author"),
        replyCount = item.optInt("replyCount"),
        updatedLabel = item.optString("updatedLabel"),
        updatedEpochSeconds = item.optLong("updatedEpochSeconds"),
        url = url,
    )
}

/** Last successfully loaded first comic page for a given source and category. */
data class CachedComic(
    val sourceId: String,
    val categoryId: String,
    val comics: List<ComicSummary>,
    val savedAtMillis: Long,
)

/** Last successfully loaded first live stream page for a given source and category. */
data class CachedLive(
    val sourceId: String,
    val category: String,
    val items: List<LiveItem>,
    val savedAtMillis: Long,
)

/** True while [savedAtMillis] is a positive timestamp no older than the 12 h comic cache TTL. */
internal fun isComicCacheFresh(
    savedAtMillis: Long,
    nowMillis: Long = System.currentTimeMillis(),
): Boolean = savedAtMillis > 0 && nowMillis - savedAtMillis in 0L..AppPreferences.COMIC_CACHE_TTL_MS

/** True while [savedAtMillis] is a positive timestamp no older than the 12 h live cache TTL. */
internal fun isLiveCacheFresh(
    savedAtMillis: Long,
    nowMillis: Long = System.currentTimeMillis(),
): Boolean = savedAtMillis > 0 && nowMillis - savedAtMillis in 0L..AppPreferences.LIVE_CACHE_TTL_MS

internal fun encodeComicCache(cache: CachedComic): String = JSONObject().apply {
    put("version", 1)
    put("sourceId", cache.sourceId)
    put("categoryId", cache.categoryId)
    put("savedAt", cache.savedAtMillis)
    put(
        "comics",
        JSONArray().apply {
            cache.comics.forEach { comic ->
                put(JSONObject().apply {
                    put("sourceId", comic.sourceId)
                    put("id", comic.id)
                    put("title", comic.title)
                    put("subtitle", comic.subtitle)
                    put("coverUrl", comic.coverUrl.orEmpty())
                    put("coverReferer", comic.coverReferer.orEmpty())
                    put("tags", JSONArray(comic.tags))
                })
            }
        },
    )
}.toString()

internal fun decodeComicCache(json: String): CachedComic? = runCatching {
    if (json.isBlank()) return null
    val payload = JSONObject(json)
    val sourceId = payload.optString("sourceId").takeIf(String::isNotBlank) ?: return null
    val categoryId = payload.optString("categoryId")
    val array = payload.optJSONArray("comics") ?: return null
    val comics = (0 until array.length()).mapNotNull { index ->
        runCatching {
            val item = array.getJSONObject(index)
            val tagsArray = item.optJSONArray("tags")
            val tags = tagsArray?.let { (0 until it.length()).map { idx -> it.getString(idx) } }.orEmpty()
            ComicSummary(
                sourceId = item.getString("sourceId"),
                id = item.getString("id"),
                title = item.getString("title"),
                subtitle = item.optString("subtitle", ""),
                coverUrl = item.optString("coverUrl").takeIf(String::isNotBlank),
                coverReferer = item.optString("coverReferer").takeIf(String::isNotBlank),
                tags = tags,
            )
        }.getOrNull()
    }.take(AppPreferences.MAX_COMIC_CACHE_ITEMS)
    if (comics.isEmpty()) return null
    CachedComic(sourceId, categoryId, comics, payload.optLong("savedAt", 0L))
}.getOrNull()

internal fun encodeLiveCache(cache: CachedLive): String = JSONObject().apply {
    put("version", 2)
    put("sourceId", cache.sourceId)
    put("category", cache.category)
    put("savedAt", cache.savedAtMillis)
    put(
        "items",
        JSONArray().apply {
            cache.items.forEach { item ->
                put(JSONObject().apply {
                    put("id", item.id)
                    put("username", item.username)
                    put("thumbnailUrl", item.thumbnailUrl)
                    put("viewersCount", item.viewersCount)
                    put("countryCode", item.countryCode)
                    put("isHd", item.isHd)
                    put("playerUrl", item.playerUrl)
                    item.hlsStreamUrl?.let { put("hlsStreamUrl", it) }
                })
            }
        },
    )
}.toString()

internal fun decodeLiveCache(json: String): CachedLive? = runCatching {
    if (json.isBlank()) return null
    val payload = JSONObject(json)
    if (payload.optInt("version", 1) < 2) return null
    val sourceId = payload.optString("sourceId").takeIf(String::isNotBlank) ?: return null
    val category = payload.optString("category").takeIf(String::isNotBlank) ?: return null
    val array = payload.optJSONArray("items") ?: return null
    val items = (0 until array.length()).mapNotNull { index ->
        runCatching {
            val item = array.getJSONObject(index)
            LiveItem(
                id = item.getString("id"),
                username = item.getString("username"),
                thumbnailUrl = item.getString("thumbnailUrl"),
                viewersCount = item.optInt("viewersCount"),
                countryCode = item.optString("countryCode"),
                isHd = item.optBoolean("isHd"),
                playerUrl = item.getString("playerUrl"),
                hlsStreamUrl = item.optString("hlsStreamUrl").takeIf { it.isNotBlank() },
            )
        }.getOrNull()
    }.take(AppPreferences.MAX_LIVE_CACHE_ITEMS)
    if (items.isEmpty()) return null
    CachedLive(sourceId, category, items, payload.optLong("savedAt", 0L))
}.getOrNull()

/**
 * Decodes the saved-video JSON blob one entry at a time, so a single corrupt record is
 * skipped instead of erasing the whole local library. Pure function, testable without
 * Android APIs; keeps the previous demo- and address-validation filtering rules.
 */
internal fun decodeSavedVideos(json: String): List<VideoItem> {
    val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
    return (0 until array.length()).mapNotNull { index ->
        runCatching {
            val item = array.getJSONObject(index)
            VideoItem(
                id = item.getString("id"), title = item.getString("title"),
                author = item.getString("author"), duration = item.getString("duration"),
                views = item.getString("views"), pageUrl = item.getString("pageUrl"),
                thumbnailUrl = item.optString("thumbnailUrl").takeIf(String::isNotBlank),
            )
        }.getOrNull()
    }.filter { !it.id.startsWith("demo-") && SourceAddress.resolve(it.pageUrl, it.pageUrl) != null }
}
