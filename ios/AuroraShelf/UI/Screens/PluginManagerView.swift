import SwiftUI

public struct PluginManagerView: View {
    @ObservedObject private var core = AuroraCoreManager.shared
    @State private var isCheckingUpdates = false
    @State private var statusMessage: String?
    @State private var updateCandidates: [PluginUpdateCandidateInfo] = []
    @State private var updatesIncomplete = false
    @State private var showUpdatesSheet = false
    @State private var showAddRepoSheet = false
    @State private var settingsTarget: InstalledPluginInfo?
    @State private var webSessionTarget: InstalledPluginInfo?
    @State private var uninstallTarget: InstalledPluginInfo?

    public init() {}

    public var body: some View {
        List {
            Section {
                VStack(alignment: .leading, spacing: 10) {
                    HStack(spacing: 10) {
                        Image(systemName: "puzzlepiece.extension.fill")
                            .font(.title3)
                            .foregroundStyle(AuroraColor.brandLabel)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(core.isReady ? "plugins.installed_count".localized(core.plugins.count) : "plugins.initializing".localized)
                                .font(.headline)
                                .foregroundStyle(AuroraColor.textPrimary)
                            Text("plugins.dual_channel_hint".localized)
                                .font(.caption)
                                .foregroundStyle(AuroraColor.textSecondary)
                        }
                    }

                    HStack(spacing: 10) {
                        Button {
                            checkUpdates()
                        } label: {
                            HStack(spacing: 6) {
                                if isCheckingUpdates {
                                    ProgressView().controlSize(.small)
                                } else {
                                    Image(systemName: "arrow.triangle.2.circlepath")
                                }
                                Text("plugins.check_updates".localized)
                            }
                            .frame(minHeight: AuroraMetrics.minTouchTarget - 8)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(AuroraColor.brandSolid)
                        .disabled(!core.isReady || isCheckingUpdates)

                        Button {
                            showAddRepoSheet = true
                        } label: {
                            Label("plugins.add_repo".localized, systemImage: "plus")
                                .frame(minHeight: AuroraMetrics.minTouchTarget - 8)
                        }
                        .buttonStyle(.bordered)
                        .disabled(!core.isReady)
                    }

                    if let statusMessage {
                        Text(statusMessage)
                            .font(.caption)
                            .foregroundStyle(AuroraColor.brandLabel)
                    }
                }
                .padding(.vertical, 4)
            }

            Section {
                Toggle(isOn: Binding(
                    get: { core.adultConfirmed },
                    set: { core.setAdultConfirmed($0) }
                )) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("plugins.adult_consent_title".localized)
                            .font(.body)
                        Text("plugins.adult_consent_desc".localized)
                            .font(.caption)
                            .foregroundStyle(AuroraColor.textSecondary)
                    }
                }
                .tint(AuroraColor.brandSolid)
            }

            Section("plugins.section_installed".localized) {
                if core.plugins.isEmpty {
                    Text(core.isReady ? "plugins.empty".localized : "plugins.loading".localized)
                        .font(.subheadline)
                        .foregroundStyle(AuroraColor.textSecondary)
                } else {
                    ForEach(core.plugins) { plugin in
                        VStack(alignment: .leading, spacing: 8) {
                            HStack(spacing: 12) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(plugin.name)
                                        .font(.headline)
                                    Text("\(plugin.key) · v\(plugin.version)")
                                        .font(.caption)
                                        .foregroundStyle(AuroraColor.textSecondary)
                                }
                                Spacer()
                                Toggle("", isOn: Binding(
                                    get: { plugin.enabled },
                                    set: { core.setPluginEnabled(key: plugin.key, enabled: $0) }
                                ))
                                .labelsHidden()
                                .tint(AuroraColor.brandSolid)
                            }

                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 6) {
                                    Text("\(originLabel(for: plugin.origin)) · \(plugin.type)")
                                        .font(.caption2.weight(.medium))
                                        .foregroundStyle(AuroraColor.textSecondary)
                                        .padding(.horizontal, 8)
                                        .padding(.vertical, 3)
                                        .background(AuroraColor.surfaceHigh, in: Capsule())
                                    if plugin.hasSearch {
                                        Text("plugins.cap_search".localized)
                                            .font(.caption2.weight(.medium))
                                            .foregroundStyle(AuroraColor.brandLabel)
                                            .padding(.horizontal, 8)
                                            .padding(.vertical, 3)
                                            .background(AuroraColor.brand.opacity(0.14), in: Capsule())
                                    }
                                    if plugin.hasSubscriptionUpdates {
                                        Text("plugins.cap_subscriptions".localized)
                                            .font(.caption2.weight(.medium))
                                            .foregroundStyle(AuroraColor.brandLabel)
                                            .padding(.horizontal, 8)
                                            .padding(.vertical, 3)
                                            .background(AuroraColor.brand.opacity(0.14), in: Capsule())
                                    }
                                }
                            }

