import PhotosUI
import SwiftUI
import UIKit

public struct ReverseSearchSheetView: View {
    public let onSearchKeyword: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var core = AuroraCoreManager.shared

    @State private var selectedItem: PhotosPickerItem?
    @State private var isRunning = false
    @State private var errorMessage: String?
    @State private var engineResults: [[String: Any]] = []

    public init(onSearchKeyword: @escaping (String) -> Void) {
        self.onSearchKeyword = onSearchKeyword
    }

    public var body: some View {
        NavigationStack {
            List {
                Section {
                    Text("rsearch.desc".localized)
                        .font(.footnote)
                        .foregroundStyle(AuroraColor.textSecondary)

                    let running = isRunning
                    PhotosPicker(selection: $selectedItem, matching: .images) {
                        HStack {
                            Spacer()
                            if running {
                                ProgressView()
                            } else {
                                Label("rsearch.pick_image".localized, systemImage: "photo.on.rectangle.angled")
                                    .font(.headline)
                            }
                            Spacer()
                        }
                        .frame(minHeight: 44)
                    }
                    .disabled(isRunning)

                    if let err = errorMessage {
                        Text(err).font(.footnote).foregroundStyle(.red)
                    }
                }

                ForEach(Array(engineResults.enumerated()), id: \.offset) { _, er in
                    let rawName = (er["sourceName"] as? String) ?? ""
                    let name = rawName.isEmpty ? ((er["sourceKey"] as? String) ?? "") : rawName
                    let err = (er["error"] as? String) ?? ""
                    let items: [[String: Any]] = (er["items"] as? [[String: Any]])
                        ?? ((er["items"] as? [String: Any])?["items"] as? [[String: Any]])
                        ?? []
                    Section(name) {
                        if !err.isEmpty {
                            Text(err).font(.caption).foregroundStyle(.red)
                        } else if items.isEmpty {
                            Text("rsearch.no_match".localized).font(.caption).foregroundStyle(AuroraColor.textSecondary)
                        } else {
                            ForEach(Array(items.prefix(5).enumerated()), id: \.offset) { _, row in
                                let title = (row["title"] as? String) ?? "Unknown"
                                let kw = (row["keyword"] as? String) ?? ""
                                let urlStr = (row["url"] as? String) ?? ""
                                HStack {
                                    Text(title).font(.subheadline)
                                    Spacer()
                                    if !kw.isEmpty {
                                        Button("tab.search".localized) {
                                            onSearchKeyword(kw)
                                            dismiss()
                                        }
                                        .buttonStyle(.borderless)
                                    } else if let url = URL(string: urlStr), urlStr.hasPrefix("https://") {
                                        Link(destination: url) {
                                            Image(systemName: "safari")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle("rsearch.title".localized)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("common.close".localized) { dismiss() }
                }
            }
            .onChange(of: selectedItem) { _, next in
                guard let next else { return }
                Task { await runSearch(item: next) }
            }
        }
    }

    private func runSearch(item: PhotosPickerItem) async {
        isRunning = true
        errorMessage = nil
        defer { isRunning = false }
        guard let raw = try? await item.loadTransferable(type: Data.self),
              let uiImage = UIImage(data: raw),
              let jpegB64 = Self.stripExifResizeBase64(uiImage, maxEdge: 1280) else {
            errorMessage = "Image decode failed"
            return
        }
        let res = await core.runReverseSearchAll(imageBase64: jpegB64, mimeType: "image/jpeg")
        switch res {
        case .success(let rows): engineResults = rows
        case .failure(let err): errorMessage = err.localizedDescription
        }
    }

    private static func stripExifResizeBase64(_ image: UIImage, maxEdge: CGFloat) -> String? {
        let size = image.size
        let longest = max(size.width, size.height, 1)
        let scale = min(1, maxEdge / longest)
        let target = CGSize(width: max(1, size.width * scale), height: max(1, size.height * scale))
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let rendered = UIGraphicsImageRenderer(size: target, format: format).image { _ in
            image.draw(in: CGRect(origin: .zero, size: target))
        }
        return rendered.jpegData(compressionQuality: 0.86)?.base64EncodedString()
    }
}

public struct CrossSiteRankingsSheetView: View {
    public let onSearchKeyword: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var core = AuroraCoreManager.shared

    @State private var selectedPluginKey = ""
    @State private var selectedRankKey = ""
    @State private var isLoading = false
    @State private var errorMessage: String?
    @State private var rows: [[String: Any]] = []

    public init(onSearchKeyword: @escaping (String) -> Void) {
        self.onSearchKeyword = onSearchKeyword
    }

    private var rankPlugins: [InstalledPluginInfo] {
        core.plugins.filter { $0.hasRankings && $0.enabled }
    }

    private var activeRanks: [[String: Any]] {
        guard let plugin = rankPlugins.first(where: { $0.key == selectedPluginKey }),
              let data = plugin.rankingsJson.data(using: .utf8),
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else { return [] }
        return arr
    }

    public var body: some View {
        NavigationStack {
            VStack(spacing: 8) {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(rankPlugins) { p in
                            Button {
                                selectedPluginKey = p.key
                                selectedRankKey = ""
                            } label: {
                                Text(p.name)
                                    .font(.subheadline.weight(.medium))
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 8)
                                    .background(selectedPluginKey == p.key ? AuroraColor.brandSolid : AuroraColor.surfaceHigh, in: Capsule())
                                    .foregroundStyle(selectedPluginKey == p.key ? .white : AuroraColor.textPrimary)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal)
                }

                if activeRanks.count > 1 {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(Array(activeRanks.enumerated()), id: \.offset) { _, rd in
                                let key = (rd["key"] as? String) ?? ""
                                let label = (rd["label"] as? String) ?? key
                                Button {
                                    selectedRankKey = key
                                } label: {
                                    Text(label)
                                        .font(.caption.weight(.semibold))
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 6)
                                        .background(selectedRankKey == key ? AuroraColor.brand.opacity(0.25) : AuroraColor.surface, in: Capsule())
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.horizontal)
                    }
                }

                List {
                    if isLoading {
                        ProgressView()
                    }
                    if let err = errorMessage {
                        Text(err).foregroundStyle(.red).font(.footnote)
                    }
                    ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                        let title = (row["title"] as? String) ?? ""
                        let code = (row["workCode"] as? String) ?? ""
                        let rating = (row["rating"] as? String) ?? ""
                        let urlStr = (row["url"] as? String) ?? ""
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(title).font(.subheadline.weight(.medium))
                                let meta = [code, rating.isEmpty ? "" : "★ \(rating)"].filter { !$0.isEmpty }.joined(separator: " · ")
                                if !meta.isEmpty {
                                    Text(meta).font(.caption).foregroundStyle(AuroraColor.textSecondary)
                                }
                            }
                            Spacer()
                            Button("tab.search".localized) {
                                onSearchKeyword(code.isEmpty ? title : code)
                                dismiss()
                            }
                            .buttonStyle(.borderless)
                            if let url = URL(string: urlStr), urlStr.hasPrefix("https://") {
                                Link(destination: url) { Image(systemName: "arrow.up.right.square") }
                            }
                        }
                    }
                }
            }
            .navigationTitle("rankings.title".localized)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("common.close".localized) { dismiss() }
                }
            }
            .onAppear {
                if selectedPluginKey.isEmpty { selectedPluginKey = rankPlugins.first?.key ?? "" }
            }
            .task(id: "\(selectedPluginKey):\(selectedRankKey)") {
                guard !selectedPluginKey.isEmpty else { return }
                let rk = selectedRankKey.isEmpty ? ((activeRanks.first?["key"] as? String) ?? "") : selectedRankKey
                guard !rk.isEmpty else { return }
                if selectedRankKey != rk { selectedRankKey = rk }
                await loadRanking(pluginKey: selectedPluginKey, rankKey: rk)
            }
        }
    }

    private func loadRanking(pluginKey: String, rankKey: String) async {
        isLoading = true
        errorMessage = nil
        defer { isLoading = false }
        do {
            let args = try JSONSerialization.data(withJSONObject: [rankKey, ["page": 1]])
            let res = try await core.browsePlugin(key: pluginKey, method: "ranking", argsJson: String(data: args, encoding: .utf8) ?? "[]")
            if (res["ok"] as? Bool) == true,
               let val = res["value"] as? [String: Any],
               let items = val["items"] as? [[String: Any]] {
                rows = items
            } else {
                rows = []
                errorMessage = (res["error"] as? [String: Any])?["message"] as? String
            }
        } catch {
            rows = []
            errorMessage = error.localizedDescription
        }
    }
}
