import SwiftUI

private struct SubWorkRoute: Identifiable, Hashable {
    let id = UUID()
    let plugin: InstalledPluginInfo
    let workId: String
    let title: String
    let cover: String
}

public struct SubscriptionCenterView: View {
    @ObservedObject private var core = AuroraCoreManager.shared
    @State private var subscriptions: [[String: Any]] = []
    @State private var events: [[String: Any]] = []
    @State private var tracks: [[String: Any]] = []
    @State private var isSyncing = false
    @State private var statusMessage: String?
    @State private var showAddSheet = false
    @State private var activeWork: SubWorkRoute?
    @State private var verifyPlugin: InstalledPluginInfo?

    @State private var newSourceKey = ""
    @State private var newDimension = "search"
    @State private var newTarget = ""
    @State private var newLabel = ""

    public init() {}

    private var subSources: [InstalledPluginInfo] {
        core.plugins
            .filter { !$0.metadataOnly && !$0.reverseSearchOnly && $0.enabled && ($0.hasSubscriptionUpdates || $0.hasSearch) }
            .sorted { a, b in
                if a.hasSubscriptionUpdates != b.hasSubscriptionUpdates {
                    return a.hasSubscriptionUpdates && !b.hasSubscriptionUpdates
                }
                return a.name < b.name
            }
    }

