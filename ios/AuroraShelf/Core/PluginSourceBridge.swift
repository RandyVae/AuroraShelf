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

    nonisolated(unsafe) private static var snapshotLock = NSLock()
    nonisolated(unsafe) private static var cachedPlugins: [InstalledPluginInfo] = []

    public static func updateSnapshot(_ plugins: [InstalledPluginInfo]) {
        snapshotLock.lock()
        cachedPlugins = plugins
        snapshotLock.unlock()
    }

    public static func pluginsSnapshot() -> [InstalledPluginInfo] {
        snapshotLock.lock()
        let copy = cachedPlugins
        snapshotLock.unlock()
        return copy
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

    public static func contentPlugins(from all: [InstalledPluginInfo] = pluginsSnapshot()) -> [InstalledPluginInfo] {
        all.filter { $0.enabled && !$0.metadataOnly && !$0.reverseSearchOnly }
    }

    public static func enabledVideoPlugins(from all: [InstalledPluginInfo] = pluginsSnapshot()) -> [InstalledPluginInfo] {
        contentPlugins(from: all).filter { $0.type == "video" && $0.category != "live" }
    }

    public static func enabledComicPlugins(from all: [InstalledPluginInfo] = pluginsSnapshot()) -> [InstalledPluginInfo] {
        contentPlugins(from: all).filter { $0.type == "comic" && !deduplicatedComicPluginKeys.contains($0.key) }
    }

    public static func enabledLivePlugins(from all: [InstalledPluginInfo] = pluginsSnapshot()) -> [InstalledPluginInfo] {
        contentPlugins(from: all).filter { $0.type == "video" && $0.category == "live" }
    }

    public static func enabledForumPlugins(from all: [InstalledPluginInfo] = pluginsSnapshot()) -> [InstalledPluginInfo] {
        contentPlugins(from: all).filter { $0.type == "article" }
    }

    public static func enabledExtensionPlugins(from all: [InstalledPluginInfo] = pluginsSnapshot()) -> [InstalledPluginInfo] {
        contentPlugins(from: all).filter { extensionPluginTypes.contains($0.type) }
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

    public static func parseImageHeaders(for plugin: InstalledPluginInfo) -> [String: String] {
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

    public static func imageHeadersSnapshot(for url: URL) -> [String: String] {
        guard let host = url.host?.lowercased(), !host.isEmpty else { return [:] }
        let plugins = pluginsSnapshot()
        guard let matched = plugins.first(where: { plugin in
            !plugin.metadataOnly && !plugin.reverseSearchOnly && plugin.domains.contains(where: { domain in
                let d = domain.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                return !d.isEmpty && (host == d || host.hasSuffix(".\(d)"))
            })
        }) else {
            return [:]
        }
        return parseImageHeaders(for: matched)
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