                            if !plugin.description.isEmpty {
                                Text(plugin.description)
                                    .font(.caption)
                                    .foregroundStyle(AuroraColor.textSecondary)
                            }

                            HStack(spacing: 8) {
                                Button("plugins.site_settings".localized) {
                                    settingsTarget = plugin
                                }
                                .buttonStyle(.bordered)
                                .controlSize(.small)
                                .frame(minHeight: AuroraMetrics.minTouchTarget - 8)

                                if !plugin.domains.isEmpty {
                                    Button("plugins.verify_login".localized) {
                                        webSessionTarget = plugin
                                    }
                                    .buttonStyle(.bordered)
                                    .controlSize(.small)
                                    .frame(minHeight: AuroraMetrics.minTouchTarget - 8)
                                }

                                Spacer()

                                Button(role: .destructive) {
                                    uninstallTarget = plugin
                                } label: {
                                    Image(systemName: "trash")
                                        .frame(minWidth: AuroraMetrics.minTouchTarget - 8, minHeight: AuroraMetrics.minTouchTarget - 8)
                                }
                                .buttonStyle(.borderless)
                                .accessibilityLabel("plugins.uninstall".localized)
                            }
                        }
                        .padding(.vertical, 4)
                    }
                }
            }
        }
        .listStyle(.insetGrouped)
        .scrollContentBackground(.hidden)
        .background(AuroraColor.canvas.ignoresSafeArea())
        .navigationTitle("plugins.title".localized)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .sheet(isPresented: $showUpdatesSheet) {
            PluginUpdatesSheet(
                candidates: $updateCandidates,
                incomplete: updatesIncomplete,
                onStatus: { statusMessage = $0 }
            )
        }
        .sheet(isPresented: $showAddRepoSheet) {
            AddThirdPartyRepoSheet(onStatus: { statusMessage = $0 })
        }
        .sheet(item: $settingsTarget) { plugin in
            PluginSiteSettingsSheet(
                plugin: plugin,
                onOpenWebSession: {
                    settingsTarget = nil
                    webSessionTarget = plugin
                },
                onStatus: { statusMessage = $0 }
            )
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
                    statusMessage = "plugins.session_synced".localized(plugin.name, count)
                }
            )
        }
        .confirmationDialog(
            "plugins.uninstall_confirm_title".localized(uninstallTarget?.name ?? ""),
            isPresented: Binding(
                get: { uninstallTarget != nil },
                set: { if !$0 { uninstallTarget = nil } }
            ),
            titleVisibility: .visible
        ) {
            if let target = uninstallTarget {
                Button("plugins.uninstall".localized, role: .destructive) {
                    Task {
                        let withdraw = target.origin == "builtin" || target.origin == "bundled" || target.origin == "official"
                        let res = await core.uninstallPlugin(key: target.key, markWithdrawn: withdraw)
                        switch res {
                        case .success:
                            statusMessage = "plugins.uninstalled".localized(target.name)
                        case .failure(let err):
                            statusMessage = err.localizedDescription
                        }
                        uninstallTarget = nil
                    }
                }
            }
            Button("common.cancel".localized, role: .cancel) { uninstallTarget = nil }
        }
    }

    private func originLabel(for origin: String) -> String {
        switch origin {
        case "builtin", "bundled":
            return "plugins.origin_builtin".localized
        case "official":
            return "plugins.origin_official".localized
        default:
            return "plugins.origin_third_party".localized
        }
    }

    private func checkUpdates() {
        isCheckingUpdates = true
        statusMessage = nil
        Task {
            let res = await core.checkOfficialUpdates()
            isCheckingUpdates = false
            switch res {
            case .success(let (list, incomplete)):
                updateCandidates = list
                updatesIncomplete = incomplete
                showUpdatesSheet = true
            case .failure(let err):
                statusMessage = err.localizedDescription
            }
        }
    }
}

