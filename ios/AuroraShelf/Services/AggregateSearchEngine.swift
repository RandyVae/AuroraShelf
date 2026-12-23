import Foundation

public struct SiteSearchSectionState: Identifiable, Sendable {
    public var id: String { sourceKey }
    public let sourceKey: String
    public let sourceName: String
    public let domain: UnifiedSourceDomain
    public let isJsPlugin: Bool
    public let baseUrl: String
    public var items: [VideoItem]
    public var page: Int
    public var hasNext: Bool
    public var isLoading: Bool
    public var error: String?
    public var needsConfirmation: Bool
    public var blockedCount: Int
    public let declaredDomains: [String]
    public let confirmationRuleJson: String?

    public init(
        sourceKey: String,
        sourceName: String,
        domain: UnifiedSourceDomain,
        isJsPlugin: Bool,
        baseUrl: String,
        items: [VideoItem] = [],
        page: Int = 0,
        hasNext: Bool = false,
        isLoading: Bool = false,
        error: String? = nil,
        needsConfirmation: Bool = false,
        blockedCount: Int = 0,
        declaredDomains: [String] = [],
        confirmationRuleJson: String? = nil
    ) {
        self.sourceKey = sourceKey
        self.sourceName = sourceName
        self.domain = domain
        self.isJsPlugin = isJsPlugin
        self.baseUrl = baseUrl
        self.items = items
        self.page = page
        self.hasNext = hasNext
        self.isLoading = isLoading
        self.error = error
        self.needsConfirmation = needsConfirmation
        self.blockedCount = blockedCount
        self.declaredDomains = declaredDomains
        self.confirmationRuleJson = confirmationRuleJson
    }
}

public struct AggregateSearchPageResult: Sendable {
    public let items: [VideoItem]
    public let hasNext: Bool
    public let needsConfirmation: Bool

    public init(items: [VideoItem], hasNext: Bool, needsConfirmation: Bool = false) {
        self.items = items
        self.hasNext = hasNext
        self.needsConfirmation = needsConfirmation
    }
}

private actor SearchConcurrencyLimiter {
    private let limit: Int
    private var running: Int = 0
    private var waiters: [CheckedContinuation<Void, Never>] = []

    init(limit: Int) {
        self.limit = max(1, limit)
    }

    func acquire() async {
        if running < limit {
            running += 1
            return
        }
        await withCheckedContinuation { cont in
            waiters.append(cont)
        }
    }

    func release() {
        if let next = waiters.first {
            waiters.removeFirst()
            next.resume()
        } else {
            running = max(0, running - 1)
        }
    }
}

/// Aggregate Search 2.0 (iOS / iPadOS):
/// - Bounded concurrency (`maxConcurrency = 6`) replacing unbounded broadcast fan-out;
/// - Independent per-source pagination, retry, and Cloudflare/login confirmation prompt;
/// - Live AuroraCore content-blocker evaluation, zero-network work-ref direct open, tag suggestions.
@MainActor
public final class AggregateSearchEngine: ObservableObject {
    public typealias SourceExecutor = @Sendable (String, String, Int) async throws -> AggregateSearchPageResult

    @Published public private(set) var sections: [SiteSearchSectionState] = []
    @Published public private(set) var isSearching: Bool = false
    @Published public private(set) var workReferences: [FfiWorkReference] = []
    @Published public private(set) var tagSuggestions: [FfiTagSuggestion] = []
    @Published public var revealBlocked: Bool = false
    @Published public private(set) var searchHistory: [String] = []

    private let limiter: SearchConcurrencyLimiter
    private let customExecutor: SourceExecutor?
    private let customTargetsProvider: (@MainActor () -> [UnifiedSourceDescriptor])?
    private var generation: Int = 0
    private var currentQuery: String = ""
    private var activeTasks: [Task<Void, Never>] = []

    public init(
        maxConcurrency: Int = 6,
        sourceExecutor: SourceExecutor? = nil,
        targetsProvider: (@MainActor () -> [UnifiedSourceDescriptor])? = nil
    ) {
        self.limiter = SearchConcurrencyLimiter(limit: maxConcurrency)
        self.customExecutor = sourceExecutor
        self.customTargetsProvider = targetsProvider
    }

    public var totalBlockedCount: Int {
        sections.reduce(0) { $0 + $1.blockedCount }
    }

    public var flattenedItems: [VideoItem] {
        var seen = Set<String>()
        var out: [VideoItem] = []
        for section in sections {
            for item in section.items where seen.insert(item.id).inserted {
                out.append(item)
            }
        }
        return out
    }

    public func refreshHistory() {
        searchHistory = AuroraCoreManager.shared.getSearchHistory(bucket: "all", limit: 15)
    }

