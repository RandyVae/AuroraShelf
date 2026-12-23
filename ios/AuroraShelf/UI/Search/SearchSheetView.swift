import SwiftUI

public struct SearchSheetView: View {
    private static let allSourceToken = "__all__"

    public enum SearchScope: String, CaseIterable, Identifiable, Sendable {
        case video = "video"
        case comic = "comic"
        case live = "live"
        case forum = "forum"

        public var id: String { rawValue }

        public var displayTitle: String {
            switch self {
            case .video: return "downloads.tab_video".localized
            case .comic: return "downloads.tab_comic".localized
            case .live: return "tab.live".localized
            case .forum: return "tab.forum".localized
            }
        }
    }

    public let isEmbeddedInTab: Bool
    public let onPlayVideo: (VideoItem) -> Void
    public let onSelectComic: ((ComicItem) -> Void)?
    public let onSelectLive: ((LiveStreamItem) -> Void)?
    public let onSelectForumPost: ((ForumPostItem) -> Void)?
    public let onDismiss: () -> Void

    @ObservedObject private var locManager = LocalizationManager.shared
    @ObservedObject private var repo = VideoRepository.shared
    @ObservedObject private var comicRepo = ComicRepository.shared
    @ObservedObject private var liveRepo = LiveRepository.shared
    @ObservedObject private var forumRepo = ForumRepository.shared
    @ObservedObject private var watchlist = WatchlistStore.shared
    @ObservedObject private var auroraCore = AuroraCoreManager.shared
    @StateObject private var aggregateEngine = AggregateSearchEngine(maxConcurrency: 6)
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var query: String = ""
    @State private var activeScope: SearchScope = .video
    @State private var comicSearchResults: [ComicItem] = []
    @State private var isSearchingComics: Bool = false
    @State private var comicSearchError: String? = nil
    @State private var lastSubmittedComicQuery: String = ""
    @State private var comicDebounceTask: Task<Void, Never>? = nil
    @State private var forumSearchResults: [ForumPostItem] = []
    @State private var isSearchingForum: Bool = false
    @State private var searchTask: Task<Void, Never>?
    @FocusState private var isSearchFocused: Bool
    @AppStorage("recent_video_searches") private var recentSearchesRaw: String = ""
    @State private var selectedSourceFilter: String = SearchSheetView.allSourceToken
    @State private var isGridView: Bool = false
    @State private var selectedDetailVideo: VideoItem? = nil
    @State private var showSourceExclusionSheet: Bool = false
    @State private var showReverseSearchSheet: Bool = false
    @State private var showRankingsSheet: Bool = false
    @State private var verifyTargetSection: SiteSearchSectionState? = nil

    private var trendingKeywords: [String] {
        [
            "search.trending_1".localized,
            "search.trending_2".localized,
            "search.trending_3".localized,
            "search.trending_4".localized,
            "search.trending_5".localized,
            "search.trending_6".localized,
            "search.trending_7".localized,
            "search.trending_8".localized
        ]
    }

    private var recentSearches: [String] {
        recentSearchesRaw
            .split(separator: "||")
            .map { String($0).trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
    }

    private var searchableSourceCount: Int {
        VideoSourceCatalog.searchableSources.count
    }

    private var searchScopeHintText: String {
        switch activeScope {
        case .video:
            return "search.concurrent_hint".localized(searchableSourceCount)
        case .comic:
            return "\("downloads.tab_comic".localized) · \(ComicSourceCatalog.allSources.count)"
        case .live:
            return "\("tab.live".localized) · \(LiveSourceCatalog.allSources.count)"
        case .forum:
            return "\("tab.forum".localized) · \(ForumSourceCatalog.allBoards.count)"
        }
    }

    private func sourceDisplayRank(_ sourceName: String) -> Int {
        if sourceName == repo.currentSource.name { return 0 }
        if sourceName == "华视影院" { return 1 }
        return 2
    }

    private var visibleSections: [SiteSearchSectionState] {
        if selectedSourceFilter == Self.allSourceToken {
            return aggregateEngine.sections
        }
        return aggregateEngine.sections.filter { $0.sourceName == selectedSourceFilter }
    }

    private var filteredLiveStreams: [LiveStreamItem] {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !trimmed.isEmpty else { return [] }
        return liveRepo.liveStreams.filter {
            $0.username.lowercased().contains(trimmed)
                || $0.title.lowercased().contains(trimmed)
                || $0.tags.contains(where: { $0.lowercased().contains(trimmed) })
        }
    }

    private var filteredForumPosts: [ForumPostItem] {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !trimmed.isEmpty else { return [] }
        return forumRepo.posts.filter {
            $0.title.lowercased().contains(trimmed)
                || ($0.author ?? "").lowercased().contains(trimmed)
                || $0.boardName.lowercased().contains(trimmed)
        }
    }

    private var availableSectionNames: [String] {
        let names = aggregateEngine.sections.map(\.sourceName)
        var unique: [String] = []
        for n in names where !unique.contains(n) { unique.append(n) }
        return [Self.allSourceToken] + unique
    }

    public init(
        initialQuery: String = "",
        initialScope: SearchScope = .video,
        isEmbeddedInTab: Bool = false,
        onPlayVideo: @escaping (VideoItem) -> Void,
        onSelectComic: ((ComicItem) -> Void)? = nil,
        onSelectLive: ((LiveStreamItem) -> Void)? = nil,
        onSelectForumPost: ((ForumPostItem) -> Void)? = nil,
        onDismiss: @escaping () -> Void
    ) {
        self._query = State(initialValue: initialQuery)
        self._activeScope = State(initialValue: initialScope)
        self.isEmbeddedInTab = isEmbeddedInTab
        self.onPlayVideo = onPlayVideo
        self.onSelectComic = onSelectComic
        self.onSelectLive = onSelectLive
        self.onSelectForumPost = onSelectForumPost
        self.onDismiss = onDismiss
    }

    public var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                Picker("search.scope_picker".localized, selection: $activeScope) {
                    ForEach(SearchScope.allCases) { scope in
                        Text(scope.displayTitle).tag(scope)
                    }
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, AuroraMetrics.contentInset)
                .padding(.vertical, AuroraMetrics.spacingS)
                .onChange(of: activeScope) { _, _ in
                    if !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        submitSearch()
                    }
                }

