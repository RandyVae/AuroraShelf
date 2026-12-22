import SwiftUI
import UniformTypeIdentifiers

private struct NgbakDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.data, .json] }
    var data: Data

    init(data: Data) { self.data = data }
    init(configuration: ReadConfiguration) throws {
        self.data = configuration.file.regularFileContents ?? Data()
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: data)
    }
}

public struct BackupSyncView: View {
    @ObservedObject private var core = AuroraCoreManager.shared
    @ObservedObject private var account = AccountService.shared

    @State private var passphrase = ""
    @State private var includeCookies = false
    @State private var mergeRestore = true
    @State private var statusMessage: String?
    @State private var exportDoc: NgbakDocument?
    @State private var showExporter = false
    @State private var showImporter = false

    @State private var maxSites: Double = 3
    @State private var maxTasks: Double = 2
    @State private var maxPages: Double = 4

    public init() {}

    public var body: some View {
        Form {
            Section("backup.ngbak_section".localized) {
                SecureField("backup.passphrase_hint".localized, text: $passphrase)
                Toggle("backup.include_cookies".localized, isOn: $includeCookies)
                Toggle("backup.merge_restore".localized, isOn: $mergeRestore)

                Button("backup.export_local".localized) {
                    if case .success(let data) = core.exportNgbakBytes(passphrase: passphrase, includeCookies: includeCookies) {
                        exportDoc = NgbakDocument(data: data)
                        showExporter = true
                    } else {
                        statusMessage = "Export failed"
                    }
                }
                .disabled(passphrase.count < 8)

                Button("backup.import_local".localized) {
                    showImporter = true
                }
                .disabled(passphrase.count < 8)

                if let token = account.currentBearerToken {
                    Button("backup.cloud_push".localized) {
                        Task { await pushCloud(token: token) }
                    }
                    .disabled(passphrase.count < 8)

                    Button("backup.cloud_pull".localized) {
                        Task { await pullCloud(token: token) }
                    }
                    .disabled(passphrase.count < 8)

                    Button("backup.cloud_delete".localized, role: .destructive) {
                        Task {
                            do {
                                try await core.deleteCloudBackup(bearerToken: token)
                                statusMessage = "Deleted cloud backup"
                            } catch {
                                statusMessage = error.localizedDescription
                            }
                        }
                    }
                } else {
                    Text("backup.login_required".localized)
                        .font(.caption)
                        .foregroundStyle(AuroraColor.textSecondary)
                }

                if let msg = statusMessage {
                    Text(msg).font(.footnote).foregroundStyle(AuroraColor.brandLabel)
                }
            }

            Section("backup.concurrency_title".localized) {
                Stepper("Sites: \(Int(maxSites))", value: $maxSites, in: 1...8)
                Stepper("Tasks / Site: \(Int(maxTasks))", value: $maxTasks, in: 1...8)
                Stepper("Pages / Comic: \(Int(maxPages))", value: $maxPages, in: 1...8)
                Button("common.save".localized) {
                    core.setDownloadConcurrency(sites: Int(maxSites), tasksPerSite: Int(maxTasks), pagesPerComic: Int(maxPages))
                    statusMessage = "Saved concurrency: \(Int(maxSites))/\(Int(maxTasks))/\(Int(maxPages))"
                }
            }
        }
        .navigationTitle("backup.title".localized)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .onAppear {
            let (s, t, p) = core.getDownloadConcurrency()
            maxSites = Double(s)
            maxTasks = Double(t)
            maxPages = Double(p)
        }
        .fileExporter(isPresented: $showExporter, document: exportDoc, contentType: .data, defaultFilename: "netgrey-backup.ngbak") { res in
            if case .success = res { statusMessage = "Exported .ngbak" }
        }
        .fileImporter(isPresented: $showImporter, allowedContentTypes: [.data, .json]) { res in
            if case .success(let url) = res, url.startAccessingSecurityScopedResource() {
                defer { url.stopAccessingSecurityScopedResource() }
                if let data = try? Data(contentsOf: url) {
                    switch core.importNgbakBytes(blob: data, passphrase: passphrase, merge: mergeRestore) {
                    case .success(let obj):
                        let p = (obj["restoredPlugins"] as? Int) ?? 0
                        let s = (obj["restoredSubscriptions"] as? Int) ?? 0
                        let t = (obj["restoredTracks"] as? Int) ?? 0
                        let c = (obj["restoredTavernCards"] as? Int) ?? 0
                        statusMessage = "Restored plugins=\(p) subs=\(s) tracks=\(t) cards=\(c)"
                    case .failure(let err):
                        statusMessage = err.localizedDescription
                    }
                }
            }
        }
    }

    private func pushCloud(token: String) async {
        guard case .success(let data) = core.exportNgbakBytes(passphrase: passphrase, includeCookies: includeCookies) else {
            statusMessage = "Encrypt failed"
            return
        }
        do {
            let out = try await core.uploadCloudBackup(bearerToken: token, blob: data)
            statusMessage = "Uploaded \((out["bytes"] as? Int) ?? data.count) bytes"
        } catch {
            statusMessage = error.localizedDescription
        }
    }

    private func pullCloud(token: String) async {
        do {
            let blob = try await core.downloadCloudBackup(bearerToken: token)
            switch core.importNgbakBytes(blob: blob, passphrase: passphrase, merge: mergeRestore) {
            case .success(let obj):
                let p = (obj["restoredPlugins"] as? Int) ?? 0
                let s = (obj["restoredSubscriptions"] as? Int) ?? 0
                let t = (obj["restoredTracks"] as? Int) ?? 0
                let c = (obj["restoredTavernCards"] as? Int) ?? 0
                statusMessage = "Cloud restored plugins=\(p) subs=\(s) tracks=\(t) cards=\(c)"
            case .failure(let err):
                statusMessage = err.localizedDescription
            }
        } catch {
            statusMessage = error.localizedDescription
        }
    }
}
