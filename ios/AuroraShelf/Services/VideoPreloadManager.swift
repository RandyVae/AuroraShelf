import Foundation
import Combine

/// 全局播放流预热与极速秒开管理器（支持全源后台异步预解析与多级内存缓存）
@MainActor
public final class VideoPreloadManager: ObservableObject {
    public static let shared = VideoPreloadManager()
    
    public struct CachedStream: Sendable {
        public let result: PlaybackSourceResult
        public let cachedAt: Date
        public let expiresAt: Date
        
        public var isExpired: Bool {
            Date() > expiresAt
        }
    }
    
    public struct HuavodTokenEntry: Sendable {
        public let episode: String
        public let token: String
        public let adDurationMs: Int
        public let directChannelURL: URL?
        public let issuedAt: Date
    }

    @Published public private(set) var isPlaybackActive: Bool = false

    // 内存缓存字典与飞行中任务表
    private var streamCache: [String: CachedStream] = [:]
    private var inFlightTasks: [String: Task<PlaybackSourceResult, Error>] = [:]
    private var huavodTokenCache: [String: HuavodTokenEntry] = [:]
    private var batchWarmTask: Task<Void, Never>?
    private var huavodTokenWarmTask: Task<Void, Never>?
    private var visibleDebounceTask: Task<Void, Never>?
    private let defaultTTL: TimeInterval = 900 // 默认 15 分钟有效期（避免长时暂停命中失效 CDN 链接）
    private let signedURLTTL: TimeInterval = 300 // 含动态签名参数的播放地址短 TTL（5 分钟）
    private let pennyTokenTTL: TimeInterval = 90 // 华视一次性 /link/penny- 直链短 TTL（90秒）
    private let huavodTokenTTL: TimeInterval = 150 // /Player/next 一次性 mt 令牌 TTL（150秒）

    public func setPlaybackActive(_ active: Bool) {
        isPlaybackActive = active
    }

    public static func isSignedEphemeralURL(_ url: URL) -> Bool {
        let lower = url.absoluteString.lowercased()
        if lower.contains("/link/penny-") { return true }
        guard let query = url.query?.lowercased(), !query.isEmpty else { return false }
        let markers = ["auth_key=", "token=", "sig=", "sign=", "expires=", "validto=", "hash=", "key=", "st=", "e=", "pkey=", "md5="]
        return markers.contains { query.contains($0) || query.contains("&\($0)") }
    }

    public func effectiveTTL(for result: PlaybackSourceResult, requestedTTL: TimeInterval?) -> TimeInterval {
        if let requestedTTL { return requestedTTL }
        let lower = result.url.absoluteString.lowercased()
        if lower.contains("/link/penny-") {
            return pennyTokenTTL
        }
        if Self.isSignedEphemeralURL(result.url) {
            return signedURLTTL
        }
        return defaultTTL
    }
    
    private init() {}
    
    /// 计算 URL 的所有等价别名键（例如华视的详情页 /voddetail/123.html 与第 1 集 /vodplay/123-1-1.html 等价）
    public static func canonicalKeys(for url: String) -> [String] {
        var keys = [url]
        guard !url.isEmpty else { return keys }
        if url.contains("huavod.com") {
            if let match = url.range(of: #"/voddetail/(\d+)"#, options: .regularExpression) {
                let vodId = String(url[match]).replacingOccurrences(of: "/voddetail/", with: "")
                let playUrl = "https://huavod.com/vodplay/\(vodId)-1-1.html"
                if !keys.contains(playUrl) { keys.append(playUrl) }
            } else if let match = url.range(of: #"/vodplay/(\d+)-1-1"#, options: .regularExpression) {
                let vodId = String(url[match]).replacingOccurrences(of: "/vodplay/", with: "").components(separatedBy: "-").first ?? ""
                if !vodId.isEmpty {
                    let detailUrl = "https://huavod.com/voddetail/\(vodId).html"
                    if !keys.contains(detailUrl) { keys.append(detailUrl) }
                }
            }
        } else if url.contains("huangguoai.com") {
            if url.range(of: #"/ep-\d+"#, options: .regularExpression) != nil {
                // Episode URLs are already canonical. Do not alias them to the series detail
                // page or episode 1, otherwise a warm cache can return the wrong stream.
                return keys
            }
            if let match = url.range(of: #"/(?:detail|video|play)/(\d+)"#, options: .regularExpression) {
                let raw = String(url[match])
                let id = raw.components(separatedBy: "/").filter({ !$0.isEmpty }).last ?? ""
                if !id.isEmpty {
                    let detailKey = "https://huangguoai.com/detail/\(id)/"
                    let videoKey = "https://huangguoai.com/video/\(id)/"
                    if !keys.contains(detailKey) { keys.append(detailKey) }
                    if !keys.contains(videoKey) { keys.append(videoKey) }
                }
            }
        }
        return keys
    }

