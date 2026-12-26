import CFNetwork
import Foundation
import Security

public struct InstalledPluginInfo: Identifiable, Hashable, Sendable {
    public var id: String { key }
    public let key: String
    public let name: String
    public let version: String
    public let origin: String
    public let type: String
    public let category: String
    public let description: String
    public let enabled: Bool
    public let domains: [String]
    public let homepage: String
    public let sha256: String
    public let hasSearch: Bool
    public let hasFeed: Bool
    public let hasDetail: Bool
    public let hasVideos: Bool
    public let hasWebVideo: Bool
    public let hasChapter: Bool
    public let hasSubscriptionUpdates: Bool
    public let hasMetadataSearch: Bool
    public let hasRankings: Bool
    public let hasReverseSearch: Bool
    public let hasTextChapter: Bool
    public let hasOnlineGame: Bool
    public let hasGameResources: Bool
    public let hasAlbum: Bool
    public let metadataOnly: Bool
    public let reverseSearchOnly: Bool
    public let rankingsJson: String
    public let feedsJson: String
    public let subscriptionDimensionsJson: String
    public let settingsSchemaJson: String
    public let imageHeadersJson: String
    public let linkPatterns: [String]
    public let idPattern: String
    public let confirmationRuleJson: String?
}

public struct PluginUpdateCandidateInfo: Identifiable, Hashable, Sendable {
    public var id: String { "\(channel):\(key)" }
    public let key: String
    public let name: String
    public let currentVersion: String
    public let newVersion: String
    public let sha256: String
    public let downloadUrls: [String]
    public let channel: String
    public let withdrawn: Bool
    public let compatible: Bool
}

public struct ThirdPartyRepoEntry: Identifiable, Hashable, Sendable {
    public var id: String { url }
    public let key: String
    public let name: String
    public let version: String
    public let description: String
    public let sha256: String
    public let url: String
}

private final class BundlePluginAssetLoader: BundledAssetLoader, @unchecked Sendable {
    private let sourcesDir: URL

    init(sourcesDir: URL) {
        self.sourcesDir = sourcesDir
    }

    func loadAsset(name: String) -> Data? {
        let candidate = sourcesDir.appendingPathComponent(name)
        return try? Data(contentsOf: candidate)
    }
}

/// Thread-safe iOS / iPadOS host manager for the clean-room Rust `AuroraCoreEngine`.
@MainActor
public final class AuroraCoreManager: ObservableObject {
    public static let shared = AuroraCoreManager()

    nonisolated private static let keychainService = "com.aurorashelf.aurora_core"
    nonisolated private static let keychainAccount = "device_key_v1"
    nonisolated private static let browseQueue = DispatchQueue(
        label: "com.aurorashelf.aurora-core.browse",
        qos: .userInitiated,
        attributes: .concurrent
    )

    @Published public private(set) var isReady: Bool = false
    @Published public private(set) var plugins: [InstalledPluginInfo] = []
    @Published public private(set) var adultConfirmed: Bool = false
    @Published public private(set) var aggregateExcluded: Set<String> = []
    @Published public private(set) var updateCount: Int = 0

    nonisolated(unsafe) private var engineRef: AuroraCoreEngine?
    private var pendingMirrorsJson: String?
    private var didStart = false

    private init() {}

