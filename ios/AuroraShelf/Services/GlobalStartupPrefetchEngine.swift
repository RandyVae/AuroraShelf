import Combine
import Foundation
import SwiftUI

/// 全平台启动静默预热中枢（遵循按需懒加载准则，等待首页稳定后再预热首屏封面与流，绝不在未打开标签页制造冷启动网络风暴）
@MainActor
public final class GlobalStartupPrefetchEngine: ObservableObject {
    public static let shared = GlobalStartupPrefetchEngine()

    @Published public private(set) var isWarmingUp: Bool = false
    @Published public private(set) var warmedVideoCount: Int = 0
    @Published public private(set) var warmedForumCount: Int = 0
    @Published public private(set) var warmedComicCount: Int = 0

    private var warmupTask: Task<Void, Never>?
    private var hasStarted = false
    private static let healthyPluginPrewarmKeys: Set<String> = [
        "nhentai", "wnacg", "hitomi_la", "danbooru_donmai", "gelbooru_com",
        "mangadex_org", "pixiv_illust", "pornpics_com", "yandere_re",
        "cosplaytele_com", "cg51_article", "heiliao_article",
        "cam4_live", "fyptt_short", "koreanbj_vod", "redgifs_short",
        "rou_video", "rule34video_com",
    ]

    private init() {}

    /// 启动期非阻塞全源预热：热启中继端口、全量域名预连接、等待首页首源稳定后错峰水合全部源首屏快照
    public func startGlobalWarmup() {
        guard !hasStarted else { return }
        hasStarted = true
        isWarmingUp = true

        // 1. 热启本地 HLS/MP4 预缓冲中继监听端口，同步远端自愈配置
        Task(priority: .userInitiated) {
            await HLSLoopbackRelayServer.shared.warmUp()
        }
        RemoteSourceManifest.shared.syncInBackground()

        // 2. 全平台域名 DNS/TLS 并行预连接（有界并发 = 4）
        warmupTask = Task(priority: .utility) { [weak self] in
            guard let self else { return }
            await self.prewarmAllOriginsBounded()

            // 3. 若本地已持有登录令牌，启动时静默刷新会话
            if AccountService.shared.hasToken {
                await AccountService.shared.refresh()
            }

            // 4. 等待首页首个视频源就绪后预热首屏封面与流，随后有节制水合全部其余源首屏
            await self.warmupVideoModuleAfterInitialFeed()
            self.warmupCachedSnapshotsOnly()
            await self.hydrateAllSourcesInBackground()
            self.isWarmingUp = false
        }
    }

    private func prewarmAllOriginsBounded() async {
        var origins: [URL] = []
        var seenHosts = Set<String>()

        func appendOrigin(_ raw: String) {
            guard let url = URL(string: raw),
                  let scheme = url.scheme,
                  let host = url.host?.lowercased(),
                  let root = URL(string: "\(scheme)://\(host)/"),
                  seenHosts.insert(host).inserted else { return }
            origins.append(root)
        }

        for src in VideoSourceCatalog.nativeSources {
            appendOrigin(src.baseUrl)
        }
        for src in ComicSourceCatalog.nativeSources where src.id != "picacg" {
            appendOrigin(src.baseUrl)
        }
        appendOrigin("https://stripchat.com/")
        appendOrigin("https://mmp.doppiocdn.com/")
        appendOrigin("https://hornystudents.com/")
        appendOrigin("https://t66y.com/")
        for plugin in PluginSourceBridge.contentPlugins() where Self.healthyPluginPrewarmKeys.contains(plugin.key) {
            appendOrigin(plugin.homepage)
        }

        var idx = 0
        while idx < origins.count && !Task.isCancelled {
            let chunk = Array(origins[idx..<min(idx + 4, origins.count)])
            idx += 4
            AuroraNetworkEngine.shared.prewarmOrigins(chunk)
            try? await Task.sleep(for: .milliseconds(120))
        }
    }

    private func warmupVideoModuleAfterInitialFeed() async {
        let repo = VideoRepository.shared
        var attempts = 0
        while repo.isLoading && repo.feedVideos.isEmpty && attempts < 40 && !Task.isCancelled {
            try? await Task.sleep(for: .milliseconds(250))
            attempts += 1
        }
        guard !Task.isCancelled else { return }

        let feed = repo.feedVideos
        for video in feed.prefix(8) where !video.coverUrl.isEmpty {
            CoverImageLoader.shared.preload(
                url: video.coverUrl,
                baseURL: video.coverBaseURL
            )
        }

        VideoPreloadManager.shared.prewarmBatch(videos: feed, maxCount: 6)
        self.warmedVideoCount = feed.count
    }

    private enum WarmWorkItem: Sendable {
        case video(VideoSourceDefinition)
        case comic(ComicSourceDefinition)
        case live
        case forum
    }

    /// 对未打开的其余视频源、免登录漫画源、直播源与论坛板块做有界并发（=3）错峰首屏快照水合；
    /// 命中 <10 分钟新鲜快照直接跳过网络，正在播片期间主动让出带宽。
    private func hydrateAllSourcesInBackground() async {
        let currentVideoID = VideoRepository.shared.currentSource.id
        var queue: [WarmWorkItem] = []
        for src in VideoSourceCatalog.nativeSources where src.id != currentVideoID {
            queue.append(.video(src))
        }
        for src in ComicSourceCatalog.nativeSources where src.id != "picacg" {
            queue.append(.comic(src))
        }
        queue.append(.live)
        queue.append(.forum)
        for src in ComicSourceCatalog.pluginComicSources {
            if let key = src.pluginKey, Self.healthyPluginPrewarmKeys.contains(key) {
                queue.append(.comic(src))
            }
        }

        var idx = 0
        while idx < queue.count && !Task.isCancelled {
            while VideoPreloadManager.shared.isPlaybackActive && !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(500))
            }
            guard !Task.isCancelled else { return }

