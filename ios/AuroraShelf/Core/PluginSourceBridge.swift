import Foundation

public struct PluginActionRequiredError: LocalizedError, Sendable {
    public let pluginKey: String
    public let code: String
    public let message: String

    public init(pluginKey: String, code: String, message: String) {
        self.pluginKey = pluginKey
        self.code = code
        self.message = message
    }

    public var errorDescription: String? { message }
}

/// Shared classification, deduplication, thread-safe image-header snapshot, and URL-fragment
/// encoding helpers that fuse AuroraCore JS plugins into Netgrey's native modules.
public enum PluginSourceBridge {
    public static let fragmentPrefix = "aurora_plugin="
    public static let deduplicatedComicPluginKeys: Set<String> = ["ehentai_org"]
    public static let subscriptionGuidedPluginKeys: Set<String> = ["fanbox_creator"]
    public static let extensionPluginTypes: Set<String> = ["novel", "voice", "tavern", "game"]

    private struct SnapshotIndex {
        let plugins: [InstalledPluginInfo]
        let byKey: [String: InstalledPluginInfo]
        let content: [InstalledPluginInfo]
        let video: [InstalledPluginInfo]
        let comic: [InstalledPluginInfo]
        let live: [InstalledPluginInfo]
        let forum: [InstalledPluginInfo]
        let extensions: [InstalledPluginInfo]
        let comicSourceNameById: [String: String]
        let comicBaseURLById: [String: URL]
        let domainHeaders: [(domain: String, headers: [String: String])]
        let headersByKey: [String: [String: String]]

        static let empty = SnapshotIndex(
            plugins: [], byKey: [:], content: [], video: [], comic: [], live: [],
            forum: [], extensions: [], comicSourceNameById: [:], comicBaseURLById: [:],
            domainHeaders: [], headersByKey: [:]
        )

        static func build(from plugins: [InstalledPluginInfo]) -> SnapshotIndex {
            var byKey: [String: InstalledPluginInfo] = [:]
            var content: [InstalledPluginInfo] = []
            var video: [InstalledPluginInfo] = []
            var comic: [InstalledPluginInfo] = []
            var live: [InstalledPluginInfo] = []
            var forum: [InstalledPluginInfo] = []
            var extensions: [InstalledPluginInfo] = []
            var comicNames: [String: String] = [:]
            var comicURLs: [String: URL] = [:]
            var domainHeaders: [(domain: String, headers: [String: String])] = []
            var headersByKey: [String: [String: String]] = [:]

            for p in plugins {
                byKey[p.key] = p
                let headers = PluginSourceBridge.computeImageHeaders(for: p)
                headersByKey[p.key] = headers
                if !p.metadataOnly && !p.reverseSearchOnly {
                    for rawDomain in p.domains {
                        let d = rawDomain.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                        if !d.isEmpty {
                            domainHeaders.append((domain: d, headers: headers))
                        }
                    }
                }
                if p.enabled && !p.metadataOnly && !p.reverseSearchOnly {
                    content.append(p)
                    if p.type == "video" && p.category == "live" {
                        live.append(p)
                    } else if p.type == "video" {
                        video.append(p)
                    } else if p.type == "comic" && !PluginSourceBridge.deduplicatedComicPluginKeys.contains(p.key) {
                        comic.append(p)
                    } else if p.type == "article" {
                        forum.append(p)
                    } else if PluginSourceBridge.extensionPluginTypes.contains(p.type) {
                        extensions.append(p)
                    }
                }
                if p.type == "comic" {
                    let sourceId = "plugin:\(p.key)"
                    comicNames[sourceId] = p.name
                    if let url = URL(string: p.homepage), !p.homepage.isEmpty {
                        comicURLs[sourceId] = url
                    }
                }
            }
            domainHeaders.sort { $0.domain.count > $1.domain.count }
            return SnapshotIndex(
                plugins: plugins, byKey: byKey, content: content, video: video,
                comic: comic, live: live, forum: forum, extensions: extensions,
                comicSourceNameById: comicNames, comicBaseURLById: comicURLs,
                domainHeaders: domainHeaders, headersByKey: headersByKey
            )
        }
    }