                HStack(spacing: 8) {
                    Button {
                        showReverseSearchSheet = true
                    } label: {
                        Label("rsearch.title".localized, systemImage: "photo.on.rectangle.angled")
                            .font(.caption.weight(.semibold))
                            .padding(.horizontal, 12)
                            .padding(.vertical, 8)
                            .background(AuroraColor.surfaceHigh, in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .frame(minHeight: 44)

                    Button {
                        showRankingsSheet = true
                    } label: {
                        Label("rankings.title".localized, systemImage: "chart.bar.fill")
                            .font(.caption.weight(.semibold))
                            .padding(.horizontal, 12)
                            .padding(.vertical, 8)
                            .background(AuroraColor.surfaceHigh, in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .frame(minHeight: 44)

                    Spacer()
                }
                .padding(.horizontal, AuroraMetrics.contentInset)
                .sheet(isPresented: $showReverseSearchSheet) {
                    ReverseSearchSheetView { kw in
                        query = kw
                        submitSearch()
                    }
                }
                .sheet(isPresented: $showRankingsSheet) {
                    CrossSiteRankingsSheetView { kw in
                        query = kw
                        submitSearch()
                    }
                }

                Group {
                    switch activeScope {
                    case .video:
                        videoSearchContent
                    case .comic:
                        comicSearchContent
                    case .live:
                        liveSearchContent
                    case .forum:
                        forumSearchContent
                    }
                }
            }
            .background(AuroraColor.canvas.ignoresSafeArea())
            .navigationTitle("tab.search".localized)
            .navigationBarTitleDisplayMode(isEmbeddedInTab ? .large : .inline)
            .searchable(
                text: $query,
                placement: .navigationBarDrawer(displayMode: .always),
                prompt: "search.placeholder".localized
            )
            .searchFocused($isSearchFocused)
            .onSubmit(of: .search) {
                submitSearch()
            }
            .onChange(of: query) { _, newValue in
                aggregateEngine.updateLiveHints(for: newValue)
                let trimmed = newValue.trimmingCharacters(in: .whitespacesAndNewlines)
                if trimmed.isEmpty {
                    comicDebounceTask?.cancel()
                    lastSubmittedComicQuery = ""
                    searchTask?.cancel()
                    aggregateEngine.cancel()
                } else if activeScope == .comic {
                    comicDebounceTask?.cancel()
                    comicDebounceTask = Task {
                        try? await Task.sleep(for: .milliseconds(350))
                        guard !Task.isCancelled else { return }
                        await MainActor.run {
                            submitSearch()
                        }
                    }
                }
            }
            .sheet(isPresented: $showSourceExclusionSheet) {
                SearchSourceExclusionSheet(
                    excludedKeys: auroraCore.aggregateExcluded,
                    onToggle: { key in
                        var next = auroraCore.aggregateExcluded
                        if next.contains(key) {
                            next.remove(key)
                        } else {
                            next.insert(key)
                        }
                        auroraCore.setAggregateExcluded(next)
                        if !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && activeScope == .video {
                            submitSearch()
                        }
                    }
                )
            }
            .sheet(item: $verifyTargetSection) { section in
                let url = section.baseUrl.isEmpty
                    ? (section.declaredDomains.first.map { "https://\($0)" } ?? "https://example.com")
                    : section.baseUrl
                SiteSessionWebSheet(
                    sourceKey: section.sourceKey,
                    sourceName: section.sourceName,
                    initialUrl: url,
                    declaredDomains: section.declaredDomains,
                    confirmationRuleJson: section.confirmationRuleJson,
                    onSessionSynced: { _ in
                        aggregateEngine.retry(sourceKey: section.sourceKey)
                    }
                )
            }
            .toolbar {
                if !isEmbeddedInTab {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("common.done".localized) {
                            onDismiss()
                        }
                        .font(.body.bold())
                        .foregroundStyle(AuroraColor.brandLabel)
                        .frame(minWidth: AuroraMetrics.minTouchTarget, minHeight: AuroraMetrics.minTouchTarget)
                        .contentShape(Rectangle())
                    }
                }
            }
            .sheet(item: $selectedDetailVideo) { video in
                VideoDetailSheet(
                    video: video,
                    onPlay: { v in
                        selectedDetailVideo = nil
                        onPlayVideo(v)
                        if !isEmbeddedInTab {
                            onDismiss()
                        }
                    },
                    onDismiss: {
                        selectedDetailVideo = nil
                    }
                )
            }
            .onAppear {
                aggregateEngine.refreshHistory()
                if !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    submitSearch()
                } else if !isEmbeddedInTab {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) {
                        isSearchFocused = true
                    }
                }
            }
            .onDisappear {
                searchTask?.cancel()
                aggregateEngine.cancel()
            }
        }
    }

    @ViewBuilder
    private var videoSearchContent: some View {
        ScrollView(.vertical, showsIndicators: false) {
            VStack(alignment: .leading, spacing: AuroraMetrics.spacingM) {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: AuroraMetrics.spacingS) {
                        Button {
                            showSourceExclusionSheet = true
                        } label: {
                            Label(
                                auroraCore.aggregateExcluded.isEmpty
                                    ? "search.manage_sources".localized
                                    : "search.excluded_count".localized(auroraCore.aggregateExcluded.count),
                                systemImage: "line.3.horizontal.decrease.circle"
                            )
                            .font(.caption.bold())
                            .padding(.horizontal, 12)
                            .frame(minHeight: AuroraMetrics.minTouchTarget - 8)
                            .background(AuroraColor.surfaceCard, in: Capsule())
                            .foregroundStyle(AuroraColor.textPrimary)
                        }
                        .buttonStyle(.plain)

                        if aggregateEngine.totalBlockedCount > 0 || aggregateEngine.revealBlocked {
                            Button {
                                aggregateEngine.revealBlocked.toggle()
                                if !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                                    submitSearch()
                                }
                            } label: {
                                Label(
                                    aggregateEngine.revealBlocked
                                        ? "search.hide_blocked".localized
                                        : "search.show_blocked".localized(aggregateEngine.totalBlockedCount),
                                    systemImage: "eye.slash"
                                )
                                .font(.caption.bold())
                                .padding(.horizontal, 12)
                                .frame(minHeight: AuroraMetrics.minTouchTarget - 8)
                                .background(AuroraColor.surfaceCard, in: Capsule())
                                .foregroundStyle(AuroraColor.brandLabel)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, AuroraMetrics.contentInset)
                }
                .padding(.top, AuroraMetrics.spacingS)

                if !aggregateEngine.workReferences.isEmpty {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("search.direct_ref".localized)
                            .font(.caption.bold())
                            .foregroundStyle(AuroraColor.brandLabel)
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(aggregateEngine.workReferences, id: \.workId) { ref in
                                    Button {
                                        openWorkReference(ref)
                                    } label: {
                                        Label(
                                            "\(ref.sourceKey.replacingOccurrences(of: "plugin:", with: "")) #\(ref.workId)",
                                            systemImage: "arrow.up.right.square"
                                        )
                                        .font(.caption.bold())
                                        .padding(.horizontal, 12)
                                        .frame(minHeight: AuroraMetrics.minTouchTarget - 8)
                                        .background(AuroraColor.brandSolid, in: Capsule())
                                        .foregroundStyle(.white)
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                        }
                    }
                    .padding(.horizontal, AuroraMetrics.contentInset)
                }

                if !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !aggregateEngine.tagSuggestions.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(aggregateEngine.tagSuggestions, id: \.name) { tag in
                                Button {
                                    let token = tag.namespace.isEmpty ? tag.name : "\(tag.namespace):\(tag.name)"
                                    query = token
                                    submitSearch()
                                } label: {
                                    let suffix = tag.translation.isEmpty ? "" : " · \(tag.translation)"
                                    Label("\(tag.name)\(suffix)", systemImage: "number")
                                        .font(.caption)
                                        .padding(.horizontal, 10)
                                        .frame(minHeight: AuroraMetrics.minTouchTarget - 8)
                                        .background(AuroraColor.surfaceCard, in: Capsule())
                                        .foregroundStyle(AuroraColor.textPrimary)
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.horizontal, AuroraMetrics.contentInset)
                    }
                }

                if aggregateEngine.isSearching && aggregateEngine.flattenedItems.isEmpty {
                    VStack(spacing: AuroraMetrics.spacingL) {
                        ProgressView()
                            .progressViewStyle(CircularProgressViewStyle(tint: AuroraColor.brandLabel))
                            .scaleEffect(1.2)
                        Text("search.concurrent_hint".localized(searchableSourceCount))
                            .font(.subheadline)
                            .foregroundStyle(AuroraColor.textSecondary)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 48)
                } else if !aggregateEngine.sections.isEmpty {
                    if availableSectionNames.count > 2 {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: AuroraMetrics.spacingS) {
                                ForEach(availableSectionNames, id: \.self) { src in
                                    let isSelected = (selectedSourceFilter == src)
                                    let displayTitle = src == Self.allSourceToken ? "home.all".localized : src
                                    let count = src == Self.allSourceToken
                                        ? aggregateEngine.flattenedItems.count
                                        : aggregateEngine.sections.filter { $0.sourceName == src }.reduce(0) { $0 + $1.items.count }
                                    Button {
                                        AuroraMotion.perform(AuroraMotion.quick, reduceMotion: reduceMotion) {
                                            selectedSourceFilter = src
                                        }
                                    } label: {
                                        Text("\(displayTitle) (\(count))")
                                            .font(.caption.bold())
                                            .padding(.horizontal, 12)
                                            .frame(minHeight: AuroraMetrics.minTouchTarget - 8)
                                            .background(isSelected ? AuroraColor.brandSolid : AuroraColor.surfaceCard, in: Capsule())
                                            .foregroundStyle(isSelected ? .white : AuroraColor.textPrimary)
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                            .padding(.horizontal, AuroraMetrics.contentInset)
                        }
                    }

                    ForEach(visibleSections) { section in
                        VStack(alignment: .leading, spacing: AuroraMetrics.spacingS) {
                            HStack(spacing: 8) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(section.sourceName)
                                        .font(.title3.weight(.bold))
                                        .foregroundStyle(AuroraColor.textPrimary)
                                        .accessibilityAddTraits(.isHeader)
                                    if section.needsConfirmation {
                                        Text("search.needs_confirmation".localized)
                                            .font(.caption)
                                            .foregroundStyle(AuroraColor.warning)
                                    } else if let err = section.error {
                                        Text(err)
                                            .font(.caption)
                                            .foregroundStyle(AuroraColor.warning)
                                    } else {
                                        Text("search.items_count".localized(section.items.count))
                                            .font(.caption)
                                            .foregroundStyle(AuroraColor.textSecondary)
                                    }
                                }
                                Spacer()
                                if section.isLoading {
                                    ProgressView().controlSize(.small).tint(AuroraColor.brandLabel)
                                }
                                if section.needsConfirmation && !section.declaredDomains.isEmpty {
                                    Button("plugins.verify_login".localized) {
                                        verifyTargetSection = section
                                    }
                                    .buttonStyle(.borderedProminent)
                                    .tint(AuroraColor.brandSolid)
                                    .controlSize(.small)
                                }
                                if section.error != nil || section.needsConfirmation {
                                    Button("common.retry".localized) {
                                        aggregateEngine.retry(sourceKey: section.sourceKey)
                                    }
                                    .buttonStyle(.bordered)
                                    .controlSize(.small)
                                }
                            }
                            .padding(.horizontal, AuroraMetrics.contentInset)

                            if !section.items.isEmpty {
                                if isGridView {
                                    LazyVGrid(
                                        columns: [GridItem(.adaptive(minimum: 110, maximum: 160), spacing: AuroraMetrics.spacingM)],
                                        spacing: AuroraMetrics.spacingL
                                    ) {
                                        ForEach(section.items) { item in
                                            searchCard(item: item, width: nil)
                                        }
                                    }
                                    .padding(.horizontal, AuroraMetrics.contentInset)
                                } else {
                                    ScrollView(.horizontal, showsIndicators: false) {
                                        HStack(spacing: AuroraMetrics.spacingM) {
                                            ForEach(section.items) { item in
                                                searchCard(item: item, width: 130)
                                            }
                                        }
                                        .padding(.horizontal, AuroraMetrics.contentInset)
                                    }
                                }
                            }

                            if section.hasNext && !section.isLoading {
                                Button("search.load_more_section".localized(section.sourceName)) {
                                    aggregateEngine.loadMore(sourceKey: section.sourceKey)
                                }
                                .buttonStyle(.bordered)
                                .padding(.horizontal, AuroraMetrics.contentInset)
                            }
                        }
                        .padding(.vertical, 4)
                    }
                    Spacer().frame(height: 60)
                } else if !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    ContentUnavailableView.search(text: query)
                } else {
                    landingExploreContent
                }
            }
        }
    }

    @ViewBuilder
    private var comicSearchContent: some View {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        if isSearchingComics && comicSearchResults.isEmpty {
            VStack(spacing: AuroraMetrics.spacingL) {
                ProgressView()
                    .tint(AuroraColor.brandLabel)
                Text("comics.loading".localized)
                    .font(.subheadline)
                    .foregroundStyle(AuroraColor.textSecondary)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if trimmed.isEmpty {
            landingExploreContent
        } else if comicSearchResults.isEmpty, let err = comicSearchError {
            ContentUnavailableView {
                Label("search.failed".localized, systemImage: "wifi.exclamationmark")
            } description: {
                Text(err)
            } actions: {
                Button("common.retry".localized, systemImage: "arrow.clockwise") {
                    submitSearch()
                }
                .buttonStyle(.borderedProminent)
            }
        } else if comicSearchResults.isEmpty && lastSubmittedComicQuery != trimmed {
            VStack(spacing: AuroraMetrics.spacingL) {
                ProgressView()
                    .tint(AuroraColor.brandLabel)
                Button("tab.search".localized) {
                    submitSearch()
                }
                .buttonStyle(.bordered)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if comicSearchResults.isEmpty {
            ContentUnavailableView.search(text: trimmed)
        } else {
            ScrollView(.vertical, showsIndicators: false) {
                LazyVGrid(
                    columns: [GridItem(.adaptive(minimum: 110, maximum: 160), spacing: AuroraMetrics.spacingM)],
                    spacing: AuroraMetrics.spacingL
                ) {
                    ForEach(comicSearchResults) { comic in
                        Button {
                            onSelectComic?(comic)
                            if !isEmbeddedInTab {
                                onDismiss()
                            }
                        } label: {
                            VStack(alignment: .leading, spacing: 6) {
                                AuroraCoverImage(
                                    url: comic.coverUrl,
                                    title: comic.title,
                                    sourceBaseURL: comic.coverBaseURL,
                                    aspectRatio: AuroraMetrics.posterAspect,
                                    contentMode: .fill,
                                    cornerRadius: 10
                                )
                                Text(comic.title)
                                    .font(.caption.bold())
                                    .foregroundStyle(AuroraColor.textPrimary)
                                    .lineLimit(1)
                                Text(comic.latestChapterTitle.isEmpty ? comic.author : comic.latestChapterTitle)
                                    .font(.caption2)
                                    .foregroundStyle(AuroraColor.textSecondary)
                                    .lineLimit(1)
                            }
                        }
                        .auroraZoomSource("comic:\(comic.id)")
                        .buttonStyle(AppleSpringCardButtonStyle())
                    }
                }
                .padding(AuroraMetrics.contentInset)
            }
        }
    }

    @ViewBuilder
    private var liveSearchContent: some View {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        let matches = filteredLiveStreams
        if trimmed.isEmpty {
            landingExploreContent
        } else if matches.isEmpty {
            ContentUnavailableView.search(text: trimmed)
        } else {
            ScrollView(.vertical, showsIndicators: false) {
                LazyVGrid(
                    columns: [GridItem(.adaptive(minimum: 150, maximum: 220), spacing: AuroraMetrics.spacingM)],
                    spacing: AuroraMetrics.spacingL
                ) {
                    ForEach(matches) { stream in
                        Button {
                            onSelectLive?(stream)
                            if !isEmbeddedInTab {
                                onDismiss()
                            }
                        } label: {
                            VStack(alignment: .leading, spacing: 6) {
                                AuroraCoverImage(
                                    url: stream.snapshotUrl.isEmpty ? stream.avatarUrl : stream.snapshotUrl,
                                    title: stream.username,
                                    aspectRatio: AuroraMetrics.liveAspect,
                                    contentMode: .fill,
                                    cornerRadius: 10
                                )
                                Text(stream.username)
                                    .font(.caption.bold())
                                    .foregroundStyle(AuroraColor.textPrimary)
                                    .lineLimit(1)
                                Text(stream.localizedSubtitle.isEmpty ? LiveSourceCatalog.name(for: stream.sourceID) : stream.localizedSubtitle)
                                    .font(.caption2)
                                    .foregroundStyle(AuroraColor.textSecondary)
                                    .lineLimit(1)
                            }
                        }
                        .auroraZoomSource("live:\(stream.id)")
                        .buttonStyle(AppleSpringCardButtonStyle())
                    }
                }
                .padding(AuroraMetrics.contentInset)
            }
        }
    }

    @ViewBuilder
    private var forumSearchContent: some View {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        let mergedMatches: [ForumPostItem] = {
            var seen = Set<String>()
            var out: [ForumPostItem] = []
            for p in (filteredForumPosts + forumSearchResults) where seen.insert(p.compositeID).inserted {
                out.append(p)
            }
            return out
        }()
        if isSearchingForum && mergedMatches.isEmpty {
            VStack(spacing: AuroraMetrics.spacingL) {
                ProgressView()
                    .tint(AuroraColor.brandLabel)
                Text("forum.loading".localized)
                    .font(.subheadline)
                    .foregroundStyle(AuroraColor.textSecondary)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if trimmed.isEmpty {
            landingExploreContent
        } else if mergedMatches.isEmpty {
            ContentUnavailableView.search(text: trimmed)
        } else {
            List(mergedMatches) { post in
                Button {
                    onSelectForumPost?(post)
                    if !isEmbeddedInTab {
                        onDismiss()
                    }
                } label: {
                    VStack(alignment: .leading, spacing: 6) {
                        Text(post.title)
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(AuroraColor.textPrimary)
                            .lineLimit(2)
                        HStack(spacing: 8) {
                            Text(post.boardName)
                                .font(.caption2.bold())
                                .foregroundStyle(AuroraColor.brandLabel)
                            if let author = post.author, !author.isEmpty {
                                Text(author)
                                    .font(.caption2)
                                    .foregroundStyle(AuroraColor.textSecondary)
                            }
                            Spacer()
                            Text("forum.replies".localized(post.replies ?? 0))
                                .font(.caption2)
                                .foregroundStyle(AuroraColor.textTertiary)
                        }
                    }
                    .padding(.vertical, 4)
                }
                .buttonStyle(.plain)
                .hoverEffect(.highlight)
                .listRowBackground(AuroraColor.surface)
            }
            .listStyle(.plain)
            .scrollContentBackground(.hidden)
        }
    }

    @ViewBuilder
    private var landingExploreContent: some View {
        ScrollView(.vertical, showsIndicators: false) {
            VStack(alignment: .leading, spacing: AuroraMetrics.spacingXL) {
                if !recentSearches.isEmpty {
                    VStack(alignment: .leading, spacing: AuroraMetrics.spacingM) {
                        HStack {
                            Text("search.history".localized)
                                .font(.headline)
                                .foregroundStyle(AuroraColor.textPrimary)
                                .accessibilityAddTraits(.isHeader)
                            Spacer()
                            Button("search.clear_history".localized) {
                                clearRecentSearches()
                            }
                            .font(.subheadline)
                            .foregroundStyle(AuroraColor.brandLabel)
                            .frame(minHeight: AuroraMetrics.minTouchTarget)
                            .contentShape(Rectangle())
                        }

                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 164), spacing: 8)], spacing: 8) {
                            ForEach(recentSearches, id: \.self) { item in
                                Button {
                                    query = item
                                    submitSearch()
                                } label: {
                                    HStack(spacing: 5) {
                                        Image(systemName: "clock.arrow.circlepath")
                                            .font(.caption2)
                                        Text(item)
                                            .font(.subheadline)
                                            .lineLimit(1)
                                            .minimumScaleFactor(0.88)
                                    }
                                    .padding(.horizontal, 12)
                                    .frame(maxWidth: .infinity, minHeight: AuroraMetrics.minTouchTarget)
                                    .background(AuroraColor.surfaceCard, in: Capsule())
                                    .overlay(Capsule().stroke(AuroraColor.hairline, lineWidth: 1))
                                    .foregroundStyle(AuroraColor.textSecondary)
                                }
                                .buttonStyle(.plain)
                                .hoverEffect(.highlight)
                            }
                        }
                    }
                }

                VStack(alignment: .leading, spacing: AuroraMetrics.spacingM) {
                    Text("search.trending_explore".localized)
                        .font(.headline)
                        .foregroundStyle(AuroraColor.textPrimary)
                        .accessibilityAddTraits(.isHeader)

                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 164), spacing: 8)], spacing: 8) {
                        ForEach(trendingKeywords, id: \.self) { keyword in
                            Button {
                                query = keyword
                                submitSearch()
                            } label: {
                                HStack(spacing: 5) {
                                    Image(systemName: "sparkle")
                                        .font(.caption2)
                                        .foregroundStyle(AuroraColor.brandLabel)
                                    Text(keyword)
                                        .font(.subheadline.weight(.medium))
                                        .lineLimit(1)
                                        .minimumScaleFactor(0.88)
                                }
                                .padding(.horizontal, 12)
                                .frame(maxWidth: .infinity, minHeight: AuroraMetrics.minTouchTarget)
                                .background(AuroraColor.surfaceCard, in: Capsule())
                                .overlay(Capsule().stroke(AuroraColor.hairline, lineWidth: 1))
                                .foregroundStyle(AuroraColor.textPrimary)
                            }
                            .buttonStyle(AppleSpringCardButtonStyle())
                        }
                    }
                }

                HStack(spacing: 6) {
                    Image(systemName: "network")
                        .font(.caption)
                        .foregroundStyle(AuroraColor.textTertiary)
                    Text(searchScopeHintText)
                        .font(.caption)
                        .foregroundStyle(AuroraColor.textTertiary)
                }
                .padding(.top, AuroraMetrics.spacingS)
            }
            .padding(.horizontal, AuroraMetrics.contentInset)
            .padding(.top, AuroraMetrics.spacingL)
            .safeAreaPadding(.bottom, AuroraMetrics.spacingXXL)
        }
    }

    @ViewBuilder
    private func searchCard(item: VideoItem, width: CGFloat?) -> some View {
        Button {
            selectedDetailVideo = item
        } label: {
            VStack(alignment: .leading, spacing: 6) {
                ZStack(alignment: .topTrailing) {
                    AuroraCoverImage(
                        url: item.coverUrl,
                        title: item.title,
                        sourceBaseURL: item.coverBaseURL,
                        aspectRatio: AuroraMetrics.posterAspect,
                        contentMode: .fill,
                        cornerRadius: 10
                    )
                    .frame(width: width, height: width != nil ? (width! * 1.5) : nil)
                    .overlay(
                        RoundedRectangle(cornerRadius: 10, style: .continuous)
                            .stroke(AuroraColor.hairline, lineWidth: 1)
                    )

                    Text(item.sourceName)
                        .font(.caption2.weight(.bold))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(Color.black.opacity(0.68), in: Capsule())
                        .padding(6)
                }

                VStack(alignment: .leading, spacing: 2) {
                    Text(item.title)
                        .font(.caption.bold())
                        .foregroundStyle(AuroraColor.textPrimary)
                        .lineLimit(1)

                    HStack(spacing: 4) {
                        if !item.rating.isEmpty {
                            HStack(spacing: 2) {
                                Image(systemName: "star.fill")
                                    .font(.caption2)
                                    .foregroundStyle(.yellow)
                                Text(item.rating)
                                    .font(.caption2.weight(.bold))
                                    .foregroundStyle(AuroraColor.textPrimary)
                            }
                        }

                        if !item.duration.isEmpty {
                            Text(item.duration)
                                .font(.caption2)
                                .foregroundStyle(AuroraColor.textTertiary)
                        }
                    }
                }
                .frame(width: width, alignment: .leading)
            }
        }
        .auroraZoomSource("video:\(item.id)")
        .buttonStyle(AppleSpringCardButtonStyle())
        .contextMenu {
            Button {
                onPlayVideo(item)
                if !isEmbeddedInTab {
                    onDismiss()
                }
            } label: {
                Label("search.play_now".localized, systemImage: "play.fill")
            }

            let isBookmarked = watchlist.contains(item)
            Button {
                try? watchlist.setBookmarked(!isBookmarked, for: item)
            } label: {
                Label(
                    isBookmarked ? "watchlist.remove".localized : "watchlist.add".localized,
                    systemImage: isBookmarked ? "bookmark.fill" : "bookmark"
                )
            }

            Button {
                selectedDetailVideo = item
            } label: {
                Label("hero.details_a11y".localized, systemImage: "info.circle")
            }
        }
    }

    private func addRecentSearch(_ keyword: String) {
        let trimmed = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        var current = recentSearches.filter { $0 != trimmed }
        current.insert(trimmed, at: 0)
        if current.count > 10 {
            current = Array(current.prefix(10))
        }
        recentSearchesRaw = current.joined(separator: "||")
    }

    private func clearRecentSearches() {
        recentSearchesRaw = ""
    }

    private func openWorkReference(_ ref: FfiWorkReference) {
        let rawKey = ref.sourceKey.hasPrefix("plugin:") ? String(ref.sourceKey.dropFirst("plugin:".count)) : ref.sourceKey
        if let plugin = PluginSourceBridge.findPlugin(rawKey, in: auroraCore.plugins) {
            let domain = PluginSourceBridge.pluginDomain(for: plugin)
            if domain == .comic, let onSelectComic {
                let item = ComicItem(
                    id: ref.workId,
                    sourceId: "plugin:\(plugin.key)",
                    title: "\(plugin.name) #\(ref.workId)",
                    author: plugin.name,
                    coverUrl: ""
                )
                onSelectComic(item)
                if !isEmbeddedInTab { onDismiss() }
                return
            }
            if domain == .forum, let onSelectForumPost {
                let boardFid = ForumSourceCatalog.pluginBoards.first(where: { $0.id == "plugin:\(plugin.key)" })?.fid ?? ForumSourceCatalog.pluginFidBase
                let post = ForumPostItem(
                    id: ref.workId,
                    fid: boardFid,
                    boardName: plugin.name,
                    title: "\(plugin.name) #\(ref.workId)",
                    author: plugin.name,
                    threadUrl: PluginSourceBridge.encodePluginURL(pluginKey: plugin.key, workId: ref.workId, rawUrl: nil, homepage: plugin.homepage)
                )
                onSelectForumPost(post)
                if !isEmbeddedInTab { onDismiss() }
                return
            }
            if domain == .video {
                let video = VideoItem(
                    id: "plugin:\(plugin.key):\(ref.workId)",
                    title: "\(plugin.name) #\(ref.workId)",
                    subtitle: plugin.name,
                    coverUrl: "",
                    playbackUrl: PluginSourceBridge.encodePluginURL(pluginKey: plugin.key, workId: ref.workId, rawUrl: nil, homepage: plugin.homepage),
                    duration: "",
                    tags: [],
                    category: plugin.category,
                    sourceName: plugin.name
                )
                onPlayVideo(video)
                if !isEmbeddedInTab { onDismiss() }
                return
            }
        }
        query = ref.workId
        submitSearch()
    }

    private func submitSearch() {
        searchTask?.cancel()
        let submittedQuery = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !submittedQuery.isEmpty else { return }
        selectedSourceFilter = Self.allSourceToken
        addRecentSearch(submittedQuery)
        switch activeScope {
        case .video:
            aggregateEngine.start(
                query: submittedQuery,
                domainFilter: .video,
                excludedKeys: auroraCore.aggregateExcluded
            )
        case .comic:
            comicDebounceTask?.cancel()
            lastSubmittedComicQuery = submittedQuery
            isSearchingComics = true
            comicSearchError = nil
            comicSearchResults = []
            let nativeSource = comicRepo.currentSource
            let pluginComicSources = ComicSourceCatalog.pluginComicSources.filter {
                guard let key = $0.pluginKey else { return false }
                return PluginSourceBridge.findPlugin(key, in: auroraCore.plugins)?.hasSearch == true
            }
            let targets = [nativeSource] + pluginComicSources.filter { $0.id != nativeSource.id }
            searchTask = Task {
                var merged: [ComicItem] = []
                var seen = Set<String>()
                var firstError: String?
                await withTaskGroup(of: Result<[ComicItem], Error>.self) { group in
                    for src in targets {
                        group.addTask { [comicRepo] in
                            do {
                                let res = try await comicRepo.searchComics(query: submittedQuery, source: src, page: 1)
                                return .success(res)
                            } catch {
                                return .failure(error)
                            }
                        }
                    }
                    for await outcome in group {
                        if Task.isCancelled { return }
                        switch outcome {
                        case .success(let list):
                            for item in list where seen.insert("\(item.sourceId):\(item.id)").inserted {
                                merged.append(item)
                            }
                            await MainActor.run {
                                self.comicSearchResults = merged
                            }
                        case .failure(let err):
                            if firstError == nil { firstError = err.localizedDescription }
                        }
                    }
                }
                guard !Task.isCancelled else { return }
                await MainActor.run {
                    self.comicSearchResults = merged
                    self.comicSearchError = merged.isEmpty ? firstError : nil
                    self.isSearchingComics = false
                }
            }
        case .live:
            if liveRepo.liveStreams.isEmpty {
                liveRepo.loadStreams()
            }
        case .forum:
            if forumRepo.posts.isEmpty {
                forumRepo.loadPosts()
            }
            let pluginBoards = ForumSourceCatalog.pluginBoards.filter {
                ForumSourceCatalog.plugin(forFid: $0.fid)?.hasSearch == true
            }
            guard !pluginBoards.isEmpty else { return }
            isSearchingForum = true
            forumSearchResults = []
            searchTask = Task {
                var merged: [ForumPostItem] = []
                var seen = Set<String>()
                await withTaskGroup(of: [ForumPostItem].self) { group in
                    for board in pluginBoards {
                        group.addTask { [forumRepo] in
                            (try? await forumRepo.searchPluginBoard(fid: board.fid, query: submittedQuery)) ?? []
                        }
                    }
                    for await list in group {
                        if Task.isCancelled { return }
                        for post in list where seen.insert(post.compositeID).inserted {
                            merged.append(post)
                        }
                        await MainActor.run {
                            self.forumSearchResults = merged
                        }
                    }
                }
                guard !Task.isCancelled else { return }
                await MainActor.run {
                    self.isSearchingForum = false
                }
            }
        }
    }
}

private struct SearchSourceExclusionSheet: View {
    let excludedKeys: Set<String>
    let onToggle: (String) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                ForEach(UnifiedSourceRegistry.allSources()) { src in
                    Toggle(
                        "\(src.name) (\(src.domain.rawValue))",
                        isOn: Binding(
                            get: { !excludedKeys.contains(src.key) },
                            set: { _ in onToggle(src.key) }
                        )
                    )
                    .tint(AuroraColor.brandSolid)
                }
            }
            .navigationTitle("search.manage_sources".localized)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("common.done".localized) { dismiss() }
                }
            }
        }
    }
}
