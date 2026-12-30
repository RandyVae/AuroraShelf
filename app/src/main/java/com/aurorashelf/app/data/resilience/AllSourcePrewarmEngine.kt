package com.aurorashelf.app.data.resilience

import android.content.Context
import android.util.Log
import com.aurorashelf.app.data.AppPreferences
import com.aurorashelf.app.data.HornyStudentsLiveRepository
import com.aurorashelf.app.data.StripchatLiveRepository
import com.aurorashelf.app.data.VideoRepository
import com.aurorashelf.app.data.comic.ComicRepository
import com.aurorashelf.app.data.comic.EncryptedComicAuthStore
import com.aurorashelf.app.data.forum.ForumRepository
import com.aurorashelf.app.data.forum.T906ForumSource
import com.aurorashelf.app.data.isPrefetchEnabled
import com.aurorashelf.app.data.playback.StreamPreloadCache
import com.aurorashelf.app.model.ContentSource
import com.aurorashelf.app.model.ContentSourceCatalog
import com.aurorashelf.app.model.FeedCategory
import com.aurorashelf.app.model.LiveCategory
import com.aurorashelf.app.model.LiveSourceCatalog
import com.aurorashelf.app.model.SourceCategory
import com.aurorashelf.app.ui.CoverImageLoader
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 全平台零阻塞后台预热引擎：
 * - Phase 1：为全部 19 个视频源、免登录漫画源、直播源与论坛域名建立 HTTP/2 与 DNS+TLS 预连接。
 * - Phase 2：在首页加载完成后以有界并发 (=3) 错峰拉取其余源的第 1 页列表写入 L1+L2 `SourceSnapshotStore`，
 *   并预热首行 4 张封面（严格跳过 <10 分钟新鲜快照、跳过需登录的 `picacg` 与高风控图站章节，播片期间自动让出带宽）。
 */
internal object AllSourcePrewarmEngine {
    private const val TAG = "AllSourcePrewarm"
    private const val HYDRATION_FRESH_MS = 10L * 60L * 1000L
    private const val CONCURRENCY = 3
    private val HEALTHY_PLUGIN_PREWARM_KEYS = setOf(
        "nhentai", "wnacg", "hitomi_la", "danbooru_donmai", "gelbooru_com",
        "mangadex_org", "pixiv_illust", "pornpics_com", "yandere_re",
        "cosplaytele_com", "cg51_article", "heiliao_article",
        "cam4_live", "fyptt_short", "koreanbj_vod", "redgifs_short",
        "rou_video", "rule34video_com",
    )

    private val started = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(context: Context) {
        val appContext = context.applicationContext
        if (!started.compareAndSet(false, true)) return

        scope.launch {
            prewarmAllOrigins()
            // Wait briefly so the active home feed & leading playback stream get uncontested first-frame bandwidth.
            delay(1_800L)
            if (isPrefetchEnabled(appContext)) {
                hydrateRemainingSources(appContext)
            }
        }
    }

    private suspend fun prewarmAllOrigins() {
        val rawOrigins = buildList {
            ContentSourceCatalog.nativeSources.forEach { add(it.baseUrl) }
            addAll(
                listOf(
                    "https://komiic.com/",
                    "https://www.twmanga.com/",
                    "https://www.mangacopy.com/",
                    "https://e-hentai.org/",
                    "https://18comic.vip/",
                    "https://8muses.io/",
                    "https://gedecomix.com/",
                    "https://91dongman.net/",
                    "https://jcomic.net/",
                    "https://manwa.me/",
                    StripchatLiveRepository.SITE_BASE,
                    HornyStudentsLiveRepository.SITE_BASE,
                    "https://t66y.com/",
                    T906ForumSource.PRIMARY_BASE_URL,
                ),
            )
            addAll(SourceHealthRegistry.resolveOrigins("91porn").take(2))
            addAll(SourceHealthRegistry.resolveOrigins("copy").take(2))
            addAll(SourceHealthRegistry.resolveOrigins("baozi").take(1))
            addAll(SourceHealthRegistry.resolveOrigins("t906", T906ForumSource.CANDIDATE_BASE_URLS).take(2))
            com.aurorashelf.app.core.PluginSourceBridge.contentPlugins()
                .filter { it.key in HEALTHY_PLUGIN_PREWARM_KEYS && it.homepage.startsWith("https://") }
                .forEach { add(it.homepage) }
        }.distinct()

        rawOrigins.chunked(6).forEach { batch ->
            AuroraHttpClient.prewarmOriginsAsync(batch)
            delay(120L)
        }
        runCatching { Log.i(TAG, "prewarmed origins=${rawOrigins.size}") }
    }

    private sealed interface WarmTask {
        data class Video(val source: ContentSource) : WarmTask
        data class Comic(val sourceId: String, val categoryId: String) : WarmTask
        data object Live : WarmTask
        data object Forum : WarmTask
    }