    /// 检查指定播放页 URL 是否已在内存缓存中且未过期（支持别名查询）
    public func cachedResult(for playbackUrl: String) -> PlaybackSourceResult? {
        let keys = Self.canonicalKeys(for: playbackUrl)
        for key in keys {
            if let entry = streamCache[key] {
                if entry.isExpired {
                    streamCache.removeValue(forKey: key)
                } else {
                    return entry.result
                }
            }
        }
        return nil
    }
    
    /// 获取正在解析中的任务（防击穿，支持别名查询）
    public func inFlightTask(for playbackUrl: String) -> Task<PlaybackSourceResult, Error>? {
        let keys = Self.canonicalKeys(for: playbackUrl)
        for key in keys {
            if let task = inFlightTasks[key] {
                return task
            }
        }
        return nil
    }
    
    /// 获取或发起播放流解析（Single-Flight 防击穿机制，彻底根除任务自身死锁）
    public func resolve(video: VideoItem) async throws -> PlaybackSourceResult {
        let key = video.playbackUrl
        guard !key.isEmpty else {
            return try await VideoRepository.shared.executeStreamResolution(video: video)
        }
        
        // 1. 命中缓存直接秒开返回
        if let cached = cachedResult(for: key) {
            return cached
        }
        
        // 2. 命中正在进行的在途任务（例如后台预热任务），等待其完成返回（防击穿）
        if let inFlight = inFlightTask(for: key) {
            return try await inFlight.value
        }
        
        // 3. 创建全新单飞任务并注册到 inFlightTasks
        let keys = Self.canonicalKeys(for: key)
        let task = Task<PlaybackSourceResult, Error> {
            let result = try await VideoRepository.shared.executeStreamResolution(video: video)
            return result
        }
        for k in keys {
            inFlightTasks[k] = task
        }
        
        do {
            let resolved = try await task.value
            let entry = CachedStream(
                result: resolved,
                cachedAt: Date(),
                expiresAt: Date().addingTimeInterval(effectiveTTL(for: resolved, requestedTTL: nil))
            )
            for k in keys {
                self.streamCache[k] = entry
                self.inFlightTasks.removeValue(forKey: k)
            }
            return resolved
        } catch {
            for k in keys {
                self.inFlightTasks.removeValue(forKey: k)
            }
            throw error
        }
    }

    /// 清除旧缓存并以指定备用线路重新解析（用于 428/2004/TLS/TS/断线重连续播自愈）
    public func resolveFresh(video: VideoItem, alternateLineIndex: Int = 0) async throws -> PlaybackSourceResult {
        if !video.playbackUrl.isEmpty {
            if let old = cachedResult(for: video.playbackUrl) {
                HLSLoopbackRelayServer.shared.clearPrebuffer(for: old.url)
            }
            invalidateCache(for: video.playbackUrl)
        }
        let resolved = try await VideoRepository.shared.executeStreamResolution(
            video: video,
            alternateLineIndex: alternateLineIndex
        )
        HLSLoopbackRelayServer.shared.clearPrebuffer(for: resolved.url)
        if !video.playbackUrl.isEmpty, alternateLineIndex == 0 {
            cache(result: resolved, for: video.playbackUrl)
        }
        return resolved
    }

    /// 存储华视 `/Player/next` 预签发 `mt` 令牌与倒计时起点
    public func cacheHuavodToken(
        episode: String,
        token: String,
        adDurationMs: Int,
        directChannelURL: URL?,
        issuedAt: Date = Date()
    ) {
        guard !episode.isEmpty, !token.isEmpty else { return }
        huavodTokenCache[episode] = HuavodTokenEntry(
            episode: episode,
            token: token,
            adDurationMs: max(0, adDurationMs),
            directChannelURL: directChannelURL,
            issuedAt: issuedAt
        )
    }

    public func hasValidHuavodToken(episode: String) -> Bool {
        guard let entry = huavodTokenCache[episode] else { return false }
        if Date().timeIntervalSince(entry.issuedAt) > huavodTokenTTL {
            huavodTokenCache.removeValue(forKey: episode)
            return false
        }
        return true
    }

