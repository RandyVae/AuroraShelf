import Foundation

/// Native adapter for https://fans-video.com (`fanvide`: popular, new, tag feeds, client-side `/search`, and `video.twimg.com` streams without `Referer`).
public actor FanvideSourceService {
    public static let shared = FanvideSourceService()
    public static let baseURL = "https://fans-video.com"
    private static let userAgent = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1"
    private static let searchPageSize = 48
    private static let searchCacheTTL: TimeInterval = 10 * 60
    private static let maxPreviewCacheEntries = 1024
    private static let maxTitleLength = 96

    public struct ParsedCard: Sendable {
        public let item: VideoItem
        public let searchText: String
        public let previewURL: String?
    }

    private static let tagSlugByCategory: [String: String] = [
        "巨乳": "t-f7f4f352",
        "中出": "t-3fe20114",
        "素人": "t-efc8194a",
        "人妻": "t-a3744f95",
        "个人拍摄": "t-2c270423",
        "自拍": "t-b03ff91d",
        "潮吹": "t-9cdef303",
        "NTR": "t-d589eb80",
        "颜出": "t-f56467f2",
        "美女": "t-a04d5bfd",
    ]

    private var previewCache: [String: String] = [:]
    private var previewInsertionOrder: [String] = []
    private var cachedSearchEntries: (fetchedAt: Date, entries: [ParsedCard])?
    private let session: URLSession

    private init() {
        let config = URLSessionConfiguration.default
        config.timeoutIntervalForRequest = 15
        config.timeoutIntervalForResource = 30
        config.httpMaximumConnectionsPerHost = 6
        config.httpAdditionalHeaders = ["User-Agent": Self.userAgent]
        self.session = URLSession.permissive(configuration: config)
    }

    public static func feedURL(category: String, page: Int = 1) -> URL? {
        let safePage = max(page, 1)
        let trimmed = category.trimmingCharacters(in: .whitespacesAndNewlines)
        if let tagSlug = tagSlugByCategory[trimmed] ?? tagSlugByCategory[trimmed.uppercased()] {
            let suffix = safePage <= 1 ? "" : "-\(safePage)"
            return URL(string: "\(baseURL)/tag/\(tagSlug)\(suffix)")
        }
        if trimmed == "最新" || trimmed.lowercased() == "new" {
            let path = safePage <= 1 ? "/new" : "/new-\(safePage)"
            return URL(string: "\(baseURL)\(path)")
        }
        let path = safePage <= 1 ? "/" : "/popular-\(safePage)"
        return URL(string: "\(baseURL)\(path)")
    }

    public func fetchFeed(category: String = "热门", page: Int = 1) async throws -> [VideoItem] {
        let safePage = max(page, 1)
        guard let url = Self.feedURL(category: category, page: safePage) else {
            throw VideoFeedError.invalidURL(source: "fanvide")
        }
        let (status, html) = try await fetchHTML(url: url, referer: "\(Self.baseURL)/")
        if status == 404 && safePage > 1 {
            return []
        }
        guard (200...299).contains(status) else {
            throw VideoFeedError.httpStatus(source: "fanvide", statusCode: status)
        }
        let cards = Self.parseFeedHTML(html, baseURL: url, category: category)
        for card in cards {
            if let preview = card.previewURL, let slug = Self.extractSlug(from: card.item.playbackUrl) {
                rememberPreview(slug: slug, url: preview)
            }
        }
        let items = cards.map(\.item)
        if safePage == 1 && items.isEmpty {
            throw VideoFeedError.malformedResponse(source: "fanvide")
        }
        return items
    }

    public func search(query: String, page: Int = 1) async throws -> [VideoItem] {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return [] }
        let entries = try await loadSearchEntries()
        return Self.filterSearchEntries(entries, query: trimmed, page: max(page, 1))
    }

    public func resolvePlayback(pageUrl: String, title: String) async throws -> PlaybackSourceResult {
        let canonical = Self.canonicalVideoURL(from: pageUrl) ?? pageUrl
        guard let url = URL(string: canonical) else {
            throw VideoFeedError.invalidURL(source: "fanvide")
        }
        let slug = Self.extractSlug(from: canonical)
        do {
            let (status, html) = try await fetchHTML(url: url, referer: "\(Self.baseURL)/")
            if (200...299).contains(status),
               let streamURL = Self.extractStreamURL(from: html, baseURL: url) {
                // Critical: video.twimg.com returns HTTP 403 when a non-Twitter Referer is sent.
                return PlaybackSourceResult(url: streamURL, referer: nil, title: title)
            }
            if let slug, let preview = previewCache[slug], let previewURL = URL(string: preview) {
                return PlaybackSourceResult(url: previewURL, referer: nil, title: title)
            }
            if !(200...299).contains(status) {
                throw VideoFeedError.httpStatus(source: "fanvide", statusCode: status)
            }
            throw VideoFeedError.malformedResponse(source: "fanvide")
        } catch {
            if let slug, let preview = previewCache[slug], let previewURL = URL(string: preview) {
                return PlaybackSourceResult(url: previewURL, referer: nil, title: title)
            }
            throw error
        }
    }

    public static func parseFeedHTML(_ html: String, baseURL: URL, category: String) -> [ParsedCard] {
        guard let cardRegex = try? NSRegularExpression(
            pattern: #"(?is)<a\b([^>]*\bclass\s*=\s*['"][^'"]*\bcard\b[^'"]*['"][^>]*)>(.*?)</a>"#
        ) else {
            return []
        }
        let nsHTML = html as NSString
        let matches = cardRegex.matches(in: html, range: NSRange(location: 0, length: nsHTML.length))
        var seenIDs = Set<String>()
        var cards: [ParsedCard] = []

        for match in matches {
            let attributes = nsHTML.substring(with: match.range(at: 1))
            let body = nsHTML.substring(with: match.range(at: 2))
            guard let rawHref = attribute("href", in: attributes) else { continue }
            let resolvedURL = URL(string: decodeHTML(rawHref), relativeTo: baseURL)?.absoluteURL
            let slug = extractSlug(from: rawHref) ?? resolvedURL.flatMap { extractSlug(from: $0.absoluteString) }
            guard let slug, !slug.isEmpty else { continue }
            let itemID = "fanvide-\(slug)"
            guard seenIDs.insert(itemID).inserted else { continue }

            let pageURL = "\(Self.baseURL)/v/\(slug)"
            let author = extractSpanText(classToken: "cn", in: body)
            let views = extractSpanText(classToken: "vb", in: body)
            let rawThumb = firstImageSrc(in: body)
            let coverURL = rawThumb.flatMap { URL(string: decodeHTML($0), relativeTo: baseURL)?.absoluteURL.absoluteString } ?? ""
            let previewURL = attribute("data-pv", in: attributes)
                .map(decodeHTML)
                .flatMap { raw -> String? in
                    let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
                    return trimmed.hasPrefix("http") ? trimmed : nil
                }

            let rawDataK = decodeHTML(attribute("data-k", in: attributes) ?? "")
                .replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression)
                .trimmingCharacters(in: .whitespacesAndNewlines)
            let title = cleanCardTitle(dataK: rawDataK, author: author, slug: slug)
            let subtitleParts = [author.isEmpty ? "fanvide" : author, views].filter { !$0.isEmpty }
            let searchText = [rawDataK, author, title, slug]
                .filter { !$0.isEmpty }
                .joined(separator: " ")
                .lowercased()

            let item = VideoItem(
                id: itemID,
                title: title,
                subtitle: subtitleParts.joined(separator: " · "),
                coverUrl: coverURL,
                heroCoverUrl: coverURL.isEmpty ? nil : coverURL,
                playbackUrl: pageURL,
                duration: "",
                rating: views,
                tags: ["fanvide", category],
                category: category,
                isTop10: false,
                rankNumber: nil,
                sourceName: "fanvide"
            )
            cards.append(ParsedCard(item: item, searchText: searchText, previewURL: previewURL))
        }
        return cards
    }

    public static func filterSearchEntries(_ entries: [ParsedCard], query: String, page: Int = 1) -> [VideoItem] {
        let tokens = query.trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .components(separatedBy: .whitespacesAndNewlines)
            .filter { !$0.isEmpty }
        guard !tokens.isEmpty else { return [] }
        let matched = entries
            .filter { entry in tokens.allSatisfy { entry.searchText.contains($0) } }
            .map(\.item)
        let start = (max(page, 1) - 1) * searchPageSize
        guard start < matched.count else { return [] }
        let end = min(start + searchPageSize, matched.count)
        return Array(matched[start..<end])
    }

    public static func extractStreamURL(from detailHTML: String, baseURL: URL) -> URL? {
        let patterns = [
            #"(?is)<div\b[^>]*class\s*=\s*['"][^'"]*\bplayer\b[^'"]*['"][^>]*\bdata-src\s*=\s*['"]([^'"]+)['"]"#,
            #"(?is)\bdata-src\s*=\s*['"]([^'"]+(?:\.mp4|\.m3u8)[^'"]*)['"]"#,
            #"(?is)<source\b[^>]*\bsrc\s*=\s*['"]([^'"]+)['"]"#,
            #"(?is)<video\b[^>]*\bsrc\s*=\s*['"]([^'"]+)['"]"#
        ]
        let nsHTML = detailHTML as NSString
        let fullRange = NSRange(location: 0, length: nsHTML.length)
        for pattern in patterns {
            guard let regex = try? NSRegularExpression(pattern: pattern),
                  let match = regex.firstMatch(in: detailHTML, range: fullRange),
                  match.numberOfRanges > 1 else { continue }
            let raw = decodeHTML(nsHTML.substring(with: match.range(at: 1)))
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if !raw.isEmpty,
               let url = URL(string: raw, relativeTo: baseURL)?.absoluteURL,
               ["http", "https"].contains(url.scheme?.lowercased() ?? "") {
                return url
            }
        }
        return nil
    }

    public static func extractSlug(from rawURL: String) -> String? {
        let trimmed = rawURL.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let regex = try? NSRegularExpression(pattern: #"(?:^|/|(?:\.\./)+)v/([^/?#]+)"#) else {
            return nil
        }
        let ns = trimmed as NSString
        guard let match = regex.firstMatch(in: trimmed, range: NSRange(location: 0, length: ns.length)),
              match.numberOfRanges > 1 else {
            return nil
        }
        let slug = ns.substring(with: match.range(at: 1)).trimmingCharacters(in: .whitespacesAndNewlines)
        return slug.isEmpty ? nil : slug
    }

    public static func canonicalVideoURL(from rawURL: String) -> String? {
        guard let slug = extractSlug(from: rawURL) else { return nil }
        return "\(baseURL)/v/\(slug)"
    }

    private func loadSearchEntries() async throws -> [ParsedCard] {
        if let cached = cachedSearchEntries,
           Date().timeIntervalSince(cached.fetchedAt) < Self.searchCacheTTL,
           !cached.entries.isEmpty {
            return cached.entries
        }
        guard let url = URL(string: "\(Self.baseURL)/search") else {
            throw VideoFeedError.invalidURL(source: "fanvide")
        }
        let (status, html) = try await fetchHTML(url: url, referer: "\(Self.baseURL)/")
        guard (200...299).contains(status) else {
            throw VideoFeedError.httpStatus(source: "fanvide", statusCode: status)
        }
        let parsed = Self.parseFeedHTML(html, baseURL: url, category: "搜索")
        for card in parsed {
            if let preview = card.previewURL, let slug = Self.extractSlug(from: card.item.playbackUrl) {
                rememberPreview(slug: slug, url: preview)
            }
        }
        if !parsed.isEmpty {
            cachedSearchEntries = (Date(), parsed)
        }
        return parsed
    }

    private func rememberPreview(slug: String, url: String) {
        if previewCache[slug] == nil {
            previewInsertionOrder.append(slug)
        }
        previewCache[slug] = url
        while previewInsertionOrder.count > Self.maxPreviewCacheEntries {
            let evicted = previewInsertionOrder.removeFirst()
            previewCache.removeValue(forKey: evicted)
        }
    }

    private func fetchHTML(url: URL, referer: String) async throws -> (Int, String) {
        var request = URLRequest(url: url)
        request.setValue(Self.userAgent, forHTTPHeaderField: "User-Agent")
        request.setValue("text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8", forHTTPHeaderField: "Accept")
        request.setValue("ja-JP,ja;q=0.9,en-US;q=0.8", forHTTPHeaderField: "Accept-Language")
        request.setValue(referer, forHTTPHeaderField: "Referer")
        let (data, response) = try await session.data(for: request)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        let html = String(data: data, encoding: .utf8) ?? String(decoding: data, as: UTF8.self)
        return (status, html)
    }

    private static func cleanCardTitle(dataK: String, author: String, slug: String) -> String {
        var cleaned = dataK
        if !author.isEmpty && cleaned.hasPrefix(author) {
            cleaned = String(cleaned.dropFirst(author.count)).trimmingCharacters(in: .whitespacesAndNewlines)
        }
        if cleaned.isEmpty {
            cleaned = author.isEmpty ? "fanvide \(slug)" : author
        }
        if cleaned.count <= maxTitleLength {
            return cleaned
        }
        let idx = cleaned.index(cleaned.startIndex, offsetBy: maxTitleLength - 1)
        return String(cleaned[..<idx]).trimmingCharacters(in: .whitespacesAndNewlines) + "…"
    }

    private static func extractSpanText(classToken: String, in html: String) -> String {
        let escaped = NSRegularExpression.escapedPattern(for: classToken)
        let pattern = "(?is)<span\\b[^>]*class\\s*=\\s*['\"][^'\"]*\\b\(escaped)\\b[^'\"]*['\"][^>]*>(.*?)</span>"
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return "" }
        let ns = html as NSString
        guard let match = regex.firstMatch(in: html, range: NSRange(location: 0, length: ns.length)),
              match.numberOfRanges > 1 else {
            return ""
        }
        return stripHTML(ns.substring(with: match.range(at: 1)))
    }

    private static func firstImageSrc(in html: String) -> String? {
        guard let imgRegex = try? NSRegularExpression(pattern: #"(?is)<img\b([^>]*)>"#) else { return nil }
        let ns = html as NSString
        guard let match = imgRegex.firstMatch(in: html, range: NSRange(location: 0, length: ns.length)) else { return nil }
        let attrs = ns.substring(with: match.range(at: 1))
        return attribute("data-src", in: attrs) ?? attribute("src", in: attrs)
    }

    private static func attribute(_ name: String, in attributes: String) -> String? {
        let escaped = NSRegularExpression.escapedPattern(for: name)
        let pattern = "(?is)\\b\(escaped)\\s*=\\s*(['\"])(.*?)\\1"
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return nil }
        let ns = attributes as NSString
        guard let match = regex.firstMatch(in: attributes, range: NSRange(location: 0, length: ns.length)),
              match.numberOfRanges > 2 else {
            return nil
        }
        return ns.substring(with: match.range(at: 2))
    }

    private static func stripHTML(_ value: String) -> String {
        guard let regex = try? NSRegularExpression(pattern: #"(?is)<[^>]+>"#) else { return value }
        let ns = value as NSString
        return decodeHTML(regex.stringByReplacingMatches(in: value, range: NSRange(location: 0, length: ns.length), withTemplate: " "))
            .replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func decodeHTML(_ value: String) -> String {
        value
            .replacingOccurrences(of: "&amp;", with: "&")
            .replacingOccurrences(of: "&quot;", with: "\"")
            .replacingOccurrences(of: "&#39;", with: "'")
            .replacingOccurrences(of: "&#039;", with: "'")
            .replacingOccurrences(of: "&apos;", with: "'")
            .replacingOccurrences(of: "&lt;", with: "<")
            .replacingOccurrences(of: "&gt;", with: ">")
    }
}
