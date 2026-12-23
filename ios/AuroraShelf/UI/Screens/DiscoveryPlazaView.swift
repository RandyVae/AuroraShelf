import SwiftUI
import UIKit

private let configOrAuthPlugins: Set<String> = [
    "alist_voice",
    "fanbox_creator",
    "x_creator",
    "myfans_creator",
    "kungal_res",
]

func pluginDefaultImageHeaders(_ plugin: InstalledPluginInfo) -> [String: String] {
    var out: [String: String] = [:]
    if let data = plugin.imageHeadersJson.data(using: .utf8),
       let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
        for (k, v) in obj {
            if let s = v as? String, !k.isEmpty, !s.isEmpty { out[k] = s }
        }
    }
    if out.isEmpty && plugin.homepage.hasPrefix("https://") {
        out["Referer"] = plugin.homepage.hasSuffix("/") ? plugin.homepage : (plugin.homepage + "/")
    }
    return out
}

struct HeaderedRemoteImage: View {
    let urlString: String
    let headers: [String: String]
    var contentMode: ContentMode = .fill

    @State private var uiImage: UIImage?
    @State private var didFail = false

    var body: some View {
        Group {
            if let img = uiImage {
                Image(uiImage: img)
                    .resizable()
                    .aspectRatio(contentMode: contentMode)
            } else if didFail {
                RoundedRectangle(cornerRadius: 8, style: .continuous)
                    .fill(AuroraColor.surfaceHigh)
                    .overlay(Image(systemName: "photo").foregroundStyle(AuroraColor.textTertiary))
            } else {
                RoundedRectangle(cornerRadius: 8, style: .continuous)
                    .fill(AuroraColor.surfaceHigh)
                    .overlay(ProgressView().controlSize(.small))
            }
        }
        .task(id: urlString) {
            await load()
        }
    }

    private func load() async {
        guard urlString.hasPrefix("https://"), let url = URL(string: urlString) else {
            didFail = true
            return
        }
        var req = URLRequest(url: url, timeoutInterval: 15)
        for (k, v) in headers {
            req.setValue(v, forHTTPHeaderField: k)
        }
        do {
            let (data, resp) = try await URLSession.shared.data(for: req)
            guard let http = resp as? HTTPURLResponse, (200..<300).contains(http.statusCode),
                  let decoded = UIImage(data: data) else {
                didFail = true
                return
            }
            uiImage = decoded
        } catch {
            didFail = true
        }
    }
}

private struct PlazaItemSelection: Identifiable, Hashable {
    let id = UUID()
    let plugin: InstalledPluginInfo
    let itemId: String
    let itemTitle: String
    let itemAuthor: String
    let itemCover: String
    let itemDescription: String

    func toDict() -> [String: Any] {
        [
            "id": itemId,
            "title": itemTitle,
            "author": itemAuthor,
            "cover": itemCover,
            "description": itemDescription,
        ]
    }
}

public struct DiscoveryPlazaView: View {
    @ObservedObject private var core = AuroraCoreManager.shared
    @State private var selectedType = "all"
    @State private var activePlugin: InstalledPluginInfo?
    @State private var selectedFeedKey = ""
    @State private var searchText = ""
    @State private var isSearchMode = false
    @State private var currentPage = 1
    @State private var hasNextPage = false
    @State private var items: [[String: Any]] = []
    @State private var isLoading = false
    @State private var statusMessage: String?
    @State private var errorCode = ""
    @State private var selectedItem: PlazaItemSelection?
    @State private var webSessionTarget: InstalledPluginInfo?
    @State private var settingsTarget: InstalledPluginInfo?

    private let types: [(String, String)] = [
        ("all", "全部"),
        ("novel", "小说"),
        ("voice", "音声"),
        ("tavern", "AI 酒馆"),
        ("game", "游戏"),
    ]

    public init() {}

    private var filteredPlugins: [InstalledPluginInfo] {
        let base = PluginSourceBridge.enabledExtensionPlugins(from: core.plugins)
            .sorted { a, b in
                let aSetup = configOrAuthPlugins.contains(a.key) ? 1 : 0
                let bSetup = configOrAuthPlugins.contains(b.key) ? 1 : 0
                if aSetup != bSetup { return aSetup < bSetup }
                if a.type != b.type { return a.type < b.type }
                return a.name < b.name
            }
        return selectedType == "all" ? base : base.filter { $0.type == selectedType }
    }