    /// 取出并消费一次性 `mt` 令牌，防止单次令牌被重复复用
    public func consumeHuavodToken(episode: String) -> HuavodTokenEntry? {
        guard let entry = huavodTokenCache.removeValue(forKey: episode) else { return nil }
        guard Date().timeIntervalSince(entry.issuedAt) <= huavodTokenTTL else { return nil }
        return entry
    }

    /// 并发 2、错峰 120ms 预签发华视前 N 集 `/Player/next` `mt` 令牌（仅获取令牌并计时，绝不并发触发 `/Player/resolveUrl` 或 BunnyCDN）
    public func prewarmHuavodTokens(videos: [VideoItem], limit: Int = 12) {
        let candidates: [(VideoItem, String)] = videos.prefix(limit).compactMap { video in
            guard let ep = VideoRepository.huavodEpisodeParam(from: video.playbackUrl),
                  !hasValidHuavodToken(episode: ep) else {
                return nil
            }
            return (video, ep)
        }
        guard !candidates.isEmpty else { return }
        huavodTokenWarmTask?.cancel()
        huavodTokenWarmTask = Task { @MainActor [weak self] in
            var nextIdx = 0
            await withTaskGroup(of: Void.self) { group in
                for _ in 0..<min(2, candidates.count) {
                    let idx = nextIdx
                    nextIdx += 1
                    let ep = candidates[idx].1
                    group.addTask {
                        if idx > 0 { try? await Task.sleep(for: .milliseconds(120)) }
                        guard !Task.isCancelled else { return }
                        await VideoRepository.shared.prefetchHuavodNextToken(episode: ep)
                    }
                }
                while await group.next() != nil {
                    guard !Task.isCancelled, self != nil else { break }
                    if nextIdx < candidates.count {
                        let idx = nextIdx
                        nextIdx += 1
                        let ep = candidates[idx].1
                        group.addTask {
                            try? await Task.sleep(for: .milliseconds(120))
                            guard !Task.isCancelled else { return }
                            await VideoRepository.shared.prefetchHuavodNextToken(episode: ep)
                        }
                    }
                }
            }
        }
    }

    private func prewarmItemNow(video: VideoItem, prebufferMedia: Bool) async {
        let key = video.playbackUrl
        guard !key.isEmpty else { return }
        if let cached = cachedResult(for: key) {
            if prebufferMedia, !isPlaybackActive, !HLSLoopbackRelayServer.shared.hasPrebufferedData(for: cached.url) {
                await HLSLoopbackRelayServer.shared.prebuffer(result: cached)
            }
            return
        }
        if let resolved = try? await resolve(video: video),
           prebufferMedia,
           !isPlaybackActive {
            await HLSLoopbackRelayServer.shared.prebuffer(result: resolved)
        }
    }

    /// 智能预热单部视频：后台异步解析播放流并可选预缓冲首段媒体字节
    public func prewarm(video: VideoItem, prebufferMedia: Bool = false) {
        let key = video.playbackUrl
        guard !key.isEmpty else { return }

        if let cached = cachedResult(for: key) {
            if prebufferMedia, !isPlaybackActive, !HLSLoopbackRelayServer.shared.hasPrebufferedData(for: cached.url) {
                Task(priority: .utility) {
                    await HLSLoopbackRelayServer.shared.prebuffer(result: cached)
                }
            }
            return
        }
        if let inFlight = inFlightTask(for: key) {
            if prebufferMedia {
                Task(priority: .utility) { [weak self] in
                    guard let self else { return }
                    if let resolved = try? await inFlight.value, !self.isPlaybackActive {
                        await HLSLoopbackRelayServer.shared.prebuffer(result: resolved)
                    }
                }
            }
            return
        }

        Task { [weak self] in
            guard let self else { return }
            await self.prewarmItemNow(video: video, prebufferMedia: prebufferMedia)
        }
    }

