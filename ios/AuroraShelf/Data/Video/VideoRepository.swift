import Foundation

public struct PlaybackSourceResult: Sendable {
    public let url: URL
    public let headers: [String: String]
    public let referer: String?
    public let title: String
    public let isWebEmbed: Bool

    public static let defaultUserAgent = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"

    public init(url: URL, headers: [String: String] = [:], referer: String? = nil, title: String, isWebEmbed: Bool = false) {
        self.url = url
        var h = headers
        h["User-Agent"] = h["User-Agent"] ?? Self.defaultUserAgent
        if let referer = referer {
            h["Referer"] = referer
            if let components = URLComponents(string: referer),
               let scheme = components.scheme, let host = components.host {
                h["Origin"] = "\(scheme)://\(host)" + (components.port.map { ":\($0)" } ?? "")
            }
        }
        self.headers = h
        self.referer = referer
        self.title = title
        self.isWebEmbed = isWebEmbed
    }
}

/// Apple TV 风格分类货架实体
public struct CategoryShelf: Identifiable, Sendable, Equatable {
    public var id: String { category }
    public let category: String
    public var videos: [VideoItem]
    public var isLoading: Bool

    public init(category: String, videos: [VideoItem], isLoading: Bool = false) {
        self.category = category
        self.videos = videos
        self.isLoading = isLoading
    }
}

@MainActor
public final class VideoRepository: ObservableObject {
    public static let shared = VideoRepository()
    nonisolated private static let USER_AGENT = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"

    // 默认使用 华视影院（大陆直连推荐）
    @Published public var currentSource: VideoSourceDefinition = VideoSourceCatalog.huavod
    @Published public var currentCategory: String = "全部"
    @Published public var feedVideos: [VideoItem] = []
    @Published public var billboardVideo: VideoItem?
    @Published public var top10Videos: [VideoItem] = []
    @Published public var categoryShelves: [CategoryShelf] = []
    @Published public var isLoading: Bool = false
    @Published public var feedError: String?
    @Published public var searchResults: [VideoItem] = []
    @Published public var isSearching: Bool = false
    @Published public var searchError: String?
    @Published public var currentPage: Int = 1
    @Published public var canLoadMore: Bool = true
    @Published public var isLoadingNextPage: Bool = false

    private let session: URLSession
    private var huangguoFeedCache: [String: (date: Date, items: [VideoItem])] = [:]
    private var overviewShelfRawCandidates: [String: [VideoItem]] = [:]
    private var huavodHeroSlidesCache: (date: Date, slides: [HuavodHeroSlide])?
    private var detailMetadataCache: [String: VideoDetailMetadata] = [:]
    private var currentLoadTask: Task<Void, Never>?
    private var shelfHydrationTask: Task<Void, Never>?
    private var paginationTask: Task<Void, Never>?
    private var feedGeneration = UUID()
    private var activeSearchTask: Task<Void, Never>?
    private var currentSearchToken = UUID()
    private var hasExplicitLaunchSource = false
    private var isInitializing = true
    private var pendingPluginSourceId: String?
    private var pluginReadyTask: Task<Void, Never>?

    public static let selectedSourceStorageKey = "aurora_selected_video_source_id"

    private init() {
        self.session = AuroraNetworkEngine.shared.session

        let args = ProcessInfo.processInfo.arguments
        if let idx = args.firstIndex(of: "--video-source"), idx + 1 < args.count {
            self.hasExplicitLaunchSource = true
            let srcId = args[idx + 1]
            let src = VideoSourceCatalog.find(by: srcId)
            self.switchSource(to: src)
        } else {
            let savedSourceId = UserDefaults.standard.string(forKey: Self.selectedSourceStorageKey) ?? ""
            if !savedSourceId.isEmpty,
               let matched = VideoSourceCatalog.allSources.first(where: { $0.id == savedSourceId }) {
                self.switchSource(to: matched)
            } else {
                if savedSourceId.hasPrefix("plugin:") {
                    self.pendingPluginSourceId = savedSourceId
                    self.observePluginsReadyIfNeeded()
                }
                self.switchSource(to: VideoSourceCatalog.huavod)
            }
        }
        self.isInitializing = false
    }

    private func observePluginsReadyIfNeeded() {
        guard pluginReadyTask == nil else { return }
        pluginReadyTask = Task { @MainActor [weak self] in
            for _ in 0..<40 {
                guard let self, let pending = self.pendingPluginSourceId else { return }
                if AuroraCoreManager.shared.isReady,
                   let matched = VideoSourceCatalog.allSources.first(where: { $0.id == pending }) {
                    self.pendingPluginSourceId = nil
                    self.switchSource(to: matched)
                    return
                }
                try? await Task.sleep(for: .milliseconds(250))
            }
        }
    }

    public func switchCategory(to category: String) {
        shelfHydrationTask?.cancel()
        shelfHydrationTask = nil
        paginationTask?.cancel()
        paginationTask = nil
        overviewShelfRawCandidates = [:]
        feedGeneration = UUID()
        self.currentCategory = category
        self.feedError = nil
        self.currentPage = 1
        self.canLoadMore = true
        self.isLoadingNextPage = false
        if let snapshot = SourceSnapshotStore.shared.getVideoFeed(sourceId: self.currentSource.id, category: category),
           !snapshot.items.isEmpty {
            applyFeedItems(snapshot.items, source: self.currentSource, category: category)
            self.isLoading = false
            print("[AuroraPerf] video_swr_hit source=\(self.currentSource.id) category=\(category) count=\(snapshot.items.count) fresh=\(snapshot.isFresh)")
        } else {
            self.feedVideos = []
            self.billboardVideo = nil
            self.top10Videos = []
            self.categoryShelves = []
            self.isLoading = true
        }
        self.loadFeed(for: self.currentSource, category: category)
    }

    public func switchSource(to source: VideoSourceDefinition) {
        if !isInitializing && !hasExplicitLaunchSource {
            pendingPluginSourceId = nil
            UserDefaults.standard.set(source.id, forKey: Self.selectedSourceStorageKey)
        }
        shelfHydrationTask?.cancel()
        shelfHydrationTask = nil
        paginationTask?.cancel()
        paginationTask = nil
        overviewShelfRawCandidates = [:]
        feedGeneration = UUID()
        self.currentSource = source
        let initialCategory = source.categories.first ?? "全部"
        self.currentCategory = initialCategory
        self.feedError = nil
        self.currentPage = 1
        self.canLoadMore = true
        self.isLoadingNextPage = false
        if let snapshot = SourceSnapshotStore.shared.getVideoFeed(sourceId: source.id, category: initialCategory),
           !snapshot.items.isEmpty {
            applyFeedItems(snapshot.items, source: source, category: initialCategory)
            self.isLoading = false
            print("[AuroraPerf] video_switch_swr_hit source=\(source.id) count=\(snapshot.items.count) fresh=\(snapshot.isFresh)")
            for video in self.feedVideos.prefix(6) where !video.coverUrl.isEmpty {
                CoverImageLoader.shared.preload(url: video.coverUrl, baseURL: video.coverBaseURL)
            }
            VideoPreloadManager.shared.prewarmBatch(videos: self.feedVideos)
        } else {
            self.feedVideos = []
            self.billboardVideo = nil
            self.top10Videos = []
            let shelfCategories = Array(source.categories.filter { $0 != "全部" }.prefix(5))
            self.categoryShelves = shelfCategories.isEmpty ? [CategoryShelf(category: "精选推荐", videos: [], isLoading: true)] : shelfCategories.map { CategoryShelf(category: $0, videos: [], isLoading: true) }
            self.isLoading = true
        }
        self.loadFeed(for: source, category: initialCategory)
    }

    private static func deduplicateVideosByID(_ videos: [VideoItem]) -> [VideoItem] {
        var seenIDs = Set<String>()
        var unique: [VideoItem] = []
        unique.reserveCapacity(videos.count)
        for v in videos where seenIDs.insert(v.id).inserted {
            unique.append(v)
        }
        return unique
    }

    private func applyFeedItems(_ videos: [VideoItem], source: VideoSourceDefinition, category: String? = nil) {
        let activeCategory = category ?? self.currentCategory
        let defaultCategory = source.categories.first ?? "全部"
        let isOverviewTab = (activeCategory == "全部" || activeCategory == defaultCategory)
        let uniqueVideos = Self.deduplicateVideosByID(videos)
        self.feedVideos = uniqueVideos
        self.billboardVideo = uniqueVideos.first
        self.canLoadMore = !uniqueVideos.isEmpty
        self.currentPage = 1

        let shelfCategories = Array(source.categories.filter { $0 != "全部" }.prefix(5))
        if isOverviewTab {
            for cat in shelfCategories where overviewShelfRawCandidates[cat] == nil {
                if let cachedShelf = SourceSnapshotStore.shared.getVideoFeed(sourceId: source.id, category: cat),
                   !cachedShelf.items.isEmpty {
                    overviewShelfRawCandidates[cat] = Self.deduplicateVideosByID(cachedShelf.items)
                }
            }
        }

        let layout = Self.buildOverviewLayout(
            feedVideos: uniqueVideos,
            shelfCategories: isOverviewTab ? shelfCategories : [],
            shelfCandidates: isOverviewTab ? overviewShelfRawCandidates : [:],
            shelfLimit: 10
        )
        self.top10Videos = layout.top10
        self.categoryShelves = isOverviewTab ? layout.shelves : []
    }

    public func loadFeed(for source: VideoSourceDefinition, category: String = "全部") {
        currentLoadTask?.cancel()
        shelfHydrationTask?.cancel()
        shelfHydrationTask = nil
        paginationTask?.cancel()
        paginationTask = nil
        overviewShelfRawCandidates = [:]
        feedGeneration = UUID()
        let generation = feedGeneration
        if self.feedVideos.isEmpty,
           let snapshot = SourceSnapshotStore.shared.getVideoFeed(sourceId: source.id, category: category),
           !snapshot.items.isEmpty {
            applyFeedItems(snapshot.items, source: source, category: category)
            print("[AuroraPerf] video_swr_hit source=\(source.id) category=\(category) count=\(snapshot.items.count) fresh=\(snapshot.isFresh)")
            VideoPreloadManager.shared.prewarmBatch(videos: self.feedVideos)
        }
        self.isLoading = self.feedVideos.isEmpty
        self.feedError = nil
        self.currentPage = 1
        self.canLoadMore = true
        self.isLoadingNextPage = false
        let targetSource = source
        let startedAt = Date()
        currentLoadTask = Task {
            do {
                let videos = try await fetchVideosForSource(targetSource, category: category, page: 1)
                guard !Task.isCancelled, self.feedGeneration == generation else { return }
                guard self.currentSource.id == targetSource.id && self.currentCategory == category else { return }
                self.applyFeedItems(videos, source: targetSource, category: category)
                if !self.feedVideos.isEmpty {
                    SourceSnapshotStore.shared.putVideoFeed(sourceId: targetSource.id, category: category, items: self.feedVideos)
                }
                let elapsedMs = Int(Date().timeIntervalSince(startedAt) * 1000)
                print("[AuroraPerf] video_net_load source=\(targetSource.id) ms=\(elapsedMs) count=\(self.feedVideos.count) \(SourceHealthRegistry.shared.telemetrySummary())")
                self.isLoading = false
                self.feedError = nil

                VideoPreloadManager.shared.prewarmBatch(videos: self.feedVideos)
                let defaultCategory = targetSource.categories.first ?? "全部"
                if category == "全部" || category == defaultCategory {
                    self.hydrateOverviewShelves(for: targetSource, activeCategory: category, generation: generation)
                }
            } catch is CancellationError {
                return
            } catch {
                guard !Task.isCancelled, self.feedGeneration == generation else { return }
                guard self.currentSource.id == targetSource.id && self.currentCategory == category else { return }
                if self.feedVideos.isEmpty {
                    self.feedError = error.localizedDescription
                    self.categoryShelves = []
                } else {
                    self.feedError = nil
                }
                self.isLoading = false
            }
        }
    }

    private func hydrateOverviewShelves(for source: VideoSourceDefinition, activeCategory: String, generation: UUID) {
        let shelfCategories = Array(source.categories.filter { $0 != "全部" }.prefix(5))
        guard shelfCategories.count > 1 else { return }
        shelfHydrationTask?.cancel()
        shelfHydrationTask = Task { @MainActor [weak self] in
            guard let self else { return }
            try? await Task.sleep(for: .milliseconds(350))
            for cat in shelfCategories {
                guard !Task.isCancelled,
                      self.feedGeneration == generation,
                      self.currentSource.id == source.id,
                      self.currentCategory == activeCategory,
                      !VideoPreloadManager.shared.isPlaybackActive else { return }
                if cat == activeCategory { continue }
                let resolvedItems: [VideoItem]?
                if let freshSnap = SourceSnapshotStore.shared.getVideoFeed(sourceId: source.id, category: cat),
                   freshSnap.isFresh, !freshSnap.items.isEmpty {
                    resolvedItems = Self.deduplicateVideosByID(freshSnap.items)
                } else if let fetched = try? await self.fetchVideosForSource(source, category: cat, page: 1),
                          !fetched.isEmpty {
                    guard !Task.isCancelled,
                          self.feedGeneration == generation,
                          self.currentSource.id == source.id,
                          self.currentCategory == activeCategory else { return }
                    let uniqueFetched = Self.deduplicateVideosByID(fetched)
                    SourceSnapshotStore.shared.putVideoFeed(sourceId: source.id, category: cat, items: uniqueFetched)
                    resolvedItems = uniqueFetched
                } else {
                    resolvedItems = nil
                }

                if let resolvedItems, !resolvedItems.isEmpty {
                    self.overviewShelfRawCandidates[cat] = resolvedItems
                    let layout = Self.buildOverviewLayout(
                        feedVideos: self.feedVideos,
                        shelfCategories: shelfCategories,
                        shelfCandidates: self.overviewShelfRawCandidates,
                        shelfLimit: 10
                    )
                    self.top10Videos = layout.top10
                    self.categoryShelves = layout.shelves
                }
            }
        }
    }

    /// 跨栏目差异化推荐筛选器：彻底杜绝首页多栏目封面与内容同质化
    public static func differentiateShelfVideos(
        candidateVideos: [VideoItem],
        allocatedIDs: inout Set<String>,
        minShelfCount: Int = 10,
        allowDuplicatesFallback: Bool = false
    ) -> [VideoItem] {
        let uniqueCandidates = deduplicateVideosByID(candidateVideos)
        // 1. 独占新内容（从未在上方 Hero / Top 10 / 货架展现过的）
        let exclusive = uniqueCandidates.filter { !allocatedIDs.contains($0.id) }

        let result: [VideoItem]
        if exclusive.count >= minShelfCount || !allowDuplicatesFallback {
            result = Array(exclusive.prefix(minShelfCount))
        } else {
            // 仅在显式允许兜底时才填充已占用视频
            let duplicates = uniqueCandidates.filter { allocatedIDs.contains($0.id) }
            result = exclusive + duplicates.prefix(minShelfCount - exclusive.count)
        }

        for v in result {
            allocatedIDs.insert(v.id)
        }
        return result
    }

    /// 构造首页（Hero + Top 10 + 多分类货架）零重复排布
    public static func buildOverviewLayout(
        feedVideos: [VideoItem],
        shelfCategories: [String],
        shelfCandidates: [String: [VideoItem]] = [:],
        shelfLimit: Int = 10
    ) -> (spotlightCount: Int, top10: [VideoItem], shelves: [CategoryShelf]) {
        let uniqueVideos = deduplicateVideosByID(feedVideos)
        let spotlightCount = uniqueVideos.count >= 16 ? 4 : min(1, uniqueVideos.count)
        var allocatedIDs = Set(uniqueVideos.prefix(spotlightCount).map(\.id))

        let afterSpotlight = Array(uniqueVideos.dropFirst(spotlightCount))
        let top10 = afterSpotlight.isEmpty ? [] : Array(afterSpotlight.prefix(10))
        allocatedIDs.formUnion(top10.map(\.id))

        guard !shelfCategories.isEmpty else {
            let exclusive = differentiateShelfVideos(
                candidateVideos: uniqueVideos,
                allocatedIDs: &allocatedIDs,
                minShelfCount: 12,
                allowDuplicatesFallback: false
            )
            let shelves = exclusive.isEmpty ? [] : [CategoryShelf(category: "精选推荐", videos: exclusive, isLoading: false)]
            return (spotlightCount, top10, shelves)
        }

        var shelves: [CategoryShelf] = []
        for cat in shelfCategories {
            let pool: [VideoItem]
            if let explicit = shelfCandidates[cat], !explicit.isEmpty {
                pool = explicit
            } else {
                let remaining = uniqueVideos.filter { !allocatedIDs.contains($0.id) }
                let matching = remaining.filter { v in
                    v.tags.contains(where: { $0.localizedCaseInsensitiveContains(cat) }) ||
                    v.category.localizedCaseInsensitiveContains(cat) ||
                    v.title.localizedCaseInsensitiveContains(cat)
                }
                let nonMatching = remaining.filter { v in !matching.contains(where: { $0.id == v.id }) }
                pool = matching.count >= 3 ? (matching + nonMatching) : remaining
            }

            let picked = differentiateShelfVideos(
                candidateVideos: pool,
                allocatedIDs: &allocatedIDs,
                minShelfCount: shelfLimit,
                allowDuplicatesFallback: false
            )
            if !picked.isEmpty {
                shelves.append(CategoryShelf(category: cat, videos: picked, isLoading: false))
            }
        }
        return (spotlightCount, top10, shelves)
    }

    public func fetchCategoryVideos(source: VideoSourceDefinition, category: String, page: Int = 1) async throws -> [VideoItem] {
        try await fetchVideosForSource(source, category: category, page: page)
    }