    private suspend fun hydrateRemainingSources(appContext: Context) {
        val activeVideoUrl = AppPreferences.get(appContext).sourceUrl.trimEnd('/')
        val comicRepository = runCatching { ComicRepository(EncryptedComicAuthStore(appContext)) }.getOrNull()
        val tasks = buildList {
            ContentSourceCatalog.nativeSources.forEach { src ->
                if (src.baseUrl.trimEnd('/') != activeVideoUrl) {
                    add(WarmTask.Video(src))
                }
            }
            comicRepository?.availableSources
                ?.filter { !it.requiresAuthentication }
                ?.forEach { info ->
                    val firstCategory = info.categories.firstOrNull()?.id.orEmpty()
                    add(WarmTask.Comic(info.id, firstCategory))
                }
            add(WarmTask.Live)
            add(WarmTask.Forum)
            com.aurorashelf.app.core.PluginSourceBridge.enabledComicPlugins()
                .filter { it.key in HEALTHY_PLUGIN_PREWARM_KEYS }
                .forEach { plugin ->
                    val firstFeed = com.aurorashelf.app.core.PluginSourceBridge.parseFeeds(plugin).firstOrNull()?.first.orEmpty()
                    add(WarmTask.Comic("plugin:${plugin.key}", firstFeed))
                }
        }

        val videoRepo = VideoRepository()
        val stripchatRepo = StripchatLiveRepository()
        val hornyRepo = HornyStudentsLiveRepository()
        val forumRepo = ForumRepository()

        tasks.chunked(CONCURRENCY).forEach { batch ->
            while (StreamPreloadCache.isPlaybackActive) {
                delay(500L)
            }
            coroutineScope {
                batch.map { task ->
                    async {
                        runCatching {
                            when (task) {
                                is WarmTask.Video -> hydrateVideoSource(videoRepo, task.source)
                                is WarmTask.Comic -> comicRepository?.let { hydrateComicSource(it, task.sourceId, task.categoryId) }
                                is WarmTask.Live -> hydrateLive(stripchatRepo, hornyRepo)
                                is WarmTask.Forum -> hydrateForum(forumRepo)
                            }
                        }
                    }
                }.awaitAll()
            }
            delay(150L)
        }
    }

    private suspend fun hydrateVideoSource(repo: VideoRepository, source: ContentSource) {
        val category = ContentSourceCatalog.sourceCategories(source.baseUrl).let { available ->
            available.firstOrNull { it.legacy == FeedCategory.MONTHLY_HOT }
                ?: available.firstOrNull()
                ?: SourceCategory.FALLBACK
        }
        val existing = SourceSnapshotStore.getVideoFeed(source.baseUrl, category.cacheKey)
        val now = System.currentTimeMillis()
        if (existing != null && existing.items.isNotEmpty() && now - existing.savedAtMs < HYDRATION_FRESH_MS) {
            warmCovers(existing.items.take(4).mapNotNull { v -> v.thumbnailUrl?.let { it to v.pageUrl } })
            return
        }
        val loaded = repo.loadFeed(source.baseUrl, category, page = 1)
        if (loaded.isNotEmpty()) {
            SourceSnapshotStore.putVideoFeed(source.baseUrl, category.cacheKey, loaded)
            warmCovers(loaded.take(4).mapNotNull { v -> v.thumbnailUrl?.let { it to v.pageUrl } })
        }
    }

    private suspend fun hydrateComicSource(repo: ComicRepository, sourceId: String, categoryId: String) {
        val existing = SourceSnapshotStore.getComicFeed(sourceId, categoryId)
        val now = System.currentTimeMillis()
        if (existing != null && existing.items.isNotEmpty() && now - existing.savedAtMs < HYDRATION_FRESH_MS) {
            warmCovers(existing.items.take(4).mapNotNull { c -> c.coverUrl?.let { it to c.coverReferer.orEmpty() } })
            return
        }
        val loaded = repo.browse(sourceId, categoryId, 1)
        if (loaded.isNotEmpty()) {
            SourceSnapshotStore.putComicFeed(sourceId, categoryId, loaded)
            warmCovers(loaded.take(4).mapNotNull { c -> c.coverUrl?.let { it to c.coverReferer.orEmpty() } })
        }
    }

    private suspend fun hydrateLive(
        stripchatRepo: StripchatLiveRepository,
        hornyRepo: HornyStudentsLiveRepository,
    ) {
        val existing = SourceSnapshotStore.getLiveFeed(LiveSourceCatalog.STRIPCHAT.id, LiveCategory.WOMEN.name)
        val now = System.currentTimeMillis()
        if (existing != null && existing.items.isNotEmpty() && now - existing.savedAtMs < HYDRATION_FRESH_MS) {
            warmCovers(existing.items.take(4).map { it.thumbnailUrl to "${StripchatLiveRepository.SITE_BASE}/" })
            return
        }
        val loaded = runCatching { stripchatRepo.load(LiveCategory.WOMEN, 1) }
            .getOrNull()
            ?.takeIf { it.items.isNotEmpty() }
        if (loaded != null) {
            SourceSnapshotStore.putLiveFeed(LiveSourceCatalog.STRIPCHAT.id, LiveCategory.WOMEN.name, loaded.items)
            warmCovers(loaded.items.take(4).map { it.thumbnailUrl to "${StripchatLiveRepository.SITE_BASE}/" })
        } else {
            val hsLoaded = runCatching { hornyRepo.load(LiveCategory.WOMEN, 1) }.getOrNull()
            if (hsLoaded != null && hsLoaded.items.isNotEmpty()) {
                SourceSnapshotStore.putLiveFeed(LiveSourceCatalog.HORNYSTUDENTS.id, LiveCategory.WOMEN.name, hsLoaded.items)
            }
        }
    }

    private suspend fun hydrateForum(forumRepo: ForumRepository) {
        val existing = SourceSnapshotStore.getForumFeed("all")
        val now = System.currentTimeMillis()
        if (existing != null && existing.items.isNotEmpty() && now - existing.savedAtMs < HYDRATION_FRESH_MS) {
            return
        }
        val page = forumRepo.load(1)
        if (page.posts.isNotEmpty()) {
            SourceSnapshotStore.putForumFeed("all", page.posts)
        }
    }

    private suspend fun warmCovers(targets: List<Pair<String, String>>) = coroutineScope {
        targets.distinctBy { it.first }.map { (url, referer) ->
            async { runCatching { CoverImageLoader.load(url, referer) } }
        }.awaitAll()
    }
}