private struct PluginUpdatesSheet: View {
    @Binding var candidates: [PluginUpdateCandidateInfo]
    let incomplete: Bool
    let onStatus: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var isInstalling = false

    var body: some View {
        NavigationStack {
            List {
                if incomplete {
                    Text("plugins.partial_channel_warning".localized)
                        .font(.caption)
                        .foregroundStyle(AuroraColor.warning)
                }
                if candidates.isEmpty {
                    Text("plugins.up_to_date".localized)
                        .foregroundStyle(AuroraColor.textSecondary)
                } else {
                    ForEach(candidates) { item in
                        VStack(alignment: .leading, spacing: 6) {
                            Text("\(item.name) · \(item.channel)")
                                .font(.headline)
                            Text(item.withdrawn ? "plugins.withdrawn".localized : "v\(item.currentVersion) → v\(item.newVersion)")
                                .font(.caption)
                                .foregroundStyle(AuroraColor.textSecondary)
                            if !item.withdrawn {
                                Text("SHA-256: \(String(item.sha256.prefix(16)))…")
                                    .font(.caption2)
                                    .foregroundStyle(AuroraColor.textTertiary)
                                if item.compatible {
                                    Button("plugins.verify_install".localized) {
                                        isInstalling = true
                                        Task {
                                            let res = await AuroraCoreManager.shared.previewAndInstall(
                                                urls: item.downloadUrls,
                                                expectedSha256: item.sha256.isEmpty ? nil : item.sha256,
                                                repositoryUrl: nil,
                                                origin: "official"
                                            )
                                            isInstalling = false
                                            switch res {
                                            case .success(let label):
                                                onStatus("plugins.installed_ok".localized(label))
                                                candidates.removeAll { $0.key == item.key }
                                            case .failure(let err):
                                                onStatus(err.localizedDescription)
                                            }
                                        }
                                    }
                                    .buttonStyle(.borderedProminent)
                                    .tint(AuroraColor.brandSolid)
                                    .disabled(isInstalling)
                                } else {
                                    Text("plugins.incompatible".localized)
                                        .font(.caption)
                                        .foregroundStyle(.red)
                                }
                            }
                        }
                        .padding(.vertical, 4)
                    }
                }
            }
            .navigationTitle("plugins.updates_title".localized)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("common.done".localized) { dismiss() }
                }
            }
        }
    }
}

private struct AddThirdPartyRepoSheet: View {
    let onStatus: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var repoUrl = ""
    @State private var entries: [ThirdPartyRepoEntry] = []
    @State private var errorText: String?
    @State private var isLoading = false

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("https://example.com/plugins/index.json", text: $repoUrl)
                        .keyboardType(.URL)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Button("plugins.fetch_repo".localized) {
                        isLoading = true
                        errorText = nil
                        let target = repoUrl.trimmingCharacters(in: .whitespacesAndNewlines)
                        Task {
                            let res = await AuroraCoreManager.shared.fetchThirdPartyRepo(repoUrl: target)
                            isLoading = false
                            switch res {
                            case .success(let list):
                                entries = list
                            case .failure(let err):
                                errorText = err.localizedDescription
                            }
                        }
                    }
                    .disabled(isLoading || !repoUrl.trimmingCharacters(in: .whitespacesAndNewlines).hasPrefix("https://"))
                    if let errorText {
                        Text(errorText).font(.caption).foregroundStyle(.red)
                    }
                }
                if !entries.isEmpty {
                    Section {
                        ForEach(entries) { entry in
                            VStack(alignment: .leading, spacing: 6) {
                                Text("\(entry.name) v\(entry.version)").font(.headline)
                                if !entry.description.isEmpty {
                                    Text(entry.description).font(.caption).foregroundStyle(AuroraColor.textSecondary)
                                }
                                Button("plugins.verify_install".localized) {
                                    isLoading = true
                                    Task {
                                        let res = await AuroraCoreManager.shared.previewAndInstall(
                                            urls: [entry.url],
                                            expectedSha256: entry.sha256.isEmpty ? nil : entry.sha256,
                                            repositoryUrl: repoUrl.trimmingCharacters(in: .whitespacesAndNewlines),
                                            origin: "third_party"
                                        )
                                        isLoading = false
                                        switch res {
                                        case .success(let label):
                                            onStatus("plugins.installed_ok".localized(label))
                                            dismiss()
                                        case .failure(let err):
                                            errorText = err.localizedDescription
                                        }
                                    }
                                }
                                .buttonStyle(.borderedProminent)
                                .tint(AuroraColor.brandSolid)
                                .disabled(isLoading)
                            }
                            .padding(.vertical, 4)
                        }
                    }
                }
            }
            .navigationTitle("plugins.add_repo".localized)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("common.close".localized) { dismiss() }
                }
            }
        }
    }
}

