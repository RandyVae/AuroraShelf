import AVFoundation
import AVKit
import SwiftUI
import UniformTypeIdentifiers
import WebKit

public struct Phase3And4ViewerView: View {
    public let plugin: InstalledPluginInfo
    public let item: [String: Any]

    @ObservedObject private var core = AuroraCoreManager.shared
    @State private var detail: [String: Any]?
    @State private var bodyText = ""
    @State private var statusMessage = "Loading…"
    @State private var novelTheme = "light"
    @State private var fontSize: Double = 17
    @State private var streamURL: URL?
    @State private var sandboxURL: URL?
    @State private var gameResources: [[String: Any]] = []
    @State private var rawLyrics = ""
    @State private var cues: [[String: Any]] = []
    @State private var sleepMinutes = 0
    @State private var synthesizer = AVSpeechSynthesizer()

    public init(plugin: InstalledPluginInfo, item: [String: Any]) {
        self.plugin = plugin
        self.item = item
    }

    private var itemId: String { (item["id"] as? String) ?? "" }
    private var itemTitle: String { (item["title"] as? String) ?? itemId }

    private var themeColors: (Color, Color) {
        switch novelTheme {
        case "sepia": return (Color(rgb: 0xF4ECD8), Color(rgb: 0x3E3022))
        case "green": return (Color(rgb: 0xE3EFE2), Color(rgb: 0x1E3220))
        case "dark": return (Color(rgb: 0x15171A), Color(rgb: 0xE6E8EC))
        default: return (AuroraColor.canvas, AuroraColor.textPrimary)
        }
    }