            let end = min(idx + 3, queue.count)
            let batch = Array(queue[idx..<end])
            idx = end

            let engine = self
            await withTaskGroup(of: Void.self) { group in
                for item in batch {
                    group.addTask {
                        await engine.hydrateWorkItem(item)
                    }
                }
            }
            try? await Task.sleep(for: .milliseconds(150))
        }
    }

    private func hydrateWorkItem(_ item: WarmWorkItem) async {
        switch item {
        case .video(let src):
            await hydrateTypedWorkItem(video: src)
        case .comic(let src):
            await hydrateTypedWorkItem(comic: src)
        case .live:
            await hydrateTypedWorkItem(isLive: true)
        case .forum:
            await hydrateTypedWorkItem(isForum: true)
        }
    }

    private func hydrateTypedWorkItem(
        video: VideoSourceDefinition? = nil,
        comic: ComicSourceDefinition? = nil,
        isLive: Bool = false,
        isForum: Bool = false
    ) async {
        let now = Date().timeIntervalSince1970
        if let src = video {
            let category = src.categories.first ?? "全部"
            if let snap = SourceSnapshotStore.shared.getVideoFeed(sourceId: src.id, category: category),
               !snap.items.isEmpty,
               (now - snap.savedAtEpoch) < 600 {
                for v in snap.items.prefix(4) where !v.coverUrl.isEmpty {
                    CoverImageLoader.shared.preload(url: v.coverUrl, baseURL: v.coverBaseURL)
                }
                return
            }
            if let fetched = try? await VideoRepository.shared.fetchVideosForSource(src, category: category, page: 1),
               !fetched.isEmpty {
                SourceSnapshotStore.shared.putVideoFeed(sourceId: src.id, category: category, items: fetched)
                for v in fetched.prefix(4) where !v.coverUrl.isEmpty {
                    CoverImageLoader.shared.preload(url: v.coverUrl, baseURL: v.coverBaseURL)
                }
            }
            return
        }

        if let src = comic {
            let category = src.categories.first ?? "全部"
            if let snap = SourceSnapshotStore.shared.getComicFeed(sourceId: src.id, category: category),
               !snap.items.isEmpty,
               (now - snap.savedAtEpoch) < 600 {
                for c in snap.items.prefix(4) where !c.coverUrl.isEmpty {
                    CoverImageLoader.shared.preload(url: c.coverUrl, baseURL: c.coverBaseURL)
                }
                return
            }
            if let fetched = try? await ComicRepository.shared.fetchRealComics(source: src, category: category, page: 1),
               !fetched.isEmpty {
                SourceSnapshotStore.shared.putComicFeed(sourceId: src.id, category: category, items: fetched)
                for c in fetched.prefix(4) where !c.coverUrl.isEmpty {
                    CoverImageLoader.shared.preload(url: c.coverUrl, baseURL: c.coverBaseURL)
                }
            }
            return
        }

        if isLive {
            await LiveRepository.shared.prewarmSnapshotIfStale()
            return
        }

        if isForum {
            await ForumRepository.shared.prewarmSnapshotIfStale()
        }
    }

    /// 仅针对本地已落盘的 SWR 缓存快照预热少量封面（零额外列表网络请求）
    private func warmupCachedSnapshotsOnly() {
        let forumPosts = ForumRepository.shared.posts
        for post in forumPosts.prefix(4) {
            if let cover = post.previewImageUrl, !cover.isEmpty {
                CoverImageLoader.shared.preload(url: cover, baseURL: nil)
            }
        }
        self.warmedForumCount = forumPosts.count

        let comics = ComicRepository.shared.comics
        for comic in comics.prefix(4) where !comic.coverUrl.isEmpty {
            CoverImageLoader.shared.preload(url: comic.coverUrl, baseURL: nil)
        }
        self.warmedComicCount = comics.count
    }

    /// 按需预热指定漫画章节的前几页（使用 ComicPageImageLoader，严禁误用 CoverImageLoader 导致混淆/鉴权失效）
    public func prewarmComicPages(_ pages: [ComicPage], limit: Int = 3) {
        let targets = Array(pages.prefix(max(0, limit)))
        guard !targets.isEmpty else { return }
        Task.detached(priority: .utility) {
            for page in targets {
                guard !Task.isCancelled else { break }
                _ = try? await ComicPageImageLoader.shared.load(page)
            }
        }
    }

    // MARK: - 剧集滑动窗口持续向后缓存中枢

    public func handleEpisodePlaying(
        video: VideoItem,
        currentEpisode: PlaybackEpisode,
        allEpisodes: [PlaybackEpisode]
    ) {
        VideoPreloadManager.shared.prewarmSlidingWindow(
            video: video,
            episodes: allEpisodes,
            currentIndex: currentEpisode.number,
            windowSize: 2
        )
    }

    public func handleEpisodeDownloadCompleted(
        video: VideoItem,
        completedEpisode: PlaybackEpisode,
        allEpisodes: [PlaybackEpisode]
    ) {
        OfflineDownloadManager.shared.queueNextEpisodeIfAvailable(
            video: video,
            currentEpisode: completedEpisode,
            allEpisodes: allEpisodes
        )
    }
}
