import AVFoundation
import AVKit
import SwiftUI
import UniformTypeIdentifiers
import WebKit

private struct GalleryImageItem: Identifiable {
    let id = UUID()
    let url: String
    let headers: [String: String]
}

public struct Phase3And4ViewerView: View {
    public let plugin: InstalledPluginInfo
    public let item: [String: Any]

    @ObservedObject private var core = AuroraCoreManager.shared
    @State private var detail: [String: Any]?
    @State private var bodyText = ""
    @State private var textImages: [String] = []
    @State private var chapters: [[String: Any]] = []
    @State private var activeChapterId = ""
    @State private var galleryPages: [GalleryImageItem] = []
    @State private var statusMessage = "正在加载详情…"
    @State private var errorCode = ""
    @State private var isLoading = true
    @State private var isChapterLoading = false
    @State private var showVerifySheet = false
    @State private var novelTheme = "light"
    @State private var fontSize: Double = 17
    @State private var avPlayer: AVPlayer?
    @State private var sandboxURL: URL?
    @State private var sandboxHeaders: [String: String] = [:]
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
    private var itemTitle: String { ((item["title"] as? String).flatMap { $0.isEmpty ? nil : $0 }) ?? itemId }
    private var defaultHeaders: [String: String] { pluginDefaultImageHeaders(plugin) }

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
                let currentIdx = chapters.firstIndex(where: { (($0["id"] as? String) ?? "") == activeChapterId }) ?? -1
                ScrollView {
                    VStack(alignment: .leading, spacing: 14) {
                        HStack {
                            ForEach([("light", "日间"), ("sepia", "羊皮纸"), ("green", "护眼"), ("dark", "夜间")], id: \.0) { k, label in
                                Button(label) { novelTheme = k }
                                    .buttonStyle(.bordered)
                                    .tint(novelTheme == k ? AuroraColor.brandSolid : .secondary)
                            }
                        }
                        if chapters.count > 1 {
                            HStack {
                                Button("上一章") {
                                    let prev = chapters[currentIdx - 1]
                                    if let cid = prev["id"] as? String {
                                        Task { await loadTextChapter(cid) }
                                    }
                                }
                                .buttonStyle(.bordered)
                                .disabled(currentIdx <= 0 || isChapterLoading)
                                Spacer()
                                Text("\(max(1, currentIdx + 1)) / \(chapters.count)")
                                    .font(.caption.monospacedDigit())
                                Spacer()
                                Button("下一章") {
                                    let next = chapters[currentIdx + 1]
                                    if let cid = next["id"] as? String {
                                        Task { await loadTextChapter(cid) }
                                    }
                                }
                                .buttonStyle(.bordered)
                                .disabled(currentIdx < 0 || currentIdx >= chapters.count - 1 || isChapterLoading)
                            }
                        }
                        HStack {
                            Slider(value: $fontSize, in: 13...26)
                            Button {
                                core.addNovelBookmark(
                                    workKey: "\(plugin.key):\(itemId)",
                                    chapterId: activeChapterId.isEmpty ? itemId : activeChapterId,
                                    chapterTitle: itemTitle,
                                    charOffset: 0,
                                    snippet: String(bodyText.prefix(60)),
                                    note: "Quick Bookmark"
                                )
                                statusMessage = "已添加书签"
                            } label: { Image(systemName: "bookmark.fill") }
                            Button {
                                let utt = AVSpeechUtterance(string: String(bodyText.prefix(2000)))
                                utt.voice = AVSpeechSynthesisVoice(language: "zh-CN")
                                synthesizer.speak(utt)
                            } label: { Image(systemName: "speaker.wave.2.fill") }
                        }
                        if isLoading || isChapterLoading {
                            ProgressView(statusMessage)
                        } else if bodyText.isEmpty {
                            Text(statusMessage)
                                .font(.body)
                                .foregroundStyle(themeColors.1)
                            if !plugin.domains.isEmpty {
                                Button("去验证/登录") { showVerifySheet = true }
                                    .buttonStyle(.bordered)
                            }
                            if let urlStr = detail?["url"] as? String, let u = URL(string: urlStr), urlStr.hasPrefix("https://") {
                                Link("在浏览器打开原站", destination: u)
                            }
                        } else {
                            Text(bodyText)
                                .font(.system(size: fontSize))
                                .lineSpacing(8)
                                .foregroundStyle(themeColors.1)
                        }
                        ForEach(Array(textImages.enumerated()), id: \.offset) { _, imgUrl in
                            HeaderedRemoteImage(urlString: imgUrl, headers: defaultHeaders, contentMode: .fit)
                                .frame(maxWidth: .infinity)
                                .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                        }
                    }
                    .padding()
                }
                .background(themeColors.0.ignoresSafeArea())
            } else {
                List {
                    Section {
                        Text(statusMessage)
                            .font(.caption)
                            .foregroundStyle(errorCode.isEmpty ? AuroraColor.brandLabel : .red)
                        if let desc = detail?["description"] as? String, !desc.isEmpty {
                            Text(desc).font(.subheadline)
                        }
                        if let urlStr = detail?["url"] as? String, let url = URL(string: urlStr), urlStr.hasPrefix("https://") {
                            Link("在浏览器打开原站", destination: url)
                        }
                        Button("加入追更书架") {
                            core.upsertLibraryTrack(
                                sourceKey: plugin.key,
                                workId: itemId,
                                title: itemTitle,
                                coverUrl: ((detail?["cover"] as? String) ?? (item["cover"] as? String)) ?? "",
                                mediaKind: plugin.type,
                                knownChapterCount: Int64(max(1, chapters.count)),
                                latestChapterId: (chapters.last?["id"] as? String) ?? "",
                                latestChapterTitle: (chapters.last?["title"] as? String) ?? "",
                                autoCache: false
                            )
                            statusMessage = "已加入追更书架"
                        }
                        if plugin.type == "tavern" {
                            Button("导入到本地 AI 酒馆") {
                                importTavernCard()
                            }
                            .font(.subheadline.weight(.semibold))
                        }
                        if !plugin.domains.isEmpty && !errorCode.isEmpty {
                            Button("去验证/登录") { showVerifySheet = true }
                        }
                        Button("重试") {
                            Task { await loadDetail() }
                        }
                    }

                    if chapters.count > 1 && (plugin.type == "comic" || plugin.hasChapter) {
                        Section("章节") {
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    ForEach(Array(chapters.prefix(40).enumerated()), id: \.offset) { _, ch in
                                        let cid = (ch["id"] as? String) ?? ""
                                        let ctitle = ((ch["title"] as? String).flatMap { $0.isEmpty ? nil : $0 }) ?? cid
                                        Button(ctitle) {
                                            Task { await loadComicChapter(cid) }
                                        }
                                        .buttonStyle(.bordered)
                                        .tint(activeChapterId == cid ? AuroraColor.brandSolid : .secondary)
                                    }
                                }
                            }
                        }
                    }

                    if isChapterLoading {
                        Section { ProgressView("正在加载正片图片…") }
                    }

                    if !galleryPages.isEmpty {
                        Section("正片（\(galleryPages.count) 页）") {
                            ForEach(galleryPages) { pg in
                                HeaderedRemoteImage(urlString: pg.url, headers: pg.headers, contentMode: .fit)
                                    .frame(maxWidth: .infinity)
                                    .listRowInsets(EdgeInsets(top: 4, leading: 0, bottom: 4, trailing: 0))
                            }
                        }
                    }

                    if let player = avPlayer {
                        Section("播放器") {
                            VideoPlayer(player: player)
                                .frame(height: plugin.type == "voice" ? 120 : 280)
                            if plugin.type == "voice" {
                                Picker("定时关闭", selection: $sleepMinutes) {
                                    Text("关").tag(0)
                                    Text("15m").tag(15)
                                    Text("30m").tag(30)
                                    Text("60m").tag(60)
                                }
                                .pickerStyle(.segmented)
                            }
                        }
                    }

                    if plugin.type == "voice" {
                        Section("同步字幕（LRC / VTT / SRT）") {
                            TextEditor(text: $rawLyrics).frame(minHeight: 72)
                            Button("解析时间轴") {
                                cues = core.parseTimedLyrics(rawText: rawLyrics)
                            }
                            ForEach(Array(cues.prefix(8).enumerated()), id: \.offset) { _, cue in
                                let sec = ((cue["startMs"] as? Int) ?? 0) / 1000
                                Text("[\(sec)s] \((cue["text"] as? String) ?? "")").font(.caption)
                            }
                        }
                        if let chs = detail?["chapters"] as? [[String: Any]], !chs.isEmpty {
                            Section("音轨") {
                                ForEach(Array(chs.enumerated()), id: \.offset) { idx, ch in
                                    Button((ch["title"] as? String) ?? "音轨 \(idx + 1)") {
                                        if let uStr = ch["url"] as? String, uStr.hasPrefix("https://"), let u = URL(string: uStr) {
                                            setPlayer(url: u, headers: defaultHeaders)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if !gameResources.isEmpty {
                        Section("资源") {
                            ForEach(Array(gameResources.enumerated()), id: \.offset) { _, res in
                                if let uStr = res["url"] as? String, let u = URL(string: uStr), uStr.hasPrefix("https://") {
                                    Link((res["label"] as? String) ?? "资源", destination: u)
                                }
                            }
                        }
                    }

                    if let sURL = sandboxURL {
                        Section(plugin.hasWebVideo ? "网页播放器" : "沙盒 HTML5 游戏") {
                            SandboxedGameWebView(url: sURL, headers: sandboxHeaders, allowCookies: plugin.hasWebVideo)
                                .frame(height: 400)
                        }
                    }
                }
            }
        }
        .navigationTitle(itemTitle)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .task { await loadDetail() }
        .onDisappear {
            avPlayer?.pause()
            synthesizer.stopSpeaking(at: .immediate)
        }
        .sheet(isPresented: $showVerifySheet) {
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
                    Task { await loadDetail() }
                }
            )
        }
    }

    private func setPlayer(url: URL, headers: [String: String]) {
        avPlayer?.pause()
        let asset = headers.isEmpty
            ? AVURLAsset(url: url)
            : AVURLAsset(url: url, options: ["AVURLAssetHTTPHeaderFieldsKey": headers])
        let p = AVPlayer(playerItem: AVPlayerItem(asset: asset))
        avPlayer = p
        p.play()
    }

    private func importTavernCard() {
        let name = ((detail?["title"] as? String).flatMap { $0.isEmpty ? nil : $0 }) ?? itemTitle
        let creator = ((detail?["author"] as? String) ?? (item["author"] as? String)) ?? ""
        let desc = ((detail?["description"] as? String) ?? (item["description"] as? String)) ?? ""
        let tags = (detail?["tags"] as? [String]) ?? []
        let card: [String: Any] = [
            "spec": "chara_card_v2",
            "spec_version": "2.0",
            "data": [
                "name": name,
                "creator": creator,
                "description": desc,
                "first_mes": "你好，我是 \(name)。",
                "tags": tags,
            ],
        ]
        guard let data = try? JSONSerialization.data(withJSONObject: card) else { return }
        switch core.importTavernCardBytes(cardIdHint: "\(plugin.key)_\(itemId)", rawBytes: data) {
        case .success:
            statusMessage = "已导入「\(name)」到本地 AI 酒馆"
        case .failure(let err):
            statusMessage = err.localizedDescription
        }
    }

    private func loadComicChapter(_ chId: String) async {
        guard !chId.isEmpty else { return }
        isChapterLoading = true
        defer { isChapterLoading = false }
        do {
            let cArgs = try JSONSerialization.data(withJSONObject: [chId])
            let res = try await core.browsePlugin(key: plugin.key, method: "chapter", argsJson: String(data: cArgs, encoding: .utf8) ?? "[]")
            if (res["ok"] as? Bool) == false {
                statusMessage = ((res["error"] as? [String: Any])?["message"] as? String) ?? "章节加载失败"
                return
            }
            var rawList: [Any] = []
            if let arr = res["value"] as? [Any] {
                rawList = arr
            } else if let obj = res["value"] as? [String: Any], let pages = obj["pages"] as? [Any] {
                rawList = pages
            }
            var out: [GalleryImageItem] = []
            for entry in rawList {
                if let dict = entry as? [String: Any], let u = dict["url"] as? String, u.hasPrefix("https://") {
                    var merged = defaultHeaders
                    if let ph = dict["headers"] as? [String: String] {
                        for (k, v) in ph { merged[k] = v }
                    }
                    out.append(GalleryImageItem(url: u, headers: merged))
                } else if let u = entry as? String, u.hasPrefix("https://") {
                    out.append(GalleryImageItem(url: u, headers: defaultHeaders))
                }
            }
            galleryPages = out
            activeChapterId = chId
            statusMessage = out.isEmpty ? "该章节暂无直连图片，可在浏览器打开原站查看" : "已载入 \(out.count) 页图片"
        } catch {
            statusMessage = error.localizedDescription
        }
    }

    private func loadTextChapter(_ chId: String) async {
        guard !chId.isEmpty else { return }
        isChapterLoading = true
        defer { isChapterLoading = false }
        do {
            let cArgs = try JSONSerialization.data(withJSONObject: [chId])
            let tRes = try await core.browsePlugin(key: plugin.key, method: "textChapter", argsJson: String(data: cArgs, encoding: .utf8) ?? "[]")
            if (tRes["ok"] as? Bool) == false {
                statusMessage = ((tRes["error"] as? [String: Any])?["message"] as? String) ?? "正文提取失败"
                return
            }
            let val = tRes["value"] as? [String: Any]
            bodyText = (val?["text"] as? String) ?? ""
            textImages = ((val?["images"] as? [String]) ?? []).filter { $0.hasPrefix("https://") }
            activeChapterId = chId
            statusMessage = bodyText.isEmpty ? "未提取到正文内容" : "已加载正文（\(bodyText.count) 字）"
        } catch {
            statusMessage = error.localizedDescription
        }
    }

    private func loadDetail() async {
        isLoading = true
        errorCode = ""
        defer { isLoading = false }
        do {
            let args = try JSONSerialization.data(withJSONObject: [itemId])
            let res = try await core.browsePlugin(key: plugin.key, method: "detail", argsJson: String(data: args, encoding: .utf8) ?? "[]")
            guard let d = res["value"] as? [String: Any] else {
                let err = res["error"] as? [String: Any]
                errorCode = (err?["code"] as? String) ?? "ERROR"
                statusMessage = (err?["message"] as? String) ?? "暂无详情"
                return
            }
            detail = d
            let chList = (d["chapters"] as? [[String: Any]]) ?? []
            chapters = chList
            statusMessage = "已加载"

            let single = (d["singleChapterId"] as? String) ?? ""
            let firstCh = (chList.first?["id"] as? String) ?? ""
            let resolvedCh = !single.isEmpty ? single : (!firstCh.isEmpty ? firstCh : itemId)

            if plugin.hasTextChapter {
                await loadTextChapter(resolvedCh)
            }
            if (plugin.type == "comic" || plugin.hasChapter) && !plugin.hasTextChapter {
                let targetCh = (single == "1" || single == "_") ? itemId : resolvedCh
                await loadComicChapter(targetCh)
            }
            if plugin.hasVideos && (plugin.type == "video" || plugin.type == "voice" || plugin.category == "shortvideo") {
                let vRes = try await core.browsePlugin(key: plugin.key, method: "videos", argsJson: String(data: args, encoding: .utf8) ?? "[]")
                if let list = vRes["value"] as? [[String: Any]], let first = list.first,
                   let uStr = first["url"] as? String, uStr.hasPrefix("https://"), let u = URL(string: uStr) {
                    var merged = defaultHeaders
                    if let vh = first["headers"] as? [String: String] {
                        for (k, v) in vh { merged[k] = v }
                    }
                    setPlayer(url: u, headers: merged)
                }
            }
            if avPlayer == nil && plugin.hasWebVideo {
                let wRes = try await core.browsePlugin(key: plugin.key, method: "webVideo", argsJson: String(data: args, encoding: .utf8) ?? "[]")
                if let val = wRes["value"] as? [String: Any], let uStr = val["url"] as? String, uStr.hasPrefix("https://") {
                    sandboxHeaders = (val["headers"] as? [String: String]) ?? [:]
                    sandboxURL = URL(string: uStr)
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
            errorCode = "NETWORK"
            statusMessage = error.localizedDescription
        }
    }
}

private struct SandboxedGameWebView: UIViewRepresentable {
    let url: URL
    let headers: [String: String]
    let allowCookies: Bool

    func makeUIView(context: Context) -> WKWebView {
        let cfg = WKWebViewConfiguration()
        cfg.websiteDataStore = allowCookies ? .default() : .nonPersistent()
        cfg.allowsInlineMediaPlayback = true
        let wv = WKWebView(frame: .zero, configuration: cfg)
        var req = URLRequest(url: url)
        for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
        wv.load(req)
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
                Button("导入 V2 JSON / PNG 角色卡") { showImporter = true }
                    .frame(minHeight: 44)
                TextField("HTTPS 模型接口", text: $endpoint)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                TextField("模型名", text: $model)
                    .textInputAutocapitalization(.never)
                SecureField("API Key（仅内存）", text: $apiKey)
                if let msg = statusMessage {
                    Text(msg).font(.caption).foregroundStyle(AuroraColor.brandLabel)
                }
            }

            if activeCard == nil {
                Section("本地角色卡 (\(cards.count))") {
                    ForEach(Array(cards.enumerated()), id: \.offset) { _, card in
                        HStack {
                            VStack(alignment: .leading) {
                                Text((card["name"] as? String) ?? "未命名").font(.headline)
                                Text((card["creator"] as? String) ?? "").font(.caption).foregroundStyle(AuroraColor.textSecondary)
                            }
                            Spacer()
                            Button("对话") {
                                activeCard = card
                                if let jsonStr = card["cardJson"] as? String,
                                   let d = jsonStr.data(using: .utf8),
                                   let obj = try? JSONSerialization.jsonObject(with: d) as? [String: Any],
                                   let greet = (obj["first_mes"] as? String) ?? (obj["firstMes"] as? String),
                                   !greet.isEmpty {
                                    history = [("assistant", greet)]
                                } else {
                                    history = []
                                }
                            }
                        }
                    }
                }
            } else if let card = activeCard {
                Section((card["name"] as? String) ?? "对话") {
                    Button("换卡") { activeCard = nil }
                    ForEach(Array(history.enumerated()), id: \.offset) { _, msg in
                        Text("\(msg.0 == "user" ? "你" : "AI"): \(msg.1)")
                            .font(.subheadline)
                    }
                    HStack {
                        TextField("发送消息…", text: $inputText)
                        Button("发送") {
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
        .onChange(of: core.isReady) { _, ready in
            if ready { cards = core.listTavernCards() }
        }
        .fileImporter(isPresented: $showImporter, allowedContentTypes: [.json, .png, .data]) { result in
            if case .success(let url) = result, url.startAccessingSecurityScopedResource() {
                defer { url.stopAccessingSecurityScopedResource() }
                if let data = try? Data(contentsOf: url) {
                    switch core.importTavernCardBytes(cardIdHint: "", rawBytes: data) {
                    case .success:
                        statusMessage = "已导入角色卡"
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
            cardJson: (card["cardJson"] as? String) ?? "{}",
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
                    let cid = (card["cardId"] as? String) ?? "default"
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