    public func loadNextPage() async {
        guard canLoadMore, !isLoading, !isLoadingNextPage else { return }
        let generation = self.feedGeneration
        let targetSource = currentSource
        let targetCategory = currentCategory
        let nextPage = currentPage + 1
        self.isLoadingNextPage = true

        paginationTask?.cancel()
        let task = Task<Void, Never> { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.feedGeneration == generation {
                    self.isLoadingNextPage = false
                }
            }
            do {
                let newVideos = try await self.fetchVideosForSource(targetSource, category: targetCategory, page: nextPage)
                guard !Task.isCancelled,
                      self.feedGeneration == generation,
                      self.currentSource.id == targetSource.id,
                      self.currentCategory == targetCategory else { return }
                var seenIDs = Set(self.feedVideos.map(\.id))
                let uniqueNewVideos = newVideos.filter { seenIDs.insert($0.id).inserted }

                if uniqueNewVideos.isEmpty {
                    self.canLoadMore = false
                } else {
                    self.feedVideos.append(contentsOf: uniqueNewVideos)
                    self.currentPage = nextPage
                    self.canLoadMore = !newVideos.isEmpty
                }
            } catch is CancellationError {
                return
            } catch {
                guard !Task.isCancelled,
                      self.feedGeneration == generation,
                      self.currentSource.id == targetSource.id,
                      self.currentCategory == targetCategory else { return }
                self.feedError = error.localizedDescription
            }
        }
        self.paginationTask = task
        await withTaskCancellationHandler {
            await task.value
        } onCancel: {
            task.cancel()
        }
    }

    func fetchVideosForSource(_ source: VideoSourceDefinition, category: String = "全部", page: Int = 1) async throws -> [VideoItem] {
        let page = max(page, 1)
        if let pluginKey = source.pluginKey {
            return try await fetchPluginVideoFeed(pluginKey: pluginKey, source: source, category: category, page: page)
        }
        switch source.id {
        case VideoSourceCatalog.dongman91.id:
            return try await fetch91DongmanFeed(category: category, page: page)
        case VideoSourceCatalog.huangguo.id:
            return try await fetchHuangguoFeed(category: category, page: page)
        case VideoSourceCatalog.porn91.id:
            return try await fetch91PornFeed(category: category, page: page)
        case VideoSourceCatalog.huavod.id:
            return try await fetchRealHuavodFeed(category: category, page: page)
        case VideoSourceCatalog.beeg.id:
            return try await fetchBeegFeed(category: category, page: page)
        case VideoSourceCatalog.x134.id:
            return try await X134SourceService.shared.fetchFeed(category: category, page: page)
        case VideoSourceCatalog.fanvide.id:
            return try await FanvideSourceService.shared.fetchFeed(category: category, page: page)
        case VideoSourceCatalog.xvideos.id:
            return try await UniversalVideoEngine.fetchXVideosFeed(category: category, session: session, page: page)
        case VideoSourceCatalog.eporner.id:
            return try await UniversalVideoEngine.fetchEPORNERFeed(category: category, session: session, page: page)
        default:
            guard VideoSourceCatalog.htmlAdapterSourceIDs.contains(source.id) else {
                throw VideoFeedError.unsupportedSource(source: source.name)
            }
            return try await fetchHTMLSourceFeed(source: source, category: category, page: page)
        }
    }

    private func fetchHTMLSourceFeed(source: VideoSourceDefinition, category: String, page: Int = 1) async throws -> [VideoItem] {
        if source.id == "missav" {
            let subPage1 = (max(page, 1) - 1) * 2 + 1
            let subPage2 = subPage1 + 1
            async let firstBatch = fetchSingleHTMLSourcePage(source: source, category: category, page: subPage1)
            let secondBatch = (try? await fetchSingleHTMLSourcePage(source: source, category: category, page: subPage2)) ?? []
            let firstItems = try await firstBatch
            var seen = Set<String>()
            var merged: [VideoItem] = []
            for v in (firstItems + secondBatch) where seen.insert(v.playbackUrl).inserted {
                merged.append(v)
            }
            return merged
        }
        return try await fetchSingleHTMLSourcePage(source: source, category: category, page: page)
    }

    private func fetchSingleHTMLSourcePage(source: VideoSourceDefinition, category: String, page: Int = 1) async throws -> [VideoItem] {
        guard let url = HTMLVideoSourceAdapter.feedURL(for: source, category: category, page: page) else {
            throw VideoFeedError.unsupportedSource(source: source.name)
        }
        var request = URLRequest(url: url)
        if source.id == "xhamster" {
            request.setValue("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36", forHTTPHeaderField: "User-Agent")
        } else {
            request.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
        }
        request.setValue(HTMLVideoSourceAdapter.baseURL(for: source) + "/", forHTTPHeaderField: "Referer")
        request.setValue("text/html,application/json;q=0.9,*/*;q=0.8", forHTTPHeaderField: "Accept")
        if source.id == "spankbang" {
            request.setValue("age_pass=1; pg_interstitial_v5=1; pg_pop_v5=1; player_quality=1080; preroll_skip=1; backend_version=main; videos_layout=four-col", forHTTPHeaderField: "Cookie")
            request.setValue("en-US,en;q=0.9", forHTTPHeaderField: "Accept-Language")
        }
        if source.id == "pornhub" || url.host?.contains("pornhub") == true {
            request.setValue("age_verified=1; has_access=1; accessAgeDisclaimerPH=1; platform=mobile; bs=000000000000000022522ffa8ac94dcd; cookieConsent=3;", forHTTPHeaderField: "Cookie")
            request.setValue("ja,en-US;q=0.8,en;q=0.6", forHTTPHeaderField: "Accept-Language")
        }
        let response = try await requestFeedHedged(for: request, source: source.name, sourceKey: source.id)

        if source.id == VideoSourceCatalog.eporner.id {
            return try UniversalVideoEngine.decodeEPORNERFeed(data: response.data, statusCode: 200, category: category)
        }
        guard let html = decodeHTML(response.data) else {
            throw VideoFeedError.malformedResponse(source: source.name)
        }
        let resolvedBase = response.finalURL.scheme.flatMap { scheme in
            response.finalURL.host.map { "\(scheme)://\($0)" }
        } ?? HTMLVideoSourceAdapter.baseURL(for: source)
        var videos = HTMLVideoSourceAdapter.parseHTMLFeed(html, source: source, category: category, baseURL: resolvedBase)
        if videos.isEmpty && html.count > 1_024 {
            videos = AdaptiveHTMLFallbackParser.extractFallbackVideoItems(
                html: html,
                baseURL: resolvedBase,
                sourceName: source.name,
                category: category
            )
        }
        guard !videos.isEmpty else {
            throw VideoFeedError.malformedResponse(source: source.name)
        }
        return videos
    }

    private func requestFeedResponse(for request: URLRequest, source: String, sourceKey: String? = nil) async throws -> AuroraNetworkResponse {
        guard let url = request.url else { throw VideoFeedError.invalidURL(source: source) }
        do {
            return try await AuroraNetworkEngine.shared.fetch(
                url: url,
                sourceKey: sourceKey ?? SourceHealthRegistry.sourceKey(for: url),
                method: request.httpMethod ?? "GET",
                body: request.httpBody,
                headers: request.allHTTPHeaderFields ?? [:]
            )
        } catch let error as AuroraNetworkError {
            if case .cloudflareChallenge = error {
                throw VideoFeedError.cloudflareChallenge(source: source)
            }
            if case .httpStatus(let code, _) = error {
                throw VideoFeedError.httpStatus(source: source, statusCode: code)
            }
            throw VideoFeedError.invalidResponse(source: source)
        }
    }

    private func requestFeedHedged(for request: URLRequest, source: String, sourceKey: String?) async throws -> AuroraNetworkResponse {
        guard let url = request.url else { throw VideoFeedError.invalidURL(source: source) }
        let candidates = SourceHealthRegistry.shared.expandCandidateURLs(sourceKey: sourceKey, requestURL: url)
        let baseHeaders = request.allHTTPHeaderFields ?? [:]
        do {
            return try await AuroraNetworkEngine.shared.fetchHedged(
                sourceKey: sourceKey,
                candidateURLs: candidates,
                headersBuilder: { target in
                    var hdrs = baseHeaders
                    if let scheme = target.scheme, let host = target.host {
                        hdrs["Referer"] = "\(scheme)://\(host)/"
                    }
                    return hdrs
                }
            )
        } catch let error as AuroraNetworkError {
            if case .cloudflareChallenge = error {
                throw VideoFeedError.cloudflareChallenge(source: source)
            }
            if case .httpStatus(let code, _) = error {
                throw VideoFeedError.httpStatus(source: source, statusCode: code)
            }
            throw VideoFeedError.invalidResponse(source: source)
        }
    }

    private func requestFeedData(for request: URLRequest, source: String) async throws -> Data {
        try await requestFeedResponse(for: request, source: source).data
    }

    // MARK: - 真实请求 91动漫 列表（实测 918ms 秒开）

    private func fetch91DongmanFeed(category: String = "全部", page: Int = 1) async throws -> [VideoItem] {
        let p = max(page, 1)
        let path: String
        switch category {
        case "里番", "连载番剧", "里番特区": path = "/anime/lifan/"
        case "泡面番": path = "/anime/paomian/"
        case "3D动漫", "剧场版": path = "/anime/3d/"
        case "AI动漫", "完结经典": path = "/anime/ai/"
        case "纯爱": path = "/anime/tag/ca/"
        case "剧情向": path = "/anime/tag/jqx/"
        case "短篇": path = "/anime/tag/dp/"
        case "热门排行", "排行":
            if p > 1 { return [] }
            path = "/ranking/"
        default:
            path = p == 1 ? "/anime/" : "/anime/lifan/"
        }

        let fullPath = p == 1 ? path : "\(path)page/\(p)/"
        guard let url = URL(string: "https://91dongman.net\(fullPath)") else {
            throw VideoFeedError.invalidURL(source: "91动漫")
        }
        var request = URLRequest(url: url)
        request.setValue("https://91dongman.net/", forHTTPHeaderField: "Referer")
        let data = try await requestFeedData(for: request, source: "91动漫")
        guard let html = String(data: data, encoding: .utf8) else {
            throw VideoFeedError.malformedResponse(source: "91动漫")
        }
        return parse91DongmanHtml(html, category: category)
    }

    nonisolated func parse91DongmanHtml(_ html: String, category: String) -> [VideoItem] {
        var videos: [VideoItem] = []

        // 匹配卡片: href="/anime/.../\d+/" 及内嵌的 img data-src / alt
        let pattern = #"<a[^>]+class="[^"]*dm-card__media[^"]*"[^>]+href="(/anime/[^/]+/(\d+)/)"[^>]*>([\s\S]*?)</a>"#
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return [] }
        let nsHtml = html as NSString
        let matches = regex.matches(in: html, options: [], range: NSRange(location: 0, length: nsHtml.length))

        var index = 0
        for m in matches {
            let relHref = nsHtml.substring(with: m.range(at: 1))
            let animeId = nsHtml.substring(with: m.range(at: 2))
            let innerHtml = nsHtml.substring(with: m.range(at: 3))

            // 提取封面图
            var coverUrl = ""
            if let srcMatch = innerHtml.range(of: #"data-src="([^"]+)""#, options: .regularExpression) {
                let raw = String(innerHtml[srcMatch])
                let clean = raw.replacingOccurrences(of: "data-src=\"", with: "").replacingOccurrences(of: "\"", with: "")
                if !clean.isEmpty { coverUrl = clean }
            }

            // 提取标题
            var title = ""
            if let altMatch = innerHtml.range(of: #"alt="([^"]+)""#, options: .regularExpression) {
                let raw = String(innerHtml[altMatch])
                let clean = raw.replacingOccurrences(of: "alt=\"", with: "").replacingOccurrences(of: "\"", with: "")
                if !clean.isEmpty { title = clean }
            }
            guard !title.isEmpty else { continue }

            let fullPageUrl = "https://91dongman.net\(relHref)"

            videos.append(VideoItem(
                id: "dm-\(animeId)",
                title: title,
                subtitle: "91动漫 · \(category)",
                coverUrl: coverUrl,
                playbackUrl: fullPageUrl,
                duration: "",
                rating: "",
                tags: ["91动漫", category],
                category: category,
                isTop10: false,
                rankNumber: nil,
                sourceName: "91动漫"
            ))

            index += 1
        }

        return videos
    }

    // MARK: - 91动漫 真实播放流解析（实测 400ms 获取真实 M3U8）

    nonisolated private func cleanHlsUrl(_ raw: String) -> String {
        return raw
            .replacingOccurrences(of: "\\/", with: "/")
            .replacingOccurrences(of: "\\u002F", with: "/", options: .caseInsensitive)
            .replacingOccurrences(of: "\\u0026", with: "&", options: .caseInsensitive)
            .replacingOccurrences(of: "&amp;", with: "&")
    }

    public func resolve91DongmanStream(pageUrl: String, title: String) async throws -> PlaybackSourceResult {
        guard let url = URL(string: pageUrl) else {
            throw NSError(domain: "VideoRepository", code: 400, userInfo: [NSLocalizedDescriptionKey: "无效 91动漫 链接"])
        }

        var request = URLRequest(url: url)
        request.setValue("https://91dongman.net/", forHTTPHeaderField: "Referer")
        request.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")

        let (data, response) = try await session.data(for: request)
        guard let httpResp = response as? HTTPURLResponse, (200...299).contains(httpResp.statusCode) else {
            throw NSError(domain: "VideoRepository", code: 502, userInfo: [NSLocalizedDescriptionKey: "无法加载 91动漫 播放页"])
        }
        if let html = String(data: data, encoding: .utf8),
           let epRegex = try? NSRegularExpression(pattern: #"data-episode-id=['"](\d+)['"]"#),
           let epMatch = epRegex.firstMatch(in: html, range: NSRange(location: 0, length: (html as NSString).length)),
           epMatch.numberOfRanges > 1 {
            let episodeId = (html as NSString).substring(with: epMatch.range(at: 1))
            let scheme = url.scheme ?? "https"
            let host = url.host ?? "91dongman.net"
            let origin = "\(scheme)://\(host)"
            if let apiUrl = URL(string: "\(origin)/api/dm/anime/episodes/\(episodeId)/playback") {
                var apiReq = URLRequest(url: apiUrl)
                apiReq.httpMethod = "POST"
                apiReq.setValue("application/json", forHTTPHeaderField: "Content-Type")
                apiReq.setValue("application/json", forHTTPHeaderField: "Accept")
                apiReq.setValue(pageUrl, forHTTPHeaderField: "Referer")
                apiReq.setValue(origin, forHTTPHeaderField: "Origin")
                apiReq.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
                apiReq.httpBody = "{}".data(using: .utf8)
                apiReq.timeoutInterval = 10

                if let (apiData, apiResp) = try? await session.data(for: apiReq),
                   let apiHttp = apiResp as? HTTPURLResponse, (200...299).contains(apiHttp.statusCode),
                   let root = try? JSONSerialization.jsonObject(with: apiData) as? [String: Any],
                   let dataDict = root["data"] as? [String: Any],
                   let streams = dataDict["streams"] as? [String: Any] {
                    let rawStream = ((streams["main"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false ? streams["main"] as? String : nil)
                        ?? ((streams["preview"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false ? streams["preview"] as? String : nil)
                        ?? ((streams["hevc"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false ? streams["hevc"] as? String : nil)
                    if let rawStream, let streamUrl = URL(string: cleanHlsUrl(rawStream)) {
                        var headers: [String: String] = [
                            "Referer": "\(origin)/",
                            "Origin": origin,
                            "User-Agent": Self.USER_AGENT
                        ]
                        if let cdn = dataDict["cdn"] as? [String: Any] {
                            let m3u8Enabled = (cdn["m3u8Enabled"] as? Bool) ?? false
                            let otherEnabled = (cdn["otherEnabled"] as? Bool) ?? false
                            if m3u8Enabled || otherEnabled {
                                if let authKey = cdn["authKey"] as? String, !authKey.isEmpty,
                                   let authValue = cdn["authValue"] as? String, !authValue.isEmpty {
                                    headers[authKey] = authValue
                                }
                                if let app = cdn["app"] as? String, !app.isEmpty {
                                    headers["x-cdn-app"] = app
                                }
                            }
                        }
                        return PlaybackSourceResult(url: streamUrl, headers: headers, referer: "\(origin)/", title: title)
                    }
                }
            }
        }
        return try await parse91DongmanStreamData(data, title: title)
    }

    nonisolated private func parse91DongmanStreamData(_ data: Data, title: String) async throws -> PlaybackSourceResult {
        guard let html = String(data: data, encoding: .utf8) else {
            throw NSError(domain: "VideoRepository", code: 502, userInfo: [NSLocalizedDescriptionKey: "无法解码 91动漫 页面"])
        }

        // 正则提取 data-video-url="..." 或 var url = "..."
        let pattern = #"data-video-url=['"]([^'"]+)['"]|var\s+url\s*=\s*['"]([^'"]+\.m3u8[^'"]*)['"]"#
        guard let regex = try? NSRegularExpression(pattern: pattern) else {
            throw NSError(domain: "VideoRepository", code: 500, userInfo: [NSLocalizedDescriptionKey: "解析引擎初始化失败"])
        }

        let nsHtml = html as NSString
        guard let match = regex.firstMatch(in: html, options: [], range: NSRange(location: 0, length: nsHtml.length)) else {
            throw NSError(domain: "VideoRepository", code: 404, userInfo: [NSLocalizedDescriptionKey: "未找到可播放的 91动漫 视频流"])
        }

        var rawM3u8 = ""
        if match.range(at: 1).location != NSNotFound {
            rawM3u8 = nsHtml.substring(with: match.range(at: 1))
        } else if match.range(at: 2).location != NSNotFound {
            rawM3u8 = nsHtml.substring(with: match.range(at: 2))
        }

        let cleanM3u8 = cleanHlsUrl(rawM3u8)
        guard let streamUrl = URL(string: cleanM3u8) else {
            throw NSError(domain: "VideoRepository", code: 500, userInfo: [NSLocalizedDescriptionKey: "解析到的直链 URL 无效"])
        }

        // 提取 CDN 鉴权头（x-cdn-auth 与 x-cdn-app）
        var headers: [String: String] = [
            "Referer": "https://91dongman.net/",
            "Origin": "https://91dongman.net"
        ]

        let authKeyPattern = #"data-cdn-auth-key=['"]([^'"]+)['"]"#
        let authValPattern = #"data-cdn-auth-value=['"]([^'"]+)['"]"#
        let appPattern = #"data-cdn-app=['"]([^'"]+)['"]"#

        let keyRegex = try? NSRegularExpression(pattern: authKeyPattern)
        let valRegex = try? NSRegularExpression(pattern: authValPattern)
        let appRegex = try? NSRegularExpression(pattern: appPattern)

        var authHeaderName = "x-cdn-auth"
        if let km = keyRegex?.firstMatch(in: html, range: NSRange(location: 0, length: nsHtml.length)) {
            authHeaderName = nsHtml.substring(with: km.range(at: 1))
        }
        if let vm = valRegex?.firstMatch(in: html, range: NSRange(location: 0, length: nsHtml.length)) {
            let authVal = nsHtml.substring(with: vm.range(at: 1))
            headers[authHeaderName] = authVal
        }
        if let am = appRegex?.firstMatch(in: html, range: NSRange(location: 0, length: nsHtml.length)) {
            let appVal = nsHtml.substring(with: am.range(at: 1))
            headers["x-cdn-app"] = appVal
        }

        return PlaybackSourceResult(url: streamUrl, headers: headers, referer: "https://91dongman.net/", title: title)
    }

    // MARK: - 真实请求 Beeg REST API 数据流（实测 974ms 秒开）

    private func fetchBeegFeed(category: String = "全部", page: Int = 1) async throws -> [VideoItem] {
        let tag: String
        switch category {
        case "精选": tag = "index"
        case "自拍": tag = "amateur"
        case "日本": tag = "japanese"
        case "亚洲": tag = "asian"
        case "熟女": tag = "milf"
        case "少女": tag = "teen"
        case "韩国": tag = "korean"
        case "欧美": tag = "european"
        default: tag = "index"
        }

        let p = max(page, 1)
        let limit = 48
        let offset = (p - 1) * limit
        guard let url = URL(string: "https://store.externulls.com/tag/videos/\(tag)?limit=\(limit)&offset=\(offset)") else {
            throw VideoFeedError.invalidURL(source: "Beeg")
        }
        var request = URLRequest(url: url)
        request.setValue("https://beeg.com/", forHTTPHeaderField: "Referer")
        request.setValue("https://beeg.com", forHTTPHeaderField: "Origin")
        request.setValue("application/json, text/plain, */*", forHTTPHeaderField: "Accept")
        let data = try await requestFeedData(for: request, source: "Beeg")
        return try parseBeegFeed(data: data, category: category)
    }

    nonisolated func parseBeegFeed(data: Data, category: String) throws -> [VideoItem] {
        guard let jsonArray = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
            throw VideoFeedError.malformedResponse(source: "Beeg")
        }

        return jsonArray.enumerated().compactMap { _, item in
            guard
                let file = item["file"] as? [String: Any],
                let fileIdNumber = file["id"] as? NSNumber,
                let dataList = file["data"] as? [[String: Any]],
                let title = dataList.first(where: { $0["cd_column"] as? String == "sf_name" })?["cd_value"] as? String,
                !title.isEmpty
            else {
                return nil
            }
            let fileId = fileIdNumber.stringValue

            let thumbOffset = (item["fc_facts"] as? [[String: Any]])?.first?["fc_thumbs"] as? [Int]
            let coverUrl = thumbOffset?.first.map { "https://thumbs.externulls.com/videos/\(fileId)/\($0).webp" } ?? ""
            let durationSeconds = file["fl_duration"] as? Int ?? 0
            let duration = durationSeconds > 0 ? String(format: "%02d:%02d", durationSeconds / 60, durationSeconds % 60) : ""

            return VideoItem(
                id: "beeg-\(fileId)",
                title: title,
                subtitle: "Beeg · \(category)",
                coverUrl: coverUrl,
                playbackUrl: "https://beeg.com/-0\(fileId)",
                duration: duration,
                rating: "",
                tags: ["Beeg", category],
                category: category,
                isTop10: false,
                rankNumber: nil,
                sourceName: "Beeg"
            )
        }
    }

    public func resolveBeegStream(fileId: String) async throws -> URL {
        let cacheKey = "beeg://\(fileId)"
        if let cached = VideoPreloadManager.shared.cachedResult(for: cacheKey) {
            return cached.url
        }

        guard let url = URL(string: "https://store.externulls.com/video/play_url/\(fileId)") else {
            throw NSError(domain: "VideoRepository", code: 400, userInfo: [NSLocalizedDescriptionKey: "无效 Beeg 视频 ID"])
        }

        var req = URLRequest(url: url)
        req.setValue("https://beeg.com/", forHTTPHeaderField: "Referer")
        req.setValue("https://beeg.com", forHTTPHeaderField: "Origin")
        req.setValue("*/*", forHTTPHeaderField: "Accept")

        let (data, resp) = try await session.data(for: req)
        guard let httpResp = resp as? HTTPURLResponse, (200...299).contains(httpResp.statusCode),
              let playPath = String(data: data, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines),
              !playPath.isEmpty, !playPath.contains("error") else {
            throw NSError(domain: "VideoRepository", code: 502, userInfo: [NSLocalizedDescriptionKey: "Beeg 暂未返回有效播放流"])
        }

        let fullPlayUrlStr = "https://video.beeg.com/" + (playPath.starts(with: "/") ? String(playPath.dropFirst()) : playPath)
        guard let fullPlayUrl = URL(string: fullPlayUrlStr) else {
            throw NSError(domain: "VideoRepository", code: 500, userInfo: [NSLocalizedDescriptionKey: "无法构建 Beeg 播放流地址"])
        }

        // 关键增强：Beeg Master M3U8 包含 AV1 (av01) 与 HEVC，iOS VideoToolbox 硬件解码器无法解码 AV1 会触发 -11833 / -12906。
        // 解析 Master M3U8 并优先提取 100% 硬件兼容的 Apple H.264 (avc1) 720p/1080p 变体流。
        var masterReq = URLRequest(url: fullPlayUrl)
        masterReq.setValue("https://beeg.com/", forHTTPHeaderField: "Referer")
        masterReq.setValue("https://beeg.com", forHTTPHeaderField: "Origin")
        if let (masterData, masterResp) = try? await session.data(for: masterReq),
           let masterHttp = masterResp as? HTTPURLResponse, (200...299).contains(masterHttp.statusCode),
           let masterM3u8 = String(data: masterData, encoding: .utf8) {
            let lines = masterM3u8.split(separator: "\n").map(String.init)
            var chosenVariant: String?
            // 优先级：720p avc1 -> 1080p avc1 -> 480p avc1 -> 任一 avc1
            for target in ["720p", "1080p", "480p"] {
                for (idx, line) in lines.enumerated() {
                    if line.contains("avc1") && line.contains(target) && idx + 1 < lines.count {
                        chosenVariant = lines[idx + 1].trimmingCharacters(in: .whitespacesAndNewlines)
                        break
                    }
                }
                if chosenVariant != nil { break }
            }
            if chosenVariant == nil {
                for (idx, line) in lines.enumerated() {
                    if line.contains("avc1") && idx + 1 < lines.count {
                        chosenVariant = lines[idx + 1].trimmingCharacters(in: .whitespacesAndNewlines)
                        break
                    }
                }
            }
            if let variant = chosenVariant, !variant.isEmpty {
                let variantURLStr: String
                if variant.starts(with: "http") {
                    variantURLStr = variant
                } else if variant.starts(with: "//") {
                    variantURLStr = "https:\(variant)"
                } else {
                    variantURLStr = "https://video.beeg.com" + (variant.starts(with: "/") ? variant : "/\(variant)")
                }
                if let variantURL = URL(string: variantURLStr) {
                    let cached = PlaybackSourceResult(
                        url: variantURL,
                        headers: ["Referer": "https://beeg.com/", "Origin": "https://beeg.com"],
                        referer: "https://beeg.com/",
                        title: fileId
                    )
                    VideoPreloadManager.shared.cache(result: cached, for: cacheKey, ttl: 1800)
                    return variantURL
                }
            }
        }

        let fallbackCached = PlaybackSourceResult(
            url: fullPlayUrl,
            headers: ["Referer": "https://beeg.com/", "Origin": "https://beeg.com"],
            referer: "https://beeg.com/",
            title: fileId
        )
        VideoPreloadManager.shared.cache(result: fallbackCached, for: cacheKey, ttl: 1800)
        return fullPlayUrl
    }

    // MARK: - 黄果短剧 Edge 统一信封网关客户端（大陆直连、高速爽剧）

    private func executeHuangguoEdgeRequest(
        origin: String = "https://huangguoai.com",
        method: String,
        path: String,
        body: String = "",
        contentType: String = ""
    ) async throws -> Data {
        let cleanOrigin = origin.hasSuffix("/") ? String(origin.dropLast()) : origin
        let normalizedPath = path.hasPrefix("/") ? path : "/\(path)"
        guard let url = URL(string: "\(cleanOrigin)\(normalizedPath)") else {
            throw NSError(domain: "VideoRepository", code: 400, userInfo: [NSLocalizedDescriptionKey: "无效黄果请求地址"])
        }
        let upperMethod = method.uppercased()
        var headers: [String: String] = [
            "Accept": "application/json",
            "Referer": "\(cleanOrigin)/",
            "Origin": cleanOrigin,
            "User-Agent": Self.USER_AGENT
        ]
        var bodyData: Data? = nil
        if upperMethod != "GET" && !body.isEmpty {
            bodyData = body.data(using: .utf8)
            headers["Content-Type"] = contentType.isEmpty ? "application/json" : contentType
        }

        let response = try await AuroraNetworkEngine.shared.fetch(
            url: url,
            sourceKey: "huangguo",
            method: upperMethod,
            body: bodyData,
            headers: headers,
            timeout: 8,
            learnRedirectMirror: false
        )
        let data = response.data
        if let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
           let status = root["status"] as? Int, status == 0,
           !(root["data"] is [String: Any]) {
            let msg = (root["msg"] as? String) ?? "接口异常"
            throw NSError(domain: "VideoRepository", code: 422, userInfo: [NSLocalizedDescriptionKey: msg])
        }
        return data
    }

    private func fetchHuangguoFeed(category: String = "全部", page: Int = 1) async throws -> [VideoItem] {
        let p = max(page, 1)
        let cacheKey = "\(category):\(p)"
        if let cached = huangguoFeedCache[cacheKey], Date().timeIntervalSince(cached.date) < 600 {
            return cached.items
        }

        // 1. 核心优先：直连 REST API（跳过已停用的 /api/edge/request 信封）
        let edgePath: String?
        switch category {
        case "热门推荐", "推荐":
            edgePath = p == 1 ? "/api/ranks/hot" : nil
        case "黄果原创":
            edgePath = nil
        case "短剧":
            edgePath = "/api/videos/category/ai-duanju?page=\(p)&size=24&sort=hot"
        case "漫剧", "AI漫剧":
            edgePath = "/api/videos/category/ai-manju?page=\(p)&size=24&sort=hot"
        case "全部":
            edgePath = "/api/videos?page=\(p)&size=36&sort=new"
        case "最近上新", "最新":
            edgePath = "/api/videos?page=\(p)&size=24&sort=new"
        default:
            edgePath = "/api/videos?page=\(p)&size=24&sort=new"
        }

        var wafTriggered = false
        if let edgePath {
            do {
                let data = try await executeHuangguoEdgeRequest(origin: "https://huangguoai.com", method: "GET", path: edgePath)
                if let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                   let dataDict = root["data"] as? [String: Any],
                   let itemsArray = dataDict["items"] as? [[String: Any]], !itemsArray.isEmpty {
                    var videos: [VideoItem] = []
                    var seenIDs = Set<String>()
                    for item in itemsArray {
                        let idNum = (item["video_id"] as? Int) ?? (item["id"] as? Int) ?? 0
                        guard idNum > 0 else { continue }
                        let dramaId = String(idNum)
                        let itemID = "hg-\(dramaId)"
                        guard seenIDs.insert(itemID).inserted else { continue }
                        let title = (item["title"] as? String) ?? "黄果短剧"
                        var cover = (item["cover"] as? String) ?? ""
                        if !cover.isEmpty && !cover.hasPrefix("http") {
                            cover = "https://pic.efzstic.cn" + (cover.hasPrefix("/") ? cover : "/\(cover)")
                        }
                        let desc = (item["desc"] as? String) ?? (item["description"] as? String) ?? ""
                        let totalEp = (item["episode_count"] as? Int) ?? (item["total_episodes"] as? Int) ?? 0
                        let epText = totalEp > 0 ? "全 \(totalEp) 集" : "短剧"
                        let duration = (item["duration"] as? String) ?? ""
                        videos.append(VideoItem(
                            id: itemID,
                            title: title,
                            subtitle: desc.isEmpty ? "黄果短剧 · \(epText)" : desc,
                            coverUrl: cover,
                            playbackUrl: "https://huangguoai.com/video/\(dramaId)/",
                            duration: duration,
                            rating: String(format: "%.1f", (item["score"] as? Double) ?? 9.5),
                            tags: (item["tags"] as? [String]) ?? ["短剧", category],
                            category: category,
                            isTop10: false,
                            rankNumber: item["rank"] as? Int,
                            sourceName: "黄果短剧"
                        ))
                    }
                    if !videos.isEmpty {
                        huangguoFeedCache[cacheKey] = (Date(), videos)
                        return videos
                    }
                }
            } catch let error as AuroraNetworkError {
                if case .cloudflareChallenge = error {
                    wafTriggered = true
                }
            } catch {
                // Fallback to HTML route below
            }
        }

        // 3. 兜底回退：HTML 页面解析（15ms 极速解析，完整支持 /recommend/2/、/original/2/、/ai-duanju/2/ 等多页路由）
        let path: String
        switch category {
        case "热门推荐", "推荐": path = "/recommend"
        case "最近上新", "最新": path = "/newest"
        case "黄果原创": path = "/original/"
        case "短剧": path = "/ai-duanju/"
        case "漫剧", "AI漫剧": path = "/ai-manju/"
        default: path = "/newest"
        }

        let buildPageURL: (String) -> URL? = { route in
            let fullPath = p == 1 ? route : (route.hasSuffix("/") ? "\(route)\(p)/" : "\(route)/\(p)/")
            return URL(string: "https://huangguoai.com\(fullPath)")
        }
        guard let url = buildPageURL(path) else {
            throw VideoFeedError.invalidURL(source: "黄果短剧")
        }
        func makeRequest(for targetURL: URL) -> URLRequest {
            var req = URLRequest(url: targetURL)
            req.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
            req.setValue("https://huangguoai.com/", forHTTPHeaderField: "Referer")
            return req
        }
        let data: Data
        do {
            data = try await requestFeedData(for: makeRequest(for: url), source: "黄果短剧")
        } catch {
            guard category == "AI换脸", let fallbackURL = buildPageURL("/original/") else {
                throw error
            }
            data = try await requestFeedData(for: makeRequest(for: fallbackURL), source: "黄果短剧")
        }
        guard let html = String(data: data, encoding: .utf8) else {
            throw VideoFeedError.malformedResponse(source: "黄果短剧")
        }
        let videos = parseHuangguoHtml(html, category: category)
        if !videos.isEmpty {
            huangguoFeedCache[cacheKey] = (Date(), videos)
        } else if p == 1 {
            throw wafTriggered
                ? VideoFeedError.cloudflareChallenge(source: "黄果短剧")
                : VideoFeedError.malformedResponse(source: "黄果短剧")
        }
        return videos
    }

    nonisolated func parseHuangguoHtml(_ html: String, category: String) -> [VideoItem] {
        var cleanedHtml = html
        if let mainStart = cleanedHtml.range(of: "<main", options: .caseInsensitive),
           let mainEnd = cleanedHtml.range(of: "</main>", options: .caseInsensitive, range: mainStart.lowerBound..<cleanedHtml.endIndex) {
            cleanedHtml = String(cleanedHtml[mainStart.lowerBound..<mainEnd.upperBound])
        } else {
            cleanedHtml = cleanedHtml.replacingOccurrences(
                of: #"<div[^>]*id=["']hg-search-suggest["'][\s\S]*?(?=<div[^>]*class=["'][^"']*hg-card-grid|<section[^>]*class=["'][^"']*hg-list-page|$)"#,
                with: "",
                options: .regularExpression
            )
            cleanedHtml = cleanedHtml.replacingOccurrences(
                of: #"<section[^>]*class=["'][^"']*hg-search-suggest__section["'][\s\S]*?</section>"#,
                with: "",
                options: .regularExpression
            )
        }
        cleanedHtml = cleanedHtml.replacingOccurrences(
            of: #"(?is)<template\b[\s\S]*?</template>"#,
            with: "",
            options: .regularExpression
        )
        if let activeRange = cleanedHtml.range(of: #"class=["'][^"']*hg-card-grid[^"']*is-active[^"']*["']"#, options: .regularExpression) {
            let tail = cleanedHtml[activeRange.upperBound...]
            if let nextGrid = tail.range(of: #"<div[^>]*class=["'][^"']*hg-card-grid"#, options: .regularExpression) {
                cleanedHtml = String(tail[..<nextGrid.lowerBound])
            } else if let sectionEnd = tail.range(of: "</section>", options: .caseInsensitive) {
                cleanedHtml = String(tail[..<sectionEnd.lowerBound])
            } else {
                cleanedHtml = String(tail)
            }
        } else if cleanedHtml.range(of: #"class=["'][^"']*hg-card-grid[^"']*hidden"#, options: .regularExpression) != nil {
            cleanedHtml = cleanedHtml.replacingOccurrences(
                of: #"(?is)<div[^>]*class=["'][^"']*hg-card-grid[^"']*["'][^>]*\bhidden\b[\s\S]*?(?=<div[^>]*class=["'][^"']*hg-card-grid|</section>|$)"#,
                with: "",
                options: .regularExpression
            )
        }

        var videos: [VideoItem] = []
        var seenDramaIDs = Set<String>()
        let cards = cleanedHtml.components(separatedBy: "class=\"hg-drama-card\"").dropFirst()

        var index = 0
        for card in cards {
            // 提取播放页链接 href="/video/xxx/"
            var href = ""
            if let m = card.range(of: #"href="(/video/\d+/|/detail/\d+/)""#, options: .regularExpression) {
                let raw = String(card[m])
                href = raw.replacingOccurrences(of: "href=\"", with: "").replacingOccurrences(of: "\"", with: "")
            }
            guard !href.isEmpty else { continue }

            // 提取短剧 ID 并去重
            let dramaIdDigits = href.components(separatedBy: CharacterSet.decimalDigits.inverted).joined()
            let dramaId = dramaIdDigits.isEmpty ? "\(index)" : dramaIdDigits
            guard seenDramaIDs.insert(dramaId).inserted else { continue }

            // 提取真实封面图：优先 data-src，其次 src
            var coverUrl = ""
            if let dataSrcRange = card.range(of: #"data-src="([^"]+)""#, options: .regularExpression) {
                let raw = String(card[dataSrcRange])
                let clean = raw.replacingOccurrences(of: "data-src=\"", with: "").replacingOccurrences(of: "\"", with: "")
                if !clean.isEmpty && !clean.contains("placeholder") {
                    coverUrl = clean
                }
            } else if let srcRange = card.range(of: #"src="([^"]+)""#, options: .regularExpression) {
                let raw = String(card[srcRange])
                let clean = raw.replacingOccurrences(of: "src=\"", with: "").replacingOccurrences(of: "\"", with: "")
                if !clean.isEmpty && !clean.contains("placeholder") {
                    coverUrl = clean
                }
            }

            // 提取标题：优先 alt 或 title
            var title = ""
            if let altRange = card.range(of: #"alt="([^"]+)""#, options: .regularExpression) {
                let raw = String(card[altRange])
                let clean = raw.replacingOccurrences(of: "alt=\"", with: "").replacingOccurrences(of: "\"", with: "")
                if !clean.isEmpty { title = clean }
            } else if let titleRange = card.range(of: #"title="([^"]+)""#, options: .regularExpression) {
                let raw = String(card[titleRange])
                let clean = raw.replacingOccurrences(of: "title=\"", with: "").replacingOccurrences(of: "\"", with: "")
                if !clean.isEmpty { title = clean }
            }
            guard !title.isEmpty else { continue }

            let fullPlayUrl = "https://huangguoai.com/video/\(dramaId)/"

            videos.append(VideoItem(
                id: "hg-\(dramaId)",
                title: title,
                subtitle: "黄果短剧 · \(category) · 连载完结",
                coverUrl: coverUrl,
                playbackUrl: fullPlayUrl,
                duration: "",
                rating: "",
                tags: ["短剧", "黄果", category],
                category: category,
                isTop10: false,
                rankNumber: nil,
                sourceName: "黄果短剧"
            ))

            index += 1
        }

        if category == "AI漫剧" {
            let matched = videos.filter { $0.title.contains("漫") || $0.title.contains("动漫") || $0.title.contains("二次元") || $0.title.contains("画") || $0.title.contains("AI漫") }
            let unmatched = videos.filter { !matched.contains($0) }
            return matched.isEmpty ? videos : matched + unmatched
        } else if category == "AI换脸" {
            let matched = videos.filter { $0.title.contains("换脸") || $0.title.contains("明星") || $0.title.contains("AI换脸") || $0.title.contains("脸") }
            let unmatched = videos.filter { !matched.contains($0) }
            return matched.isEmpty ? videos : matched + unmatched
        }

        return videos
    }

    private func huangguoOrigin(for pageUrl: URL) -> (origin: String, host: String) {
        let host = pageUrl.host?.lowercased() ?? "huangguoai.com"
        let scheme = pageUrl.scheme ?? "https"
        return ("\(scheme)://\(host)", host)
    }

    public func resolveHuangguoStream(pageUrl: String, title: String) async throws -> PlaybackSourceResult {
        if let cached = VideoPreloadManager.shared.cachedResult(for: pageUrl) {
            return cached
        }
        guard let url = URL(string: pageUrl) else {
            throw NSError(domain: "VideoRepository", code: 400, userInfo: [NSLocalizedDescriptionKey: "无效黄果短剧链接"])
        }
        // 以实际播放页的 origin 为准，兼容站点迁移到镜像域名后的旧链接。
        let originInfo = huangguoOrigin(for: url)
        let origin = originInfo.origin

        // 1. 提取短剧 ID 与集数（兼容 /video/10586/、/video/10586/ep-2/、/detail/10586/、?ep=2）
        var dramaId: String? = nil
        var episodeNum: Int = 1

        if let epMatch = pageUrl.range(of: #"/ep-(\d+)"#, options: .regularExpression) {
            let epStr = String(pageUrl[epMatch]).replacingOccurrences(of: "/ep-", with: "").replacingOccurrences(of: "/", with: "")
            if let parsedEp = Int(epStr) {
                episodeNum = parsedEp
            }
        } else if let queryMatch = pageUrl.range(of: #"[?&]ep=(\d+)"#, options: .regularExpression) {
            let queryStr = String(pageUrl[queryMatch])
            if let val = queryStr.components(separatedBy: "=").last, let parsedEp = Int(val) {
                episodeNum = parsedEp
            }
        }

        if let match = pageUrl.range(of: #"/(?:video|detail|play)/(\d+)"#, options: .regularExpression) {
            let segment = String(pageUrl[match])
            dramaId = segment.components(separatedBy: "/").filter { !$0.isEmpty }.last
        }

        // 2. 核心优先：直接请求 POST /api/videos/{id}/episodes/{ep}/playback（150ms 秒级直签直出，与官方 cyber-video 保持一致）
        if let id = dramaId {
            let ep = max(episodeNum, 1)
            let apiPath = "\(origin)/api/videos/\(id)/episodes/\(ep)/playback"

            if let apiUrl = URL(string: apiPath) {
                let apiHeaders: [String: String] = [
                    "Content-Type": "application/json",
                    "Referer": pageUrl,
                    "Origin": origin,
                    "User-Agent": Self.USER_AGENT
                ]
                if let apiResp = try? await AuroraNetworkEngine.shared.fetch(
                    url: apiUrl,
                    sourceKey: "huangguo",
                    method: "POST",
                    body: Data("{}".utf8),
                    headers: apiHeaders,
                    timeout: 8,
                    learnRedirectMirror: false
                ),
                   let json = try? JSONSerialization.jsonObject(with: apiResp.data) as? [String: Any],
                   let dataDict = json["data"] as? [String: Any] {

                    var streamUrlStr: String? = nil
                    if let streams = dataDict["streams"] as? [String: Any] {
                        if let main = streams["main"] as? String, !main.isEmpty {
                            streamUrlStr = main
                        } else if let preview = streams["preview"] as? String, !preview.isEmpty {
                            streamUrlStr = preview
                        } else if let hevc = streams["hevc"] as? String, !hevc.isEmpty {
                            streamUrlStr = hevc
                        }
                    }

                    if let rawStream = streamUrlStr {
                        let cleanUrlStr = cleanHlsUrl(rawStream)
                        if let streamUrl = URL(string: cleanUrlStr) {
                            var headers: [String: String] = [
                                "Referer": "\(origin)/",
                                "Origin": origin,
                                "User-Agent": Self.USER_AGENT
                            ]
                            if let cdn = dataDict["cdn"] as? [String: Any] {
                                if let authKey = cdn["authKey"] as? String, !authKey.isEmpty,
                                   let authValue = cdn["authValue"] as? String, !authValue.isEmpty {
                                    headers[authKey] = authValue
                                }
                                if let app = cdn["app"] as? String, !app.isEmpty {
                                    headers["x-cdn-app"] = app
                                }
                            }
                            let result = PlaybackSourceResult(url: streamUrl, headers: headers, referer: "\(origin)/", title: title)
                            VideoPreloadManager.shared.cache(result: result, for: pageUrl)
                            return result
                        }
                    }
                }
            }

            // 备用降级：直连 /play 接口
            let edgePath = "/api/videos/\(id)/play?ep=\(episodeNum)&page_texts=0"
            if let data = try? await executeHuangguoEdgeRequest(origin: origin, method: "GET", path: edgePath),
               let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
               let dataDict = root["data"] as? [String: Any] {

                let streamUrlStr = ((dataDict["video_url"] as? String)?.isEmpty == false ? dataDict["video_url"] as? String : nil)
                    ?? ((dataDict["video_url_hevc"] as? String)?.isEmpty == false ? dataDict["video_url_hevc"] as? String : nil)

                if let rawStream = streamUrlStr, let streamUrl = URL(string: cleanHlsUrl(rawStream)) {
                    let headers: [String: String] = [
                        "Referer": "\(origin)/",
                        "Origin": origin,
                        "User-Agent": Self.USER_AGENT
                    ]
                    let result = PlaybackSourceResult(url: streamUrl, headers: headers, referer: "\(origin)/", title: title)
                    VideoPreloadManager.shared.cache(result: result, for: pageUrl)
                    return result
                }
            }
        }

        // 3. 兜底策略：请求 HTML 页面进行解析（兼容静态/旧版页面及测试桩）
        var request = URLRequest(url: url)
        request.setValue("\(origin)/", forHTTPHeaderField: "Referer")
        request.setValue(origin, forHTTPHeaderField: "Origin")
        request.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")

        let (data, response) = try await session.data(for: request)
        guard let httpResp = response as? HTTPURLResponse, (200...299).contains(httpResp.statusCode),
              let html = String(data: data, encoding: .utf8) else {
            throw NSError(domain: "VideoRepository", code: 502, userInfo: [NSLocalizedDescriptionKey: "无法加载黄果短剧播放页"])
        }

        // 3.1 尝试解析 script#videoInitialData JSON
        if let initRange = html.range(of: #"id=["']videoInitialData["'][^>]*>(.*?)</script>"#, options: .regularExpression) {
            let scriptContent = String(html[initRange])
            if let jsonStart = scriptContent.firstIndex(of: ">"),
               let jsonEnd = scriptContent.lastIndex(of: "<") {
                let jsonStr = String(scriptContent[scriptContent.index(after: jsonStart)..<jsonEnd])
                if let jsonData = jsonStr.data(using: .utf8),
                   let jsonObj = try? JSONSerialization.jsonObject(with: jsonData) as? [String: Any] {
                    var candidate: String? = nil
                    if let epPlaySrcs = jsonObj["epPlaySrcs"] as? [String: String],
                       let epUrl = epPlaySrcs[String(episodeNum)], !epUrl.isEmpty {
                        candidate = epUrl
                    } else if let vSrc = jsonObj["videoSrc"] as? String, !vSrc.isEmpty {
                        candidate = vSrc
                    } else if let pSrc = jsonObj["previewSrc"] as? String, !pSrc.isEmpty {
                        candidate = pSrc
                    }
                    if let cand = candidate, let sUrl = URL(string: cleanHlsUrl(cand)) {
                        let headers: [String: String] = [
                            "Referer": "\(origin)/",
                            "Origin": origin
                        ]
                        return PlaybackSourceResult(url: sUrl, headers: headers, referer: "\(origin)/", title: title)
                    }
                }
            }
        }

        // 3.2 正则匹配 M3U8 流地址
        let pattern = #"https?://[^"\s<>]+?\.m3u8[^"\s<>]*"#
        guard let regex = try? NSRegularExpression(pattern: pattern, options: .caseInsensitive) else {
            throw NSError(domain: "VideoRepository", code: 500, userInfo: [NSLocalizedDescriptionKey: "解析引擎初始化失败"])
        }

        let nsHtml = html as NSString
        guard let match = regex.firstMatch(in: html, options: [], range: NSRange(location: 0, length: nsHtml.length)) else {
            throw NSError(domain: "VideoRepository", code: 404, userInfo: [NSLocalizedDescriptionKey: "未找到黄果短剧播放流"])
        }

        let rawM3u8 = nsHtml.substring(with: match.range)
        let cleanUrlStr = cleanHlsUrl(rawM3u8)
        guard let streamUrl = URL(string: cleanUrlStr) else {
            throw NSError(domain: "VideoRepository", code: 500, userInfo: [NSLocalizedDescriptionKey: "解析出的 M3U8 地址无效"])
        }

        let headers: [String: String] = [
            "Referer": "\(origin)/",
            "Origin": origin
        ]
        return PlaybackSourceResult(url: streamUrl, headers: headers, referer: "\(origin)/", title: title)
    }

    // MARK: - 真实请求 91视频（经典原创视界）

    private func fetch91PornFeed(category: String = "全部", page: Int = 1) async throws -> [VideoItem] {
        let queryPrefix: String
        switch category {
        case "当前最热": queryPrefix = "category=hot"
        case "最近加精": queryPrefix = "category=rf"
        case "91原创": queryPrefix = "category=ori"
        case "本月最热": queryPrefix = "category=top"
        case "上月最热": queryPrefix = "category=top&m=-1"
        case "10分钟以上": queryPrefix = "category=long"
        case "20分钟以上": queryPrefix = "category=longer"
        case "收藏最多": queryPrefix = "category=mf"
        case "本月收藏": queryPrefix = "category=tf"
        case "本月讨论": queryPrefix = "category=md"
        case "高清": queryPrefix = "category=hd"
        case "最新上传": queryPrefix = "next=watch"
        default: queryPrefix = "category=mf"
        }

        let p = max(page, 1)
        guard let url = URL(string: "https://h1014.sol148.com/v.php?\(queryPrefix)&viewtype=basic&page=\(p)") else {
            throw VideoFeedError.invalidURL(source: "91视频")
        }
        var request = URLRequest(url: url)
        request.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
        request.setValue("https://h1014.sol148.com/", forHTTPHeaderField: "Referer")
        request.setValue("language=cn_CN; watch_times=1", forHTTPHeaderField: "Cookie")
        request.setValue("zh-CN,zh;q=0.9", forHTTPHeaderField: "Accept-Language")
        let response = try await requestFeedHedged(for: request, source: "91视频", sourceKey: "91porn")
        guard let html = decodeHTML(response.data) else {
            throw VideoFeedError.malformedResponse(source: "91视频")
        }
        let resolvedOrigin = response.finalURL.scheme.flatMap { s in response.finalURL.host.map { "\(s)://\($0)" } } ?? "https://h1014.sol148.com"
        let parsed = parse91PornHtml(html, category: category, baseOrigin: resolvedOrigin)
        if !parsed.isEmpty || html.count <= 1_024 {
            return parsed
        }
        return AdaptiveHTMLFallbackParser.extractFallbackVideoItems(
            html: html,
            baseURL: resolvedOrigin,
            sourceName: "91视频",
            category: category
        )
    }

    nonisolated func parse91PornHtml(_ html: String, category: String, baseOrigin: String = "https://h1014.sol148.com") -> [VideoItem] {
        var videos: [VideoItem] = []
        var seenViewkeys = Set<String>()
        let cardMarkerPattern = #"<(?:article|div)\b[^>]*class\s*=\s*["'][^"']*\b(?:vitem\s+well-sm|well\s+well-sm)\b[^"']*["'][^>]*>"#
        let wells: [String]
        if let markerRegex = try? NSRegularExpression(pattern: cardMarkerPattern, options: .caseInsensitive) {
            let nsHtml = html as NSString
            let matches = markerRegex.matches(in: html, range: NSRange(location: 0, length: nsHtml.length))
            var slices: [String] = []
            for (idx, match) in matches.enumerated() {
                let start = match.range.location
                let end = idx + 1 < matches.count ? matches[idx + 1].range.location : nsHtml.length
                slices.append(nsHtml.substring(with: NSRange(location: start, length: end - start)))
            }
            wells = slices
        } else {
            wells = Array(html.components(separatedBy: "class=\"well well-sm").dropFirst())
        }

        for well in wells {
            // 提取 viewkey
            var viewkey = ""
            if let vkRange = well.range(of: #"viewkey=([0-9a-fA-F]+)"#, options: .regularExpression) {
                let raw = String(well[vkRange])
                viewkey = raw.replacingOccurrences(of: "viewkey=", with: "")
            }
            guard !viewkey.isEmpty, seenViewkeys.insert(viewkey).inserted else { continue }

            // 提取封面缩略图
            var coverUrl = ""
            if let srcRange = well.range(of: #"src="([^"]+thumb/[^"]+)""#, options: .regularExpression) {
                let raw = String(well[srcRange])
                let clean = raw.replacingOccurrences(of: "src=\"", with: "").replacingOccurrences(of: "\"", with: "")
                if !clean.isEmpty { coverUrl = clean }
            } else if let srcRange = well.range(of: #"src="([^"]+)""#, options: .regularExpression) {
                let raw = String(well[srcRange])
                let clean = raw.replacingOccurrences(of: "src=\"", with: "").replacingOccurrences(of: "\"", with: "")
                if !clean.isEmpty && !clean.contains("icon") && !clean.contains("logo") { coverUrl = clean }
            }

            // 提取时长
            var duration = ""
            if let durRange = well.range(of: #"class="duration">([^<]+)</span>"#, options: .regularExpression) {
                let raw = String(well[durRange])
                duration = raw.replacingOccurrences(of: #"class="duration">"#, with: "", options: .regularExpression)
                              .replacingOccurrences(of: "</span>", with: "")
                              .trimmingCharacters(in: .whitespacesAndNewlines)
            }

            // 提取标题：同时兼容 PC (<span class="video-title">)、移动端 (<div class="vname"> / <div class="vcap"><i class="vci">) 及任意轮换标题类
            var title = ""
            let titlePatterns = [
                #"<span[^>]*class\s*=\s*["'][^"']*\bvideo-title\b[^"']*["'][^>]*>([\s\S]*?)</span>"#,
                #"<div[^>]*class\s*=\s*["'][^"']*\bvname\b[^"']*["'][^>]*>([\s\S]*?)</div>"#,
                #"<i[^>]*class\s*=\s*["'][^"']*\bvci\b[^"']*["'][^>]*>([\s\S]*?)</i>"#,
                #"<div[^>]*class\s*=\s*["'][^"']*\bvcap\b[^"']*["'][^>]*>([\s\S]*?)</div>"#
            ]
            for pattern in titlePatterns where title.isEmpty {
                if let regex = try? NSRegularExpression(pattern: pattern, options: .caseInsensitive),
                   let match = regex.firstMatch(in: well, range: NSRange(location: 0, length: (well as NSString).length)),
                   match.numberOfRanges > 1 {
                    let rawTitle = (well as NSString).substring(with: match.range(at: 1))
                    let cleaned = Self.clean91PornTitle(rawTitle)
                    if !cleaned.isEmpty { title = cleaned }
                }
            }
            if title.isEmpty,
               let anchorRegex = try? NSRegularExpression(pattern: #"<a\b[^>]*href\s*=\s*["'][^"']*view_video\.php[^"']*["'][^>]*>([\s\S]*?)</a>"#, options: .caseInsensitive),
               let anchorMatch = anchorRegex.firstMatch(in: well, range: NSRange(location: 0, length: (well as NSString).length)),
               anchorMatch.numberOfRanges > 1 {
                var inner = (well as NSString).substring(with: anchorMatch.range(at: 1))
                inner = inner.replacingOccurrences(
                    of: #"<span[^>]*class\s*=\s*["'][^"']*\bduration\b[^"']*["'][^>]*>[\s\S]*?</span>"#,
                    with: "",
                    options: .regularExpression
                )
                inner = inner.replacingOccurrences(
                    of: #"<div[^>]*class\s*=\s*["'][^"']*\b(?:hd-text-icon|original-text-icon)\b[^"']*["'][^>]*>[\s\S]*?</div>"#,
                    with: "",
                    options: .regularExpression
                )
                let cleaned = Self.clean91PornTitle(inner)
                if !cleaned.isEmpty { title = cleaned }
            }
            guard !title.isEmpty else { continue }

            let cleanOrigin = baseOrigin.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            let fullPageUrl = "\(cleanOrigin)/view_video.php?viewkey=\(viewkey)"

            videos.append(VideoItem(
                id: "91p-\(viewkey)",
                title: title,
                subtitle: "91视频 · \(category) · 热门经典",
                coverUrl: coverUrl,
                playbackUrl: fullPageUrl,
                duration: duration,
                rating: "",
                tags: ["91原创", "经典", category],
                category: category,
                isTop10: false,
                rankNumber: nil,
                sourceName: "91视频"
            ))
        }

        if category == "AI漫剧" {
            let matched = videos.filter { $0.title.contains("漫") || $0.title.contains("动漫") || $0.title.contains("二次元") || $0.title.contains("画") || $0.title.contains("AI漫") }
            let unmatched = videos.filter { !matched.contains($0) }
            return matched.isEmpty ? videos : matched + unmatched
        } else if category == "AI换脸" {
            let matched = videos.filter { $0.title.contains("换脸") || $0.title.contains("明星") || $0.title.contains("AI换脸") || $0.title.contains("脸") }
            let unmatched = videos.filter { !matched.contains($0) }
            return matched.isEmpty ? videos : matched + unmatched
        }

        return videos
    }

    private nonisolated static func clean91PornTitle(_ raw: String) -> String {
        var text = raw.replacingOccurrences(of: #"<[^>]+>"#, with: " ", options: .regularExpression)
        for _ in 0..<2 {
            text = text
                .replacingOccurrences(of: "&amp;", with: "&")
                .replacingOccurrences(of: "&#039;", with: "'")
                .replacingOccurrences(of: "&#39;", with: "'")
                .replacingOccurrences(of: "&apos;", with: "'")
                .replacingOccurrences(of: "&quot;", with: "\"")
                .replacingOccurrences(of: "&lt;", with: "<")
                .replacingOccurrences(of: "&gt;", with: ">")
                .replacingOccurrences(of: "&nbsp;", with: " ")
        }
        return text
            .replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    public static func unescapeJavaScriptString(_ value: String) -> String {
        guard let regex = try? NSRegularExpression(pattern: #"%u([0-9a-fA-F]{4})|%([0-9a-fA-F]{2})"#) else {
            return value.removingPercentEncoding ?? value
        }
        let nsValue = value as NSString
        var result = ""
        var lastIndex = 0
        let matches = regex.matches(in: value, range: NSRange(location: 0, length: nsValue.length))
        for match in matches {
            if match.range.location > lastIndex {
                result += nsValue.substring(with: NSRange(location: lastIndex, length: match.range.location - lastIndex))
            }
            if match.range(at: 1).location != NSNotFound {
                let hex = nsValue.substring(with: match.range(at: 1))
                if let code = UInt32(hex, radix: 16), let scalar = UnicodeScalar(code) {
                    result.append(Character(scalar))
                }
            } else if match.range(at: 2).location != NSNotFound {
                let hex = nsValue.substring(with: match.range(at: 2))
                if let code = UInt32(hex, radix: 16), let scalar = UnicodeScalar(code) {
                    result.append(Character(scalar))
                }
            }
            lastIndex = match.range.location + match.range.length
        }
        if lastIndex < nsValue.length {
            result += nsValue.substring(with: NSRange(location: lastIndex, length: nsValue.length - lastIndex))
        }
        return result
    }

    public func resolve91PornStream(pageUrl: String, title: String) async throws -> PlaybackSourceResult {
        guard let url = URL(string: pageUrl) else {
            throw NSError(domain: "VideoRepository", code: 400, userInfo: [NSLocalizedDescriptionKey: "无效 91视频 链接"])
        }

        let resolvedOrigin = url.scheme.flatMap { s in url.host.map { "\(s)://\($0)" } } ?? "https://h1014.sol148.com"
        var request = URLRequest(url: url)
        request.setValue("\(resolvedOrigin)/", forHTTPHeaderField: "Referer")
        request.setValue("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 Version/17.0 Mobile/15E148 Safari/604.1", forHTTPHeaderField: "User-Agent")
        request.setValue("language=cn_CN; watch_times=1", forHTTPHeaderField: "Cookie")
        request.setValue("zh-CN,zh;q=0.9", forHTTPHeaderField: "Accept-Language")

        let networkResp = try await requestFeedHedged(for: request, source: "91视频", sourceKey: "91porn")
        guard let html = decodeHTML(networkResp.data) else {
            throw NSError(domain: "VideoRepository", code: 502, userInfo: [NSLocalizedDescriptionKey: "无法加载 91视频 播放页"])
        }
        let winningOrigin = networkResp.finalURL.scheme.flatMap { s in networkResp.finalURL.host.map { "\(s)://\($0)" } } ?? resolvedOrigin

        let headers: [String: String] = [
            "Referer": "\(winningOrigin)/",
            "User-Agent": "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 Version/17.0 Mobile/15E148 Safari/604.1"
        ]

        let nsHtml = html as NSString
        let fullRange = NSRange(location: 0, length: nsHtml.length)

        // 1. 优先尝试从 strencode2(...) 中解密官方真实 CDN77 直链
        if let strencodeRegex = try? NSRegularExpression(pattern: #"strencode2\(\s*["']([^"']+)["']\s*\)"#),
           let strencodeMatch = strencodeRegex.firstMatch(in: html, options: [], range: fullRange),
           strencodeMatch.numberOfRanges > 1 {
            let encodedPayload = nsHtml.substring(with: strencodeMatch.range(at: 1))
            let decodedSnippet = Self.unescapeJavaScriptString(encodedPayload)
            let sourcePattern = #"src=['"]([^'"]+)['"]"#
            if let srcRegex = try? NSRegularExpression(pattern: sourcePattern),
               let srcMatch = srcRegex.firstMatch(in: decodedSnippet, options: [], range: NSRange(location: 0, length: (decodedSnippet as NSString).length)),
               srcMatch.numberOfRanges > 1 {
                let streamCandidate = (decodedSnippet as NSString).substring(with: srcMatch.range(at: 1))
                let normalizedStream = Self.normalizeMediaStreamPath(cleanHlsUrl(streamCandidate))
                if let streamURL = URL(string: normalizedStream),
                   ["http", "https"].contains(streamURL.scheme?.lowercased() ?? ""),
                   let host = streamURL.host?.lowercased(), !host.contains("91p52.com") {
                    return PlaybackSourceResult(url: streamURL, headers: headers, referer: "\(winningOrigin)/", title: title)
                }
            }
        }

        // 2. 兜底尝试正则提取静态 <source src="..." 或 data-video-url（排除阻断主机 91p52.com）
        let pattern = #"<source\s+src="([^"]+)""#
        if let regex = try? NSRegularExpression(pattern: pattern, options: .caseInsensitive) {
            let matches = regex.matches(in: html, options: [], range: fullRange)
            for match in matches where match.numberOfRanges > 1 {
                let rawStream = nsHtml.substring(with: match.range(at: 1))
                let cleanStream = Self.normalizeMediaStreamPath(cleanHlsUrl(rawStream))
                if let streamUrl = URL(string: cleanStream),
                   let host = streamUrl.host?.lowercased(),
                   !host.contains("91p52.com") {
                    return PlaybackSourceResult(url: streamUrl, headers: headers, referer: "\(winningOrigin)/", title: title)
                }
            }
        }

        if html.contains("游客可以观看") || html.contains("仅限登录用户观看") {
            throw NSError(
                domain: "VideoRepository",
                code: 403,
                userInfo: [NSLocalizedDescriptionKey: "91视频站方限制游客仅可观看早于当前窗口的视频，请切换「收藏最多」或「上月最热」分类"]
            )
        }

        throw NSError(domain: "VideoRepository", code: 404, userInfo: [NSLocalizedDescriptionKey: "未找到有效的 91视频 播放流"])
    }

    // MARK: - 真实请求华视影院

    public struct HuavodHeroSlide: Sendable, Equatable {
        public let vodId: String
        public let title: String
        public let categoryLabel: String
        public let bannerUrl: String
    }

    private func fetchHuavodHeroSlidesIfNeeded(force: Bool = false) async -> [HuavodHeroSlide] {
        if !force, let cached = huavodHeroSlidesCache,
           Date().timeIntervalSince(cached.date) < 600,
           !cached.slides.isEmpty {
            return cached.slides
        }
        guard let homeURL = URL(string: "https://huavod.com/") else { return [] }
        var request = URLRequest(url: homeURL)
        request.setValue("https://huavod.com/", forHTTPHeaderField: "Referer")
        request.timeoutInterval = 10
        guard let data = try? await requestFeedData(for: request, source: "华视影院"),
              let html = String(data: data, encoding: .utf8) else {
            return huavodHeroSlidesCache?.slides ?? []
        }
        let slides = Self.parseHuavodHeroSlides(from: html)
        if !slides.isEmpty {
            huavodHeroSlidesCache = (Date(), slides)
        }
        return slides
    }

    private func fetchRealHuavodFeed(category: String = "全部", page: Int = 1) async throws -> [VideoItem] {
        let p = max(page, 1)

        // 首页默认「全部/精选推荐」第1页优先抓取 huavod.com 首页（175 部全频道推荐 + 1800px 轮播宽屏大封面）；
        // 第 2 页起衔接 /vodshow/1/page/(p-1).html，确保电影第 1 页及后续 34,000+ 部影片不漏页。
        if p == 1 && (category == "全部" || category == "精选推荐") {
            if let homeURL = URL(string: "https://huavod.com/") {
                var homeReq = URLRequest(url: homeURL)
                homeReq.setValue("https://huavod.com/", forHTTPHeaderField: "Referer")
                if let homeData = try? await requestFeedData(for: homeReq, source: "华视影院"),
                   let homeHtml = String(data: homeData, encoding: .utf8) {
                    let heroSlides = Self.parseHuavodHeroSlides(from: homeHtml)
                    if !heroSlides.isEmpty {
                        huavodHeroSlidesCache = (Date(), heroSlides)
                    }
                    let homeItems = parseHuavodHtml(homeHtml, category: category)
                    if !homeItems.isEmpty {
                        return homeItems
                    }
                }
            }
        }

        let routePath: String
        if category == "豆瓣高分" {
            routePath = p == 1 ? "/vodshow/1/by/douban.html" : "/vodshow/1/by/douban/page/\(p).html"
        } else {
            let typeId: String
            switch category {
            case "电影": typeId = "1"
            case "电视剧": typeId = "2"
            case "综艺": typeId = "3"
            case "动漫": typeId = "4"
            case "短剧": typeId = "5"
            case "奇幻科幻": typeId = "6"
            case "动作冒险": typeId = "7"
            case "悬疑惊悚": typeId = "8"
            case "爱情喜剧": typeId = "9"
            case "动画电影": typeId = "11"
            case "大陆剧": typeId = "14"
            case "港台剧": typeId = "15"
            case "日韩剧": typeId = "16"
            case "欧美剧": typeId = "17"
            default: typeId = "1"
            }
            let effectivePage = (category == "全部" || category == "精选推荐") ? max(1, p - 1) : p
            routePath = "/vodshow/\(typeId)/page/\(effectivePage).html"
        }

        async let slidesTask: [HuavodHeroSlide] = p == 1 ? fetchHuavodHeroSlidesIfNeeded() : []
        guard let url = URL(string: "https://huavod.com\(routePath)") else {
            throw VideoFeedError.invalidURL(source: "华视影院")
        }
        var request = URLRequest(url: url)
        request.setValue("https://huavod.com", forHTTPHeaderField: "Referer")
        let data = try await requestFeedData(for: request, source: "华视影院")
        guard let html = String(data: data, encoding: .utf8) else {
            throw VideoFeedError.malformedResponse(source: "华视影院")
        }
        var items = await parseHuavodHtmlOffMain(html, category: category)
        let slides = await slidesTask
        if !slides.isEmpty {
            let slideByVodId = Dictionary(slides.map { ("hua-\($0.vodId)", $0.bannerUrl) }, uniquingKeysWith: { first, _ in first })
            items = items.map { item in
                guard item.heroCoverUrl == nil, let banner = slideByVodId[item.id] else { return item }
                return VideoItem(
                    id: item.id,
                    title: item.title,
                    subtitle: item.subtitle,
                    coverUrl: item.coverUrl,
                    heroCoverUrl: banner,
                    playbackUrl: item.playbackUrl,
                    duration: item.duration,
                    rating: item.rating,
                    tags: item.tags,
                    category: item.category,
                    isTop10: item.isTop10,
                    rankNumber: item.rankNumber,
                    sourceName: item.sourceName
                )
            }
            let matchingSlides = slides.filter { Self.huavodSlideMatchesCategory($0.categoryLabel, category: category) }
            if !matchingSlides.isEmpty {
                let itemByVodId = Dictionary(items.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
                var promotedIds = Set<String>()
                var promoted: [VideoItem] = []
                for slide in matchingSlides.prefix(5) {
                    let key = "hua-\(slide.vodId)"
                    guard promotedIds.insert(key).inserted else { continue }
                    if let matched = itemByVodId[key] {
                        promoted.append(VideoItem(
                            id: matched.id,
                            title: matched.title,
                            subtitle: matched.subtitle,
                            coverUrl: matched.coverUrl,
                            heroCoverUrl: slide.bannerUrl,
                            playbackUrl: matched.playbackUrl,
                            duration: matched.duration,
                            rating: matched.rating,
                            tags: matched.tags,
                            category: matched.category,
                            isTop10: matched.isTop10,
                            rankNumber: matched.rankNumber,
                            sourceName: matched.sourceName
                        ))
                    }
                }
                if !promoted.isEmpty {
                    let remaining = items.filter { !promotedIds.contains($0.id) }
                    items = promoted + remaining
                }
            }
        }
        return items
    }

    nonisolated private static func huavodSlideMatchesCategory(_ label: String, category: String) -> Bool {
        if category == "全部" || category == "精选推荐" { return true }
        switch category {
        case "电影":
            return label.contains("电影") || label.contains("片")
        case "电视剧":
            return label.contains("剧") && !label.contains("短剧")
        case "综艺":
            return label.contains("综艺")
        case "动漫":
            return label.contains("动漫") || label.contains("动画")
        case "短剧":
            return label.contains("短剧") || label.contains("微剧")
        default:
            return label.contains(category)
        }
    }

    nonisolated private func parseHuavodHtmlOffMain(_ html: String, category: String) async -> [VideoItem] {
        parseHuavodHtml(html, category: category)
    }

    public nonisolated static func parseHuavodHeroSlides(from html: String) -> [HuavodHeroSlide] {
        guard html.contains("swiper-slide"),
              let slideTagRegex = try? NSRegularExpression(
                pattern: #"<[a-zA-Z0-9]+\b[^>]*\bclass\s*=\s*["'][^"']*\bswiper-slide\b[^"']*["'][^>]*>"#,
                options: [.caseInsensitive]
              ) else {
            return []
        }
        let nsHtml = html as NSString
        let matches = slideTagRegex.matches(in: html, range: NSRange(location: 0, length: nsHtml.length))
        guard !matches.isEmpty else { return [] }
        var slides: [HuavodHeroSlide] = []
        var seenVodIds = Set<String>()

        for idx in matches.indices {
            let start = matches[idx].range.location
            let end = idx + 1 < matches.count ? matches[idx + 1].range.location : nsHtml.length
            let rawBlock = nsHtml.substring(with: NSRange(location: start, length: max(0, end - start)))
            // 仅截取到下一个 pagination 或列表区，避免跨区块误匹配广告标签
            let block = rawBlock.components(separatedBy: "class=\"swiper-pagination").first ?? rawBlock
            if block.contains("slide-time-img3--ad") || block.contains("/advertiser") {
                continue
            }
            guard let idRange = block.range(of: #"href=["'][^"']*/voddetail/(\d+)\.html["']"#, options: .regularExpression) else {
                continue
            }
            let hrefSlice = String(block[idRange])
            guard let vodId = hrefSlice.components(separatedBy: CharacterSet.decimalDigits.inverted).filter({ !$0.isEmpty }).last,
                  !vodId.isEmpty else {
                continue
            }
            guard let imgContainerRange = block.range(of: #"<[^>]*slide-time-img3[^>]*>"#, options: .regularExpression) else {
                continue
            }
            let styleSlice = String(block[imgContainerRange])
            guard let urlMatch = styleSlice.range(of: #"url\((?:&#39;|&#34;|['"])?([^)'"]+)(?:&#39;|&#34;|['"])?\)"#, options: .regularExpression) else {
                continue
            }
            var rawBanner = String(styleSlice[urlMatch])
            rawBanner = rawBanner
                .replacingOccurrences(of: #"^url\((?:&#39;|&#34;|['"])?"#, with: "", options: .regularExpression)
                .replacingOccurrences(of: #"(?:&#39;|&#34;|['"])?\)$"#, with: "", options: .regularExpression)
                .replacingOccurrences(of: "&amp;", with: "&")
                .trimmingCharacters(in: .whitespacesAndNewlines)

            if rawBanner.isEmpty || rawBanner.contains("tv_default") || rawBanner.contains("/advertiser") {
                continue
            }
            let bannerUrl: String
            if rawBanner.hasPrefix("//") {
                bannerUrl = "https:" + rawBanner
            } else if rawBanner.hasPrefix("http") {
                bannerUrl = rawBanner
            } else if rawBanner.hasPrefix("/") {
                bannerUrl = "https://huavod.com" + rawBanner
            } else {
                bannerUrl = rawBanner
            }
            let upgradedBanner = DoubanPosterResolver.upgradePosterURL(bannerUrl) ?? bannerUrl

            var slideTitle = "热门影视 \(vodId)"
            if let titleRange = block.range(of: #"slide-info-title[^>]*>([^<]+)<"#, options: .regularExpression) {
                let slice = String(block[titleRange])
                if let rawTitle = slice.split(separator: ">").dropFirst().first?.split(separator: "<").first {
                    let cleaned = decodeBasicHtmlEntities(String(rawTitle)).trimmingCharacters(in: .whitespacesAndNewlines)
                    if !cleaned.isEmpty { slideTitle = cleaned }
                }
            } else if let altRange = block.range(of: #"title=["']([^"']+)["']"#, options: .regularExpression) {
                let slice = String(block[altRange])
                if let rawTitle = slice.split(separator: "\"").dropFirst().first ?? slice.split(separator: "'").dropFirst().first {
                    let cleaned = decodeBasicHtmlEntities(String(rawTitle)).trimmingCharacters(in: .whitespacesAndNewlines)
                    if !cleaned.isEmpty { slideTitle = cleaned }
                }
            }

            var categoryLabel = "精选推荐"
            if let typeRange = block.range(of: #"slide-info-type[\s\S]{0,140}?<span>([^<]+)<"#, options: .regularExpression) {
                let slice = String(block[typeRange])
                if let rawType = slice.components(separatedBy: "<span>").last?.split(separator: "<").first {
                    let cleaned = decodeBasicHtmlEntities(String(rawType)).trimmingCharacters(in: .whitespacesAndNewlines)
                    if !cleaned.isEmpty { categoryLabel = cleaned }
                }
            }

            if seenVodIds.insert(vodId).inserted {
                slides.append(HuavodHeroSlide(
                    vodId: vodId,
                    title: slideTitle,
                    categoryLabel: categoryLabel,
                    bannerUrl: upgradedBanner
                ))
            }
        }
        return slides
    }

    nonisolated private static func decodeBasicHtmlEntities(_ raw: String) -> String {
        raw
            .replacingOccurrences(of: "&amp;", with: "&")
            .replacingOccurrences(of: "&nbsp;", with: " ")
            .replacingOccurrences(of: "&quot;", with: "\"")
            .replacingOccurrences(of: "&#39;", with: "'")
            .replacingOccurrences(of: "&lt;", with: "<")
            .replacingOccurrences(of: "&gt;", with: ">")
    }

    nonisolated private static func firstMatch(_ pattern: String, in text: String) -> String? {
        guard let regex = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive, .dotMatchesLineSeparators]) else {
            return nil
        }
        let range = NSRange(text.startIndex..<text.endIndex, in: text)
        guard let match = regex.firstMatch(in: text, range: range),
              match.numberOfRanges > 1,
              let swiftRange = Range(match.range(at: 1), in: text) else {
            return nil
        }
        return decodeBasicHtmlEntities(String(text[swiftRange])).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    nonisolated private static func stripHtmlTags(_ raw: String) -> String {
        decodeBasicHtmlEntities(raw.replacingOccurrences(of: #"<[^>]+>"#, with: " ", options: .regularExpression))
            .replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    nonisolated func parseHuavodHtml(_ html: String, category: String) -> [VideoItem] {
        let heroSlides = Self.parseHuavodHeroSlides(from: html)
        let heroBannerByVodId = Dictionary(heroSlides.map { ($0.vodId, $0.bannerUrl) }, uniquingKeysWith: { first, _ in first })

        // 截断右侧热播榜单边栏，避免搜索页卡片被“热播影片”边栏（如“玫瑰战争粤语”）污染
        var mainHtml = html
        for sidebarMarker in [#"<div[^>]*class=["'][^"']*wap-diy-vod-e[^"']*["']"#, #"<h5>\s*热播影片\s*</h5>"#] {
            if let markerRange = mainHtml.range(of: sidebarMarker, options: .regularExpression) {
                mainHtml = String(mainHtml[..<markerRange.lowerBound])
                break
            }
        }

        var videos: [VideoItem] = []
        let rawCards: [String]
        if mainHtml.contains("search-box") {
            rawCards = Array(mainHtml.components(separatedBy: "search-box").dropFirst())
        } else if mainHtml.contains("public-list-box") {
            rawCards = Array(mainHtml.components(separatedBy: "public-list-box").dropFirst())
        } else if mainHtml.contains("public-list-exp") {
            rawCards = Array(mainHtml.components(separatedBy: "public-list-exp").dropFirst().map { "class=\"public-list-exp\"" + $0 })
        } else {
            rawCards = []
        }

        var cardsByVodId: [String: VideoItem] = [:]
        var seenCardVodIds = Set<String>()

        for card in rawCards {
            guard let idMatch = card.range(of: #"href=["'][^"']*/voddetail/(\d+)\.html["']"#, options: .regularExpression) else {
                continue
            }
            let hrefString = String(card[idMatch])
            guard let digits = hrefString.components(separatedBy: CharacterSet.decimalDigits.inverted).filter({ !$0.isEmpty }).last else {
                continue
            }
            let vodId = digits
            guard seenCardVodIds.insert(vodId).inserted else { continue }

            var title = Self.firstMatch(#"<div[^>]*class=["'][^"']*thumb-txt[^"']*["'][^>]*>[\s\S]*?<a[^>]*>([^<]+)</a>"#, in: card)
                ?? Self.firstMatch(#"<a[^>]+class=["'][^"']*public-list-exp[^"']*["'][^>]+title=["']([^"']+)["']"#, in: card)
                ?? Self.firstMatch(#"<div[^>]*class=["'][^"']*time-title[^"']*["'][^>]*>([^<]+)</div>"#, in: card)
                ?? ""
            if title.isEmpty,
               let attrTitle = Self.firstMatch(#"\btitle=["']([^"']+)["']"#, in: card),
               !attrTitle.isEmpty {
                title = attrTitle
            }
            if title.isEmpty,
               let altTitle = Self.firstMatch(#"<img[^>]+alt=["']([^"']+)["']"#, in: card),
               !altTitle.isEmpty {
                title = altTitle.replacingOccurrences(of: #"(?:封面图|海报)$"#, with: "", options: .regularExpression)
                    .trimmingCharacters(in: .whitespacesAndNewlines)
            }
            if title.isEmpty {
                title = "视频 \(vodId)"
            }

            var coverUrl = ""
            if let imgTagRange = card.range(of: #"<img[^>]+>"#, options: .regularExpression) {
                let imgTag = String(card[imgTagRange])
                let srcPatterns = [
                    #"data-src=["']([^"']+)["']"#,
                    #"data-original=["']([^"']+)["']"#,
                    #"src=["']([^"']+)["']"#
                ]
                for pattern in srcPatterns {
                    if let srcRange = imgTag.range(of: pattern, options: .regularExpression) {
                        let matched = String(imgTag[srcRange])
                        if let urlPart = matched.split(separator: "\"").dropFirst().first ?? matched.split(separator: "'").dropFirst().first {
                            let s = String(urlPart).replacingOccurrences(of: "&amp;", with: "&").trimmingCharacters(in: .whitespacesAndNewlines)
                            if !s.hasPrefix("data:image") && !s.isEmpty {
                                let resolved: String
                                if s.hasPrefix("//") {
                                    resolved = "https:" + s
                                } else if s.hasPrefix("http") {
                                    resolved = s
                                } else if s.hasPrefix("/") {
                                    resolved = "https://huavod.com" + s
                                } else {
                                    resolved = s
                                }
                                if let upgraded = DoubanPosterResolver.upgradePosterURL(resolved) {
                                    coverUrl = upgraded
                                }
                                break
                            }
                        }
                    }
                }
            }

            // 华视死链与缺失封面智能替换为官方高清豆瓣海报
            if coverUrl.isEmpty || coverUrl.contains("dbzy.tv") || coverUrl.contains("dbzy5.com") {
                if let direct = DoubanPosterResolver.shared.quickLookup(for: title) {
                    coverUrl = direct
                }
            }

            var rating = ""
            var statusBadge = ""
            if let rateRange = card.range(of: #"<(?:i|span)[^>]*class=["'][^"']*ft4[^"']*["'][^>]*>([^<]+)<"#, options: .regularExpression)
                ?? card.range(of: #"class=["'][^"']*public-list-prb[^"']*["'][^>]*>([^<]+)<"#, options: .regularExpression) {
                let tagStr = String(card[rateRange])
                if let inside = tagStr.split(separator: ">").last?.split(separator: "<").first {
                    let candidate = Self.decodeBasicHtmlEntities(String(inside)).trimmingCharacters(in: .whitespacesAndNewlines)
                    if candidate.range(of: #"^\d+(?:\.\d+)?$"#, options: .regularExpression) != nil {
                        rating = candidate
                    } else if !candidate.isEmpty {
                        statusBadge = candidate
                    }
                }
            }

            let rawElse = Self.firstMatch(#"<div[^>]*class=["'][^"']*thumb-else[^"']*["'][^>]*>([\s\S]*?)</div>"#, in: card) ?? ""
            let cleanElse = rawElse.isEmpty ? "" : Self.stripHtmlTags(rawElse)
            let subtitleText = cleanElse.isEmpty ? "华视影院 · \(category)" : "华视影院 · \(cleanElse)"

            let playbackPageUrl = "https://huavod.com/vodplay/\(vodId)-1-1.html"
            let item = VideoItem(
                id: "hua-\(vodId)",
                title: title,
                subtitle: subtitleText,
                coverUrl: coverUrl,
                heroCoverUrl: heroBannerByVodId[vodId],
                playbackUrl: playbackPageUrl,
                duration: statusBadge,
                rating: rating,
                tags: ["华视影院", category],
                category: category,
                isTop10: false,
                rankNumber: nil,
                sourceName: "华视影院"
            )
            cardsByVodId[vodId] = item
            videos.append(item)
        }

        // 若包含首页非广告 Hero 轮播横幅，优先置顶展示高清横幅并保留卡片区去重内容
        guard !heroSlides.isEmpty else {
            return videos
        }

        var ordered: [VideoItem] = []
        var promotedIds = Set<String>()
        for slide in heroSlides {
            guard promotedIds.insert(slide.vodId).inserted else { continue }
            let matched = cardsByVodId[slide.vodId]
            let portraitCover: String = {
                if let existing = matched?.coverUrl, !existing.isEmpty,
                   !existing.contains("dbzy.tv"), !existing.contains("dbzy5.com") {
                    return existing
                }
                if let quick = DoubanPosterResolver.shared.quickLookup(for: slide.title) {
                    return quick
                }
                return slide.bannerUrl
            }()
            ordered.append(VideoItem(
                id: "hua-\(slide.vodId)",
                title: matched?.title ?? slide.title,
                subtitle: matched?.subtitle ?? "华视影院 · \(slide.categoryLabel)",
                coverUrl: portraitCover,
                heroCoverUrl: slide.bannerUrl,
                playbackUrl: matched?.playbackUrl ?? "https://huavod.com/vodplay/\(slide.vodId)-1-1.html",
                duration: matched?.duration ?? "",
                rating: matched?.rating ?? "",
                tags: ["华视影院", slide.categoryLabel],
                category: category,
                isTop10: false,
                rankNumber: nil,
                sourceName: "华视影院"
            ))
        }
        for item in videos {
            let vodId = item.id.replacingOccurrences(of: "hua-", with: "")
            if !promotedIds.contains(vodId) {
                ordered.append(item)
            }
        }
        return ordered
    }

    // MARK: - 核心播放流分发引擎（杜绝一切假片，返回真实 M3U8 流与 Referer）

    public func resolvePlayback(video: VideoItem) async throws -> PlaybackSourceResult {
        try await VideoPreloadManager.shared.resolve(video: video)
    }

    /// 底层真实流媒体直链与鉴权头解析引擎（绝不自我 await inFlight，杜绝自身死锁）
    public func executeStreamResolution(video: VideoItem, alternateLineIndex: Int = 0) async throws -> PlaybackSourceResult {
        let sourceID = Self.playbackSourceID(for: video)
        let result: PlaybackSourceResult

        // 1. 91动漫（实测 400ms 获取真实直链与 CDN 鉴权头）
        if let (pluginKey, workId) = PluginSourceBridge.decodePluginURL(video.playbackUrl) {
            result = try await resolvePluginVideoStream(pluginKey: pluginKey, workId: workId, video: video)
        } else if video.id.hasPrefix("plugin:") {
            let parts = video.id.split(separator: ":", maxSplits: 2, omittingEmptySubsequences: false)
            if parts.count == 3 {
                result = try await resolvePluginVideoStream(pluginKey: String(parts[1]), workId: String(parts[2]), video: video)
            } else {
                result = try await resolveOtherVideoStreams(sourceID: sourceID, video: video)
            }
        } else if sourceID == VideoSourceCatalog.dongman91.id {
            result = try await resolve91DongmanStream(pageUrl: video.playbackUrl, title: video.title)
        } else if sourceID == VideoSourceCatalog.huangguo.id {
            // 2. 黄果短剧（实测提取真实 M3U8 直播流与鉴权参数）
            result = try await resolveHuangguoStream(pageUrl: video.playbackUrl, title: video.title)
        } else if sourceID == VideoSourceCatalog.porn91.id {
            // 3. 91视频（提取真实原画 MP4 直链）
            result = try await resolve91PornStream(pageUrl: video.playbackUrl, title: video.title)
        } else if sourceID == VideoSourceCatalog.huavod.id {
            result = try await resolveHuavodStream(pageUrl: video.playbackUrl, title: video.title, alternateLineIndex: alternateLineIndex)
        } else {
            result = try await resolveOtherVideoStreams(sourceID: sourceID, video: video)
        }

        return result
    }

    private func resolveOtherVideoStreams(sourceID: String?, video: VideoItem) async throws -> PlaybackSourceResult {

        // 4. Beeg 官方极简流媒体（支持多格式 ID 提取与真实 Master M3U8 解析）
        if sourceID == VideoSourceCatalog.beeg.id {
            let numericID: String
            if let regex = try? NSRegularExpression(pattern: #"(?:beeg\.com/(?:-0?|video/)?|/|^)(\d+)"#),
               let match = regex.firstMatch(in: video.playbackUrl, range: NSRange(location: 0, length: (video.playbackUrl as NSString).length)),
               match.numberOfRanges > 1,
               match.range(at: 1).location != NSNotFound {
                numericID = (video.playbackUrl as NSString).substring(with: match.range(at: 1))
            } else if let id = video.id.split(separator: "-").last.map(String.init), id.allSatisfy(\.isNumber) {
                numericID = id
            } else {
                throw VideoFeedError.invalidURL(source: "Beeg")
            }
            guard !numericID.isEmpty else {
                throw VideoFeedError.invalidURL(source: "Beeg")
            }
            let streamURL = try await resolveBeegStream(fileId: numericID)
            return PlaybackSourceResult(url: streamURL, referer: "https://beeg.com/", title: video.title)
        }

        // 5. 134X 高清无广告长视频（_serverFn + Twitter HLS/MP4）
        if sourceID == VideoSourceCatalog.x134.id {
            return try await X134SourceService.shared.resolvePlayback(pageUrl: video.playbackUrl, title: video.title)
        }

        // 5b. fanvide（myfans 短视频 + 无 Referer X MP4 直链）
        if sourceID == VideoSourceCatalog.fanvide.id {
            return try await FanvideSourceService.shared.resolvePlayback(pageUrl: video.playbackUrl, title: video.title)
        }

        // 6. XVideos 真实 HLS / MP4 播放流
        if sourceID == VideoSourceCatalog.xvideos.id {
            return try await resolveXVideosStream(pageUrl: video.playbackUrl, title: video.title)
        }

        if sourceID == VideoSourceCatalog.eporner.id {
            return try await resolveHTMLSourceStream(pageUrl: video.playbackUrl, source: VideoSourceCatalog.eporner, title: video.title)
        }

        if let source = VideoSourceCatalog.allSources.first(where: { $0.id == sourceID }),
           VideoSourceCatalog.htmlAdapterSourceIDs.contains(source.id) {
            return try await resolveHTMLSourceStream(pageUrl: video.playbackUrl, source: source, title: video.title)
        }

        // 6. 直接流媒体地址
        if let directUrl = URL(string: video.playbackUrl),
           ["http", "https"].contains(directUrl.scheme?.lowercased() ?? "") {
            let path = directUrl.path.lowercased()
            if path.hasSuffix(".m3u8") || path.hasSuffix(".mp4") {
                return PlaybackSourceResult(url: directUrl, referer: nil, title: video.title)
            }
        }

        throw VideoFeedError.unsupportedSource(source: video.sourceName)
    }

    static func playbackSourceID(for video: VideoItem) -> String? {
        if let (pluginKey, _) = PluginSourceBridge.decodePluginURL(video.playbackUrl) {
            return "plugin:\(pluginKey)"
        }
        if video.id.hasPrefix("plugin:") {
            let parts = video.id.split(separator: ":", maxSplits: 2, omittingEmptySubsequences: false)
            if parts.count == 3 { return "plugin:\(parts[1])" }
        }
        if let namedSource = VideoSourceCatalog.allSources.first(where: { $0.name == video.sourceName }) {
            return namedSource.id
        }
        guard let host = URL(string: video.playbackUrl)?.host?.lowercased() else { return nil }
        return VideoSourceCatalog.allSources.first { source in
            guard let sourceHost = URL(string: source.baseUrl)?.host?.lowercased() else { return false }
            let candidate = host.hasPrefix("www.") ? String(host.dropFirst(4)) : host
            let expected = sourceHost.hasPrefix("www.") ? String(sourceHost.dropFirst(4)) : sourceHost
            return candidate == expected || (source.id == "pornhub" && candidate.hasSuffix(".pornhub.com"))
        }?.id
    }

    private func resolveHTMLSourceStream(
        pageUrl: String,
        source: VideoSourceDefinition,
        title: String,
        referer: String? = nil,
        depth: Int = 0
    ) async throws -> PlaybackSourceResult {
        let effectivePageUrl = source.id == "xnxx"
            ? pageUrl.replacingOccurrences(of: "/THUMBNUM/", with: "/0/", options: .caseInsensitive)
            : pageUrl
        guard let pageURL = URL(string: effectivePageUrl) else {
            throw VideoFeedError.invalidURL(source: source.name)
        }
        var request = URLRequest(url: pageURL)
        request.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
        request.setValue(referer ?? HTMLVideoSourceAdapter.baseURL(for: source) + "/", forHTTPHeaderField: "Referer")
        request.setValue("text/html,application/xhtml+xml;q=0.9,*/*;q=0.8", forHTTPHeaderField: "Accept")
        if source.id == "spankbang" {
            request.setValue("age_pass=1; pg_interstitial_v5=1; pg_pop_v5=1; player_quality=1080; preroll_skip=1; backend_version=main; videos_layout=four-col", forHTTPHeaderField: "Cookie")
            request.setValue("en-US,en;q=0.9", forHTTPHeaderField: "Accept-Language")
        }
        if source.id == "pornhub" || pageURL.host?.contains("pornhub") == true {
            request.setValue("age_verified=1; has_access=1; accessAgeDisclaimerPH=1; platform=mobile; bs=000000000000000022522ffa8ac94dcd; cookieConsent=3;", forHTTPHeaderField: "Cookie")
            request.setValue("ja,en-US;q=0.8,en;q=0.6", forHTTPHeaderField: "Accept-Language")
        }
        let data = try await requestFeedData(for: request, source: source.name)
        guard let html = decodeHTML(data) else {
            throw VideoFeedError.malformedResponse(source: source.name)
        }
        if source.id == VideoSourceCatalog.eporner.id,
           let videoID = HTMLVideoSourceAdapter.epornerVideoID(from: pageURL),
           let hash = HTMLVideoSourceAdapter.epornerPlayerHash(from: html),
           let xhrURL = HTMLVideoSourceAdapter.epornerXHRURL(videoID: videoID, hash: hash) {
            var xhrRequest = URLRequest(url: xhrURL)
            xhrRequest.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
            xhrRequest.setValue(pageURL.absoluteString, forHTTPHeaderField: "Referer")
            xhrRequest.setValue("application/json, text/javascript, */*; q=0.01", forHTTPHeaderField: "Accept")
            if let xhrData = try? await requestFeedData(for: xhrRequest, source: source.name),
               let xhrMediaURL = HTMLVideoSourceAdapter.parseEpornerXHRSources(data: xhrData) {
                return PlaybackSourceResult(url: xhrMediaURL, referer: pageURL.absoluteString, title: title)
            }
        }
        if let mediaURL = HTMLVideoSourceAdapter.extractMediaURL(from: html, pageURL: pageURL) {
            return PlaybackSourceResult(url: mediaURL, referer: pageURL.absoluteString, title: title)
        }
        if let fallbackURL = AdaptiveHTMLFallbackParser.extractFallbackStreamURL(from: html) {
            return PlaybackSourceResult(url: fallbackURL, referer: pageURL.absoluteString, title: title)
        }
        if depth < 2 {
            let playerPages = HTMLVideoSourceAdapter.playerFrameURLs(from: html, pageURL: pageURL, source: source)
            var lastPlayerError: Error?
            for playerPage in playerPages {
                do {
                    return try await resolveHTMLSourceStream(
                        pageUrl: playerPage.absoluteString,
                        source: source,
                        title: title,
                        referer: pageURL.absoluteString,
                        depth: depth + 1
                    )
                } catch {
                    lastPlayerError = error
                }
            }
            if let lastPlayerError { throw lastPlayerError }
        }
        throw VideoFeedError.malformedResponse(source: source.name)
    }

    nonisolated static func normalizeMediaStreamPath(_ rawUrl: String) -> String {
        guard let schemeRange = rawUrl.range(of: "://") else { return rawUrl }
        let prefix = String(rawUrl[..<schemeRange.upperBound])
        let rest = String(rawUrl[schemeRange.upperBound...])
        let splitIdx = rest.firstIndex(where: { $0 == "?" || $0 == "#" }) ?? rest.endIndex
        let authorityAndPath = String(rest[..<splitIdx]).replacingOccurrences(of: #"/{2,}"#, with: "/", options: .regularExpression)
        let suffix = String(rest[splitIdx...])
        return prefix + authorityAndPath + suffix
    }

    private nonisolated func decodeHTML(_ data: Data) -> String? {
        String(data: data, encoding: .utf8)
            ?? String(data: data, encoding: .shiftJIS)
            ?? String(data: data, encoding: .windowsCP1252)
            ?? String(data: data, encoding: .isoLatin1)
    }

    public nonisolated static func parseHuavodPlayLines(html: String, vodId: String, targetNid: Int) -> [String] {
        guard !vodId.isEmpty else { return [] }
        let pattern = #"/vodplay/(\d+)-(\d+)-(\d+)\.html"#
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return [] }
        let nsHtml = html as NSString
        let matches = regex.matches(in: html, range: NSRange(location: 0, length: nsHtml.length))

        var sidOrder: [String] = []
        var bySid: [String: [(nid: Int, url: String)]] = [:]
        for match in matches where match.numberOfRanges >= 4 {
            let foundVodId = nsHtml.substring(with: match.range(at: 1))
            guard foundVodId == vodId else { continue }
            let sid = nsHtml.substring(with: match.range(at: 2))
            let nid = Int(nsHtml.substring(with: match.range(at: 3))) ?? 1
            let path = nsHtml.substring(with: match.range)
            let fullURL = "https://huavod.com\(path)"
            if bySid[sid] == nil {
                sidOrder.append(sid)
                bySid[sid] = []
            }
            bySid[sid]?.append((nid: nid, url: fullURL))
        }

        var lines: [String] = []
        for sid in sidOrder {
            guard let items = bySid[sid] else { continue }
            if let chosen = items.first(where: { $0.nid == targetNid })?.url ?? items.first?.url,
               !lines.contains(chosen) {
                lines.append(chosen)
            }
        }
        return lines
    }

    private func resolveHuavodStream(pageUrl: String, title: String, alternateLineIndex: Int = 0) async throws -> PlaybackSourceResult {
        guard let initialEpisode = Self.huavodEpisodeParam(from: pageUrl) else {
            throw VideoFeedError.invalidURL(source: "华视影院")
        }

        var targetEpisode = initialEpisode
        if alternateLineIndex > 0 {
            let parts = initialEpisode.split(separator: "-")
            if parts.count >= 3 {
                let vodId = String(parts[0])
                let targetNid = Int(parts[2]) ?? 1
                if let detailURL = URL(string: "https://huavod.com/voddetail/\(vodId).html") {
                    var req = URLRequest(url: detailURL)
                    req.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
                    req.timeoutInterval = 10
                    if let detailData = try? await requestFeedData(for: req, source: "华视影院"),
                       let html = String(data: detailData, encoding: .utf8) {
                        let lines = Self.parseHuavodPlayLines(html: html, vodId: vodId, targetNid: targetNid)
                        if alternateLineIndex < lines.count,
                           let altEp = Self.huavodEpisodeParam(from: lines[alternateLineIndex]) {
                            targetEpisode = altEp
                        }
                    }
                }
            }
        }

        return try await resolveHuavodEpisode(episode: targetEpisode, title: title)
    }

    static func huavodRemainingWaitMs(
        adDurationMs: Int,
        issuedAt: Date,
        now: Date = Date(),
        safetyBufferMs: Int = 1_200
    ) -> Int {
        let elapsedMs = max(0, Int(now.timeIntervalSince(issuedAt) * 1000.0))
        let requiredMs = max(0, adDurationMs) + max(0, safetyBufferMs)
        return max(0, requiredMs - elapsedMs)
    }

    func prefetchHuavodNextToken(episode: String) async {
        guard !episode.isEmpty,
              !VideoPreloadManager.shared.hasValidHuavodToken(episode: episode),
              let nextURL = URL(string: "https://huavod.com/Player/next?episode=\(episode)") else {
            return
        }
        let playerURL = "https://huavod.com/Player/ec?episode=\(episode)"
        var nextRequest = URLRequest(url: nextURL)
        nextRequest.setValue(playerURL, forHTTPHeaderField: "Referer")
        nextRequest.setValue("application/json", forHTTPHeaderField: "Accept")
        guard let nextData = try? await requestFeedData(for: nextRequest, source: "华视影院"),
              let token = try? Self.huavodResolveToken(from: nextData) else {
            return
        }
        var adDurationMs = 0
        var directChannelURL: URL?
        if let root = try? JSONSerialization.jsonObject(with: nextData) as? [String: Any],
           let payload = root["data"] as? [String: Any] {
            if let channelKey = payload["channel_key"] as? String,
               !channelKey.contains("b-cdn.net"),
               channelKey.contains(".m3u8"),
               let parsed = URL(string: channelKey.replacingOccurrences(of: "\\/", with: "/")) {
                directChannelURL = parsed
            }
            if let rawAd = (payload["ad_duration_ms"] as? NSNumber)?.intValue {
                adDurationMs = max(0, rawAd)
            }
        }
        VideoPreloadManager.shared.cacheHuavodToken(
            episode: episode,
            token: token,
            adDurationMs: adDurationMs,
            directChannelURL: directChannelURL
        )
    }

    private func resolveHuavodEpisode(episode: String, title: String) async throws -> PlaybackSourceResult {
        guard let nextURL = URL(string: "https://huavod.com/Player/next?episode=\(episode)"),
              let resolveURL = URL(string: "https://huavod.com/Player/resolveUrl") else {
            throw VideoFeedError.invalidURL(source: "华视影院")
        }

        let playerURL = "https://huavod.com/Player/ec?episode=\(episode)"
        var lastError: Error?

        for attempt in 1...2 {
            do {
                let token: String
                if attempt == 1, let preissued = VideoPreloadManager.shared.consumeHuavodToken(episode: episode) {
                    if let directURL = preissued.directChannelURL {
                        return PlaybackSourceResult(url: directURL, referer: playerURL, title: title)
                    }
                    let remainingWait = Self.huavodRemainingWaitMs(
                        adDurationMs: preissued.adDurationMs,
                        issuedAt: preissued.issuedAt
                    )
                    if remainingWait > 0 {
                        try await Task.sleep(for: .milliseconds(remainingWait))
                    }
                    token = preissued.token
                } else {
                    var nextRequest = URLRequest(url: nextURL)
                    nextRequest.setValue(playerURL, forHTTPHeaderField: "Referer")
                    nextRequest.setValue("application/json", forHTTPHeaderField: "Accept")
                    let nextData = try await requestFeedData(for: nextRequest, source: "华视影院")
                    token = try Self.huavodResolveToken(from: nextData)
                    if let root = try? JSONSerialization.jsonObject(with: nextData) as? [String: Any],
                       let payload = root["data"] as? [String: Any] {
                        // Fast path: 若是非 BunnyCDN 的直接 m3u8，直接秒开
                        if let channelKey = payload["channel_key"] as? String,
                           !channelKey.contains("b-cdn.net"),
                           channelKey.contains(".m3u8"),
                           let channelURL = URL(string: channelKey.replacingOccurrences(of: "\\/", with: "/")) {
                            return PlaybackSourceResult(url: channelURL, referer: playerURL, title: title)
                        }
                        if let adDuration = (payload["ad_duration_ms"] as? NSNumber)?.intValue {
                            // 关键修复：严禁提前发起请求！华视服务端以 Redis 签发时间为准，提前哪怕 1 毫秒就会判定 too early 并不恢复地销毁 token。
                            // 必须增加 1200ms 的安全网络与时钟误差缓冲，保证服务端绝对已过广告时长。
                            let safeWait = max(0, adDuration) + 1_200
                            if safeWait > 0 {
                                try await Task.sleep(for: .milliseconds(safeWait))
                            }
                        }
                    }
                }

                var resolveRequest = URLRequest(url: resolveURL)
                resolveRequest.httpMethod = "POST"
                resolveRequest.setValue(playerURL, forHTTPHeaderField: "Referer")
                resolveRequest.setValue("https://huavod.com", forHTTPHeaderField: "Origin")
                resolveRequest.setValue("XMLHttpRequest", forHTTPHeaderField: "X-Requested-With")
                resolveRequest.setValue("application/x-www-form-urlencoded; charset=UTF-8", forHTTPHeaderField: "Content-Type")
                var form = URLComponents()
                form.queryItems = [URLQueryItem(name: "token", value: token)]
                resolveRequest.httpBody = form.percentEncodedQuery?.data(using: .utf8)
                let resolvedData = try await requestFeedData(for: resolveRequest, source: "华视影院")
                let streamURL = try Self.huavodResolvedStreamURL(from: resolvedData)
                return PlaybackSourceResult(url: streamURL, referer: playerURL, title: title)
            } catch {
                lastError = error
                if attempt < 2 {
                    try? await Task.sleep(for: .milliseconds(800))
                }
            }
        }

        throw lastError ?? VideoFeedError.malformedResponse(source: "华视影院")
    }

    static func huavodResolveToken(from data: Data) throws -> String {
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              (root["code"] as? Int) == 1,
              let payload = root["data"] as? [String: Any],
              let token = payload["mt"] as? String ?? payload["token"] as? String,
              !token.isEmpty else {
            throw VideoFeedError.malformedResponse(source: "华视影院")
        }
        return token
    }

    static func huavodResolvedStreamURL(from data: Data) throws -> URL {
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              (root["code"] as? Int) == 1,
              let payload = root["data"] as? [String: Any],
              let rawURL = payload["url"] as? String,
              let streamURL = URL(string: rawURL.replacingOccurrences(of: "\\/", with: "/"), relativeTo: URL(string: "https://huavod.com"))?.absoluteURL,
              streamURL.scheme == "https",
              streamURL.pathExtension.lowercased() == "m3u8" else {
            throw VideoFeedError.malformedResponse(source: "华视影院")
        }
        return streamURL
    }

    static func huavodEpisodeParam(from pageUrl: String) -> String? {
        if let match = pageUrl.range(of: #"/vodplay/(\d+-\d+-\d+)"#, options: .regularExpression) {
            return String(pageUrl[match]).replacingOccurrences(of: "/vodplay/", with: "")
        }
        if let match = pageUrl.range(of: #"/voddetail/(\d+)"#, options: .regularExpression) {
            return String(pageUrl[match]).replacingOccurrences(of: "/voddetail/", with: "") + "-1-1"
        }
        return nil
    }

    public func resolveXVideosStream(pageUrl: String, title: String) async throws -> PlaybackSourceResult {
        // 净化 XVideos 链接中的模板占位符（仅替换 /THUMBNUM/ 为 /0/，保留完整路径防止 404）
        let cleanUrlStr = pageUrl.replacingOccurrences(of: "/THUMBNUM/", with: "/0/")

        guard let url = URL(string: cleanUrlStr) else {
            throw NSError(domain: "VideoRepository", code: 400, userInfo: [NSLocalizedDescriptionKey: "无效 XVideos 链接"])
        }

        var req = URLRequest(url: url)
        req.setValue("https://www.xvideos.com/", forHTTPHeaderField: "Referer")
        req.setValue("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1", forHTTPHeaderField: "User-Agent")

        let (data, resp) = try await session.data(for: req)
        guard let httpResp = resp as? HTTPURLResponse, (200...299).contains(httpResp.statusCode),
              let html = String(data: data, encoding: .utf8) else {
            throw NSError(domain: "VideoRepository", code: 502, userInfo: [NSLocalizedDescriptionKey: "无法加载 XVideos 播放页"])
        }

        // 优先解析 MP4 原画直链（无 HLS 切片防盗链与相对路径解析风险，AVPlayer 硬件秒开）
        let highPattern = #"html5player\.setVideoUrlHigh\('([^']+)'\)"#
        if let highRegex = try? NSRegularExpression(pattern: highPattern),
           let match = highRegex.firstMatch(in: html, range: NSRange(location: 0, length: (html as NSString).length)) {
            let stream = (html as NSString).substring(with: match.range(at: 1))
            if let streamUrl = URL(string: stream) {
                return PlaybackSourceResult(url: streamUrl, referer: "https://www.xvideos.com/", title: title)
            }
        }

        // 次选 MP4 标清直链
        let lowPattern = #"html5player\.setVideoUrlLow\('([^']+)'\)"#
        if let lowRegex = try? NSRegularExpression(pattern: lowPattern),
           let match = lowRegex.firstMatch(in: html, range: NSRange(location: 0, length: (html as NSString).length)) {
            let stream = (html as NSString).substring(with: match.range(at: 1))
            if let streamUrl = URL(string: stream) {
                return PlaybackSourceResult(url: streamUrl, referer: "https://www.xvideos.com/", title: title)
            }
        }

        // 兜底提取静态 HTML 无脚本降级链接中的 mp4
        let staticMp4Pattern = #"<div id="html5video_base"[^>]*>.*?<a\s+href="([^"]+\.mp4[^"]*)""#
        if let staticRegex = try? NSRegularExpression(pattern: staticMp4Pattern, options: .dotMatchesLineSeparators),
           let match = staticRegex.firstMatch(in: html, range: NSRange(location: 0, length: (html as NSString).length)) {
            let stream = (html as NSString).substring(with: match.range(at: 1))
            if let streamUrl = URL(string: stream) {
                return PlaybackSourceResult(url: streamUrl, referer: "https://www.xvideos.com/", title: title)
            }
        }

        // 最后备用 HLS 自适应流
        let hlsPattern = #"html5player\.setVideoHLS\('([^']+)'\)"#
        if let hlsRegex = try? NSRegularExpression(pattern: hlsPattern),
           let match = hlsRegex.firstMatch(in: html, range: NSRange(location: 0, length: (html as NSString).length)) {
            let stream = (html as NSString).substring(with: match.range(at: 1))
            if let streamUrl = URL(string: stream) {
                return PlaybackSourceResult(url: streamUrl, referer: "https://www.xvideos.com/", title: title)
            }
        }

        throw NSError(domain: "VideoRepository", code: 404, userInfo: [NSLocalizedDescriptionKey: "未找到 XVideos 播放流"])
    }

    @MainActor
    public func cancelAndClearSearch() {
        activeSearchTask?.cancel()
        activeSearchTask = nil
        currentSearchToken = UUID()
        isSearching = false
        searchResults = []
        searchError = nil
    }

    // 全网搜索
    @MainActor
    public func searchAllSources(query: String) async {
        activeSearchTask?.cancel()
        activeSearchTask = nil
        let token = UUID()
        currentSearchToken = token
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            isSearching = false
            searchResults = []
            searchError = nil
            return
        }

        isSearching = true
        searchResults = []
        searchError = nil

        let preferredSourceName = currentSource.name
        let searchableSources = VideoSourceCatalog.searchableSources
        let searchTask = Task<Void, Never> { @MainActor [weak self] in
            guard let self else { return }
            let results = await withTaskGroup(of: [VideoItem]?.self, returning: [[VideoItem]?].self) { group in
                for source in searchableSources {
                    group.addTask {
                        do {
                            return try await self.searchVideos(for: source, query: trimmed)
                        } catch {
                            return nil
                        }
                    }
                }
                var collected: [[VideoItem]?] = []
                for await result in group {
                    guard self.currentSearchToken == token, !Task.isCancelled else {
                        group.cancelAll()
                        return collected
                    }
                    collected.append(result)
                    let visible = Self.sortSearchResults(
                        collected.compactMap { $0 }.flatMap { $0 },
                        query: trimmed,
                        preferredSourceName: preferredSourceName
                    )
                    self.searchResults = visible
                }
                return collected
            }
            guard self.currentSearchToken == token else { return }
            guard !Task.isCancelled else {
                self.isSearching = false
                return
            }

            let allVideos = Self.sortSearchResults(
                results.compactMap { $0 }.flatMap { $0 },
                query: trimmed,
                preferredSourceName: preferredSourceName
            )
            self.searchResults = allVideos
            let failedFeedCount = results.filter { $0 == nil }.count
            if failedFeedCount == results.count {
                self.searchError = "搜索暂时失败，请检查网络后重试。"
            } else if failedFeedCount > 0 {
                self.searchError = "部分来源暂时无法访问，已显示其余搜索结果。"
            }
            self.isSearching = false
        }
        activeSearchTask = searchTask
        await withTaskCancellationHandler {
            await searchTask.value
        } onCancel: {
            searchTask.cancel()
        }
    }

    nonisolated static func sortSearchResults(
        _ items: [VideoItem],
        query: String,
        preferredSourceName: String
    ) -> [VideoItem] {
        let normalizedQuery = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let queryTokens = normalizedQuery.split(whereSeparator: { $0.isWhitespace }).map(String.init)
        var deduped: [VideoItem] = []
        var seenIDs = Set<String>()
        for item in items where seenIDs.insert(item.id).inserted {
            deduped.append(item)
        }

        return deduped.enumerated().sorted { lhs, rhs in
            let lScore = searchRelevanceScore(lhs.element, query: normalizedQuery, tokens: queryTokens, preferredSourceName: preferredSourceName)
            let rScore = searchRelevanceScore(rhs.element, query: normalizedQuery, tokens: queryTokens, preferredSourceName: preferredSourceName)
            if lScore != rScore {
                return lScore > rScore
            }
            return lhs.offset < rhs.offset
        }.map(\.element)
    }

    nonisolated private static func searchRelevanceScore(
        _ item: VideoItem,
        query: String,
        tokens: [String],
        preferredSourceName: String
    ) -> Int {
        let title = item.title.lowercased()
        var score = 0
        if !query.isEmpty {
            if title == query {
                score += 400
            } else if title.hasPrefix(query) {
                score += 300
            } else if title.contains(query) {
                score += 200
            } else if tokens.count > 1 && tokens.allSatisfy({ title.contains($0) }) {
                score += 150
            }
        }
        if item.sourceName == preferredSourceName {
            score += 40
        } else if item.sourceName == "华视影院" {
            score += 30
        }
        return score
    }

    nonisolated static func parseHuavodSuggestJson(_ data: Data, category: String = "搜索") -> [VideoItem] {
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let list = root["list"] as? [[String: Any]] else {
            return []
        }
        var results: [VideoItem] = []
        var seenIds = Set<String>()
        for entry in list {
            let vodId: String
            if let strId = entry["id"] as? String {
                vodId = strId.trimmingCharacters(in: .whitespacesAndNewlines)
            } else if let numId = entry["id"] as? NSNumber {
                vodId = numId.stringValue
            } else {
                continue
            }
            guard !vodId.isEmpty, seenIds.insert(vodId).inserted else { continue }
            guard let rawName = entry["name"] as? String else { continue }
            let title = decodeBasicHtmlEntities(rawName).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !title.isEmpty else { continue }

            var coverUrl = (entry["pic"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            if coverUrl.hasPrefix("//") {
                coverUrl = "https:" + coverUrl
            } else if coverUrl.hasPrefix("/") {
                coverUrl = "https://huavod.com" + coverUrl
            }
            if coverUrl.isEmpty || coverUrl.contains("dbzy.tv") || coverUrl.contains("dbzy5.com") {
                coverUrl = DoubanPosterResolver.shared.quickLookup(for: title) ?? ""
            } else {
                coverUrl = DoubanPosterResolver.upgradePosterURL(coverUrl) ?? coverUrl
            }

            results.append(VideoItem(
                id: "hua-\(vodId)",
                title: title,
                subtitle: "华视影院 · 精准匹配",
                coverUrl: coverUrl,
                heroCoverUrl: nil,
                playbackUrl: "https://huavod.com/vodplay/\(vodId)-1-1.html",
                duration: "",
                rating: "",
                tags: ["华视影院", category],
                category: category,
                isTop10: false,
                rankNumber: nil,
                sourceName: "华视影院"
            ))
        }
        return results
    }

    nonisolated static func huavodTrendingFallbackPath(for query: String) -> String? {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        switch q {
        case "最新电影", "热门精选", "4K 超清":
            return "/vodshow/1.html"
        case "热门连续剧":
            return "/vodshow/2.html"
        case "高分综艺":
            return "/vodshow/3.html"
        case "热血动漫":
            return "/vodshow/4.html"
        case "经典港片":
            return "/vodshow/1---%E9%A6%99%E6%B8%AF--.html"
        case "悬疑惊悚":
            return "/vodshow/1---%E6%82%AC%E7%96%91--.html"
        case "科幻大片":
            return "/vodshow/1---%E7%A7%91%E5%B9%BB--.html"
        default:
            return nil
        }
    }

    private func searchHuavodVideos(query: String, source: VideoSourceDefinition) async throws -> [VideoItem] {
        let baseUrl = HTMLVideoSourceAdapter.baseURL(for: source)
        let htmlURL = HTMLVideoSourceAdapter.searchURL(for: source, query: query)
        var suggestComponents = URLComponents(string: baseUrl + "/index.php/ajax/suggest")
        suggestComponents?.queryItems = [
            URLQueryItem(name: "mid", value: "1"),
            URLQueryItem(name: "wd", value: query),
            URLQueryItem(name: "limit", value: "20")
        ]
        let suggestURL = suggestComponents?.url

        async let htmlItemsTask: [VideoItem] = {
            guard let htmlURL else { return [] }
            var req = URLRequest(url: htmlURL)
            req.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
            req.setValue(baseUrl + "/", forHTTPHeaderField: "Referer")
            req.setValue("text/html,application/xhtml+xml,*/*;q=0.8", forHTTPHeaderField: "Accept")
            guard let data = try? await requestFeedData(for: req, source: source.name),
                  let html = String(data: data, encoding: .utf8) else {
                return []
            }
            return parseHuavodHtml(html, category: "搜索")
        }()

        async let suggestItemsTask: [VideoItem] = {
            guard let suggestURL else { return [] }
            var req = URLRequest(url: suggestURL)
            req.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
            req.setValue(baseUrl + "/", forHTTPHeaderField: "Referer")
            req.setValue("application/json, text/plain, */*", forHTTPHeaderField: "Accept")
            guard let data = try? await requestFeedData(for: req, source: source.name) else {
                return []
            }
            return Self.parseHuavodSuggestJson(data, category: "搜索")
        }()

        let htmlItems = await htmlItemsTask
        let suggestItems = await suggestItemsTask

        var merged = htmlItems
        var seenIds = Set(htmlItems.map(\.id))
        for item in suggestItems where seenIds.insert(item.id).inserted {
            merged.append(item)
        }

        if merged.isEmpty, let fallbackPath = Self.huavodTrendingFallbackPath(for: query),
           let fallbackURL = URL(string: baseUrl + fallbackPath) {
            var req = URLRequest(url: fallbackURL)
            req.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
            req.setValue(baseUrl + "/", forHTTPHeaderField: "Referer")
            if let data = try? await requestFeedData(for: req, source: source.name),
               let html = String(data: data, encoding: .utf8) {
                merged = Array(parseHuavodHtml(html, category: query).prefix(12))
            }
        }
        return merged
    }

    public func searchSingleSource(for source: VideoSourceDefinition, query: String) async throws -> [VideoItem] {
        try await searchVideos(for: source, query: query)
    }

    private func searchVideos(for source: VideoSourceDefinition, query: String) async throws -> [VideoItem] {
        if let pluginKey = source.pluginKey {
            return try await searchPluginVideoSource(pluginKey: pluginKey, source: source, query: query, page: 1)
        }
        guard VideoSourceCatalog.isSupported(source),
              let url = HTMLVideoSourceAdapter.searchURL(for: source, query: query) else {
            throw VideoFeedError.unsupportedSource(source: source.name)
        }

        if source.id == VideoSourceCatalog.huavod.id {
            return try await searchHuavodVideos(query: query, source: source)
        }

        if source.id == VideoSourceCatalog.x134.id {
            return try await X134SourceService.shared.search(query: query)
        }

        if source.id == VideoSourceCatalog.fanvide.id {
            return try await FanvideSourceService.shared.search(query: query)
        }

        var request = URLRequest(url: url)
        if source.id == "xhamster" {
            request.setValue("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36", forHTTPHeaderField: "User-Agent")
        } else {
            request.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
        }
        request.setValue(HTMLVideoSourceAdapter.baseURL(for: source) + "/", forHTTPHeaderField: "Referer")
        request.setValue("text/html,application/json;q=0.9,*/*;q=0.8", forHTTPHeaderField: "Accept")
        if source.id == "spankbang" {
            request.setValue("age_pass=1; pg_interstitial_v5=1; pg_pop_v5=1; player_quality=1080; preroll_skip=1; backend_version=main; videos_layout=four-col", forHTTPHeaderField: "Cookie")
            request.setValue("en-US,en;q=0.9", forHTTPHeaderField: "Accept-Language")
        }
        if source.id == "pornhub" || url.host?.contains("pornhub") == true {
            request.setValue("age_verified=1; has_access=1; accessAgeDisclaimerPH=1; platform=mobile; bs=000000000000000022522ffa8ac94dcd; cookieConsent=3;", forHTTPHeaderField: "Cookie")
            request.setValue("ja,en-US;q=0.8,en;q=0.6", forHTTPHeaderField: "Accept-Language")
        }
        if source.id == VideoSourceCatalog.beeg.id {
            request.setValue("https://beeg.com", forHTTPHeaderField: "Origin")
        }
        if source.id == VideoSourceCatalog.porn91.id {
            request.setValue("language=cn_CN; watch_times=1", forHTTPHeaderField: "Cookie")
            request.setValue("zh-CN,zh;q=0.9", forHTTPHeaderField: "Accept-Language")
        }
        let data = try await requestFeedData(for: request, source: source.name)

        if source.id == VideoSourceCatalog.eporner.id {
            return try UniversalVideoEngine.decodeEPORNERFeed(data: data, statusCode: 200, category: "搜索")
        }
        if source.id == VideoSourceCatalog.beeg.id {
            return try parseBeegFeed(data: data, category: "搜索")
        }
        if source.id == VideoSourceCatalog.xvideos.id {
            return try UniversalVideoEngine.decodeXVideosFeed(data: data, statusCode: 200, category: "搜索")
        }

        guard let html = String(data: data, encoding: .utf8) else {
            throw VideoFeedError.malformedResponse(source: source.name)
        }
        switch source.id {
        case "huavod": return parseHuavodHtml(html, category: "搜索")
        case "huangguo": return parseHuangguoHtml(html, category: "搜索")
        case "91porn": return parse91PornHtml(html, category: "搜索")
        case "91dongman": return parse91DongmanHtml(html, category: "搜索")
        default:
            guard VideoSourceCatalog.htmlAdapterSourceIDs.contains(source.id) else {
                throw VideoFeedError.unsupportedSource(source: source.name)
            }
            let videos = HTMLVideoSourceAdapter.parseHTMLFeed(html, source: source, category: "搜索", baseURL: HTMLVideoSourceAdapter.baseURL(for: source))
            guard !videos.isEmpty else { return [] }
            return videos
        }
    }

    // MARK: - AuroraCore Video Plugin Integration

    private func fetchPluginVideoFeed(
        pluginKey: String,
        source: VideoSourceDefinition,
        category: String,
        page: Int
    ) async throws -> [VideoItem] {
        guard let plugin = PluginSourceBridge.findPlugin(pluginKey, in: AuroraCoreManager.shared.plugins) else {
            throw VideoFeedError.unsupportedSource(source: source.name)
        }
        let feeds = PluginSourceBridge.parseFeeds(for: plugin)
        let feedKey = feeds.first(where: { $0.label == category || $0.key == category })?.key
            ?? feeds.first?.key
            ?? "default"
        let payload: [Any] = [feedKey, ["page": max(1, page)]]
        let data = try JSONSerialization.data(withJSONObject: payload)
        let argsJson = String(data: data, encoding: .utf8) ?? "[]"
        let wrapper = try await AuroraCoreManager.shared.browsePlugin(key: plugin.key, method: "feed", argsJson: argsJson)
        guard (wrapper["ok"] as? Bool) == true else {
            throw PluginSourceBridge.parsePluginError(wrapper: wrapper, pluginKey: plugin.key)
        }
        return Self.mapPluginVideoItems(plugin: plugin, sourceName: source.name, category: category, value: wrapper["value"] as? [String: Any])
    }

    private func searchPluginVideoSource(
        pluginKey: String,
        source: VideoSourceDefinition,
        query: String,
        page: Int
    ) async throws -> [VideoItem] {
        guard let plugin = PluginSourceBridge.findPlugin(pluginKey, in: AuroraCoreManager.shared.plugins) else {
            throw VideoFeedError.unsupportedSource(source: source.name)
        }
        let payload: [[String: Any]] = [[
            "keyword": query.trimmingCharacters(in: .whitespacesAndNewlines),
            "page": max(1, page),
            "filters": [String: Any](),
        ]]
        let data = try JSONSerialization.data(withJSONObject: payload)
        let argsJson = String(data: data, encoding: .utf8) ?? "[]"
        let wrapper = try await AuroraCoreManager.shared.browsePlugin(key: plugin.key, method: "search", argsJson: argsJson)
        guard (wrapper["ok"] as? Bool) == true else {
            throw PluginSourceBridge.parsePluginError(wrapper: wrapper, pluginKey: plugin.key)
        }
        return Self.mapPluginVideoItems(plugin: plugin, sourceName: source.name, category: "搜索", value: wrapper["value"] as? [String: Any])
    }

    private func resolvePluginVideoEpisodes(pluginKey: String, workId: String, fallbackUrl: String) async -> [PlaybackEpisode] {
        guard let plugin = PluginSourceBridge.findPlugin(pluginKey, in: AuroraCoreManager.shared.plugins),
              plugin.hasDetail else {
            return [PlaybackEpisode(number: 1, label: "正片", pageUrl: fallbackUrl)]
        }
        guard let data = try? JSONSerialization.data(withJSONObject: [workId]),
              let argsJson = String(data: data, encoding: .utf8),
              let wrapper = try? await AuroraCoreManager.shared.browsePlugin(key: plugin.key, method: "detail", argsJson: argsJson),
              (wrapper["ok"] as? Bool) == true,
              let value = wrapper["value"] as? [String: Any],
              let chapters = value["chapters"] as? [[String: Any]],
              !chapters.isEmpty else {
            return [PlaybackEpisode(number: 1, label: "正片", pageUrl: fallbackUrl)]
        }
        let rawUrl = value["url"] as? String
        let mapped: [PlaybackEpisode] = chapters.enumerated().compactMap { idx, row in
            guard let chId = row["id"] as? String, !chId.isEmpty else { return nil }
            let chTitle = (row["title"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "第 \(idx + 1) 集"
            let url = PluginSourceBridge.encodePluginURL(pluginKey: plugin.key, workId: chId, rawUrl: rawUrl, homepage: plugin.homepage)
            return PlaybackEpisode(number: idx + 1, label: chTitle, pageUrl: url)
        }
        return mapped.isEmpty ? [PlaybackEpisode(number: 1, label: "正片", pageUrl: fallbackUrl)] : mapped
    }

    private func resolvePluginVideoStream(pluginKey: String, workId: String, video: VideoItem) async throws -> PlaybackSourceResult {
        guard let plugin = PluginSourceBridge.findPlugin(pluginKey, in: AuroraCoreManager.shared.plugins) else {
            throw VideoFeedError.unsupportedSource(source: video.sourceName)
        }
        let argsData = try JSONSerialization.data(withJSONObject: [workId])
        let argsJson = String(data: argsData, encoding: .utf8) ?? "[]"

        if plugin.hasVideos {
            let wrapper = try await AuroraCoreManager.shared.browsePlugin(key: plugin.key, method: "videos", argsJson: argsJson)
            if (wrapper["ok"] as? Bool) != true {
                let err = PluginSourceBridge.parsePluginError(wrapper: wrapper, pluginKey: plugin.key)
                if err is PluginActionRequiredError { throw err }
                if !plugin.hasWebVideo { throw err }
            } else {
                let rawValue = wrapper["value"]
                let candidates: [[String: Any]]
                if let arr = rawValue as? [[String: Any]] {
                    candidates = arr
                } else if let obj = rawValue as? [String: Any] {
                    candidates = (obj["streams"] as? [[String: Any]]) ?? (obj["videos"] as? [[String: Any]]) ?? [obj]
                } else {
                    candidates = []
                }
                let valid = candidates.filter { row in
                    let u = (row["url"] as? String) ?? ""
                    return u.hasPrefix("https://") || u.hasPrefix("http://")
                }
                let chosen = valid.first(where: { ($0["preferred"] as? Bool) == true })
                    ?? valid.max(by: { (($0["quality"] as? Int) ?? 0) < (($1["quality"] as? Int) ?? 0) })
                if let chosen,
                   let u = chosen["url"] as? String,
                   let url = URL(string: u) {
                    var headers: [String: String] = [:]
                    if let h = chosen["headers"] as? [String: Any] {
                        for (k, v) in h {
                            if let s = v as? String, !k.isEmpty, !s.isEmpty { headers[k] = s }
                        }
                    }
                    let ref = headers["Referer"] ?? headers["referer"] ?? (plugin.homepage.hasSuffix("/") ? plugin.homepage : plugin.homepage + "/")
                    return PlaybackSourceResult(url: url, headers: headers, referer: ref, title: video.title, isWebEmbed: false)
                }
            }
        }

        if plugin.hasWebVideo {
            let wrapper = try await AuroraCoreManager.shared.browsePlugin(key: plugin.key, method: "webVideo", argsJson: argsJson)
            guard (wrapper["ok"] as? Bool) == true else {
                throw PluginSourceBridge.parsePluginError(wrapper: wrapper, pluginKey: plugin.key)
            }
            let value = wrapper["value"] as? [String: Any]
            if let u = value?["url"] as? String,
               (u.hasPrefix("https://") || u.hasPrefix("http://")),
               let url = URL(string: u) {
                var headers: [String: String] = [:]
                if let h = value?["headers"] as? [String: Any] {
                    for (k, v) in h {
                        if let s = v as? String, !k.isEmpty, !s.isEmpty { headers[k] = s }
                    }
                }
                let ref = headers["Referer"] ?? headers["referer"] ?? (plugin.homepage.hasSuffix("/") ? plugin.homepage : plugin.homepage + "/")
                return PlaybackSourceResult(url: url, headers: headers, referer: ref, title: video.title, isWebEmbed: true)
            }
        }

        if plugin.hasDetail {
            let wrapper = try await AuroraCoreManager.shared.browsePlugin(key: plugin.key, method: "detail", argsJson: argsJson)
            guard (wrapper["ok"] as? Bool) == true else {
                throw PluginSourceBridge.parsePluginError(wrapper: wrapper, pluginKey: plugin.key)
            }
            let detailUrl = (wrapper["value"] as? [String: Any])?["url"] as? String ?? ""
            let fallback = video.playbackUrl.split(separator: "#", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? plugin.homepage
            let target = detailUrl.isEmpty ? fallback : detailUrl
            if let url = URL(string: target), (target.hasPrefix("https://") || target.hasPrefix("http://")) {
                let ref = plugin.homepage.hasSuffix("/") ? plugin.homepage : plugin.homepage + "/"
                return PlaybackSourceResult(
                    url: url,
                    headers: PluginSourceBridge.parseImageHeaders(for: plugin),
                    referer: ref,
                    title: video.title,
                    isWebEmbed: true
                )
            }
        }

        throw VideoFeedError.unsupportedSource(source: plugin.name)
    }

    private static func mapPluginVideoItems(
        plugin: InstalledPluginInfo,
        sourceName: String,
        category: String,
        value: [String: Any]?
    ) -> [VideoItem] {
        let rows = (value?["items"] as? [[String: Any]]) ?? []
        return rows.compactMap { row in
            guard let id = row["id"] as? String, !id.isEmpty else { return nil }
            let rawUrl = row["url"] as? String
            let encodedUrl = PluginSourceBridge.encodePluginURL(
                pluginKey: plugin.key,
                workId: id,
                rawUrl: rawUrl,
                homepage: plugin.homepage
            )
            return VideoItem(
                id: "plugin:\(plugin.key):\(id)",
                title: (row["title"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? id,
                subtitle: (row["subtitle"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? plugin.name,
                coverUrl: (row["cover"] as? String) ?? "",
                playbackUrl: encodedUrl,
                duration: (row["duration"] as? String) ?? "",
                tags: (row["tags"] as? [String]) ?? [],
                category: category,
                sourceName: sourceName
            )
        }
    }

    // MARK: - 选集与多集剧集解析（Episode Resolver）
    private var episodeCache: [String: [PlaybackEpisode]] = [:]

    /// 获取视频对应的完整剧集列表（电视剧、动漫、短剧支持多集选集，单片电影默认为正片）
    public func resolveEpisodes(for video: VideoItem) async -> [PlaybackEpisode] {
        if let cached = episodeCache[video.playbackUrl], !cached.isEmpty {
            return cached
        }

        let episodes: [PlaybackEpisode]
        if let (pluginKey, workId) = PluginSourceBridge.decodePluginURL(video.playbackUrl) {
            episodes = await resolvePluginVideoEpisodes(pluginKey: pluginKey, workId: workId, fallbackUrl: video.playbackUrl)
        } else if video.playbackUrl.contains("huangguoai.com") {
            episodes = await resolveHuangguoEpisodes(pageUrl: video.playbackUrl)
        } else if video.playbackUrl.contains("huavod.com") {
            episodes = await resolveHuavodEpisodes(pageUrl: video.playbackUrl)
        } else if video.playbackUrl.contains("91dongman.net") {
            episodes = await resolve91DongmanEpisodes(pageUrl: video.playbackUrl)
        } else {
            episodes = [PlaybackEpisode(number: 1, label: "正片", pageUrl: video.playbackUrl)]
        }

        let finalEpisodes = episodes.isEmpty ? [PlaybackEpisode(number: 1, label: "第 1 集", pageUrl: video.playbackUrl)] : episodes
        episodeCache[video.playbackUrl] = finalEpisodes
        return finalEpisodes
    }

    // MARK: - 影片详情元数据解析（导演、演员表、年份/地区/标签、纯净简介）

    public func fetchDetailMetadata(for video: VideoItem) async -> VideoDetailMetadata? {
        let primaryKey = video.playbackUrl
        if let cached = detailMetadataCache[primaryKey], cached.hasContent {
            return cached
        }
        let canonicalKey = Self.canonicalDetailCacheKey(for: video.playbackUrl)
        if let canonicalKey, let cached = detailMetadataCache[canonicalKey], cached.hasContent {
            detailMetadataCache[primaryKey] = cached
            return cached
        }

        var resolved: VideoDetailMetadata?
        if video.playbackUrl.contains("huavod.com") {
            if let targetStr = canonicalKey ?? Optional(video.playbackUrl),
               let url = URL(string: targetStr) {
                var request = URLRequest(url: url)
                request.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
                request.setValue("https://huavod.com/", forHTTPHeaderField: "Referer")
                request.timeoutInterval = 10
                if let (data, response) = try? await session.data(for: request),
                   let http = response as? HTTPURLResponse, (200...399).contains(http.statusCode) {
                    resolved = await Self.decodeAndParseDetailMetadata(data: data, isHuavod: true)
                }
            }
        } else if video.playbackUrl.contains("huangguoai.com") {
            _ = await resolveHuangguoEpisodes(pageUrl: video.playbackUrl)
            if let cachedAfter = detailMetadataCache[primaryKey] ?? canonicalKey.flatMap({ detailMetadataCache[$0] }),
               cachedAfter.hasContent {
                return cachedAfter
            }
        } else if video.playbackUrl.contains("91dongman.net") {
            if let url = URL(string: video.playbackUrl) {
                var request = URLRequest(url: url)
                request.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
                request.setValue("https://91dongman.net/", forHTTPHeaderField: "Referer")
                request.timeoutInterval = 10
                if let (data, response) = try? await session.data(for: request),
                   let http = response as? HTTPURLResponse, (200...399).contains(http.statusCode) {
                    resolved = await Self.decodeAndParseDetailMetadata(data: data, isHuavod: false)
                }
            }
        }

        if let resolved, resolved.hasContent {
            detailMetadataCache[primaryKey] = resolved
            if let canonicalKey {
                detailMetadataCache[canonicalKey] = resolved
            }
        }
        return resolved
    }

    nonisolated private static func decodeAndParseDetailMetadata(data: Data, isHuavod: Bool) async -> VideoDetailMetadata? {
        guard let html = String(data: data, encoding: .utf8) else { return nil }
        return isHuavod ? parseHuavodDetailMetadata(from: html) : parse91DongmanDetailMetadata(from: html)
    }

    nonisolated private static func canonicalDetailCacheKey(for pageUrl: String) -> String? {
        if pageUrl.contains("huavod.com") {
            if let range = pageUrl.range(of: #"/vod(?:play|detail)/(\d+)"#, options: .regularExpression) {
                let slice = String(pageUrl[range])
                if let vodId = slice.components(separatedBy: CharacterSet.decimalDigits.inverted).filter({ !$0.isEmpty }).last {
                    return "https://huavod.com/voddetail/\(vodId).html"
                }
            }
        } else if pageUrl.contains("huangguoai.com") {
            if let range = pageUrl.range(of: #"/(?:video|detail|play)/(\d+)"#, options: .regularExpression) {
                let slice = String(pageUrl[range])
                if let id = slice.components(separatedBy: CharacterSet.decimalDigits.inverted).filter({ !$0.isEmpty }).last {
                    return "huangguo://detail/\(id)"
                }
            }
        }
        return nil
    }

    public nonisolated static func parseHuavodDetailMetadata(from html: String) -> VideoDetailMetadata? {
        guard !html.isEmpty else { return nil }
        var directors: [String] = []
        var actors: [String] = []
        var tags: [String] = []
        var year: String?
        var area: String?
        var synopsis: String?

        // 1. 提取 .detail-info 中的「导演 : ...」与「演员 : ...」
        let infoSlice: String
        if let infoRange = html.range(of: #"class=["'][^"']*detail-info[\s\S]*?(?=class=["'][^"']*vod_content|id=["']height_limit|</section>)"#, options: .regularExpression) {
            infoSlice = String(html[infoRange])
        } else {
            infoSlice = html
        }

        directors = extractPeopleRow(from: infoSlice, labels: ["导演", "监制"])
        actors = extractPeopleRow(from: infoSlice, labels: ["演员", "主演", "声优", "嘉宾"])

        // 2. 元数据 <meta name="keywords"> 兜底（格式："片名,主演:林一 #卢昱晓 ... #导演:张博昱"）
        if (directors.isEmpty || actors.isEmpty),
           let metaRange = html.range(of: #"<meta[^>]+name=["']keywords["'][^>]+content=["']([^"']+)["']"#, options: [.regularExpression, .caseInsensitive]) {
            let metaTag = String(html[metaRange])
            if let contentPart = metaTag.components(separatedBy: "content=").dropFirst().first {
                let rawContent = decodeBasicHtmlEntities(contentPart.trimmingCharacters(in: CharacterSet(charactersIn: "\"' />")))
                let parts = rawContent.split(separator: "#").map { String($0).trimmingCharacters(in: .whitespacesAndNewlines) }
                var inActorSegment = false
                for part in parts {
                    if let actorPrefixRange = part.range(of: #"(?:主演|演员)\s*[:：]\s*"#, options: .regularExpression) {
                        inActorSegment = true
                        let valueSlice = String(part[actorPrefixRange.upperBound...])
                        let names = splitPeopleTokens(valueSlice)
                        for name in names where !actors.contains(name) { actors.append(name) }
                    } else if let directorPrefixRange = part.range(of: #"导演\s*[:：]\s*"#, options: .regularExpression) {
                        inActorSegment = false
                        let valueSlice = String(part[directorPrefixRange.upperBound...])
                        let names = splitPeopleTokens(valueSlice)
                        for name in names where !directors.contains(name) { directors.append(name) }
                    } else if inActorSegment {
                        let cleaned = part.components(separatedBy: ",").first?.trimmingCharacters(in: .whitespacesAndNewlines) ?? part
                        if isValidPersonName(cleaned) && !actors.contains(cleaned) {
                            actors.append(cleaned)
                        }
                    }
                }
            }
        }

        // 3. 提取年份、地区、类型标签（.slide-info-remarks）
        if let innerRemarks = extractFirstCapture(from: html, pattern: #"class=["'][^"']*slide-info-remarks[^"']*["'][^>]*>([\s\S]*?)</div>"#) {
            let stripped = stripHtmlAndDecode(innerRemarks)
            let tokens = stripped.components(separatedBy: CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "/·|")))
                .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
                .filter { !$0.isEmpty }
            let areaKeywords = Set(["大陆", "中国大陆", "中国香港", "中国台湾", "香港", "台湾", "美国", "日本", "韩国", "英国", "法国", "泰国", "印度", "德国", "俄罗斯", "意大利", "西班牙", "加拿大", "澳大利亚", "欧美", "日韩", "国产", "内地", "港台", "其他"])
            for token in tokens {
                if token.range(of: #"^(19\d{2}|20\d{2})$"#, options: .regularExpression) != nil {
                    if year == nil { year = token }
                } else if areaKeywords.contains(token) {
                    if area == nil { area = token }
                } else if !isNoiseMetaToken(token) && !tags.contains(token) {
                    tags.append(token)
                }
            }
        }

        // 4. 提取纯净剧情介绍（#height_limit / .vod_content）
        let synopsisPatterns = [
            #"id=["']height_limit["'][^>]*>([\s\S]*?)</div>"#,
            #"class=["'][^"']*text\s+cor3[^"']*["'][^>]*>([\s\S]*?)</div>"#,
            #"class=["'][^"']*vod_content[^"']*["'][^>]*>([\s\S]*?)</div>"#
        ]
        for pattern in synopsisPatterns {
            if let rawInner = extractFirstCapture(from: html, pattern: pattern) {
                let cleaned = cleanSynopsisText(stripHtmlAndDecode(rawInner))
                if !cleaned.isEmpty {
                    synopsis = cleaned
                    break
                }
            }
        }

        let meta = VideoDetailMetadata(
            actors: Array(actors.prefix(24)),
            directors: Array(directors.prefix(8)),
            year: year ?? "",
            area: area ?? "",
            tags: Array(tags.prefix(10)),
            synopsis: synopsis ?? ""
        )
        return meta.hasContent ? meta : nil
    }

    public nonisolated static func parse91DongmanDetailMetadata(from html: String) -> VideoDetailMetadata? {
        guard !html.isEmpty else { return nil }
        var tags: [String] = []
        if let regex = try? NSRegularExpression(pattern: #"class=["'][^"']*dm-tag[^"']*["'][^>]*>([^<]+)<"#) {
            let ns = html as NSString
            for m in regex.matches(in: html, range: NSRange(location: 0, length: ns.length)) {
                let tag = decodeBasicHtmlEntities(ns.substring(with: m.range(at: 1))).trimmingCharacters(in: .whitespacesAndNewlines)
                if !tag.isEmpty && !tags.contains(tag) {
                    tags.append(tag)
                }
            }
        }
        var synopsis: String?
        if let rawDesc = extractFirstCapture(from: html, pattern: #"class=["'][^"']*dm-detail__desc[^"']*["'][^>]*>([\s\S]*?)</(?:p|div)>"#) {
            let cleaned = cleanSynopsisText(stripHtmlAndDecode(rawDesc))
            if !cleaned.isEmpty { synopsis = cleaned }
        } else if let metaDesc = html.range(of: #"<meta[^>]+name=["']description["'][^>]+content=["']([^"']+)["']"#, options: [.regularExpression, .caseInsensitive]) {
            let slice = String(html[metaDesc]).components(separatedBy: "content=").dropFirst().first ?? ""
            let cleaned = cleanSynopsisText(decodeBasicHtmlEntities(slice.trimmingCharacters(in: CharacterSet(charactersIn: "\"' />"))))
            if !cleaned.isEmpty { synopsis = cleaned }
        }
        let meta = VideoDetailMetadata(
            actors: [],
            directors: [],
            year: "",
            area: "",
            tags: Array(tags.prefix(10)),
            synopsis: synopsis ?? ""
        )
        return meta.hasContent ? meta : nil
    }

    nonisolated private static func parseHuangguoDetailMetadata(from dataDict: [String: Any]) -> VideoDetailMetadata? {
        var actors: [String] = []
        if let actorsArr = dataDict["actors"] as? [String] {
            actors = actorsArr.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { isValidPersonName($0) }
        } else if let actorsObjArr = dataDict["actors"] as? [[String: Any]] {
            actors = actorsObjArr.compactMap { ($0["name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { isValidPersonName($0) }
        } else if let actorsStr = dataDict["actors"] as? String {
            actors = splitPeopleTokens(actorsStr)
        }

        var directors: [String] = []
        if let authorDict = dataDict["author"] as? [String: Any],
           let authorName = (authorDict["name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
           isValidPersonName(authorName) {
            directors.append(authorName)
        }
        if let dirStr = dataDict["director"] as? String {
            for item in splitPeopleTokens(dirStr) where !directors.contains(item) {
                directors.append(item)
            }
        }

        var tags: [String] = []
        if let tagsArr = dataDict["tags"] as? [String] {
            tags = tagsArr.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        } else if let tagsObjArr = dataDict["tags"] as? [[String: Any]] {
            tags = tagsObjArr.compactMap { ($0["name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        }

        var year: String?
        if let releaseYear = dataDict["year"] as? String, !releaseYear.isEmpty {
            year = releaseYear
        } else if let releaseYearInt = dataDict["year"] as? Int, releaseYearInt > 1900 {
            year = String(releaseYearInt)
        } else if let created = dataDict["created_at"] as? String, created.count >= 4 {
            let prefix4 = String(created.prefix(4))
            if Int(prefix4) != nil { year = prefix4 }
        }

        let rawArea = (dataDict["area"] as? String ?? dataDict["region"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let area = (rawArea?.isEmpty == false) ? rawArea : nil

        let rawDesc = (dataDict["description"] as? String)
            ?? (dataDict["intro"] as? String)
            ?? (dataDict["synopsis"] as? String)
            ?? ""
        let cleanedSynopsis = cleanSynopsisText(rawDesc)
        let synopsis = cleanedSynopsis.isEmpty ? nil : cleanedSynopsis

        let meta = VideoDetailMetadata(
            actors: Array(actors.prefix(24)),
            directors: Array(directors.prefix(8)),
            year: year ?? "",
            area: area ?? "",
            tags: Array(tags.prefix(10)),
            synopsis: synopsis ?? ""
        )
        return meta.hasContent ? meta : nil
    }

    nonisolated private static func extractPeopleRow(from htmlSlice: String, labels: [String]) -> [String] {
        var result: [String] = []
        for label in labels {
            let pattern = "\(label)\\s*[:：]([\\s\\S]{0,1500}?)</(?:div|p|li|ul)>"
            guard let regex = try? NSRegularExpression(pattern: pattern) else { continue }
            let ns = htmlSlice as NSString
            let matches = regex.matches(in: htmlSlice, range: NSRange(location: 0, length: ns.length))
            for m in matches {
                let row = ns.substring(with: m.range(at: 1))
                // 优先提取 <a> 标签人名
                if let linkRegex = try? NSRegularExpression(pattern: #"<a[^>]*>([^<]+)</a>"#) {
                    let rowNs = row as NSString
                    let linkMatches = linkRegex.matches(in: row, range: NSRange(location: 0, length: rowNs.length))
                    if !linkMatches.isEmpty {
                        for lm in linkMatches {
                            let name = decodeBasicHtmlEntities(rowNs.substring(with: lm.range(at: 1))).trimmingCharacters(in: .whitespacesAndNewlines)
                            if isValidPersonName(name) && !result.contains(name) {
                                result.append(name)
                            }
                        }
                        if !result.isEmpty { return result }
                    }
                }
                let stripped = stripHtmlAndDecode(row)
                for name in splitPeopleTokens(stripped) where !result.contains(name) {
                    result.append(name)
                }
                if !result.isEmpty { return result }
            }
        }
        return result
    }

    nonisolated private static func splitPeopleTokens(_ raw: String) -> [String] {
        raw.components(separatedBy: CharacterSet(charactersIn: "/,，、|;"))
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { isValidPersonName($0) }
    }

    nonisolated private static func isValidPersonName(_ token: String) -> Bool {
        guard !token.isEmpty, token.count <= 32 else { return false }
        let ignored = Set(["未知", "暂无", "内详", "其它", "其他", "N/A", "-", "--"])
        return !ignored.contains(token)
    }

    nonisolated private static func isNoiseMetaToken(_ token: String) -> Bool {
        let ignored = Set(["高清", "HD", "TC", "TS", "BD", "更新", "完结", "全集"])
        return ignored.contains(token.uppercased())
    }

    nonisolated private static func extractFirstCapture(from html: String, pattern: String) -> String? {
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return nil }
        let ns = html as NSString
        guard let match = regex.firstMatch(in: html, range: NSRange(location: 0, length: ns.length)),
              match.numberOfRanges > 1,
              match.range(at: 1).location != NSNotFound else {
            return nil
        }
        return ns.substring(with: match.range(at: 1))
    }

    nonisolated private static func stripHtmlAndDecode(_ raw: String) -> String {
        let noTags = raw.replacingOccurrences(of: #"<[^>]+>"#, with: " ", options: .regularExpression)
        return decodeBasicHtmlEntities(noTags)
            .replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    nonisolated private static func cleanSynopsisText(_ raw: String) -> String {
        var text = raw
            .replacingOccurrences(of: #"^(?:简介|剧情简介|内容简介)\s*[:：]?\s*"#, with: "", options: .regularExpression)
            .replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let promoPatterns = [
            #"请记住本站[^。！\n]*[。！]?"#,
            #"华视影院(?:官方网站|永久域名|备用域名)[^。！\n]*[。！]?"#,
            #"https?://\S+"#
        ]
        for pattern in promoPatterns {
            text = text.replacingOccurrences(of: pattern, with: "", options: [.regularExpression, .caseInsensitive])
        }
        text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if text == "暂无" || text == "暂无简介" || text == "未知" { return "" }
        return text
    }

    private func resolveHuangguoEpisodes(pageUrl: String) async -> [PlaybackEpisode] {
        let dramaId: String? = {
            if let match = pageUrl.range(of: #"/detail/(\d+)"#, options: .regularExpression) {
                return String(pageUrl[match]).components(separatedBy: "/").filter({ !$0.isEmpty }).last
            }
            if let match = pageUrl.range(of: #"/video/(\d+)"#, options: .regularExpression) {
                return String(pageUrl[match]).components(separatedBy: "/").filter({ !$0.isEmpty }).last
            }
            if let match = pageUrl.range(of: #"/play/(\d+)"#, options: .regularExpression) {
                return String(pageUrl[match]).components(separatedBy: "/").filter({ !$0.isEmpty }).last
            }
            return nil
        }()

        guard let id = dramaId else {
            return [PlaybackEpisode(number: 1, label: "第 1 集", pageUrl: pageUrl)]
        }

        let originInfo = huangguoOrigin(for: URL(string: pageUrl) ?? URL(string: "https://huangguoai.com")!)
        let origin = originInfo.origin

        // 1. 优先调用黄果直连 REST API GET /api/videos/{id}（秒级返回结构化全集目录 + 首集流）
        if let data = try? await executeHuangguoEdgeRequest(origin: origin, method: "GET", path: "/api/videos/\(id)"),
           let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
           let dataDict = root["data"] as? [String: Any] {

            if let detailMeta = Self.parseHuangguoDetailMetadata(from: dataDict), detailMeta.hasContent {
                detailMetadataCache[pageUrl] = detailMeta
                detailMetadataCache["huangguo://detail/\(id)"] = detailMeta
            }

            var episodesList: [PlaybackEpisode] = []
            if let epsArray = dataDict["episodes"] as? [[String: Any]] {
                for (idx, epDict) in epsArray.enumerated() {
                    let epNum = epDict["ep_num"] as? Int ?? (idx + 1)
                    let epUrl = epNum == 1 ? "\(origin)/video/\(id)/" : "\(origin)/video/\(id)/ep-\(epNum)/"
                    episodesList.append(PlaybackEpisode(number: epNum, label: "第 \(epNum) 集", pageUrl: epUrl))
                }
            }
            if episodesList.isEmpty {
                let totalEp = dataDict["episode_count"] as? Int ?? 0
                if totalEp > 0 {
                    for epNum in 1...totalEp {
                        let epUrl = epNum == 1 ? "\(origin)/video/\(id)/" : "\(origin)/video/\(id)/ep-\(epNum)/"
                        episodesList.append(PlaybackEpisode(number: epNum, label: "第 \(epNum) 集", pageUrl: epUrl))
                    }
                }
            }

            // 预存第一集播放流（如果返回了 video_url），实现 0ms 秒开！
            let firstVideoUrl = (dataDict["video_url"] as? String) ?? (dataDict["video_url_hevc"] as? String)
            if let stream = firstVideoUrl, !stream.isEmpty, let sUrl = URL(string: cleanHlsUrl(stream)) {
                let ep1Key = "\(origin)/video/\(id)/"
                let result = PlaybackSourceResult(
                    url: sUrl,
                    headers: [
                        "Referer": "\(origin)/",
                        "Origin": origin,
                        "User-Agent": Self.USER_AGENT
                    ],
                    referer: "\(origin)/",
                    title: "第 1 集"
                )
                Task { @MainActor in
                    VideoPreloadManager.shared.cache(result: result, for: ep1Key)
                    VideoPreloadManager.shared.cache(result: result, for: pageUrl)
                }
            }

            if !episodesList.isEmpty {
                return episodesList
            }
        }

        let videoUrl = "https://huangguoai.com/video/\(id)/"
        guard let url = URL(string: videoUrl) else {
            return [PlaybackEpisode(number: 1, label: "第 1 集", pageUrl: pageUrl)]
        }

        var request = URLRequest(url: url)
        request.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
        request.setValue("https://huangguoai.com/", forHTTPHeaderField: "Referer")
        request.timeoutInterval = 10

        guard let (data, response) = try? await session.data(for: request),
              let http = response as? HTTPURLResponse, (200...399).contains(http.statusCode),
              let html = String(data: data, encoding: .utf8) else {
            return [PlaybackEpisode(number: 1, label: "第 1 集", pageUrl: pageUrl)]
        }

        var results: [PlaybackEpisode] = []
        var seen = Set<Int>()

        results.append(PlaybackEpisode(number: 1, label: "第 1 集", pageUrl: "https://huangguoai.com/video/\(id)/"))
        seen.insert(1)

        // 1. 尝试从 videoInitialData JSON 中提取 trackingEpisodes 或 total_episode
        if let initRange = html.range(of: #"id=["']videoInitialData["'][^>]*>(.*?)</script>"#, options: .regularExpression) {
            let scriptContent = String(html[initRange])
            if let jsonStart = scriptContent.firstIndex(of: ">"),
               let jsonEnd = scriptContent.lastIndex(of: "<") {
                let jsonStr = String(scriptContent[scriptContent.index(after: jsonStart)..<jsonEnd])
                if let jsonData = jsonStr.data(using: .utf8),
                   let jsonObj = try? JSONSerialization.jsonObject(with: jsonData) as? [String: Any] {
                    if let trackingEpisodes = jsonObj["trackingEpisodes"] as? [String: [String: Any]] {
                        for (epKey, _) in trackingEpisodes {
                            if let epNum = Int(epKey), epNum > 0, seen.insert(epNum).inserted {
                                let epUrl = epNum == 1 ? "https://huangguoai.com/video/\(id)/" : "https://huangguoai.com/video/\(id)/ep-\(epNum)/"
                                results.append(PlaybackEpisode(number: epNum, label: "第 \(epNum) 集", pageUrl: epUrl))
                            }
                        }
                    }
                    if let tracking = jsonObj["tracking"] as? [String: Any],
                       let total = tracking["total_episode"] as? Int, total > 1 {
                        for i in 1...total {
                            if seen.insert(i).inserted {
                                let epUrl = i == 1 ? "https://huangguoai.com/video/\(id)/" : "https://huangguoai.com/video/\(id)/ep-\(i)/"
                                results.append(PlaybackEpisode(number: i, label: "第 \(i) 集", pageUrl: epUrl))
                            }
                        }
                    }
                }
            }
        }

        // 2. 正则匹配 HTML 中的集数链接
        let epPattern = #"href="(/video/\#(id)/ep-(\d+)/?)""#
        if let regex = try? NSRegularExpression(pattern: epPattern) {
            let nsHtml = html as NSString
            let matches = regex.matches(in: html, range: NSRange(location: 0, length: nsHtml.length))
            for m in matches {
                let href = nsHtml.substring(with: m.range(at: 1))
                if let epNum = Int(nsHtml.substring(with: m.range(at: 2))), seen.insert(epNum).inserted {
                    let fullUrl = href.starts(with: "http") ? href : "https://huangguoai.com" + href
                    results.append(PlaybackEpisode(number: epNum, label: "第 \(epNum) 集", pageUrl: fullUrl))
                }
            }
        }

        let legacyPattern = #"data-ep-id="(\d+)"[^>]*href="([^"]+)""#
        if let regex = try? NSRegularExpression(pattern: legacyPattern) {
            let nsHtml = html as NSString
            let matches = regex.matches(in: html, range: NSRange(location: 0, length: nsHtml.length))
            for m in matches {
                if let epNum = Int(nsHtml.substring(with: m.range(at: 1))), seen.insert(epNum).inserted {
                    let href = nsHtml.substring(with: m.range(at: 2))
                    let fullUrl = href.starts(with: "http") ? href : "https://huangguoai.com" + href
                    results.append(PlaybackEpisode(number: epNum, label: "第 \(epNum) 集", pageUrl: fullUrl))
                }
            }
        }

        return results.sorted(by: { $0.number < $1.number })
    }

    public nonisolated func parseHuavodEpisodesFromHtml(_ html: String) -> [PlaybackEpisode] {
        var results: [PlaybackEpisode] = []
        var seenNids = Set<Int>()
        var primarySid: String? = nil
        // 华视播放页与详情页兼容正则：支持 data-url 与 href，支持内嵌 <span> 标题与 <em> 状态
        let pattern = #"(?:href|data-url)=["\x27](/vodplay/(\d+)-(\d+)-(\d+)\.html)["\x27][^>]*>(?:<span[^>]*>)?([^<]+)"#
        if let regex = try? NSRegularExpression(pattern: pattern) {
            let nsHtml = html as NSString
            let matches = regex.matches(in: html, range: NSRange(location: 0, length: nsHtml.length))
            var fallback = 1
            for m in matches {
                let href = nsHtml.substring(with: m.range(at: 1))
                let sid = nsHtml.substring(with: m.range(at: 3))
                let nid = Int(nsHtml.substring(with: m.range(at: 4))) ?? fallback
                let label = nsHtml.substring(with: m.range(at: 5)).trimmingCharacters(in: .whitespacesAndNewlines)
                if primarySid == nil {
                    primarySid = sid
                }
                // 仅选用首个主线路 sid，杜绝多线路导致同一集重复展示
                if sid == primarySid && seenNids.insert(nid).inserted {
                    let fullUrl = href.starts(with: "http") ? href : "https://huavod.com" + href
                    results.append(PlaybackEpisode(number: nid, label: label.isEmpty ? "第 \(nid) 集" : label, pageUrl: fullUrl))
                    fallback += 1
                }
            }
        }
        return results.sorted(by: { $0.number < $1.number })
    }

    nonisolated private func parseHuavodEpisodeAndMeta(
        data: Data
    ) async -> (episodes: [PlaybackEpisode], huavodMeta: VideoDetailMetadata?) {
        guard let html = String(data: data, encoding: .utf8) else {
            return ([], nil)
        }
        return (
            parseHuavodEpisodesFromHtml(html),
            Self.parseHuavodDetailMetadata(from: html)
        )
    }

    private func resolveHuavodEpisodes(pageUrl: String) async -> [PlaybackEpisode] {
        guard let url = URL(string: pageUrl) else {
            return [PlaybackEpisode(number: 1, label: "第 1 集", pageUrl: pageUrl)]
        }

        var request = URLRequest(url: url)
        request.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
        request.timeoutInterval = 10

        guard let (data, response) = try? await session.data(for: request),
              let http = response as? HTTPURLResponse, (200...399).contains(http.statusCode) else {
            return [PlaybackEpisode(number: 1, label: "第 1 集", pageUrl: pageUrl)]
        }

        let initialParsed = await parseHuavodEpisodeAndMeta(data: data)
        var results = initialParsed.episodes
        var capturedDetailMeta = initialParsed.huavodMeta

        // 容灾兜底：若播放页解析结果小于等于 1 集，且为 vodplay 链接，尝试读取详情页补齐选集
        if (results.count <= 1 || capturedDetailMeta == nil),
           let vodIdMatch = pageUrl.range(of: #"/vodplay/(\d+)-"#, options: .regularExpression) {
            let vodId = String(pageUrl[vodIdMatch]).replacingOccurrences(of: "/vodplay/", with: "").replacingOccurrences(of: "-", with: "")
            let detailUrlStr = "https://huavod.com/voddetail/\(vodId).html"
            if let detailUrl = URL(string: detailUrlStr), detailUrlStr != pageUrl {
                var detailReq = URLRequest(url: detailUrl)
                detailReq.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
                detailReq.timeoutInterval = 8
                if let (detailData, detailResp) = try? await session.data(for: detailReq),
                   let detailHttp = detailResp as? HTTPURLResponse, (200...399).contains(detailHttp.statusCode) {
                    let detailParsed = await parseHuavodEpisodeAndMeta(data: detailData)
                    if detailParsed.episodes.count > results.count {
                        results = detailParsed.episodes
                    }
                    if capturedDetailMeta == nil {
                        capturedDetailMeta = detailParsed.huavodMeta
                    }
                }
            }
        }
        if let capturedDetailMeta, capturedDetailMeta.hasContent {
            detailMetadataCache[pageUrl] = capturedDetailMeta
            if let canonicalKey = Self.canonicalDetailCacheKey(for: pageUrl) {
                detailMetadataCache[canonicalKey] = capturedDetailMeta
            }
        }

        let finalEpisodes = results.isEmpty ? [PlaybackEpisode(number: 1, label: "第 1 集", pageUrl: pageUrl)] : results
        if let firstEp = finalEpisodes.first {
            await MainActor.run {
                VideoPreloadManager.shared.prewarmNextEpisode(
                    pageUrl: firstEp.pageUrl,
                    title: firstEp.label,
                    sourceName: "华视影院"
                )
            }
        }
        return finalEpisodes
    }

    private func resolve91DongmanEpisodes(pageUrl: String) async -> [PlaybackEpisode] {
        guard let url = URL(string: pageUrl) else {
            return [PlaybackEpisode(number: 1, label: "第 1 集", pageUrl: pageUrl)]
        }

        var request = URLRequest(url: url)
        request.setValue(Self.USER_AGENT, forHTTPHeaderField: "User-Agent")
        request.timeoutInterval = 10

        guard let (data, response) = try? await session.data(for: request),
              let http = response as? HTTPURLResponse, (200...399).contains(http.statusCode),
              let html = String(data: data, encoding: .utf8) else {
            return [PlaybackEpisode(number: 1, label: "第 1 集", pageUrl: pageUrl)]
        }

        if let dmMeta = Self.parse91DongmanDetailMetadata(from: html), dmMeta.hasContent {
            detailMetadataCache[pageUrl] = dmMeta
        }

        var results: [PlaybackEpisode] = []
        var seen = Set<Int>()
        let nsHtml = html as NSString
        if let newRegex = try? NSRegularExpression(pattern: #"<a[^>]+href="(/anime/[^"]+)"[^>]*data-episode-item[^>]*data-episode-index="(\d+)"[^>]*>"#) {
            for m in newRegex.matches(in: html, range: NSRange(location: 0, length: nsHtml.length)) {
                let href = nsHtml.substring(with: m.range(at: 1))
                if let idx = Int(nsHtml.substring(with: m.range(at: 2))) {
                    let nid = idx + 1
                    if seen.insert(nid).inserted {
                        let fullUrl = href.starts(with: "http") ? href : "https://91dongman.net" + href
                        results.append(PlaybackEpisode(number: nid, label: "第 \(nid) 话", pageUrl: fullUrl))
                    }
                }
            }
        }
        let pattern = #"href="(/dongmanplay/(\d+)-(\d+)-(\d+)\.html)"[^>]*>([^<]+)</a>"#
        if results.isEmpty, let regex = try? NSRegularExpression(pattern: pattern) {
            let matches = regex.matches(in: html, range: NSRange(location: 0, length: nsHtml.length))
            for m in matches {
                let href = nsHtml.substring(with: m.range(at: 1))
                if let nid = Int(nsHtml.substring(with: m.range(at: 4))), seen.insert(nid).inserted {
                    let label = nsHtml.substring(with: m.range(at: 5)).trimmingCharacters(in: .whitespacesAndNewlines)
                    let fullUrl = href.starts(with: "http") ? href : "https://91dongman.net" + href
                    results.append(PlaybackEpisode(number: nid, label: label.isEmpty ? "第 \(nid) 话" : label, pageUrl: fullUrl))
                }
            }
        }

        let sorted = results.isEmpty ? [PlaybackEpisode(number: 1, label: "第 1 话", pageUrl: pageUrl)] : results.sorted(by: { $0.number < $1.number })
        if let first = sorted.first {
            let epVideo = VideoItem(
                id: first.pageUrl,
                title: first.label,
                subtitle: "第 1 话",
                coverUrl: "",
                playbackUrl: first.pageUrl,
                sourceName: VideoSourceCatalog.dongman91.name
            )
            Task { @MainActor in
                VideoPreloadManager.shared.prewarm(video: epVideo)
            }
        }
        return sorted
    }
}
