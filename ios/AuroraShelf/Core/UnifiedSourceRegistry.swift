import Foundation

public enum UnifiedSourceDomain: String, CaseIterable, Sendable {
    case video
    case comic
    case live
    case forum
    case plugin
}

public struct UnifiedSourceDescriptor: Identifiable, Hashable, Sendable {
    public var id: String { key }
    public let key: String
    public let name: String
    public let domain: UnifiedSourceDomain
    public let category: String
    public let isJsPlugin: Bool
    public let baseUrl: String
    public let domains: [String]
    public let linkPatterns: [String]
    public let idPattern: String
    public let enabled: Bool
    public let confirmationRuleJson: String?
}

/// Unifies all native Netgrey catalogs (video + comic + live + forum) with installed AuroraCore JS plugins.
@MainActor
public enum UnifiedSourceRegistry {
    public static func allSources() -> [UnifiedSourceDescriptor] {
        var result: [UnifiedSourceDescriptor] = []

        for src in VideoSourceCatalog.allSources {
            result.append(
                UnifiedSourceDescriptor(
                    key: "native-video:\(src.id)",
                    name: src.name,
                    domain: .video,
                    category: "adult",
                    isJsPlugin: false,
                    baseUrl: src.baseUrl,
                    domains: [],
                    linkPatterns: [],
                    idPattern: "",
                    enabled: true,
                    confirmationRuleJson: nil
                )
            )
        }

        for comic in ComicSourceCatalog.allSources {
            result.append(
                UnifiedSourceDescriptor(
                    key: "native-comic:\(comic.id)",
                    name: comic.name,
                    domain: .comic,
                    category: "doujin",
                    isJsPlugin: false,
                    baseUrl: comic.baseUrl,
                    domains: [],
                    linkPatterns: [],
                    idPattern: "",
                    enabled: true,
                    confirmationRuleJson: nil
                )
            )
        }

        for live in LiveSourceCatalog.allSources where live.id != LiveSourceCatalog.allSourcesID {
            result.append(
                UnifiedSourceDescriptor(
                    key: "native-live:\(live.id)",
                    name: live.name,
                    domain: .live,
                    category: "live",
                    isJsPlugin: false,
                    baseUrl: "",
                    domains: [],
                    linkPatterns: [],
                    idPattern: "",
                    enabled: true,
                    confirmationRuleJson: nil
                )
            )
        }

        for board in ForumSourceCatalog.allBoards {
            result.append(
                UnifiedSourceDescriptor(
                    key: "native-forum:\(board.id)",
                    name: board.name,
                    domain: .forum,
                    category: "forum",
                    isJsPlugin: false,
                    baseUrl: "",
                    domains: [],
                    linkPatterns: [],
                    idPattern: "",
                    enabled: true,
                    confirmationRuleJson: nil
                )
            )
        }

        for plugin in AuroraCoreManager.shared.plugins where plugin.enabled && plugin.hasSearch && !plugin.metadataOnly && !plugin.reverseSearchOnly {
            let domain: UnifiedSourceDomain
            switch plugin.type {
            case "comic": domain = .comic
            case "video": domain = .video
            default: domain = .plugin
            }
            result.append(
                UnifiedSourceDescriptor(
                    key: "plugin:\(plugin.key)",
                    name: plugin.name,
                    domain: domain,
                    category: plugin.category,
                    isJsPlugin: true,
                    baseUrl: plugin.homepage,
                    domains: plugin.domains,
                    linkPatterns: plugin.linkPatterns,
                    idPattern: plugin.idPattern,
                    enabled: plugin.enabled,
                    confirmationRuleJson: plugin.confirmationRuleJson
                )
            )
        }

        return result
    }

    public static func catalogJsonForWorkRefs() -> String {
        let entries: [[String: Any]] = allSources()
            .filter { !$0.linkPatterns.isEmpty || !$0.idPattern.isEmpty }
            .map { src in
                [
                    "key": src.key,
                    "enabled": src.enabled,
                    "detail": true,
                    "category": src.category,
                    "linkPatterns": src.linkPatterns,
                    "idPattern": src.idPattern,
                ]
            }
        guard let data = try? JSONSerialization.data(withJSONObject: entries),
              let raw = String(data: data, encoding: .utf8) else {
            return "[]"
        }
        return raw
    }
}