    public func start() {
        guard !didStart else { return }
        didStart = true
        let appVersion = (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "2.20.0"
        let pluginsRoot = Bundle.main.url(forResource: "plugins", withExtension: nil)
        let queuedMirrors = pendingMirrorsJson
        pendingMirrorsJson = nil

        Task.detached(priority: .userInitiated) {
            do {
                let deviceKey = Self.loadOrCreateDeviceKey()
                let appSupport = try FileManager.default.url(
                    for: .applicationSupportDirectory,
                    in: .userDomainMask,
                    appropriateFor: nil,
                    create: true
                )
                let dataDir = appSupport.appendingPathComponent("aurora_core", isDirectory: true)
                try FileManager.default.createDirectory(at: dataDir, withIntermediateDirectories: true)

                let engine = try AuroraCoreEngine.open(
                    dataDir: dataDir.path,
                    deviceKey: deviceKey,
                    appVersion: appVersion
                )
                Self.syncSystemProxy(engine)

                if let mirrors = queuedMirrors {
                    try? engine.applyRemoteMirrors(mirrorsJson: mirrors)
                }

                if let root = pluginsRoot {
                    for channel in ["sources", "metadata", "reverse-search"] {
                        let chDir = root.appendingPathComponent(channel, isDirectory: true)
                        let indexURL = chDir.appendingPathComponent("index.json")
                        if let indexData = try? Data(contentsOf: indexURL),
                           let indexJson = String(data: indexData, encoding: .utf8) {
                            let loader = BundlePluginAssetLoader(sourcesDir: chDir)
                            _ = try? engine.loadBundledChannel(channel: channel, indexJson: indexJson, loader: loader)
                        }
                    }

                    let dictURL = root
                        .appendingPathComponent("tag-translations", isDirectory: true)
                        .appendingPathComponent("zh-Hans-core.json")
                    if let dictData = try? Data(contentsOf: dictURL),
                       let dictJson = String(data: dictData, encoding: .utf8) {
                        _ = try? engine.loadTagDictionary(jsonText: dictJson)
                    }
                }

                let adult = engine.isAdultConfirmed()
                let excluded = Set(engine.getAggregateExcluded())
                let parsedPlugins = Self.parseInstalledPlugins(from: (try? engine.listPlugins()) ?? "[]")

                await MainActor.run {
                    self.engineRef = engine
                    if let lateMirrors = self.pendingMirrorsJson {
                        try? engine.applyRemoteMirrors(mirrorsJson: lateMirrors)
                        self.pendingMirrorsJson = nil
                    }
                    self.adultConfirmed = adult
                    self.aggregateExcluded = excluded
                    self.plugins = parsedPlugins
                    PluginSourceBridge.updateSnapshot(parsedPlugins)
                    self.isReady = true
                }
            } catch {
                print("[AuroraCoreManager] init failed: \(error)")
            }
        }
    }

    public func engineOrNil() -> AuroraCoreEngine? {
        engineRef
    }

    public func applyRemoteMirrors(_ mirrorsJson: String) {
        if let engine = engineRef {
            Task.detached(priority: .utility) {
                try? engine.applyRemoteMirrors(mirrorsJson: mirrorsJson)
            }
        } else {
            pendingMirrorsJson = mirrorsJson
        }
    }

    public func refreshPlugins() {
        guard let engine = engineRef else { return }
        Task.detached(priority: .userInitiated) {
            let list = Self.parseInstalledPlugins(from: (try? engine.listPlugins()) ?? "[]")
            await MainActor.run {
                self.plugins = list
                PluginSourceBridge.updateSnapshot(list)
            }
        }
    }

    public func setPluginEnabled(key: String, enabled: Bool) {
        guard let engine = engineRef else { return }
        Task.detached(priority: .userInitiated) {
            try? engine.setPluginEnabled(key: key, enabled: enabled)
            let list = Self.parseInstalledPlugins(from: (try? engine.listPlugins()) ?? "[]")
            await MainActor.run {
                self.plugins = list
                PluginSourceBridge.updateSnapshot(list)
            }
        }
    }

    public func getPluginSettings(key: String) -> String {
        guard let engine = engineRef else { return "{}" }
        let rawKey = key.hasPrefix("plugin:") ? String(key.dropFirst("plugin:".count)) : key
        return (try? engine.getPluginSettings(key: rawKey)) ?? "{}"
    }

    public func savePluginSettings(key: String, settingsJson: String) -> Result<Void, Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        let rawKey = key.hasPrefix("plugin:") ? String(key.dropFirst("plugin:".count)) : key
        do {
            try engine.savePluginSettings(key: rawKey, settingsJson: settingsJson)
            return .success(())
        } catch {
            return .failure(error)
        }
    }