    private func dimensionOptions(for plugin: InstalledPluginInfo?) -> [(String, String, String)] {
        guard let plugin,
              let data = plugin.subscriptionDimensionsJson.data(using: .utf8),
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
            return [("search", "关键词搜索", "输入搜索关键词")]
        }
        let parsed = arr.compactMap { o -> (String, String, String)? in
            guard let k = o["key"] as? String, !k.isEmpty else { return nil }
            let label = ((o["label"] as? String).flatMap { $0.isEmpty ? nil : $0 }) ?? k
            let hint = ((o["hint"] as? String).flatMap { $0.isEmpty ? nil : $0 }) ?? "输入订阅目标"
            return (k, label, hint)
        }
        return parsed.isEmpty ? [("search", "关键词搜索", "输入搜索关键词")] : parsed
    }

    public var body: some View {
        List {
            Section {
                HStack(spacing: 12) {
                    Button {
                        if newSourceKey.isEmpty {
                            newSourceKey = subSources.first(where: { $0.key == "danbooru_donmai" })?.key ?? subSources.first?.key ?? ""
                            newDimension = dimensionOptions(for: subSources.first(where: { $0.key == newSourceKey })).first?.0 ?? "search"
                        }
                        showAddSheet = true
                    } label: {
                        HStack(spacing: 6) {
                            Image(systemName: "plus")
                            Text("sub.add".localized)
                        }
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(.white)
                        .frame(maxWidth: .infinity, minHeight: 44)
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(!core.isReady)

                    Button {
                        Task { await runCheck() }
                    } label: {
                        if isSyncing {
                            ProgressView()
                                .frame(maxWidth: .infinity, minHeight: 44)
                        } else {
                            HStack(spacing: 6) {
                                Image(systemName: "arrow.clockwise")
                                Text("sub.check_now".localized)
                            }
                            .font(.subheadline.weight(.semibold))
                            .frame(maxWidth: .infinity, minHeight: 44)
                        }
                    }
                    .buttonStyle(.bordered)
                    .disabled(!core.isReady || isSyncing)
                }
                if let msg = statusMessage {
                    Text(msg)
                        .font(.footnote)
                        .foregroundStyle(AuroraColor.brandLabel)
                }
                if events.contains(where: { ($0["unread"] as? Bool) == true }) {
                    Button("sub.mark_all_read".localized) {
                        core.markAllSubscriptionEventsRead()
                        reload()
                    }
                    .frame(minHeight: 44)
                }
            }

            Section("\("sub.list_title".localized) (\(subscriptions.count))") {
                if subscriptions.isEmpty {
                    Text("sub.empty".localized)
                        .font(.footnote)
                        .foregroundStyle(AuroraColor.textSecondary)
                } else {
                    ForEach(Array(subscriptions.enumerated()), id: \.offset) { _, item in
                        let identity = (item["identity"] as? String) ?? ""
                        let label = ((item["label"] as? String).flatMap { $0.isEmpty ? nil : $0 }) ?? ((item["target"] as? String) ?? "")
                        let src = (item["source"] as? String) ?? ""
                        let dim = (item["dimension"] as? String) ?? ""
                        let target = (item["target"] as? String) ?? ""
                        let enabled = (item["enabled"] as? Bool) ?? true
                        let notify = (item["notify"] as? Bool) ?? true
                        let baseline = (item["baseline"] as? Bool) ?? false
                        let seenCount = (item["seenCount"] as? Int) ?? 0
                        let errCode = (item["errorCode"] as? String) ?? ""
                        let matchedPlugin = core.plugins.first(where: { $0.key == src })

                        VStack(alignment: .leading, spacing: 4) {
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(label).font(.headline)
                                    Text("\(matchedPlugin?.name ?? src) · \(dim) · \(target)")
                                        .font(.caption)
                                        .foregroundStyle(AuroraColor.textSecondary)
                                    let statusHint: String = {
                                        if !errCode.isEmpty { return "上次错误：\(errCode)" }
                                        if baseline { return "已建立基线（已收录 \(seenCount) 条现有内容）" }
                                        return "尚未执行首次检查"
                                    }()
                                    Text(statusHint)
                                        .font(.caption2)
                                        .foregroundStyle(errCode.isEmpty ? AuroraColor.brandLabel : .red)
                                }
                                Spacer()
                                Toggle("", isOn: Binding(
                                    get: { enabled },
                                    set: { next in
                                        core.setSubscriptionFlags(identity: identity, enabled: next, notify: notify)
                                        reload()
                                    }
                                ))
                                .labelsHidden()
                            }
                            if !errCode.isEmpty, let p = matchedPlugin, !p.domains.isEmpty {
                                Button("去验证/登录 \(p.name)") {
                                    verifyPlugin = p
                                }
                                .font(.caption.weight(.semibold))
                                .buttonStyle(.bordered)
                                .controlSize(.small)
                            }
                        }
                        .swipeActions {
                            Button(role: .destructive) {
                                core.deleteSubscription(identity: identity)
                                reload()
                            } label: {
                                Label("common.delete".localized, systemImage: "trash")
                            }
                        }
                    }
                }
            }

            Section("\("sub.tracks_title".localized) (\(tracks.count))") {
                ForEach(Array(tracks.enumerated()), id: \.offset) { _, tr in
                    let key = (tr["trackKey"] as? String) ?? ""
                    let src = (tr["sourceKey"] as? String) ?? ""
                    let workId = (tr["workId"] as? String) ?? ""
                    let title = ((tr["title"] as? String).flatMap { $0.isEmpty ? nil : $0 }) ?? key
                    let cover = (tr["coverUrl"] as? String) ?? ""
                    let kind = (tr["mediaKind"] as? String) ?? ""
                    let count = (tr["knownChapterCount"] as? Int) ?? 0
                    let latest = (tr["latestChapterTitle"] as? String) ?? ""
                    let unread = (tr["unreadChapters"] as? Int) ?? 0
                    let autoCache = (tr["autoCache"] as? Bool) ?? false
                    let matchedPlugin = core.plugins.first(where: { $0.key == src })

                    HStack {
                        Button {
                            guard let p = matchedPlugin else { return }
                            activeWork = SubWorkRoute(plugin: p, workId: workId, title: title, cover: cover)
                        } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(title).font(.subheadline.weight(.semibold)).foregroundStyle(AuroraColor.textPrimary)
                                let meta = [matchedPlugin?.name ?? src, kind, "\(count) 章", latest, unread > 0 ? "未读 +\(unread)" : ""]
                                    .filter { !$0.isEmpty }
                                    .joined(separator: " · ")
                                Text(meta)
                                    .font(.caption)
                                    .foregroundStyle(AuroraColor.textSecondary)
                            }
                        }
                        .buttonStyle(.plain)
                        Spacer()
                        Toggle("sub.auto_cache".localized, isOn: Binding(
                            get: { autoCache },
                            set: { next in
                                core.setLibraryTrackAutoCache(key, autoCache: next)
                                reload()
                            }
                        ))
                        .labelsHidden()
                    }
                    .swipeActions {
                        Button(role: .destructive) {
                            core.removeLibraryTrack(key)
                            reload()
                        } label: {
                            Label("common.delete".localized, systemImage: "trash")
                        }
                        if unread > 0 {
                            Button("sub.read".localized) {
                                core.markLibraryTrackRead(key)
                                reload()
                            }
                        }
                    }
                }
            }

            Section("\("sub.events_title".localized) (\(events.count))") {
                ForEach(Array(events.enumerated()), id: \.offset) { _, ev in
                    let key = (ev["eventKey"] as? String) ?? ""
                    let title = ((ev["title"] as? String).flatMap { $0.isEmpty ? nil : $0 }) ?? ""
                    let source = (ev["source"] as? String) ?? ""
                    let contentId = (ev["contentId"] as? String) ?? ""
                    let isRead = !((ev["unread"] as? Bool) ?? true)
                    let matchedPlugin = core.plugins.first(where: { $0.key == source })

                    HStack {
                        Button {
                            guard let p = matchedPlugin else { return }
                            activeWork = SubWorkRoute(plugin: p, workId: contentId, title: title, cover: "")
                        } label: {
                            HStack {
                                Image(systemName: "bell.fill")
                                    .foregroundStyle(isRead ? AuroraColor.textTertiary : AuroraColor.brandLabel)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(title)
                                        .font(.subheadline.weight(isRead ? .regular : .semibold))
                                        .foregroundStyle(AuroraColor.textPrimary)
                                    Text(matchedPlugin?.name ?? source)
                                        .font(.caption)
                                        .foregroundStyle(AuroraColor.textSecondary)
                                }
                            }
                        }
                        .buttonStyle(.plain)
                        Spacer()
                        if !isRead {
                            Button("sub.read".localized) {
                                core.markSubscriptionEventRead(key)
                                reload()
                            }
                            .buttonStyle(.borderless)
                        }
                    }
                }
            }
        }
        .navigationTitle("sub.title".localized)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .onAppear { reload() }
        .onChange(of: core.isReady) { _, ready in
            if ready { reload() }
        }
        .navigationDestination(item: $activeWork) { route in
            Phase3And4ViewerView(
                plugin: route.plugin,
                item: ["id": route.workId, "title": route.title, "cover": route.cover]
            )
        }
        .sheet(item: $verifyPlugin) { plugin in
            let url = plugin.homepage.isEmpty
                ? (plugin.domains.first.map { "https://\($0)" } ?? "https://example.com")
                : plugin.homepage
            SiteSessionWebSheet(
                sourceKey: plugin.key,
                sourceName: plugin.name,
                initialUrl: url,
                declaredDomains: plugin.domains,
                confirmationRuleJson: plugin.confirmationRuleJson,
                onSessionSynced: { _ in
                    statusMessage = "已同步 \(plugin.name) 会话，可重新点击「立即检查」"
                }
            )
        }
        .sheet(isPresented: $showAddSheet) {
            let picked = subSources.first(where: { $0.key == newSourceKey })
            let dims = dimensionOptions(for: picked)
            let activeDim = dims.first(where: { $0.0 == newDimension }) ?? dims.first!

            NavigationStack {
                Form {
                    Picker("插件源", selection: $newSourceKey) {
                        ForEach(subSources) { p in
                            Text(p.name).tag(p.key)
                        }
                    }
                    .onChange(of: newSourceKey) { _, nextKey in
                        let nextPlugin = subSources.first(where: { $0.key == nextKey })
                        newDimension = dimensionOptions(for: nextPlugin).first?.0 ?? "search"
                    }

                    Picker("订阅维度", selection: $newDimension) {
                        ForEach(dims, id: \.0) { d in
                            Text(d.1).tag(d.0)
                        }
                    }

                    TextField(activeDim.2, text: $newTarget)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    TextField("sub.label_placeholder".localized, text: $newLabel)
                }
                .navigationTitle("sub.add".localized)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("common.cancel".localized) { showAddSheet = false }
                    }
                    ToolbarItem(placement: .confirmationAction) {
                        Button("common.save".localized) {
                            let cleanTarget = newTarget.trimmingCharacters(in: .whitespacesAndNewlines)
                            guard !newSourceKey.isEmpty, !cleanTarget.isEmpty else { return }
                            _ = core.upsertSubscription(
                                source: newSourceKey,
                                dimension: activeDim.0,
                                target: cleanTarget,
                                label: newLabel.trimmingCharacters(in: .whitespaces).isEmpty
                                    ? "\(picked?.name ?? newSourceKey): \(cleanTarget)"
                                    : newLabel.trimmingCharacters(in: .whitespaces),
                                notify: true
                            )
                            newTarget = ""
                            newLabel = ""
                            showAddSheet = false
                            reload()
                        }
                    }
                }
            }
        }
    }

    private func reload() {
        subscriptions = core.listSubscriptions()
        events = core.listSubscriptionEvents()
        tracks = core.listLibraryTracks()
    }

    private func runCheck() async {
        isSyncing = true
        statusMessage = "sub.checking".localized
        let res = await core.runDueSubscriptions(forceAll: true, intervalMinutes: 60, workerId: "ios-ui")
        isSyncing = false
        reload()
        switch res {
        case .success(let obj):
            let checked = (obj["checkedSubscriptions"] as? Int) ?? 0
            let added = (obj["newEvents"] as? Int) ?? 0
            let failed = (obj["failedSubscriptions"] as? Int) ?? 0
            let trChecked = (obj["checkedTracks"] as? Int) ?? 0
            let trUpdated = (obj["updatedTracks"] as? Int) ?? 0
            var msg = "检查订阅 \(checked) 项（失败 \(failed)），新增 \(added) 条更新；追更检查 \(trChecked) 项（更新 \(trUpdated)）"
            if checked > 0 && added == 0 && failed == 0 {
                msg += "。首次检查会自动建立基线，后续新内容将弹出提醒。"
            }
            statusMessage = msg
        case .failure(let err):
            statusMessage = err.localizedDescription
        }
    }
}