    nonisolated(unsafe) private static var snapshotLock = NSLock()
    nonisolated(unsafe) private static var cachedIndex: SnapshotIndex = .empty

    public static func updateSnapshot(_ plugins: [InstalledPluginInfo]) {
        let index = SnapshotIndex.build(from: plugins)
        snapshotLock.lock()
        cachedIndex = index
        snapshotLock.unlock()
    }

    private static func currentIndex() -> SnapshotIndex {
        snapshotLock.lock()
        let copy = cachedIndex
        snapshotLock.unlock()
        return copy
    }

    public static func pluginsSnapshot() -> [InstalledPluginInfo] {
        currentIndex().plugins
    }

    public static func comicSourceName(for sourceId: String) -> String? {
        currentIndex().comicSourceNameById[sourceId]
    }

    public static func comicBaseURL(for sourceId: String) -> URL? {
        currentIndex().comicBaseURLById[sourceId]
    }

    public static func pluginDomain(for plugin: InstalledPluginInfo) -> UnifiedSourceDomain {
        if plugin.type == "video" && plugin.category == "live" { return .live }
        switch plugin.type {
        case "video": return .video
        case "comic": return .comic
        case "article": return .forum
        default: return .plugin
        }
    }

    public static func moduleBadgeLabel(for plugin: InstalledPluginInfo) -> String {
        if plugin.metadataOnly { return "元数据" }
        if plugin.reverseSearchOnly { return "以图搜图" }
        if deduplicatedComicPluginKeys.contains(plugin.key) { return "漫画源（已去重）" }
        switch pluginDomain(for: plugin) {
        case .video: return "视频源"
        case .comic: return "漫画源"
        case .live: return "直播源"
        case .forum: return "论坛资讯"
        case .plugin: return "扩展内容"
        }
    }

    public static func contentPlugins(from all: [InstalledPluginInfo]? = nil) -> [InstalledPluginInfo] {
        guard let all else { return currentIndex().content }
        return all.filter { $0.enabled && !$0.metadataOnly && !$0.reverseSearchOnly }
    }

    public static func enabledVideoPlugins(from all: [InstalledPluginInfo]? = nil) -> [InstalledPluginInfo] {
        guard let all else { return currentIndex().video }
        return contentPlugins(from: all).filter { $0.type == "video" && $0.category != "live" }
    }

    public static func enabledComicPlugins(from all: [InstalledPluginInfo]? = nil) -> [InstalledPluginInfo] {
        guard let all else { return currentIndex().comic }
        return contentPlugins(from: all).filter { $0.type == "comic" && !deduplicatedComicPluginKeys.contains($0.key) }
    }

    public static func enabledLivePlugins(from all: [InstalledPluginInfo]? = nil) -> [InstalledPluginInfo] {
        guard let all else { return currentIndex().live }
        return contentPlugins(from: all).filter { $0.type == "video" && $0.category == "live" }
    }

    public static func enabledForumPlugins(from all: [InstalledPluginInfo]? = nil) -> [InstalledPluginInfo] {
        guard let all else { return currentIndex().forum }
        return contentPlugins(from: all).filter { $0.type == "article" }
    }

    public static func enabledExtensionPlugins(from all: [InstalledPluginInfo]? = nil) -> [InstalledPluginInfo] {
        guard let all else { return currentIndex().extensions }
        return contentPlugins(from: all).filter { extensionPluginTypes.contains($0.type) }
    }

    public static func isSubscriptionGuidedPlugin(_ key: String) -> Bool {
        let raw = key.hasPrefix("plugin:") ? String(key.dropFirst("plugin:".count)) : key
        return subscriptionGuidedPluginKeys.contains(raw)
    }