    public func importSiteCookies(key: String, siteUrl: String, cookieHeader: String) -> Result<Void, Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        let rawKey = key.hasPrefix("plugin:") ? String(key.dropFirst("plugin:".count)) : key
        do {
            try engine.importSiteCookies(key: rawKey, siteUrl: siteUrl, cookieHeader: cookieHeader)
            return .success(())
        } catch {
            return .failure(error)
        }
    }

    public func clearSiteCookies(key: String) -> Result<Void, Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        let rawKey = key.hasPrefix("plugin:") ? String(key.dropFirst("plugin:".count)) : key
        do {
            try engine.clearSiteCookies(key: rawKey)
            return .success(())
        } catch {
            return .failure(error)
        }
    }

    public func setAdultConfirmed(_ confirmed: Bool) {
        guard let engine = engineRef else { return }
        do {
            try engine.setAdultConfirmed(confirmed: confirmed)
            adultConfirmed = confirmed
        } catch {
            print("[AuroraCoreManager] setAdultConfirmed failed: \(error)")
        }
    }

    public func ageConfirmationCheckScript() -> String? {
        guard let engine = engineRef,
              let data = engine.ageConfirmationScripts().data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let script = obj["checkAndSubmit"] as? String,
              !script.isEmpty else {
            return nil
        }
        return script
    }

    nonisolated public static func detectSystemProxyUrl() -> String? {
        guard let cfSettings = CFNetworkCopySystemProxySettings()?.takeRetainedValue() as? [String: Any] else {
            return nil
        }
        let formatHost: (String) -> String = { raw in
            (raw.contains(":") && !raw.hasPrefix("[")) ? "[\(raw)]" : raw
        }
        if (cfSettings["HTTPSEnable"] as? NSNumber)?.boolValue == true,
           let host = (cfSettings["HTTPSProxy"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
           !host.isEmpty,
           let port = (cfSettings["HTTPSPort"] as? NSNumber)?.intValue,
           (1...65535).contains(port) {
            return "http://\(formatHost(host)):\(port)"
        }
        if (cfSettings[kCFNetworkProxiesHTTPEnable as String] as? NSNumber)?.boolValue == true,
           let host = (cfSettings[kCFNetworkProxiesHTTPProxy as String] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
           !host.isEmpty,
           let port = (cfSettings[kCFNetworkProxiesHTTPPort as String] as? NSNumber)?.intValue,
           (1...65535).contains(port) {
            return "http://\(formatHost(host)):\(port)"
        }
        return nil
    }

    nonisolated private static func syncSystemProxy(_ engine: AuroraCoreEngine) {
        try? engine.setRuntimeProxy(proxyUrl: detectSystemProxyUrl())
    }

    public func getManualProxy() -> String {
        guard let engine = engineRef else { return "" }
        return engine.getNetworkProxy()
    }

    public func setManualProxy(_ proxyUrl: String?) -> Result<Void, Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        let clean = proxyUrl?.trimmingCharacters(in: .whitespacesAndNewlines)
        let target = (clean?.isEmpty == true) ? nil : clean
        return Result { try engine.setNetworkProxy(proxyUrl: target) }
    }

    public func checkOfficialUpdates() async -> Result<([PluginUpdateCandidateInfo], Bool), Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        do {
            let raw = try await Task.detached(priority: .userInitiated) {
                Self.syncSystemProxy(engine)
                return try engine.checkPluginUpdates()
            }.value
            guard let data = raw.data(using: .utf8),
                  let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
                return .success(([], true))
            }
            let incomplete = (obj["incomplete"] as? Bool) ?? true
            let arr = (obj["candidates"] as? [[String: Any]]) ?? []
            let candidates = arr.map { item in
                PluginUpdateCandidateInfo(
                    key: (item["key"] as? String) ?? "",
                    name: (item["name"] as? String) ?? "",
                    currentVersion: (item["currentVersion"] as? String) ?? "",
                    newVersion: (item["newVersion"] as? String) ?? "",
                    sha256: (item["sha256"] as? String) ?? "",
                    downloadUrls: (item["downloadUrls"] as? [String]) ?? [],
                    channel: (item["channel"] as? String) ?? "",
                    withdrawn: (item["withdrawn"] as? Bool) ?? false,
                    compatible: (item["compatible"] as? Bool) ?? false
                )
            }
            updateCount = candidates.filter { $0.compatible && !$0.withdrawn }.count
            return .success((candidates, incomplete))
        } catch {
            return .failure(error)
        }
    }

    public func fetchThirdPartyRepo(repoUrl: String) async -> Result<[ThirdPartyRepoEntry], Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        do {
            let raw = try await Task.detached(priority: .userInitiated) {
                Self.syncSystemProxy(engine)
                return try engine.fetchThirdPartyRepository(repoUrl: repoUrl)
            }.value
            guard let data = raw.data(using: .utf8),
                  let arr = try JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
                return .success([])
            }
            let entries = arr.compactMap { item -> ThirdPartyRepoEntry? in
                guard let url = item["url"] as? String, !url.isEmpty else { return nil }
                return ThirdPartyRepoEntry(
                    key: (item["key"] as? String) ?? "",
                    name: (item["name"] as? String) ?? "",
                    version: (item["version"] as? String) ?? "",
                    description: (item["description"] as? String) ?? "",
                    sha256: (item["sha256"] as? String) ?? "",
                    url: url
                )
            }
            return .success(entries)
        } catch {
            return .failure(error)
        }
    }

    public func previewAndInstall(
        urls: [String],
        expectedSha256: String?,
        repositoryUrl: String?,
        origin: String
    ) async -> Result<String, Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        do {
            let (label, list) = try await Task.detached(priority: .userInitiated) {
                Self.syncSystemProxy(engine)
                let previewRaw = try engine.previewPluginUrl(
                    urls: urls,
                    expectedSha256: expectedSha256,
                    repositoryUrl: repositoryUrl,
                    origin: origin
                )
                guard let data = previewRaw.data(using: .utf8),
                      let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
                    throw NSError(domain: "AuroraCore", code: -2, userInfo: [NSLocalizedDescriptionKey: "Invalid preview"])
                }
                guard (obj["compatible"] as? Bool) == true,
                      let token = obj["previewToken"] as? String else {
                    throw NSError(domain: "AuroraCore", code: -3, userInfo: [NSLocalizedDescriptionKey: "Incompatible plugin version"])
                }
                try engine.installPreviewedPlugin(previewToken: token)
                let label = "\((obj["name"] as? String) ?? "") v\((obj["version"] as? String) ?? "")"
                let refreshed = Self.parseInstalledPlugins(from: (try? engine.listPlugins()) ?? "[]")
                return (label, refreshed)
            }.value
            plugins = list
            return .success(label)
        } catch {
            return .failure(error)
        }
    }

    public func uninstallPlugin(key: String, markWithdrawn: Bool) async -> Result<Void, Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        do {
            let list = try await Task.detached(priority: .userInitiated) {
                try engine.uninstallPlugin(key: key, markWithdrawn: markWithdrawn)
                return Self.parseInstalledPlugins(from: (try? engine.listPlugins()) ?? "[]")
            }.value
            plugins = list
            return .success(())
        } catch {
            return .failure(error)
        }
    }

    public func browsePluginRaw(key: String, method: String, argsJson: String) async throws -> String {
        guard let engine = engineRef else {
            throw NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"])
        }
        let rawKey = key.hasPrefix("plugin:") ? String(key.dropFirst("plugin:".count)) : key
        return try await withCheckedThrowingContinuation { continuation in
            Self.browseQueue.async {
                do {
                    Self.syncSystemProxy(engine)
                    let result = try engine.browsePlugin(key: rawKey, method: method, argsJson: argsJson)
                    continuation.resume(returning: result)
                } catch {
                    continuation.resume(throwing: error)
                }
            }
        }
    }

    public func browsePlugin(key: String, method: String, argsJson: String) async throws -> [String: Any] {
        let raw = try await browsePluginRaw(key: key, method: method, argsJson: argsJson)
        guard let data = raw.data(using: .utf8),
              let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return [:]
        }
        return obj
    }

    public func matchWorkReferences(
        catalogJson: String,
        query: String,
        domain: String,
        linksOnly: Bool
    ) -> [FfiWorkReference] {
        guard let engine = engineRef, !query.isEmpty else { return [] }
        return engine.matchWorkReferences(
            catalogJson: catalogJson,
            query: query,
            domain: domain,
            linksOnly: linksOnly
        )
    }

    public func suggestTags(query: String, limit: UInt32 = 10) -> [FfiTagSuggestion] {
        guard let engine = engineRef, !query.isEmpty else { return [] }
        return engine.suggestTags(query: query, limit: limit)
    }

    public func getBlockRulesJson() -> String {
        guard let engine = engineRef else { return "{}" }
        return (try? engine.getBlockRules()) ?? "{}"
    }

    public func saveBlockRulesJson(_ json: String) -> Result<Void, Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        do {
            try engine.saveBlockRules(configJson: json)
            return .success(())
        } catch {
            return .failure(error)
        }
    }

    public func blockedIds(for worksJson: String) -> Set<String> {
        guard let engine = engineRef,
              let raw = try? engine.filterWorksJson(worksJson: worksJson),
              let data = raw.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let ids = obj["blockedIds"] as? [String] else {
            return []
        }
        return Set(ids)
    }

    public func setAggregateExcluded(_ keys: Set<String>) {
        guard let engine = engineRef else { return }
        try? engine.setAggregateExcluded(keys: keys.sorted())
        aggregateExcluded = keys
    }

    public func recordSearchHistory(bucket: String, keyword: String) {
        guard let engine = engineRef else { return }
        Task.detached(priority: .utility) {
            try? engine.recordSearchHistory(bucket: bucket, keyword: keyword)
        }
    }

    public func getSearchHistory(bucket: String, limit: UInt32 = 15) -> [String] {
        guard let engine = engineRef else { return [] }
        return (try? engine.getSearchHistory(bucket: bucket, limit: limit)) ?? []
    }

    public func clearSearchHistory(bucket: String) {
        guard let engine = engineRef else { return }
        Task.detached(priority: .utility) {
            try? engine.clearSearchHistory(bucket: bucket)
        }
    }

    // MARK: - Phase 2–4: Subscriptions, Library Tracks & Notifications

    public func upsertSubscription(source: String, dimension: String, target: String, label: String, notify: Bool) -> Result<String, Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        return Result { try engine.upsertSubscription(source: source, dimension: dimension, target: target, label: label, notify: notify) }
    }

    public func listSubscriptions() -> [[String: Any]] {
        guard let engine = engineRef,
              let raw = try? engine.listSubscriptionsJson(),
              let data = raw.data(using: .utf8),
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else { return [] }
        return arr
    }

    public func setSubscriptionFlags(identity: String, enabled: Bool, notify: Bool) {
        guard let engine = engineRef else { return }
        try? engine.setSubscriptionFlags(identity: identity, enabled: enabled, notify: notify)
    }

    public func deleteSubscription(identity: String) {
        guard let engine = engineRef else { return }
        try? engine.deleteSubscription(identity: identity)
    }

    public func runDueSubscriptions(forceAll: Bool = true, intervalMinutes: UInt32 = 60, workerId: String = "ios-ui") async -> Result<[String: Any], Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        do {
            let raw = try await Task.detached(priority: .utility) {
                Self.syncSystemProxy(engine)
                return try engine.runDueSubscriptionsJson(forceAll: forceAll, intervalMinutes: intervalMinutes, workerId: workerId)
            }.value
            let obj = (raw.data(using: .utf8).flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }) ?? [:]
            return .success(obj)
        } catch {
            return .failure(error)
        }
    }

    public func listSubscriptionEvents(unreadOnly: Bool = false, limit: UInt32 = 60) -> [[String: Any]] {
        guard let engine = engineRef,
              let raw = try? engine.listSubscriptionEventsJson(unreadOnly: unreadOnly, limit: limit, beforeMs: 0),
              let data = raw.data(using: .utf8),
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else { return [] }
        return arr
    }

    public func unreadSubscriptionCount() -> Int {
        guard let engine = engineRef else { return 0 }
        return Int(engine.unreadSubscriptionCount())
    }

    public func markSubscriptionEventRead(_ key: String) {
        guard let engine = engineRef else { return }
        try? engine.markSubscriptionEventRead(eventKey: key)
    }

    public func markAllSubscriptionEventsRead() {
        guard let engine = engineRef else { return }
        try? engine.markAllSubscriptionEventsRead()
    }

    public func popUndeliveredNotifications(limit: UInt32 = 10) async -> [[String: Any]] {
        guard let engine = engineRef else { return [] }
        let raw = await Task.detached(priority: .utility) {
            (try? engine.popUndeliveredNotificationsJson(limit: limit)) ?? "[]"
        }.value
        guard let data = raw.data(using: .utf8),
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else { return [] }
        return arr
    }

    public func upsertLibraryTrack(sourceKey: String, workId: String, title: String, coverUrl: String, mediaKind: String, knownChapterCount: Int64, latestChapterId: String, latestChapterTitle: String, autoCache: Bool) {
        guard let engine = engineRef else { return }
        _ = try? engine.upsertLibraryTrack(
            sourceKey: sourceKey, workId: workId, title: title, coverUrl: coverUrl, mediaKind: mediaKind,
            knownChapterCount: knownChapterCount, latestChapterId: latestChapterId,
            latestChapterTitle: latestChapterTitle, autoCache: autoCache
        )
    }

    public func listLibraryTracks() -> [[String: Any]] {
        guard let engine = engineRef,
              let raw = try? engine.listLibraryTracksJson(),
              let data = raw.data(using: .utf8),
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else { return [] }
        return arr
    }

    public func markLibraryTrackRead(_ key: String) {
        guard let engine = engineRef else { return }
        try? engine.markLibraryTrackRead(trackKey: key)
    }

    public func setLibraryTrackAutoCache(_ key: String, autoCache: Bool) {
        guard let engine = engineRef else { return }
        try? engine.setLibraryTrackAutoCache(trackKey: key, autoCache: autoCache)
    }

    public func removeLibraryTrack(_ key: String) {
        guard let engine = engineRef else { return }
        try? engine.removeLibraryTrack(trackKey: key)
    }

    // MARK: - Phase 2: Reverse Image Search

    public func runReverseSearchAll(imageBase64: String, mimeType: String = "image/jpeg") async -> Result<[[String: Any]], Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        do {
            let raw = try await Task.detached(priority: .userInitiated) {
                Self.syncSystemProxy(engine)
                return try engine.runReverseSearchAllJson(imageBase64: imageBase64, mimeType: mimeType)
            }.value
            guard let data = raw.data(using: .utf8),
                  let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
                return .success([])
            }
            return .success(arr)
        } catch {
            return .failure(error)
        }
    }

    // MARK: - Phase 3 & 4: HLS / Lyrics / Novels / Tavern / Downloads / CBZ / `.ngbak`

    public func parseHlsMediaPlaylistJson(baseUrl: String, m3u8Text: String) -> String {
        guard let engine = engineRef else { return "{}" }
        return (try? engine.parseHlsMediaPlaylistJson(baseUrl: baseUrl, m3u8Text: m3u8Text)) ?? "{}"
    }

    public func parseTimedLyrics(rawText: String) -> [[String: Any]] {
        guard let engine = engineRef else { return [] }
        let raw = engine.parseTimedLyricsJson(rawText: rawText)
        guard let data = raw.data(using: .utf8),
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else { return [] }
        return arr
    }

    public func addNovelBookmark(workKey: String, chapterId: String, chapterTitle: String, charOffset: Int64, snippet: String, note: String) {
        guard let engine = engineRef else { return }
        _ = try? engine.addNovelBookmark(workKey: workKey, chapterId: chapterId, chapterTitle: chapterTitle, charOffset: charOffset, snippet: snippet, note: note)
    }

    public func importTavernCardBytes(cardIdHint: String, rawBytes: Data) -> Result<[String: Any], Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        do {
            let raw = try engine.importTavernCardBytes(cardIdHint: cardIdHint, rawBytes: rawBytes)
            let obj = (raw.data(using: .utf8).flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }) ?? [:]
            return .success(obj)
        } catch {
            return .failure(error)
        }
    }

    public func listTavernCards() -> [[String: Any]] {
        guard let engine = engineRef,
              let raw = try? engine.listTavernCardsJson(),
              let data = raw.data(using: .utf8),
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else { return [] }
        return arr
    }

    public func saveTavernSession(sessionId: String, cardId: String, title: String, userName: String, messagesJson: String) {
        guard let engine = engineRef else { return }
        try? engine.saveTavernSession(sessionId: sessionId, cardId: cardId, title: title, userName: userName, messagesJson: messagesJson)
    }

    public func buildTavernPromptJson(cardJson: String, historyJson: String, userName: String, maxContextChars: UInt32 = 16000) -> Result<String, Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        return Result { try engine.buildTavernPromptJson(cardJson: cardJson, historyJson: historyJson, userName: userName, maxContextChars: maxContextChars) }
    }

    public func getDownloadConcurrency() -> (Int, Int, Int) {
        guard let engine = engineRef,
              let data = engine.getDownloadConcurrencyJson().data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return (3, 2, 4)
        }
        return (
            (obj["maxActiveSites"] as? Int) ?? 3,
            (obj["maxTasksPerSite"] as? Int) ?? 2,
            (obj["maxPagesPerComic"] as? Int) ?? 4
        )
    }

    public func setDownloadConcurrency(sites: Int, tasksPerSite: Int, pagesPerComic: Int) {
        guard let engine = engineRef else { return }
        try? engine.setDownloadConcurrency(maxActiveSites: UInt32(max(1, min(8, sites))), maxTasksPerSite: UInt32(max(1, min(8, tasksPerSite))), maxPagesPerComic: UInt32(max(1, min(8, pagesPerComic))))
    }

    public func exportCbz(pagePaths: [String], comicInfoXml: String, outputPath: String) -> Result<UInt64, Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        return Result { try engine.exportCbzFromFiles(pagePaths: pagePaths, comicInfoXml: comicInfoXml, outputPath: outputPath) }
    }

    public func exportNgbakBytes(passphrase: String, includeCookies: Bool, hostPayloadJson: String = "{}") -> Result<Data, Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        return Result { try engine.exportNgbakBytes(passphrase: passphrase, includeCookies: includeCookies, hostPayloadJson: hostPayloadJson) }
    }

    public func importNgbakBytes(blob: Data, passphrase: String, merge: Bool) -> Result<[String: Any], Error> {
        guard let engine = engineRef else {
            return .failure(NSError(domain: "AuroraCore", code: -1, userInfo: [NSLocalizedDescriptionKey: "Core not ready"]))
        }
        do {
            let raw = try engine.importNgbakBytes(blob: blob, passphrase: passphrase, merge: merge)
            let obj = (raw.data(using: .utf8).flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }) ?? [:]
            return .success(obj)
        } catch {
            return .failure(error)
        }
    }

    public func uploadCloudBackup(bearerToken: String, blob: Data) async throws -> [String: Any] {
        var req = URLRequest(url: URL(string: "https://bananarey.us/api/backup/cloud")!)
        req.httpMethod = "PUT"
        req.setValue("Bearer \(bearerToken)", forHTTPHeaderField: "Authorization")
        req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        req.httpBody = blob
        let (data, resp) = try await URLSession.shared.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            throw NSError(domain: "CloudBackup", code: code, userInfo: [NSLocalizedDescriptionKey: "HTTP \(code)"])
        }
        return (try? JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:]
    }

    public func downloadCloudBackup(bearerToken: String) async throws -> Data {
        var req = URLRequest(url: URL(string: "https://bananarey.us/api/backup/cloud")!)
        req.httpMethod = "GET"
        req.setValue("Bearer \(bearerToken)", forHTTPHeaderField: "Authorization")
        let (data, resp) = try await URLSession.shared.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            throw NSError(domain: "CloudBackup", code: code, userInfo: [NSLocalizedDescriptionKey: "HTTP \(code)"])
        }
        return data
    }

    public func deleteCloudBackup(bearerToken: String) async throws {
        var req = URLRequest(url: URL(string: "https://bananarey.us/api/backup/cloud")!)
        req.httpMethod = "DELETE"
        req.setValue("Bearer \(bearerToken)", forHTTPHeaderField: "Authorization")
        let (_, resp) = try await URLSession.shared.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            throw NSError(domain: "CloudBackup", code: code, userInfo: [NSLocalizedDescriptionKey: "HTTP \(code)"])
        }
    }

    public func callOpenAiCompatibleChat(endpointURL: String, apiKey: String, model: String, messagesJson: String) async throws -> String {
        guard endpointURL.lowercased().hasPrefix("https://"), let url = URL(string: endpointURL) else {
            throw NSError(domain: "Tavern", code: -1, userInfo: [NSLocalizedDescriptionKey: "HTTPS URL required"])
        }
        let msgs = (messagesJson.data(using: .utf8).flatMap { try? JSONSerialization.jsonObject(with: $0) }) ?? []
        let payload: [String: Any] = [
            "model": model.isEmpty ? "gpt-4o-mini" : model,
            "messages": msgs,
            "stream": false,
        ]
        var req = URLRequest(url: url, timeoutInterval: 45)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if !apiKey.isEmpty { req.setValue("Bearer \(apiKey)", forHTTPHeaderField: "Authorization") }
        req.httpBody = try JSONSerialization.data(withJSONObject: payload)
        let (data, resp) = try await URLSession.shared.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            throw NSError(domain: "Tavern", code: code, userInfo: [NSLocalizedDescriptionKey: "HTTP \(code)"])
        }
        guard let json = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              let choices = json["choices"] as? [[String: Any]],
              let message = choices.first?["message"] as? [String: Any],
              let content = message["content"] as? String, !content.isEmpty else {
            throw NSError(domain: "Tavern", code: -2, userInfo: [NSLocalizedDescriptionKey: "Empty response"])
        }
        return content
    }

    nonisolated private static func parseInstalledPlugins(from rawJson: String) -> [InstalledPluginInfo] {
        guard let data = rawJson.data(using: .utf8),
              let rows = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
            return []
        }
        return rows.map { row in
            let manifestStr = (row["manifestJson"] as? String) ?? "{}"
            let manifest = (manifestStr.data(using: .utf8)
                .flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }) ?? [:]
            let caps = (manifest["capabilities"] as? [String: Any]) ?? [:]
            let domains = (manifest["domains"] as? [String]) ?? []
            let links = (manifest["linkPatterns"] as? [String]) ?? []
            let network = manifest["network"] as? [String: Any]
            var confirmationJson: String?
            if let conf = network?["confirmation"] as? [String: Any],
               let confData = try? JSONSerialization.data(withJSONObject: conf) {
                confirmationJson = String(data: confData, encoding: .utf8)
            }
            let key = (row["key"] as? String) ?? ""
            let overrideCat = (row["categoryOverride"] as? String) ?? ""
            var rankingsJson = "[]"
            if let ranks = manifest["rankings"] as? [[String: Any]],
               let rData = try? JSONSerialization.data(withJSONObject: ranks) {
                rankingsJson = String(data: rData, encoding: .utf8) ?? "[]"
            }
            var feedsJson = "[]"
            if let feeds = manifest["feeds"] as? [[String: Any]],
               let fData = try? JSONSerialization.data(withJSONObject: feeds) {
                feedsJson = String(data: fData, encoding: .utf8) ?? "[]"
            }
            var subDimsJson = "[]"
            if let dims = (manifest["updateSubscriptions"] as? [String: Any])?["dimensions"] as? [[String: Any]],
               let dData = try? JSONSerialization.data(withJSONObject: dims) {
                subDimsJson = String(data: dData, encoding: .utf8) ?? "[]"
            }
            var settingsSchemaJson = "[]"
            if let schema = manifest["settings"] as? [[String: Any]],
               let sData = try? JSONSerialization.data(withJSONObject: schema) {
                settingsSchemaJson = String(data: sData, encoding: .utf8) ?? "[]"
            }
            var imageHeadersJson = "{}"
            if let hdrs = manifest["imageHeaders"] as? [String: Any],
               let hData = try? JSONSerialization.data(withJSONObject: hdrs) {
                imageHeadersJson = String(data: hData, encoding: .utf8) ?? "{}"
            }
            return InstalledPluginInfo(
                key: key,
                name: (manifest["name"] as? String) ?? key,
                version: (row["version"] as? String) ?? "",
                origin: (row["origin"] as? String) ?? "",
                type: (manifest["type"] as? String) ?? "comic",
                category: overrideCat.isEmpty ? ((manifest["category"] as? String) ?? "other") : overrideCat,
                description: (manifest["description"] as? String) ?? "",
                enabled: (row["enabled"] as? Bool) ?? true,
                domains: domains.filter { !$0.isEmpty },
                homepage: (manifest["homepage"] as? String) ?? "",
                sha256: (row["sha256"] as? String) ?? "",
                hasSearch: (caps["search"] as? Bool) ?? false,
                hasFeed: (caps["feed"] as? Bool) ?? false,
                hasDetail: (caps["detail"] as? Bool) ?? false,
                hasVideos: (caps["videos"] as? Bool) ?? false,
                hasWebVideo: (caps["webVideo"] as? Bool) ?? false,
                hasChapter: (caps["chapter"] as? Bool) ?? false,
                hasSubscriptionUpdates: (caps["subscriptionUpdates"] as? Bool) ?? false,
                hasMetadataSearch: (caps["metadataSearch"] as? Bool) ?? false,
                hasRankings: (caps["rankings"] as? Bool) ?? false,
                hasReverseSearch: (caps["reverseSearch"] as? Bool) ?? false,
                hasTextChapter: (caps["textChapter"] as? Bool) ?? false,
                hasOnlineGame: (caps["onlineGame"] as? Bool) ?? false,
                hasGameResources: (caps["gameResources"] as? Bool) ?? false,
                hasAlbum: (caps["album"] as? Bool) ?? false,
                metadataOnly: (manifest["metadataOnly"] as? Bool) ?? false,
                reverseSearchOnly: (manifest["reverseSearchOnly"] as? Bool) ?? false,
                rankingsJson: rankingsJson,
                feedsJson: feedsJson,
                subscriptionDimensionsJson: subDimsJson,
                settingsSchemaJson: settingsSchemaJson,
                imageHeadersJson: imageHeadersJson,
                linkPatterns: links.filter { !$0.isEmpty },
                idPattern: (manifest["idPattern"] as? String) ?? "",
                confirmationRuleJson: confirmationJson
            )
        }
    }

    nonisolated private static func loadOrCreateDeviceKey() -> Data {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: keychainAccount,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var item: CFTypeRef?
        if SecItemCopyMatching(query as CFDictionary, &item) == errSecSuccess,
           let data = item as? Data,
           data.count == 32 {
            return data
        }

        var bytes = [UInt8](repeating: 0, count: 32)
        _ = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        let fresh = Data(bytes)

        let deleteQuery: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: keychainAccount,
        ]
        SecItemDelete(deleteQuery as CFDictionary)

        let addQuery: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: keychainAccount,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
            kSecValueData as String: fresh,
        ]
        SecItemAdd(addQuery as CFDictionary, nil)
        return fresh
    }
}