    private func feedDefs(for plugin: InstalledPluginInfo) -> [(String, String)] {
        guard let data = plugin.feedsJson.data(using: .utf8),
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
            return []
        }
        return arr.compactMap { o in
            guard let k = o["key"] as? String, !k.isEmpty else { return nil }
            let label = (o["label"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? k
            return (k, label)
        }
    }

    public var body: some View {
        VStack(spacing: 8) {
            if !core.isReady {
                ProgressView("正在初始化插件内核…")
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if activePlugin == nil {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(types, id: \.0) { key, label in
                            Button {
                                selectedType = key
                            } label: {
                                Text(label)
                                    .font(.subheadline.weight(.medium))
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 8)
                                    .background(selectedType == key ? AuroraColor.brandSolid : AuroraColor.surfaceHigh, in: Capsule())
                                    .foregroundStyle(selectedType == key ? .white : AuroraColor.textPrimary)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal)
                }

                List(filteredPlugins) { plugin in
                    let needsSetup = configOrAuthPlugins.contains(plugin.key)
                    Button {
                        let firstFeed = feedDefs(for: plugin).first?.0 ?? ""
                        selectedFeedKey = firstFeed
                        isSearchMode = false
                        searchText = ""
                        activePlugin = plugin
                        Task { await fetchItems(for: plugin, feedKey: firstFeed, page: 1, append: false, keyword: nil) }
                    } label: {
                        HStack(spacing: 12) {
                            Image(systemName: "safari.fill")
                                .font(.title3)
                                .foregroundStyle(needsSetup ? AuroraColor.textTertiary : AuroraColor.brandLabel)
                                .frame(width: 32)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(plugin.name).font(.headline).foregroundStyle(AuroraColor.textPrimary)
                                let metaPrefix = plugin.type == plugin.category ? plugin.type : "\(plugin.type) · \(plugin.category)"
                                Text(needsSetup ? "需配置或登录" : "\(metaPrefix) · v\(plugin.version)")
                                    .font(.caption)
                                    .foregroundStyle(needsSetup ? AuroraColor.textSecondary : AuroraColor.brandLabel)
                                if !plugin.description.isEmpty {
                                    Text(plugin.description)
                                        .font(.caption)
                                        .foregroundStyle(AuroraColor.textSecondary)
                                        .lineLimit(2)
                                }
                            }
                            Spacer()
                            Image(systemName: "chevron.right")
                                .font(.caption)
                                .foregroundStyle(AuroraColor.textTertiary)
                        }
                        .frame(minHeight: 44)
                    }
                }
                .listStyle(.insetGrouped)
            } else if let plugin = activePlugin {
                let feeds = feedDefs(for: plugin)
                let headers = pluginDefaultImageHeaders(plugin)

                VStack(spacing: 8) {
                    HStack {
                        Button {
                            activePlugin = nil
                            items = []
                            statusMessage = nil
                            errorCode = ""
                            isSearchMode = false
                        } label: {
                            Label("plaza.switch_source".localized, systemImage: "chevron.left")
                        }
                        Spacer()
                        if let msg = statusMessage {
                            Text(msg)
                                .font(.caption)
                                .foregroundStyle(errorCode.isEmpty ? AuroraColor.textSecondary : .red)
                                .lineLimit(2)
                        }
                    }

                    if feeds.count > 1 && !isSearchMode {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 6) {
                                ForEach(feeds, id: \.0) { fk, flabel in
                                    Button {
                                        selectedFeedKey = fk
                                        Task { await fetchItems(for: plugin, feedKey: fk, page: 1, append: false, keyword: nil) }
                                    } label: {
                                        Text(flabel)
                                            .font(.caption.weight(.semibold))
                                            .padding(.horizontal, 10)
                                            .padding(.vertical, 6)
                                            .background(selectedFeedKey == fk ? AuroraColor.brandSolid : AuroraColor.surfaceHigh, in: Capsule())
                                            .foregroundStyle(selectedFeedKey == fk ? .white : AuroraColor.textPrimary)
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                        }
                    }

                    if plugin.hasSearch {
                        HStack {
                            TextField("search.placeholder".localized, text: $searchText)
                                .textFieldStyle(.roundedBorder)
                                .onSubmit {
                                    guard !searchText.trimmingCharacters(in: .whitespaces).isEmpty else { return }
                                    isSearchMode = true
                                    Task { await fetchItems(for: plugin, feedKey: selectedFeedKey, page: 1, append: false, keyword: searchText.trimmingCharacters(in: .whitespaces)) }
                                }
                            Button {
                                guard !searchText.trimmingCharacters(in: .whitespaces).isEmpty else { return }
                                isSearchMode = true
                                Task { await fetchItems(for: plugin, feedKey: selectedFeedKey, page: 1, append: false, keyword: searchText.trimmingCharacters(in: .whitespaces)) }
                            } label: {
                                Image(systemName: "magnifyingglass")
                                    .frame(minWidth: 44, minHeight: 44)
                            }
                            .disabled(isLoading)
                        }
                    }

                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            if !plugin.domains.isEmpty {
                                Button("去验证/登录") { webSessionTarget = plugin }
                                    .buttonStyle(.bordered)
                                    .controlSize(.small)
                            }
                            Button("站点设置") { settingsTarget = plugin }
                                .buttonStyle(.bordered)
                                .controlSize(.small)
                            if plugin.hasSearch || plugin.hasSubscriptionUpdates {
                                Button("订阅此源") {
                                    let target = searchText.trimmingCharacters(in: .whitespaces).isEmpty ? plugin.name : searchText.trimmingCharacters(in: .whitespaces)
                                    let dim = (searchText.trimmingCharacters(in: .whitespaces).isEmpty ? firstSubDim(for: plugin) : "search")
                                    _ = core.upsertSubscription(source: plugin.key, dimension: dim, target: target, label: "\(plugin.name): \(target)", notify: true)
                                    statusMessage = "已加入订阅「\(plugin.name): \(target)」"
                                }
                                .buttonStyle(.bordered)
                                .controlSize(.small)
                            }
                            Button("重试") {
                                Task {
                                    if isSearchMode && !searchText.trimmingCharacters(in: .whitespaces).isEmpty {
                                        await fetchItems(for: plugin, feedKey: selectedFeedKey, page: 1, append: false, keyword: searchText.trimmingCharacters(in: .whitespaces))
                                    } else {
                                        isSearchMode = false
                                        await fetchItems(for: plugin, feedKey: selectedFeedKey, page: 1, append: false, keyword: nil)
                                    }
                                }
                            }
                            .buttonStyle(.bordered)
                            .controlSize(.small)
                        }
                    }
                }
                .padding(.horizontal)

                List {
                    if isLoading && items.isEmpty {
                        ProgressView("加载中…")
                    }
                    ForEach(Array(items.enumerated()), id: \.offset) { _, row in
                        let rowId = (row["id"] as? String) ?? ""
                        let title = ((row["title"] as? String).flatMap { $0.isEmpty ? nil : $0 }) ?? rowId
                        let author = (row["author"] as? String) ?? ""
                        let cover = (row["cover"] as? String) ?? ""
                        let desc = (row["description"] as? String) ?? ""
                        Button {
                            selectedItem = PlazaItemSelection(
                                plugin: plugin,
                                itemId: rowId,
                                itemTitle: title,
                                itemAuthor: author,
                                itemCover: cover,
                                itemDescription: desc
                            )
                        } label: {
                            HStack(spacing: 12) {
                                if cover.hasPrefix("https://") {
                                    HeaderedRemoteImage(urlString: cover, headers: headers, contentMode: .fill)
                                        .frame(width: 60, height: 80)
                                        .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                                } else {
                                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                                        .fill(AuroraColor.surfaceHigh)
                                        .frame(width: 48, height: 48)
                                        .overlay(Image(systemName: "safari").foregroundStyle(AuroraColor.brandLabel))
                                }
                                VStack(alignment: .leading, spacing: 3) {
                                    Text(title)
                                        .font(.subheadline.weight(.semibold))
                                        .foregroundStyle(AuroraColor.textPrimary)
                                        .lineLimit(2)
                                    if !author.isEmpty {
                                        Text(author).font(.caption).foregroundStyle(AuroraColor.textSecondary)
                                    }
                                    if !desc.isEmpty {
                                        Text(desc).font(.caption).foregroundStyle(AuroraColor.textTertiary).lineLimit(2)
                                    }
                                }
                                Spacer()
                                Image(systemName: "chevron.right")
                                    .font(.caption)
                                    .foregroundStyle(AuroraColor.textTertiary)
                            }
                            .frame(minHeight: 48)
                        }
                    }
                    if hasNextPage && !isLoading {
                        Button("加载更多（第 \(currentPage + 1) 页）") {
                            Task {
                                await fetchItems(
                                    for: plugin,
                                    feedKey: selectedFeedKey,
                                    page: currentPage + 1,
                                    append: true,
                                    keyword: isSearchMode ? searchText.trimmingCharacters(in: .whitespaces) : nil
                                )
                            }
                        }
                        .frame(maxWidth: .infinity, alignment: .center)
                    }
                }
                .listStyle(.insetGrouped)
            }
        }
        .navigationTitle(activePlugin?.name ?? "plaza.title".localized)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .navigationDestination(item: $selectedItem) { sel in
            Phase3And4ViewerView(plugin: sel.plugin, item: sel.toDict())
        }
        .sheet(item: $webSessionTarget) { plugin in
            let url = plugin.homepage.isEmpty
                ? (plugin.domains.first.map { "https://\($0)" } ?? "https://example.com")
                : plugin.homepage
            SiteSessionWebSheet(
                sourceKey: plugin.key,
                sourceName: plugin.name,
                initialUrl: url,
                declaredDomains: plugin.domains,
                confirmationRuleJson: plugin.confirmationRuleJson,
                onSessionSynced: { count in
                    statusMessage = "已同步 \(count) 条 Cookie，正在重试…"
                    Task { await fetchItems(for: plugin, feedKey: selectedFeedKey, page: 1, append: false, keyword: isSearchMode ? searchText : nil) }
                }
            )
        }
        .sheet(item: $settingsTarget) { plugin in
            PluginSiteSettingsSheet(
                plugin: plugin,
                onOpenWebSession: {
                    settingsTarget = nil
                    webSessionTarget = plugin
                },
                onStatus: { msg in
                    statusMessage = msg
                    Task { await fetchItems(for: plugin, feedKey: selectedFeedKey, page: 1, append: false, keyword: nil) }
                }
            )
        }
    }

    private func firstSubDim(for plugin: InstalledPluginInfo) -> String {
        guard let data = plugin.subscriptionDimensionsJson.data(using: .utf8),
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]],
              let key = arr.first?["key"] as? String, !key.isEmpty else {
            return "search"
        }
        return key
    }

    private func fetchItems(for plugin: InstalledPluginInfo, feedKey: String, page: Int, append: Bool, keyword: String?) async {
        isLoading = true
        errorCode = ""
        if !append { statusMessage = nil }
        defer { isLoading = false }
        do {
            let method: String
            let payloadObj: [Any]
            if let kw = keyword, !kw.isEmpty {
                method = "search"
                payloadObj = [["keyword": kw, "page": page]]
            } else {
                method = "feed"
                payloadObj = [feedKey, ["page": page]]
            }
            let args = try JSONSerialization.data(withJSONObject: payloadObj)
            let res = try await core.browsePlugin(key: plugin.key, method: method, argsJson: String(data: args, encoding: .utf8) ?? "[]")
            if (res["ok"] as? Bool) == true,
               let val = res["value"] as? [String: Any],
               let rows = val["items"] as? [[String: Any]] {
                items = append ? (items + rows) : rows
                currentPage = page
                hasNextPage = (val["hasNext"] as? Bool) ?? false
                statusMessage = items.isEmpty ? "暂无内容" : "已载入 \(items.count) 条"
            } else {
                let err = res["error"] as? [String: Any]
                errorCode = (err?["code"] as? String) ?? "ERROR"
                statusMessage = (err?["message"] as? String) ?? "站点暂不可达或需完成验证/登录"
                if !append {
                    items = []
                    hasNextPage = false
                }
            }
        } catch {
            errorCode = "NETWORK"
            statusMessage = error.localizedDescription
            if !append {
                items = []
                hasNextPage = false
            }
        }
    }
}