    public static func isConfirmationOrAuthError(_ codeOrMessage: String) -> Bool {
        let upper = codeOrMessage.uppercased()
        return upper.contains("CONFIRM_REQUIRED")
            || upper.contains("AUTH_REQUIRED")
            || upper.contains("LOGIN_REQUIRED")
            || upper.contains("CLOUDFLARE")
            || codeOrMessage.contains("去验证")
            || codeOrMessage.contains("站点验证")
            || codeOrMessage.contains("同步会话")
            || codeOrMessage.contains("匿名访问")
            || codeOrMessage.contains("登录")
    }

    public static func parseFeeds(for plugin: InstalledPluginInfo) -> [(key: String, label: String)] {
        guard let data = plugin.feedsJson.data(using: .utf8),
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
            return []
        }
        return arr.compactMap { row in
            guard let k = row["key"] as? String, !k.isEmpty else { return nil }
            let rawLabel = (row["label"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            return (k, rawLabel.isEmpty ? k : rawLabel)
        }
    }

    fileprivate static func computeImageHeaders(for plugin: InstalledPluginInfo) -> [String: String] {
        var out: [String: String] = [:]
        if let data = plugin.imageHeadersJson.data(using: .utf8),
           let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
            for (k, v) in obj {
                if let s = v as? String, !k.isEmpty, !s.isEmpty {
                    out[k] = s
                }
            }
        }
        if out.isEmpty && plugin.homepage.hasPrefix("https://") {
            out["Referer"] = plugin.homepage.hasSuffix("/") ? plugin.homepage : (plugin.homepage + "/")
        }
        return out
    }

    public static func parseImageHeaders(for plugin: InstalledPluginInfo) -> [String: String] {
        if let cached = currentIndex().headersByKey[plugin.key] {
            return cached
        }
        return computeImageHeaders(for: plugin)
    }

    public static func imageHeadersSnapshot(for url: URL) -> [String: String] {
        guard let host = url.host?.lowercased(), !host.isEmpty else { return [:] }
        let entries = currentIndex().domainHeaders
        for entry in entries {
            if host == entry.domain || host.hasSuffix(".\(entry.domain)") {
                return entry.headers
            }
        }
        return [:]
    }