private struct PluginSiteSettingsSheet: View {
    let plugin: InstalledPluginInfo
    let onOpenWebSession: () -> Void
    let onStatus: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var userAgent: String = ""
    @State private var headersJson: String = ""
    @State private var cookieHeader: String = ""
    @State private var errorText: String?

    var body: some View {
        NavigationStack {
            Form {
                Section("plugins.site_headers".localized) {
                    TextField("User-Agent", text: $userAgent)
                        .autocorrectionDisabled()
                    TextField("{\"Accept-Language\":\"zh-CN\"}", text: $headersJson, axis: .vertical)
                        .lineLimit(2...5)
                        .autocorrectionDisabled()
                }
                Section("plugins.cookies".localized) {
                    TextField("key1=val1; key2=val2", text: $cookieHeader, axis: .vertical)
                        .lineLimit(2...4)
                        .autocorrectionDisabled()
                    Button("plugins.clear_cookies".localized, role: .destructive) {
                        let res = AuroraCoreManager.shared.clearSiteCookies(key: plugin.key)
                        if case .success = res {
                            onStatus("plugins.cookies_cleared".localized(plugin.name))
                        }
                    }
                    if !plugin.domains.isEmpty {
                        Button("plugins.verify_login".localized) { onOpenWebSession() }
                    }
                }
                if let errorText {
                    Section {
                        Text(errorText).font(.caption).foregroundStyle(.red)
                    }
                }
            }
            .navigationTitle(plugin.name)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("common.cancel".localized) { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("common.save".localized) {
                        var payload: [String: String] = [:]
                        if !userAgent.trimmingCharacters(in: .whitespaces).isEmpty {
                            payload["siteUserAgent"] = userAgent.trimmingCharacters(in: .whitespaces)
                        }
                        if !headersJson.trimmingCharacters(in: .whitespaces).isEmpty {
                            payload["siteRequestHeaders"] = headersJson.trimmingCharacters(in: .whitespaces)
                        }
                        let raw = (try? JSONSerialization.data(withJSONObject: payload))
                            .flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
                        if case .failure(let err) = AuroraCoreManager.shared.savePluginSettings(key: plugin.key, settingsJson: raw) {
                            errorText = err.localizedDescription
                            return
                        }
                        let trimmedCookie = cookieHeader.trimmingCharacters(in: .whitespacesAndNewlines)
                        if !trimmedCookie.isEmpty {
                            let url = plugin.homepage.isEmpty
                                ? (plugin.domains.first.map { "https://\($0)" } ?? "")
                                : plugin.homepage
                            if !url.isEmpty,
                               case .failure(let err) = AuroraCoreManager.shared.importSiteCookies(
                                   key: plugin.key,
                                   siteUrl: url,
                                   cookieHeader: trimmedCookie
                               ) {
                                errorText = err.localizedDescription
                                return
                            }
                        }
                        onStatus("plugins.saved".localized(plugin.name))
                        dismiss()
                    }
                }
            }
            .onAppear {
                let raw = AuroraCoreManager.shared.getPluginSettings(key: plugin.key)
                if let data = raw.data(using: .utf8),
                   let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                    userAgent = (obj["siteUserAgent"] as? String) ?? ""
                    headersJson = (obj["siteRequestHeaders"] as? String) ?? ""
                }
            }
        }
    }
}
