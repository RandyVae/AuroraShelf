import SwiftUI

private struct BlockPresetModel: Identifiable {
    let id: String
    let label: String
    let entries: [String]
    let strongEntries: [String]
    var enabled: Bool
    var strongEnabled: Bool
    var titleEnabled: Bool
}

private struct BlockConfigModel {
    var blockedTags: [String] = []
    var blockedAuthors: [String] = []
    var matchTitlesForPlain: Bool = true
    var presets: [BlockPresetModel] = []

    static func parse(from rawJson: String) -> BlockConfigModel {
        guard let data = rawJson.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return BlockConfigModel()
        }
        let tags = ((obj["blockedTags"] as? [String]) ?? []).filter { !$0.isEmpty }
        let authors = ((obj["blockedAuthors"] as? [String]) ?? []).filter { !$0.isEmpty }
        let matchTitles = (obj["matchTitlesForPlain"] as? Bool) ?? true
        let presetArr = (obj["presets"] as? [[String: Any]]) ?? []
        let presets = presetArr.map { p in
            BlockPresetModel(
                id: (p["id"] as? String) ?? "",
                label: (p["label"] as? String) ?? "",
                entries: (p["entries"] as? [String]) ?? [],
                strongEntries: (p["strongEntries"] as? [String]) ?? [],
                enabled: (p["enabled"] as? Bool) ?? false,
                strongEnabled: (p["strongEnabled"] as? Bool) ?? false,
                titleEnabled: (p["titleEnabled"] as? Bool) ?? false
            )
        }
        return BlockConfigModel(
            blockedTags: tags,
            blockedAuthors: authors,
            matchTitlesForPlain: matchTitles,
            presets: presets
        )
    }

    func toJsonString() -> String {
        let presetsJson: [[String: Any]] = presets.map { p in
            [
                "id": p.id,
                "label": p.label,
                "entries": p.entries,
                "strongEntries": p.strongEntries,
                "enabled": p.enabled,
                "strongEnabled": p.strongEnabled,
                "titleEnabled": p.titleEnabled,
            ]
        }
        let obj: [String: Any] = [
            "blockedTags": blockedTags,
            "blockedAuthors": blockedAuthors,
            "matchTitlesForPlain": matchTitlesForPlain,
            "aliases": [String: [String]](),
            "presets": presetsJson,
        ]
        guard let data = try? JSONSerialization.data(withJSONObject: obj),
              let raw = String(data: data, encoding: .utf8) else {
            return "{}"
        }
        return raw
    }
}

public struct ContentFilterView: View {
    @ObservedObject private var core = AuroraCoreManager.shared
    @State private var config: BlockConfigModel = .init()
    @State private var newRule: String = ""
    @State private var statusMessage: String?

    public init() {}

    public var body: some View {
        List {
            Section {
                Text("filter.syntax_hint".localized)
                    .font(.caption)
                    .foregroundStyle(AuroraColor.textSecondary)
                Toggle("filter.match_titles".localized, isOn: Binding(
                    get: { config.matchTitlesForPlain },
                    set: { next in
                        config.matchTitlesForPlain = next
                        persist()
                    }
                ))
                .tint(AuroraColor.brandSolid)
                if let statusMessage {
                    Text(statusMessage)
                        .font(.caption)
                        .foregroundStyle(AuroraColor.brandLabel)
                }
            }

            Section("filter.presets".localized) {
                ForEach(config.presets.indices, id: \.self) { idx in
                    let preset = config.presets[idx]
                    VStack(alignment: .leading, spacing: 6) {
                        Toggle(isOn: Binding(
                            get: { config.presets[idx].enabled },
                            set: { next in
                                config.presets[idx].enabled = next
                                persist()
                            }
                        )) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(preset.label).font(.body.weight(.semibold))
                                Text("filter.preset_counts".localized(preset.entries.count, preset.strongEntries.count))
                                    .font(.caption)
                                    .foregroundStyle(AuroraColor.textSecondary)
                            }
                        }
                        .tint(AuroraColor.brandSolid)

                        if config.presets[idx].enabled && !preset.strongEntries.isEmpty {
                            Toggle("filter.strong_mode".localized, isOn: Binding(
                                get: { config.presets[idx].strongEnabled },
                                set: { next in
                                    config.presets[idx].strongEnabled = next
                                    persist()
                                }
                            ))
                            .font(.subheadline)
                            .tint(AuroraColor.brandSolid)
                        }
                    }
                    .padding(.vertical, 2)
                }
            }

            Section("filter.custom_rules".localized) {
                HStack(spacing: 8) {
                    TextField("filter.add_placeholder".localized, text: $newRule)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                    Button("filter.add".localized) {
                        let trimmed = newRule.trimmingCharacters(in: .whitespacesAndNewlines)
                        guard !trimmed.isEmpty, !config.blockedTags.contains(trimmed) else { return }
                        config.blockedTags.append(trimmed)
                        newRule = ""
                        persist()
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(AuroraColor.brandSolid)
                    .disabled(newRule.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
                .listRowSeparator(.hidden)

                if config.blockedTags.isEmpty {
                    Text("filter.custom_empty".localized)
                        .font(.caption)
                        .foregroundStyle(AuroraColor.textSecondary)
                        .listRowSeparator(.hidden)
                } else {
                    ForEach(config.blockedTags, id: \.self) { rule in
                        Text(rule)
                    }
                    .onDelete { offsets in
                        config.blockedTags.remove(atOffsets: offsets)
                        persist()
                    }
                }
            }
        }
        .listStyle(.insetGrouped)
        .scrollContentBackground(.hidden)
        .background(AuroraColor.canvas.ignoresSafeArea())
        .navigationTitle("filter.title".localized)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .onAppear {
            config = BlockConfigModel.parse(from: AuroraCoreManager.shared.getBlockRulesJson())
        }
        .onChange(of: core.isReady) { _, ready in
            if ready {
                config = BlockConfigModel.parse(from: AuroraCoreManager.shared.getBlockRulesJson())
            }
        }
    }

    private func persist() {
        let res = AuroraCoreManager.shared.saveBlockRulesJson(config.toJsonString())
        if case .success = res {
            statusMessage = "filter.saved".localized
        } else if case .failure(let err) = res {
            statusMessage = err.localizedDescription
        }
    }
}