    public static func encodePluginURL(
        pluginKey: String,
        workId: String,
        rawUrl: String?,
        homepage: String
    ) -> String {
        let rawKey = pluginKey.hasPrefix("plugin:") ? String(pluginKey.dropFirst("plugin:".count)) : pluginKey
        let trimmedRaw = (rawUrl ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let chosen: String
        if trimmedRaw.hasPrefix("https://") || trimmedRaw.hasPrefix("http://") {
            chosen = trimmedRaw
        } else if homepage.hasPrefix("https://") || homepage.hasPrefix("http://") {
            chosen = homepage.trimmingCharacters(in: .whitespacesAndNewlines)
        } else {
            chosen = "https://\(rawKey).plugin.invalid/"
        }
        let base = chosen.split(separator: "#", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? chosen
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-_.~")
        let encodedId = workId.addingPercentEncoding(withAllowedCharacters: allowed) ?? workId
        return "\(base)#\(fragmentPrefix)\(rawKey)/\(encodedId)"
    }

    public static func decodePluginURL(_ urlString: String?) -> (pluginKey: String, workId: String)? {
        guard let raw = urlString?.trimmingCharacters(in: .whitespacesAndNewlines),
              let markerRange = raw.range(of: "#\(fragmentPrefix)") else {
            return nil
        }
        let payload = raw[markerRange.upperBound...]
        guard let slash = payload.firstIndex(of: "/") else { return nil }
        let key = String(payload[..<slash])
        let encodedId = String(payload[payload.index(after: slash)...])
        let workId = encodedId.removingPercentEncoding ?? encodedId
        guard !key.isEmpty, !workId.isEmpty else { return nil }
        return (key, workId)
    }

    public static func sessionLoginURL(for plugin: InstalledPluginInfo) -> String {
        switch plugin.key {
        case "reddit_media":
            return "https://www.reddit.com/login/"
        case "x_creator":
            return "https://x.com/i/flow/login"
        default:
            if !plugin.homepage.isEmpty { return plugin.homepage }
            return plugin.domains.first.map { "https://\($0)" } ?? "https://example.com"
        }
    }

    public static func sessionAllowedDomains(for plugin: InstalledPluginInfo) -> [String] {
        let extras: [String]
        switch plugin.key {
        case "reddit_media":
            extras = [
                "reddit.com", "www.reddit.com", "old.reddit.com",
                "accounts.reddit.com", "oauth.reddit.com",
                "accounts.google.com", "appleid.apple.com", "account.apple.com",
            ]
        case "x_creator":
            extras = ["x.com", "twitter.com"]
        default:
            extras = []
        }
        var seen = Set<String>()
        return (plugin.domains + extras).compactMap { raw in
            let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !clean.isEmpty, seen.insert(clean).inserted else { return nil }
            return clean
        }
    }

    public static func findPlugin(_ key: String, in plugins: [InstalledPluginInfo] = pluginsSnapshot()) -> InstalledPluginInfo? {
        let rawKey = key.hasPrefix("plugin:") ? String(key.dropFirst("plugin:".count)) : key
        let idx = currentIndex()
        if plugins.count == idx.plugins.count, let hit = idx.byKey[rawKey] {
            return hit
        }
        return plugins.first(where: { $0.key == rawKey })
    }

    public static func resolveSingleChapterId(singleChapterId: String?, workId: String) -> String {
        let candidate = (singleChapterId ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if !candidate.isEmpty && candidate != "_" && candidate != "1" {
            return candidate
        }
        return workId
    }

    public static func parsePluginError(wrapper: [String: Any], pluginKey: String) -> Error {
        let errObj = wrapper["error"] as? [String: Any]
        let code = (errObj?["code"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? "PLUGIN_ERROR"
        let message = (errObj?["message"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? code
        if isConfirmationOrAuthError(code) || isConfirmationOrAuthError(message) {
            return PluginActionRequiredError(pluginKey: pluginKey, code: code, message: message)
        }
        return NSError(domain: "AuroraPlugin", code: -1, userInfo: [NSLocalizedDescriptionKey: "\(code): \(message)"])
    }

    public static func extractArticleBodyAndImages(from value: [String: Any]) -> (title: String, text: String, images: [String]) {
        let title = (value["title"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        var textParts: [String] = []
        var images: [String] = []
        var seenImages = Set<String>()

        func appendImage(_ raw: String?) {
            guard let clean = raw?.trimmingCharacters(in: .whitespacesAndNewlines),
                  clean.hasPrefix("https://") || clean.hasPrefix("http://"),
                  seenImages.insert(clean).inserted else { return }
            images.append(clean)
        }

        if let text = value["text"] as? String, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            textParts.append(text.trimmingCharacters(in: .whitespacesAndNewlines))
        }
        if let rawImages = value["images"] as? [String] {
            for img in rawImages { appendImage(img) }
        }
        if let blocks = value["blocks"] as? [[String: Any]] {
            for block in blocks {
                let kind = (block["type"] as? String) ?? ""
                if kind == "text", let t = block["text"] as? String, !t.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    textParts.append(t.trimmingCharacters(in: .whitespacesAndNewlines))
                } else if kind == "image" {
                    appendImage(block["url"] as? String)
                }
            }
        }
        if textParts.isEmpty, let desc = value["description"] as? String, !desc.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            textParts.append(desc.trimmingCharacters(in: .whitespacesAndNewlines))
        }
        return (title, textParts.joined(separator: "\n\n"), images)
    }
}
