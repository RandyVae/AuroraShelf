import SwiftUI

public struct DiscoveryPlazaView: View {
    @ObservedObject private var core = AuroraCoreManager.shared
    @State private var selectedType = "all"
    @State private var activePlugin: InstalledPluginInfo?
    @State private var searchText = ""
    @State private var items: [[String: Any]] = []
    @State private var isLoading = false
    @State private var statusMessage: String?

    private let types: [(String, String)] = [
        ("all", "All"),
        ("video", "Video"),
        ("comic", "Comic"),
        ("article", "Article"),
        ("voice", "Voice"),
        ("novel", "Novel"),
        ("game", "Game"),
        ("tavern", "Tavern"),
    ]

    public init() {}

    private var filteredPlugins: [InstalledPluginInfo] {
        let base = core.plugins.filter { !$0.metadataOnly && !$0.reverseSearchOnly && $0.enabled }
        return selectedType == "all" ? base : base.filter { $0.type == selectedType }
    }

    public var body: some View {
        VStack(spacing: 8) {
            if activePlugin == nil {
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
                    Button {
                        activePlugin = plugin
                        Task { await loadFeed(for: plugin) }
                    } label: {
                        HStack(spacing: 12) {
                            Image(systemName: "safari.fill")
                                .font(.title3)
                                .foregroundStyle(AuroraColor.brandLabel)
                                .frame(width: 32)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(plugin.name).font(.headline).foregroundStyle(AuroraColor.textPrimary)
                                Text("\(plugin.type) · \(plugin.category) · v\(plugin.version)")
                                    .font(.caption)
                                    .foregroundStyle(AuroraColor.brandLabel)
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
            } else if let plugin = activePlugin {
                HStack {
                    Button {
                        activePlugin = nil
                        items = []
                    } label: {
                        Label("plaza.switch_source".localized, systemImage: "chevron.left")
                    }
                    Spacer()
                    if let msg = statusMessage {
                        Text(msg).font(.caption).foregroundStyle(AuroraColor.textSecondary)
                    }
                }
                .padding(.horizontal)

                if plugin.hasSearch {
                    HStack {
                        TextField("search.placeholder".localized, text: $searchText)
                            .textFieldStyle(.roundedBorder)
                        Button {
                            Task { await runSearch(for: plugin) }
                        } label: {
                            Image(systemName: "magnifyingglass")
                                .frame(minWidth: 44, minHeight: 44)
                        }
                    }
                    .padding(.horizontal)
                }

                List {
                    if isLoading { ProgressView() }
                    ForEach(Array(items.enumerated()), id: \.offset) { _, row in
                        let title = (row["title"] as? String) ?? (row["id"] as? String) ?? ""
                        let author = (row["author"] as? String) ?? ""
                        NavigationLink {
                            Phase3And4ViewerView(plugin: plugin, item: row)
                        } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(title).font(.subheadline.weight(.semibold))
                                if !author.isEmpty {
                                    Text(author).font(.caption).foregroundStyle(AuroraColor.textSecondary)
                                }
                            }
                            .frame(minHeight: 44)
                        }
                    }
                }
            }
        }
        .navigationTitle(activePlugin?.name ?? "plaza.title".localized)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
    }

    private func loadFeed(for plugin: InstalledPluginInfo) async {
        isLoading = true
        statusMessage = nil
        defer { isLoading = false }
        do {
            let args = try JSONSerialization.data(withJSONObject: ["", ["page": 1]])
            let res = try await core.browsePlugin(key: plugin.key, method: "feed", argsJson: String(data: args, encoding: .utf8) ?? "[]")
            if (res["ok"] as? Bool) == true,
               let val = res["value"] as? [String: Any],
               let rows = val["items"] as? [[String: Any]] {
                items = rows
                statusMessage = "\(rows.count) items"
            } else {
                items = []
                statusMessage = (res["error"] as? [String: Any])?["message"] as? String
            }
        } catch {
            items = []
            statusMessage = error.localizedDescription
        }
    }

    private func runSearch(for plugin: InstalledPluginInfo) async {
        isLoading = true
        defer { isLoading = false }
        do {
            let args = try JSONSerialization.data(withJSONObject: [["keyword": searchText, "page": 1]])
            let res = try await core.browsePlugin(key: plugin.key, method: "search", argsJson: String(data: args, encoding: .utf8) ?? "[]")
            if (res["ok"] as? Bool) == true,
               let val = res["value"] as? [String: Any],
               let rows = val["items"] as? [[String: Any]] {
                items = rows
                statusMessage = "\(rows.count) results"
            }
        } catch {
            statusMessage = error.localizedDescription
        }
    }
}
