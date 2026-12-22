import SwiftUI

public struct SubscriptionCenterView: View {
    @ObservedObject private var core = AuroraCoreManager.shared
    @State private var subscriptions: [[String: Any]] = []
    @State private var events: [[String: Any]] = []
    @State private var tracks: [[String: Any]] = []
    @State private var isSyncing = false
    @State private var statusMessage: String?
    @State private var showAddSheet = false

    @State private var newSource = "jable"
    @State private var newDimension = "search"
    @State private var newTarget = ""
    @State private var newLabel = ""

    public init() {}

    public var body: some View {
        List {
            Section {
                HStack(spacing: 12) {
                    Button {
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
                    .disabled(isSyncing)
                }
                if let msg = statusMessage {
                    Text(msg)
                        .font(.footnote)
                        .foregroundStyle(AuroraColor.brandLabel)
                }
                if events.contains(where: { ($0["is_read"] as? Bool) == false }) {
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
                        let label = (item["label"] as? String) ?? (item["target"] as? String) ?? ""
                        let src = (item["source"] as? String) ?? ""
                        let dim = (item["dimension"] as? String) ?? ""
                        let target = (item["target"] as? String) ?? ""
                        let enabled = (item["enabled"] as? Bool) ?? true
                        let notify = (item["notify"] as? Bool) ?? true
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(label).font(.headline)
                                Text("\(src) · \(dim) · \(target)")
                                    .font(.caption)
                                    .foregroundStyle(AuroraColor.textSecondary)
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
                    let key = (tr["track_key"] as? String) ?? ""
                    let title = (tr["title"] as? String) ?? key
                    let kind = (tr["media_kind"] as? String) ?? ""
                    let count = (tr["known_chapter_count"] as? Int) ?? 0
                    let unread = (tr["unread_delta"] as? Int) ?? 0
                    let autoCache = (tr["auto_cache"] as? Bool) ?? false
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(title).font(.subheadline.weight(.semibold))
                            Text("\(kind) · \(count)" + (unread > 0 ? " · +\(unread)" : ""))
                                .font(.caption)
                                .foregroundStyle(AuroraColor.textSecondary)
                        }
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
                }
            }

            Section("\("sub.events_title".localized) (\(events.count))") {
                ForEach(Array(events.enumerated()), id: \.offset) { _, ev in
                    let key = (ev["event_key"] as? String) ?? ""
                    let title = (ev["title"] as? String) ?? ""
                    let source = (ev["source_key"] as? String) ?? ""
                    let isRead = (ev["is_read"] as? Bool) ?? false
                    HStack {
                        Image(systemName: "bell.fill")
                            .foregroundStyle(isRead ? AuroraColor.textTertiary : AuroraColor.brandLabel)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(title).font(.subheadline.weight(isRead ? .regular : .semibold))
                            Text(source).font(.caption).foregroundStyle(AuroraColor.textSecondary)
                        }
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
        .sheet(isPresented: $showAddSheet) {
            NavigationStack {
                Form {
                    TextField("jable / pixiv_illust / ao3_novel", text: $newSource)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    TextField("search / code / posts / work", text: $newDimension)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    TextField("sub.target_placeholder".localized, text: $newTarget)
                    TextField("sub.label_placeholder".localized, text: $newLabel)
                }
                .navigationTitle("sub.add".localized)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("common.cancel".localized) { showAddSheet = false }
                    }
                    ToolbarItem(placement: .confirmationAction) {
                        Button("common.save".localized) {
                            guard !newSource.isEmpty, !newTarget.isEmpty else { return }
                            _ = core.upsertSubscription(
                                source: newSource.trimmingCharacters(in: .whitespaces),
                                dimension: newDimension.trimmingCharacters(in: .whitespaces).isEmpty ? "search" : newDimension,
                                target: newTarget.trimmingCharacters(in: .whitespaces),
                                label: newLabel.isEmpty ? newTarget : newLabel,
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
        switch res {
        case .success(let obj):
            let checked = (obj["checked"] as? Int) ?? 0
            let added = (obj["new_events"] as? Int) ?? 0
            statusMessage = "Checked \(checked), +\(added) new"
        case .failure(let err):
            statusMessage = err.localizedDescription
        }
        reload()
    }
}