    /// 全源批量预热视频列表：常规 18 源有界并发=3 预解析前 6 部并 RAM 预缓冲前 3 部；
    /// 华视源仅错峰 350ms 预签发前 6 集 `mt` 令牌 + 仅预解/预缓冲排头第 1 部，彻底规避 BunnyCDN 428 限流。
    public func prewarmBatch(videos: [VideoItem], maxCount: Int = 6) {
        guard !videos.isEmpty else { return }
        batchWarmTask?.cancel()

        let isHuavodBatch = videos.first.map {
            $0.playbackUrl.contains("huavod.com") || $0.sourceName == "华视影院"
        } ?? false

        if isHuavodBatch {
            if let first = videos.first {
                prewarm(video: first, prebufferMedia: true)
            }
            prewarmHuavodTokens(videos: Array(videos.prefix(max(maxCount, 12))), limit: 12)
            return
        }

        let targets = Array(videos.prefix(maxCount))
        batchWarmTask = Task(priority: .utility) { @MainActor [weak self] in
            guard let manager = self else { return }
            var nextIndex = 0
            await withTaskGroup(of: Void.self) { group in
                let initialWorkers = min(3, targets.count)
                for _ in 0..<initialWorkers {
                    let idx = nextIndex
                    nextIndex += 1
                    let video = targets[idx]
                    let prebufferMedia = idx < 3
                    group.addTask {
                        await manager.prewarmItemNow(video: video, prebufferMedia: prebufferMedia)
                    }
                }
                while await group.next() != nil {
                    guard !Task.isCancelled else { break }
                    if nextIndex < targets.count {
                        let idx = nextIndex
                        nextIndex += 1
                        let video = targets[idx]
                        let prebufferMedia = idx < 3
                        group.addTask {
                            await manager.prewarmItemNow(video: video, prebufferMedia: prebufferMedia)
                        }
                    }
                }
            }
        }
    }

    /// 滚动可见视口预测性防抖预热（180ms 防抖）
    public func prewarmVisible(video: VideoItem, neighbors: [VideoItem] = []) {
        visibleDebounceTask?.cancel()
        let candidates = [video] + neighbors.prefix(5)
        visibleDebounceTask = Task(priority: .utility) { @MainActor [weak self] in
            try? await Task.sleep(for: .milliseconds(180))
            guard !Task.isCancelled, let self, !self.isPlaybackActive else { return }
            if video.playbackUrl.contains("huavod.com") || video.sourceName == "华视影院" {
                self.prewarmHuavodTokens(videos: candidates, limit: 6)
                return
            }
            await self.prewarmItemNow(video: video, prebufferMedia: true)
            for neighbor in neighbors.prefix(2) {
                guard !Task.isCancelled, !self.isPlaybackActive else { break }
                await self.prewarmItemNow(video: neighbor, prebufferMedia: false)
            }
        }
    }
    
    /// 预热下一集剧集
    public func prewarmNextEpisode(pageUrl: String, title: String, sourceName: String) {
        guard !pageUrl.isEmpty else { return }
        let stubVideo = VideoItem(
            id: pageUrl,
            title: title,
            subtitle: "",
            coverUrl: "",
            playbackUrl: pageUrl,
            duration: "",
            rating: "",
            tags: [],
            category: "",
            isTop10: false,
            rankNumber: nil,
            sourceName: sourceName
        )
        prewarm(video: stubVideo)
    }
    
    /// 针对多集剧集的滑动窗口向后预热（预热 currentIndex + 1 到 currentIndex + windowSize 集）
    public func prewarmSlidingWindow(
        video: VideoItem,
        episodes: [PlaybackEpisode],
        currentIndex: Int,
        windowSize: Int = 2
    ) {
        guard !episodes.isEmpty else { return }
        let nextEps = episodes.filter { $0.number > currentIndex && $0.number <= currentIndex + windowSize }
        for ep in nextEps {
            prewarmNextEpisode(
                pageUrl: ep.pageUrl,
                title: "\(video.title) \(ep.label)",
                sourceName: video.sourceName
            )
        }
    }

    /// 手动存入解析结果（支持自动多别名同步存入）
    public func cache(result: PlaybackSourceResult, for playbackUrl: String, ttl: TimeInterval? = nil) {
        let keys = Self.canonicalKeys(for: playbackUrl)
        let entry = CachedStream(
            result: result,
            cachedAt: Date(),
            expiresAt: Date().addingTimeInterval(effectiveTTL(for: result, requestedTTL: ttl))
        )
        for k in keys {
            streamCache[k] = entry
        }
    }

    /// 清除指定播放地址及其别名的缓存，避免失效令牌/链接导致重进无法播放
    public func invalidateCache(for playbackUrl: String) {
        let keys = Self.canonicalKeys(for: playbackUrl)
        for k in keys {
            streamCache.removeValue(forKey: k)
            inFlightTasks[k]?.cancel()
            inFlightTasks.removeValue(forKey: k)
        }
    }
    
    /// 清除所有缓存
    public func clearCache() {
        batchWarmTask?.cancel()
        batchWarmTask = nil
        huavodTokenWarmTask?.cancel()
        huavodTokenWarmTask = nil
        visibleDebounceTask?.cancel()
        visibleDebounceTask = nil
        huavodTokenCache.removeAll()
        streamCache.removeAll()
        inFlightTasks.values.forEach { $0.cancel() }
        inFlightTasks.removeAll()
    }
}