    public var body: some View {
        Group {
            if plugin.type == "novel" || plugin.type == "article" {
                ScrollView {
                    VStack(alignment: .leading, spacing: 14) {
                        HStack {
                            ForEach([("light", "Light"), ("sepia", "Sepia"), ("green", "Green"), ("dark", "Dark")], id: \.0) { k, label in
                                Button(label) { novelTheme = k }
                                    .buttonStyle(.bordered)
                                    .tint(novelTheme == k ? AuroraColor.brandSolid : .secondary)
                            }
                        }
                        HStack {
                            Slider(value: $fontSize, in: 13...26)
                            Button {
                                core.addNovelBookmark(
                                    workKey: "\(plugin.key):\(itemId)",
                                    chapterId: itemId,
                                    chapterTitle: itemTitle,
                                    charOffset: 0,
                                    snippet: String(bodyText.prefix(60)),
                                    note: "Quick Bookmark"
                                )
                            } label: { Image(systemName: "bookmark.fill") }
                            Button {
                                let utt = AVSpeechUtterance(string: String(bodyText.prefix(2000)))
                                utt.voice = AVSpeechSynthesisVoice(language: "zh-CN")
                                synthesizer.speak(utt)
                            } label: { Image(systemName: "speaker.wave.2.fill") }
                        }
                        Text(bodyText.isEmpty ? statusMessage : bodyText)
                            .font(.system(size: fontSize))
                            .lineSpacing(8)
                            .foregroundStyle(themeColors.1)
                    }
                    .padding()
                }
                .background(themeColors.0.ignoresSafeArea())
            } else {
                List {
                    Section {
                        Text(statusMessage).font(.caption).foregroundStyle(AuroraColor.brandLabel)
                        if let desc = detail?["description"] as? String, !desc.isEmpty {
                            Text(desc).font(.subheadline)
                        }
                        if let urlStr = detail?["url"] as? String, let url = URL(string: urlStr), urlStr.hasPrefix("https://") {
                            Link("Open Source Page", destination: url)
                        }
                        Button("Add to Tracking Shelf") {
                            let chapters = (detail?["chapters"] as? [[String: Any]]) ?? []
                            core.upsertLibraryTrack(
                                sourceKey: plugin.key,
                                workId: itemId,
                                title: itemTitle,
                                coverUrl: (item["cover"] as? String) ?? "",
                                mediaKind: plugin.type,
                                knownChapterCount: Int64(max(1, chapters.count)),
                                latestChapterId: "",
                                latestChapterTitle: "",
                                autoCache: false
                            )
                            statusMessage = "Tracked"
                        }
                    }

                    if let url = streamURL {
                        Section("Player") {
                            VideoPlayer(player: AVPlayer(url: url))
                                .frame(height: plugin.type == "voice" ? 120 : 280)
                            if plugin.type == "voice" {
                                Picker("Sleep Timer", selection: $sleepMinutes) {
                                    Text("Off").tag(0)
                                    Text("15m").tag(15)
                                    Text("30m").tag(30)
                                    Text("60m").tag(60)
                                }
                                .pickerStyle(.segmented)
                            }
                        }
                    }

                    if plugin.type == "voice" {
                        Section("Timed Subtitles (LRC / VTT / SRT)") {
                            TextEditor(text: $rawLyrics).frame(minHeight: 72)
                            Button("Parse Cues") {
                                cues = core.parseTimedLyrics(rawText: rawLyrics)
                            }
                            ForEach(Array(cues.prefix(8).enumerated()), id: \.offset) { _, cue in
                                let sec = ((cue["start_ms"] as? Int) ?? 0) / 1000
                                Text("[\(sec)s] \((cue["text"] as? String) ?? "")").font(.caption)
                            }
                        }
                        if let chapters = detail?["chapters"] as? [[String: Any]] {
                            Section("Tracks") {
                                ForEach(Array(chapters.enumerated()), id: \.offset) { idx, ch in
                                    Button((ch["title"] as? String) ?? "Track \(idx + 1)") {
                                        if let u = (ch["url"] as? String).flatMap(URL.init(string:)) {
                                            streamURL = u
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if !gameResources.isEmpty {
                        Section("Resources") {
                            ForEach(Array(gameResources.enumerated()), id: \.offset) { _, res in
                                if let uStr = res["url"] as? String, let u = URL(string: uStr), uStr.hasPrefix("https://") {
                                    Link((res["label"] as? String) ?? "Resource", destination: u)
                                }
                            }
                        }
                    }

                    if let sURL = sandboxURL {
                        Section("Sandboxed HTML5 Game") {
                            SandboxedGameWebView(url: sURL).frame(height: 400)
                        }
                    }
                }
            }
        }
        .navigationTitle(itemTitle)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .task { await loadDetail() }
        .onDisappear { synthesizer.stopSpeaking(at: .immediate) }
    }

    private func loadDetail() async {
        do {
            let args = try JSONSerialization.data(withJSONObject: [itemId])
            let res = try await core.browsePlugin(key: plugin.key, method: "detail", argsJson: String(data: args, encoding: .utf8) ?? "[]")
            guard let d = res["value"] as? [String: Any] else {
                statusMessage = (res["error"] as? [String: Any])?["message"] as? String ?? "No detail"
                return
            }
            detail = d
            statusMessage = "Loaded"
            if plugin.hasTextChapter {
                let single = (d["singleChapterId"] as? String) ?? ""
                let firstCh = ((d["chapters"] as? [[String: Any]])?.first?["id"] as? String) ?? ""
                let chId = single.isEmpty ? firstCh : single
                if !chId.isEmpty {
                    let cArgs = try JSONSerialization.data(withJSONObject: [chId])
                    let tRes = try await core.browsePlugin(key: plugin.key, method: "textChapter", argsJson: String(data: cArgs, encoding: .utf8) ?? "[]")
                    bodyText = ((tRes["value"] as? [String: Any])?["text"] as? String) ?? ""
                }
            }
            if plugin.hasVideos && (plugin.type == "video" || plugin.type == "voice" || plugin.category == "shortvideo") {
                let vRes = try await core.browsePlugin(key: plugin.key, method: "videos", argsJson: String(data: args, encoding: .utf8) ?? "[]")
                if let list = vRes["value"] as? [[String: Any]], let uStr = list.first?["url"] as? String, uStr.hasPrefix("https://") {
                    streamURL = URL(string: uStr)
                }
            }
            if plugin.hasGameResources {
                let gRes = try await core.browsePlugin(key: plugin.key, method: "gameResources", argsJson: String(data: args, encoding: .utf8) ?? "[]")
                gameResources = (gRes["value"] as? [[String: Any]]) ?? []
            }
            if plugin.hasOnlineGame {
                let oRes = try await core.browsePlugin(key: plugin.key, method: "onlineGame", argsJson: String(data: args, encoding: .utf8) ?? "[]")
                if let uStr = (oRes["value"] as? [String: Any])?["url"] as? String, uStr.hasPrefix("https://") {
                    sandboxURL = URL(string: uStr)
                }
            }
        } catch {
            statusMessage = error.localizedDescription
        }
    }
}

private struct SandboxedGameWebView: UIViewRepresentable {
    let url: URL

    func makeUIView(context: Context) -> WKWebView {
        let cfg = WKWebViewConfiguration()
        cfg.websiteDataStore = .nonPersistent()
        let wv = WKWebView(frame: .zero, configuration: cfg)
        wv.load(URLRequest(url: url))
        return wv
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}
}

public struct AiTavernView: View {
    @ObservedObject private var core = AuroraCoreManager.shared
    @State private var cards: [[String: Any]] = []
    @State private var activeCard: [String: Any]?
    @State private var endpoint = "https://api.openai.com/v1/chat/completions"
    @State private var model = "gpt-4o-mini"
    @State private var apiKey = ""
    @State private var inputText = ""
    @State private var history: [(String, String)] = []
    @State private var statusMessage: String?
    @State private var showImporter = false

    public init() {}

    public var body: some View {
        List {
            Section {
                Button("Import V2 JSON / PNG Card") { showImporter = true }
                    .frame(minHeight: 44)
                TextField("HTTPS Endpoint", text: $endpoint)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                TextField("Model", text: $model)
                    .textInputAutocapitalization(.never)
                SecureField("API Key (Memory Only)", text: $apiKey)
                if let msg = statusMessage {
                    Text(msg).font(.caption).foregroundStyle(AuroraColor.brandLabel)
                }
            }

            if activeCard == nil {
                Section("Local Cards (\(cards.count))") {
                    ForEach(Array(cards.enumerated()), id: \.offset) { _, card in
                        HStack {
                            VStack(alignment: .leading) {
                                Text((card["name"] as? String) ?? "Unnamed").font(.headline)
                                Text((card["creator"] as? String) ?? "").font(.caption).foregroundStyle(AuroraColor.textSecondary)
                            }
                            Spacer()
                            Button("Chat") {
                                activeCard = card
                                if let jsonStr = card["card_json"] as? String,
                                   let d = jsonStr.data(using: .utf8),
                                   let obj = try? JSONSerialization.jsonObject(with: d) as? [String: Any],
                                   let greet = obj["first_mes"] as? String, !greet.isEmpty {
                                    history = [("assistant", greet)]
                                } else {
                                    history = []
                                }
                            }
                        }
                    }
                }
            } else if let card = activeCard {
                Section((card["name"] as? String) ?? "Chat") {
                    Button("Switch Card") { activeCard = nil }
                    ForEach(Array(history.enumerated()), id: \.offset) { _, msg in
                        Text("\(msg.0 == "user" ? "You" : "AI"): \(msg.1)")
                            .font(.subheadline)
                    }
                    HStack {
                        TextField("Message…", text: $inputText)
                        Button("Send") {
                            Task { await sendMessage(card: card) }
                        }
                        .disabled(inputText.trimmingCharacters(in: .whitespaces).isEmpty)
                    }
                }
            }
        }
        .navigationTitle("tavern.title".localized)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .onAppear { cards = core.listTavernCards() }
        .fileImporter(isPresented: $showImporter, allowedContentTypes: [.json, .png, .data]) { result in
            if case .success(let url) = result, url.startAccessingSecurityScopedResource() {
                defer { url.stopAccessingSecurityScopedResource() }
                if let data = try? Data(contentsOf: url) {
                    switch core.importTavernCardBytes(cardIdHint: "", rawBytes: data) {
                    case .success:
                        statusMessage = "Imported card"
                        cards = core.listTavernCards()
                    case .failure(let err):
                        statusMessage = err.localizedDescription
                    }
                }
            }
        }
    }

    private func sendMessage(card: [String: Any]) async {
        let text = inputText.trimmingCharacters(in: .whitespaces)
        guard !text.isEmpty else { return }
        inputText = ""
        history.append(("user", text))
        let arr = history.map { ["role": $0.0, "content": $0.1] }
        guard let hData = try? JSONSerialization.data(withJSONObject: arr),
              let hJson = String(data: hData, encoding: .utf8) else { return }
        let promptRes = core.buildTavernPromptJson(
            cardJson: (card["card_json"] as? String) ?? "{}",
            historyJson: hJson,
            userName: "User"
        )
        switch promptRes {
        case .success(let pJson):
            do {
                let reply = try await core.callOpenAiCompatibleChat(endpointURL: endpoint, apiKey: apiKey, model: model, messagesJson: pJson)
                history.append(("assistant", reply))
                let updatedArr = history.map { ["role": $0.0, "content": $0.1] }
                if let uData = try? JSONSerialization.data(withJSONObject: updatedArr),
                   let uJson = String(data: uData, encoding: .utf8) {
                    let cid = (card["card_id"] as? String) ?? "default"
                    core.saveTavernSession(sessionId: "sess_\(cid)", cardId: cid, title: (card["name"] as? String) ?? "", userName: "User", messagesJson: uJson)
                }
            } catch {
                statusMessage = error.localizedDescription
            }
        case .failure(let err):
            statusMessage = err.localizedDescription
        }
    }
}