    public func clearHistory() {
        AuroraCoreManager.shared.clearSearchHistory(bucket: "all")
        searchHistory = []
    }

    public func updateLiveHints(for rawQuery: String) {
        let trimmed = rawQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            workReferences = []
            tagSuggestions = []
            return
        }
        let catalogJson = UnifiedSourceRegistry.catalogJsonForWorkRefs()
        workReferences = AuroraCoreManager.shared.matchWorkReferences(
            catalogJson: catalogJson,
            query: trimmed,
            domain: "all",
            linksOnly: false
        )
        tagSuggestions = AuroraCoreManager.shared.suggestTags(query: trimmed, limit: 10)
    }

    public func start(
        query: String,
        domainFilter: UnifiedSourceDomain? = .video,
        excludedKeys: Set<String> = []
    ) {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        cancel()
        guard !trimmed.isEmpty else {
            sections = []
            isSearching = false
            return
        }
        currentQuery = trimmed
        generation += 1
        let gen = generation
        let allTargets = customTargetsProvider?() ?? UnifiedSourceRegistry.allSources()
        let targets = allTargets
            .filter { $0.enabled }
            .filter { !excludedKeys.contains($0.key) }
            .filter { domainFilter == nil ? true : ($0.domain == domainFilter) }

        guard !targets.isEmpty else {
            sections = []
            isSearching = false
            return
        }

        AuroraCoreManager.shared.recordSearchHistory(bucket: "all", keyword: trimmed)
        refreshHistory()

        sections = targets.map { src in
            SiteSearchSectionState(
                sourceKey: src.key,
                sourceName: src.name,
                domain: src.domain,
                isJsPlugin: src.isJsPlugin,
                baseUrl: src.baseUrl,
                isLoading: true,
                declaredDomains: src.domains,
                confirmationRuleJson: src.confirmationRuleJson
            )
        }
        isSearching = true

        for target in targets {
            let task = Task { [weak self] in
                guard let self else { return }
                await self.fetchPage(gen: gen, sourceKey: target.key, query: trimmed, page: 1)
            }
            activeTasks.append(task)
        }
    }

    public func loadMore(sourceKey: String) {
        guard let existing = sections.first(where: { $0.sourceKey == sourceKey }),
              !existing.isLoading,
              existing.hasNext,
              !currentQuery.isEmpty else {
            return
        }
        let gen = generation
        let nextPage = existing.page + 1
        updateSection(sourceKey) {
            $0.isLoading = true
            $0.error = nil
        }
        isSearching = true
        let q = currentQuery
        let task = Task { [weak self] in
            guard let self else { return }
            await self.fetchPage(gen: gen, sourceKey: sourceKey, query: q, page: nextPage)
        }
        activeTasks.append(task)
    }

    public func retry(sourceKey: String) {
        guard let existing = sections.first(where: { $0.sourceKey == sourceKey }),
              !existing.isLoading,
              !currentQuery.isEmpty else {
            return
        }
        let gen = generation
        let targetPage = max(1, existing.page == 0 ? 1 : existing.page)
        updateSection(sourceKey) {
            $0.isLoading = true
            $0.error = nil
            $0.needsConfirmation = false
        }
        isSearching = true
        let q = currentQuery
        let task = Task { [weak self] in
            guard let self else { return }
            await self.fetchPage(gen: gen, sourceKey: sourceKey, query: q, page: targetPage)
        }
        activeTasks.append(task)
    }

    public func cancel() {
        generation += 1
        for task in activeTasks { task.cancel() }
        activeTasks.removeAll()
        isSearching = false
    }

    private func fetchPage(gen: Int, sourceKey: String, query: String, page: Int) async {
        await limiter.acquire()
        if Task.isCancelled || gen != generation {
            await limiter.release()
            return
        }

        let outcome: Result<AggregateSearchPageResult, Error>
        do {
            let res: AggregateSearchPageResult
            if let executor = customExecutor {
                res = try await executor(sourceKey, query, page)
            } else {
                res = try await executeDefault(sourceKey: sourceKey, query: query, page: page)
            }
            outcome = .success(res)
        } catch {
            outcome = .failure(error)
        }
        await limiter.release()

        guard !Task.isCancelled, gen == generation else { return }

        switch outcome {
        case .success(let res):
            let blockedIds = Self.filterBlockedIds(items: res.items)
            let visibleNew = revealBlocked ? res.items : res.items.filter { !blockedIds.contains($0.id) }
            updateSection(sourceKey) { section in
                var seen = Set(section.items.map(\.id))
                var merged = section.items
                for item in visibleNew where seen.insert(item.id).inserted {
                    merged.append(item)
                }
                section.items = merged
                section.page = page
                section.hasNext = res.hasNext
                section.isLoading = false
                section.error = nil
                section.needsConfirmation = res.needsConfirmation
                section.blockedCount += blockedIds.count
            }
        case .failure(let err):
            if err is CancellationError { return }
            let msg = err.localizedDescription
            let needsConfirm = msg.localizedCaseInsensitiveContains("CLOUDFLARE")
                || msg.localizedCaseInsensitiveContains("CONFIRM_REQUIRED")
                || msg.localizedCaseInsensitiveContains("LOGIN_REQUIRED")
                || msg.contains("403")
            updateSection(sourceKey) { section in
                section.isLoading = false
                section.needsConfirmation = needsConfirm
                section.error = needsConfirm ? "search.needs_confirmation".localized : msg
            }
        }
        isSearching = sections.contains(where: \.isLoading)
    }

    private func executeDefault(sourceKey: String, query: String, page: Int) async throws -> AggregateSearchPageResult {
        if sourceKey.hasPrefix("native-video:") {
            let id = String(sourceKey.dropFirst("native-video:".count))
            guard let source = VideoSourceCatalog.allSources.first(where: { $0.id == id }),
                  VideoSourceCatalog.isSupported(source) else {
                return AggregateSearchPageResult(items: [], hasNext: false)
            }
            let items = try await VideoRepository.shared.searchSingleSource(for: source, query: query)
            return AggregateSearchPageResult(items: items, hasNext: false)
        }

        if sourceKey.hasPrefix("plugin:") {
            let rawKey = String(sourceKey.dropFirst("plugin:".count))
            let argPayload: [[String: Any]] = [[
                "keyword": query,
                "page": page,
                "filters": [String: Any](),
            ]]
            let argData = try JSONSerialization.data(withJSONObject: argPayload)
            let argsJson = String(data: argData, encoding: .utf8) ?? "[]"
            let wrapper = try await AuroraCoreManager.shared.browsePlugin(
                key: rawKey,
                method: "search",
                argsJson: argsJson
            )
            if (wrapper["ok"] as? Bool) != true {
                let errObj = wrapper["error"] as? [String: Any]
                let code = (errObj?["code"] as? String) ?? "PLUGIN_ERROR"
                let message = (errObj?["message"] as? String) ?? code
                throw NSError(domain: "AuroraPlugin", code: -1, userInfo: [NSLocalizedDescriptionKey: "\(code): \(message)"])
            }
            let value = wrapper["value"] as? [String: Any]
            let rawItems = (value?["items"] as? [[String: Any]]) ?? []
            let pluginInfo = AuroraCoreManager.shared.plugins.first(where: { $0.key == rawKey })
            let items: [VideoItem] = rawItems.compactMap { row in
                guard let id = row["id"] as? String, !id.isEmpty else { return nil }
                let encodedUrl = PluginSourceBridge.encodePluginURL(
                    pluginKey: rawKey,
                    workId: id,
                    rawUrl: row["url"] as? String,
                    homepage: pluginInfo?.homepage ?? ""
                )
                return VideoItem(
                    id: "plugin:\(rawKey):\(id)",
                    title: (row["title"] as? String) ?? id,
                    subtitle: (row["subtitle"] as? String) ?? pluginInfo?.name ?? rawKey,
                    coverUrl: (row["cover"] as? String) ?? "",
                    playbackUrl: encodedUrl,
                    duration: (row["duration"] as? String) ?? "",
                    tags: (row["tags"] as? [String]) ?? [],
                    category: pluginInfo?.category ?? "plugin",
                    sourceName: pluginInfo?.name ?? rawKey
                )
            }
            let hasNext = (value?["hasNext"] as? Bool) ?? false
            return AggregateSearchPageResult(items: items, hasNext: hasNext)
        }

        return AggregateSearchPageResult(items: [], hasNext: false)
    }

    private static func filterBlockedIds(items: [VideoItem]) -> Set<String> {
        guard !items.isEmpty else { return [] }
        let payload: [[String: Any]] = items.map { item in
            [
                "id": item.id,
                "title": item.title,
                "tags": item.tags,
                "authors": [item.sourceName],
            ]
        }
        guard let data = try? JSONSerialization.data(withJSONObject: payload),
              let json = String(data: data, encoding: .utf8) else {
            return []
        }
        return AuroraCoreManager.shared.blockedIds(for: json)
    }

    private func updateSection(_ sourceKey: String, mutate: (inout SiteSearchSectionState) -> Void) {
        guard let idx = sections.firstIndex(where: { $0.sourceKey == sourceKey }) else { return }
        var copy = sections[idx]
        mutate(&copy)
        sections[idx] = copy
    }
}
