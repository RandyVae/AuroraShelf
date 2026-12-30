import Foundation

enum ComicSourceAdapter {
    static let userAgent = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 Version/17.0 Mobile/15E148 Safari/604.1"

    static func categoryID(sourceID: String, label: String) -> String {
        let maps: [String: [String: String]] = [
            "baozi": ["全部": "all", "恋爱": "lianai", "纯爱": "chunai", "古风": "gufeng", "都市": "dushi", "热血": "rexie", "搞笑": "gaoxiao"],
            "jm": ["全部": "0", "同人": "doujin", "单本": "single", "短篇": "short", "韩漫": "hanman", "美漫": "meiman", "3D": "3D"],
            "komiic": ["全部": "0", "爱情": "1", "冒险": "8", "魔幻": "11", "科幻": "17", "热血": "21", "恐怖": "27", "百合": "9"],
            "dongman91": ["全部": "tongrenzhi", "精选漫画": "tongrenzhi", "日韩专区": "hanman", "欧美连载": "books"],
            "8muses": ["全部": "browse", "Popular": "popular", "New": "new", "Classics": "top"],
            "gedecomix": ["全部": "", "Latest": "", "Trending": "trending", "Manhwa": "", "热度": "views", "评分": "rating"],
            "copy": ["全部": "", "日漫": "riman", "韩漫": "hanman", "美漫": "meiman", "爱情": "aiqing", "欢乐向": "huanlexiang", "冒险": "maoxian", "奇幻": "qihuan", "百合": "baihe", "校园": "xiaoyuan", "科幻": "kehuan"],
            "ikmmh": ["全部": "全部"],
            "ehentai": ["全部": "0", "Doujinshi": "2", "Manga": "4", "Artist CG": "8"],
            "jcomic": ["全部": "最近更新", "最近更新": "最近更新", "全彩": "全彩", "同人": "同人", "單行本": "單行本", "单行本": "單行本", "長篇": "長篇", "长篇": "長篇", "短篇": "短篇", "WEBTOON": "WEBTOON", "条漫": "WEBTOON", "隨機": "隨機", "随机": "隨機"],
            "manwa": ["全部": "all", "排行榜": "rank", "禁漫": "gender:1", "一般向": "gender:2", "BL向": "gender:0", "全彩": "tag:全彩", "韩漫": "tag:韩漫", "日漫": "tag:日漫"]
        ]
        return maps[sourceID]?[label] ?? label
    }

    static func browseURL(source: ComicSourceDefinition, category: String, page: Int) -> URL? {
        let page = max(page, 1)
        let id = categoryID(sourceID: source.id, label: category)
        let encoded = query(id)
        switch source.id {
        case "baozi":
            return URL(string: "https://www.twmanga.com/api/bzmhq/amp_comic_list?type=\(id)&region=all&state=all&filter=%2A&page=\(page)&limit=36&language=cn")
        case "jm":
            return URL(string: "https://www.cdnhjk.net/categories/filter?o=mr&c=\(encoded)&page=\(page)")
        case "komiic":
            return URL(string: "https://komiic.com/api/query")
        case "copy":
            return URL(string: "https://api.2024manga.com/api/v3/comics?limit=24&offset=\((page - 1) * 24)&ordering=-datetime_updated&theme=\(encoded)&top=&platform=3")
        case "picacg":
            let sort = ["官方推荐": "dd", "生肉": "ld", "Cosplay": "vd", "重口": "vd", "纯爱": "dd"][category] ?? "dd"
            return URL(string: "https://picaapi.picacomic.com/comics?page=\(page)&s=\(sort)")
        case "dongman91":
            let path = id == "ranking" ? "/ranking/" : "/manga/\(id)/"
            return URL(string: "https://91dongman.net\(page == 1 ? path : path + "\(page)/")")
        case "8muses":
            let path = id.isEmpty ? "browse" : id
            return URL(string: "https://8muses.io/\(path)\(page == 1 ? "" : "?page=\(page)")")
        case "gedecomix":
            let path = page == 1 ? "/porn-comics/" : "/porn-comics/page/\(page)/"
            let order = id.isEmpty ? "" : "?m_orderby=\(encoded)"
            return URL(string: "https://gedecomix.com\(path)\(order)")
        case "ikmmh":
            return URL(string: "https://ymcdnyfqdapp.ikmmh.com/booklists/9/\(encoded)/3/\(page).html")
        case "ehentai":
            var components = URLComponents(string: "https://e-hentai.org/")
            var items: [URLQueryItem] = []
            if page > 1 { items.append(URLQueryItem(name: "page", value: String(page - 1))) }
            if id != "0", let mask = Int(id) { items.append(URLQueryItem(name: "f_cats", value: String(0x3ff ^ mask))) }
            components?.queryItems = items.isEmpty ? nil : items
            return components?.url
        case "jcomic":
            let cat = id.isEmpty ? "最近更新" : id
            let encodedCat = pathSegment(cat)
            return URL(string: "https://jcomic.net/cat/\(encodedCat)\(page > 1 ? "/\(page)" : "")")
        case "manwa":
            if id == "rank" {
                return page == 1 ? URL(string: "https://manwa.me/rank") : nil
            }
            if id.hasPrefix("gender:") {
                let gender = String(id.dropFirst("gender:".count))
                return URL(string: "https://manwa.me/booklist?gender=\(gender)&page=\(page)")
            }
            if id.hasPrefix("tag:") {
                let tag = queryValue(String(id.dropFirst("tag:".count)))
                return URL(string: "https://manwa.me/booklist?tag=\(tag)&page=\(page)")
            }
            return URL(string: "https://manwa.me/booklist?page=\(page)")
        default: return nil
        }
    }

    static func searchURL(source: ComicSourceDefinition, query: String, page: Int) -> URL? {
        let q = queryValue(query)
        switch source.id {
        case "baozi": return URL(string: "https://www.twmanga.com/search?q=\(q)")
        case "jm": return URL(string: "https://www.cdnhjk.net/search?search_query=\(q)&o=mr&page=\(max(page, 1))")
        case "komiic": return URL(string: "https://komiic.com/api/query")
        case "copy": return URL(string: "https://api.2024manga.com/api/v3/search/comic?limit=24&offset=\((page - 1) * 24)&q=\(q)&q_type=&platform=3")
        case "dongman91": return URL(string: "https://91dongman.net/search-result/?q=\(q)\(page > 1 ? "&page=\(page)" : "")")
        case "8muses": return URL(string: "https://8muses.io/search?q=\(q)\(page > 1 ? "&page=\(page)" : "")")
        case "gedecomix": return URL(string: "https://gedecomix.com/?s=\(q)&post_type=wp-manga\(page > 1 ? "&paged=\(page)" : "")")
        case "ikmmh": return URL(string: "https://ymcdnyfqdapp.ikmmh.com/search?searchkey=\(q)")
        case "ehentai": return URL(string: "https://e-hentai.org/?f_search=\(q)\(page > 1 ? "&page=\(page - 1)" : "")")
        case "jcomic":
            let encodedQuery = pathSegment(query.trimmingCharacters(in: .whitespacesAndNewlines))
            guard !encodedQuery.isEmpty else { return nil }
            return URL(string: "https://jcomic.net/search/\(encodedQuery)\(page > 1 ? "/\(page)" : "")")
        case "manwa":
            return URL(string: "https://manwa.me/search?keyword=\(q)\(page > 1 ? "&page=\(page)" : "")")
        default: return nil
        }
    }

    static func decodeCopyComicFeed(_ data: Data) throws -> [ComicItem] {
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let results = root["results"] as? [String: Any],
              let list = results["list"] as? [[String: Any]] else {
            throw ComicFetchError.malformedResponse
        }
        return list.compactMap { raw in
            let item = raw["comic"] as? [String: Any] ?? raw
            guard let id = item["path_word"] as? String, !id.isEmpty,
                  let title = item["name"] as? String, !title.isEmpty else { return nil }
            let author = ((item["author"] as? [[String: Any]])?.first?["name"] as? String) ?? ""
            let tags = (item["theme"] as? [[String: Any]] ?? []).compactMap { $0["name"] as? String }
            return ComicItem(id: id, sourceId: "copy", title: title, author: author, coverUrl: item["cover"] as? String ?? "", tags: tags)
        }
    }

    static func decodeKomiicFeed(_ data: Data, operation: String) throws -> [ComicItem] {
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw ComicFetchError.malformedResponse
        }
        if let errors = root["errors"] as? [[String: Any]], !errors.isEmpty {
            throw ComicFetchError.networkError(errors.first?["message"] as? String ?? "Komiic 查询失败。")
        }
        guard let data = root["data"] as? [String: Any] else {
            throw ComicFetchError.malformedResponse
        }
        let responseKey = (data[operation] != nil) ? operation : (operation == "recentUpdate" ? "recentUpdate" : "comicByCategories")
        guard let list = data[responseKey] as? [[String: Any]] else {
            throw ComicFetchError.malformedResponse
        }
        return list.compactMap { raw in
            guard let id = raw["id"] as? String, !id.isEmpty,
                  let title = raw["title"] as? String, !title.isEmpty else { return nil }
            let authors = (raw["authors"] as? [[String: Any]] ?? []).compactMap { $0["name"] as? String }
            let tags = (raw["categories"] as? [[String: Any]] ?? []).compactMap { $0["name"] as? String }
            return ComicItem(id: id, sourceId: "komiic", title: title, author: authors.first ?? "", coverUrl: raw["imageUrl"] as? String ?? "", tags: tags)
        }
    }

    static func decodeIkmmhPageBatch(_ data: Data, referer: String) throws -> (pages: [ComicPage], total: Int) {
        guard let root = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              let payload = root["data"] as? [String: Any],
              let rawPages = payload["pic"] as? [[String: Any]],
              let baseURL = URL(string: "https://ymcdnyfqdapp.ikmmh.com") else {
            throw ComicFetchError.malformedResponse
        }
        let headers = requestHeaders(sourceID: "ikmmh", referer: referer)
        let pages = rawPages.compactMap { row -> ComicPage? in
            guard let rawURL = row["pic"] as? String, !rawURL.isEmpty,
                  let url = URL(string: rawURL, relativeTo: baseURL)?.absoluteURL,
                  url.scheme == "https", url.host != nil else { return nil }
            return ComicPage(imageUrl: url.absoluteString, referer: referer, headers: headers)
        }
        return (pages, payload["total"] as? Int ?? 0)
    }

    static func decodePicacgComicFeed(_ data: Data) throws -> [ComicItem] {
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let data = root["data"] as? [String: Any],
              let comics = data["comics"] as? [String: Any],
              let docs = comics["docs"] as? [[String: Any]] else {
            throw ComicFetchError.malformedResponse
        }
        return docs.compactMap { raw in
            guard let id = raw["_id"] as? String ?? raw["id"] as? String, !id.isEmpty,
                  let title = raw["title"] as? String, !title.isEmpty else { return nil }
            let thumb = raw["thumb"] as? [String: Any] ?? [:]
            let server = thumb["fileServer"] as? String ?? ""
            let path = thumb["path"] as? String ?? ""
            let categories = raw["categories"] as? [String] ?? []
            let cover = server.isEmpty || path.isEmpty ? "" : "\(server)/static/\(path)"
            return ComicItem(id: id, sourceId: "picacg", title: title, author: raw["author"] as? String ?? "", coverUrl: cover, tags: categories)
        }
    }

    static func parseHTMLList(_ html: String, source: ComicSourceDefinition, finalURL: URL) -> [ComicItem] {
        if source.id == "jcomic" {
            return parseJComicList(html, finalURL: finalURL)
        }
        if source.id == "manwa" {
            return parseManwaList(html, finalURL: finalURL)
        }
        let pathPattern: String
        switch source.id {
        case "baozi": pathPattern = #"/comic/([^/?#]+)"#
        case "dongman91": pathPattern = #"/comic/(\d+)"#
        case "8muses": pathPattern = #"/g/(\d+)"#
        case "gedecomix": pathPattern = #"/porncomic/([^/?#]+)"#
        case "ikmmh": pathPattern = #"/book/([^/?#]+)"#
        case "ehentai": pathPattern = #"/g/(\d+)/([a-f0-9]+)"#
        default: return []
        }
        guard let anchorRegex = try? NSRegularExpression(pattern: #"(?is)<a\b([^>]*)>(.*?)</a>"#),
              let idRegex = try? NSRegularExpression(pattern: pathPattern, options: [.caseInsensitive]) else { return [] }
        let ns = html as NSString
        let all = NSRange(location: 0, length: ns.length)
        var items: [ComicItem] = []
        var seen = Set<String>()
        for match in anchorRegex.matches(in: html, range: all) {
            let attributes = ns.substring(with: match.range(at: 1))
            guard let href = attribute("href", in: attributes),
                  let url = URL(string: decodeHTML(href), relativeTo: finalURL)?.absoluteURL,
                  url.host?.lowercased() == finalURL.host?.lowercased(),
                  let idMatch = idRegex.firstMatch(in: url.absoluteString, range: NSRange(url.absoluteString.startIndex..., in: url.absoluteString)),
                  let idRange = Range(idMatch.range(at: 1), in: url.absoluteString) else { continue }
            var id = String(url.absoluteString[idRange])
            if source.id == "ehentai", idMatch.numberOfRanges > 2,
               let tokenRange = Range(idMatch.range(at: 2), in: url.absoluteString) {
                id += "/" + url.absoluteString[tokenRange]
            }
            guard seen.insert(id).inserted else { continue }
            let body = ns.substring(with: match.range(at: 2))
            let context = cardContext(in: ns, around: match.range)
            let titleCandidates = [
                attribute("title", in: attributes),
                textContent(matching: #"(?is)<strong\b[^>]*>(.*?)</strong>"#, in: body),
                attribute("title", in: body),
                attribute("alt", in: body),
                textContent(matching: #"(?is)<(?:span|h[1-6])\b[^>]*class=['\"][^'\"]*(?:mc-card__title|grid-card__title|card-title|title)[^'\"]*['\"][^>]*>(.*?)</(?:span|h[1-6])>"#, in: body),
                attribute("alt", in: context),
                stripHTML(body)
            ]
            let title = titleCandidates
                .compactMap { $0.map(decodeHTML) }
                .map { stripHTML($0).trimmingCharacters(in: .whitespacesAndNewlines) }
                .first { !$0.isEmpty } ?? ""
            guard !title.isEmpty else { continue }
            let coverImgAttrs = textContent(matching: #"(?is)<img\b([^>]*class=['\"][^'\"]*cover__image[^'\"]*['\"][^>]*)>"#, in: body) ?? body
            let rawImage = ["data-src", "data-original", "data-lazy-src", "src"]
                .compactMap { attribute($0, in: coverImgAttrs) ?? attribute($0, in: context) ?? attribute($0, in: body) }
                .first { !$0.hasPrefix("data:") && !$0.contains("default_cover") && !$0.contains("flags/") }
            let cover = rawImage.flatMap { URL(string: decodeHTML($0), relativeTo: finalURL)?.absoluteURL.absoluteString } ?? ""
            let chapter = source.id == "ehentai" ? [ComicChapter(id: id, title: "完整画廊")] : []
            items.append(ComicItem(id: id, sourceId: source.id, title: title, author: "", coverUrl: cover, chapters: chapter, latestChapterTitle: chapter.first?.title ?? ""))
        }
        return items
    }

    private static func parseJComicList(_ html: String, finalURL: URL) -> [ComicItem] {
        guard let anchorRegex = try? NSRegularExpression(pattern: #"(?is)<a\b([^>]*)href\s*=\s*(['"])([^'"]*(?:/eps/|/page/)[^'"]*)\2([^>]*)>(.*?)</a>"#) else {
            return []
        }
        let ns = html as NSString
        var items: [ComicItem] = []
        var seen = Set<String>()
        for match in anchorRegex.matches(in: html, range: NSRange(location: 0, length: ns.length)) {
            let rawHref = decodeHTML(ns.substring(with: match.range(at: 3)))
            guard let slug = extractJComicSlug(from: rawHref), seen.insert(slug).inserted else { continue }
            let start = max(0, match.range.location - 40)
            let spanEnd = min(ns.length, match.range.location + 2_200)
            let block = ns.substring(with: NSRange(location: start, length: spanEnd - start))
            let titleCandidates = [
                textContent(matching: #"(?is)<p\b[^>]*class=['"][^'"]*\bcomic-title\b[^'"]*['"][^>]*>(.*?)</p>"#, in: block),
                attribute("title", in: ns.substring(with: match.range(at: 1)) + " " + ns.substring(with: match.range(at: 4))),
                attribute("alt", in: block),
                slug
            ]
            let title = titleCandidates
                .compactMap { $0.map(decodeHTML) }
                .map { stripHTML($0).trimmingCharacters(in: .whitespacesAndNewlines) }
                .first { !$0.isEmpty } ?? slug
            let author = textContent(matching: #"(?is)href=['"]/author/[^'"]*['"][^>]*>\s*(?:<button[^>]*>)?([^<]+)"#, in: block)
                .map { stripHTML(decodeHTML($0)) } ?? ""
            let cover = extractJComicImageURL(from: block, baseURL: finalURL) ?? ""
            items.append(ComicItem(id: slug, sourceId: "jcomic", title: title, author: author, coverUrl: cover, tags: []))
        }
        return items
    }

    private static func parseManwaList(_ html: String, finalURL: URL) -> [ComicItem] {
        guard let anchorRegex = try? NSRegularExpression(pattern: #"(?is)<a\b([^>]*)>(.*?)</a>"#),
              let idRegex = try? NSRegularExpression(pattern: #"/book/(\d+)"#) else { return [] }
        let ns = html as NSString
        var items: [ComicItem] = []
        var seen = Set<String>()
        for match in anchorRegex.matches(in: html, range: NSRange(location: 0, length: ns.length)) {
            let attributes = ns.substring(with: match.range(at: 1))
            guard let href = attribute("href", in: attributes),
                  let idMatch = idRegex.firstMatch(in: href, range: NSRange(href.startIndex..., in: href)),
                  let idRange = Range(idMatch.range(at: 1), in: href) else { continue }
            let id = String(href[idRange])
            guard seen.insert(id).inserted else { continue }
            let body = ns.substring(with: match.range(at: 2))
            let context = manwaCardContext(in: ns, around: match.range)
            let titleCandidates = [
                attribute("title", in: attributes),
                textContent(matching: #"(?is)<(?:p|a)\b[^>]*class=['"][^'"]*(?:manga-list-2-title|book-list-info-title|rank-list-info-title)[^'"]*['"][^>]*>(.*?)</(?:p|a)>"#, in: context),
                attribute("alt", in: body),
                attribute("alt", in: context),
                stripHTML(body)
            ]
            let title = titleCandidates
                .compactMap { $0.map(decodeHTML) }
                .map { stripHTML($0).trimmingCharacters(in: .whitespacesAndNewlines) }
                .first { !$0.isEmpty } ?? ""
            guard !title.isEmpty else { continue }
            let coverCandidates = ["data-original", "data-src", "data-lazy-src", "src"].compactMap {
                attribute($0, in: body) ?? attribute($0, in: context)
            }
            let rawCover = coverCandidates.first { candidate in
                let lower = candidate.lowercased()
                return !lower.hasPrefix("data:") && !isManwaPlaceholderImage(lower)
            }
            let cover = rawCover.flatMap { URL(string: decodeHTML($0), relativeTo: finalURL)?.absoluteURL.absoluteString } ?? ""
            items.append(ComicItem(id: id, sourceId: "manwa", title: title, author: "", coverUrl: cover, tags: []))
        }
        return items
    }

    private static func manwaCardContext(in html: NSString, around range: NSRange) -> String {
        let before = NSRange(location: 0, length: range.location)
        let prevLi = html.range(of: "<li", options: .backwards, range: before)
        if prevLi.location != NSNotFound {
            let after = NSRange(location: NSMaxRange(range), length: html.length - NSMaxRange(range))
            let closing = html.range(of: "</li>", range: after)
            let end = closing.location == NSNotFound ? NSMaxRange(range) : NSMaxRange(closing)
            if end >= prevLi.location, end - prevLi.location < 4_000 {
                return html.substring(with: NSRange(location: prevLi.location, length: end - prevLi.location))
            }
        }
        return cardContext(in: html, around: range)
    }

    static func parseChapters(_ html: String, sourceID: String, finalURL: URL) -> [ComicChapter] {
        if sourceID == "jcomic" {
            return parseJComicChapters(html)
        }
        guard let regex = try? NSRegularExpression(pattern: #"(?is)<a\b([^>]*)>(.*?)</a>"#) else { return [] }
        let ns = html as NSString
        var chapters: [ComicChapter] = []
        var seen = Set<String>()
        for match in regex.matches(in: html, range: NSRange(location: 0, length: ns.length)) {
            let attributes = ns.substring(with: match.range(at: 1))
            let body = ns.substring(with: match.range(at: 2))
            if sourceID == "gedecomix" {
                let lowerAttrs = attributes.lowercased()
                if lowerAttrs.contains("mc-actions__first") || lowerAttrs.contains("mc-actions__last") {
                    continue
                }
            }
            guard let href = attribute("href", in: attributes), isChapterLink(href, sourceID: sourceID, finalURL: finalURL),
                  let url = URL(string: decodeHTML(href), relativeTo: finalURL)?.absoluteURL else { continue }
            let rawTitle = sourceID == "gedecomix"
                ? (textContent(matching: #"(?is)<span\b[^>]*class=['\"][^'\"]*\bmc-chapter__name\b[^'\"]*['\"][^>]*>(.*?)</span>"#, in: body)
                    .map(stripHTML) ?? stripHTML(body))
                : stripHTML(body)
            let title = rawTitle.trimmingCharacters(in: .whitespacesAndNewlines)
            if sourceID == "gedecomix" {
                let lowerTitle = title.lowercased()
                if lowerTitle == "start reading" || lowerTitle == "last chapter" { continue }
            }
            if sourceID == "manwa", title == "开始阅读" {
                continue
            }
            guard !title.isEmpty, seen.insert(url.absoluteString).inserted else { continue }
            chapters.append(ComicChapter(id: url.absoluteString, title: title))
            if chapters.count == 500 { break }
        }
        return sourceID == "gedecomix" ? Array(chapters.reversed()) : chapters
    }

    private static func parseJComicChapters(_ html: String) -> [ComicChapter] {
        guard let regex = try? NSRegularExpression(pattern: #"(?is)<a\b([^>]*)>(.*?)</a>"#) else { return [] }
        let ns = html as NSString
        var rawChapters: [(path: String, title: String, hasButton: Bool)] = []
        for match in regex.matches(in: html, range: NSRange(location: 0, length: ns.length)) {
            let attributes = ns.substring(with: match.range(at: 1))
            let body = ns.substring(with: match.range(at: 2))
            guard let rawHref = attribute("href", in: attributes),
                  let subPath = extractJComicSubPath(from: decodeHTML(rawHref), prefix: "/page/") else { continue }
            let lowerAttrs = attributes.lowercased()
            let lowerBody = body.lowercased()
            let hasExplicit = lowerBody.contains("<button") || lowerAttrs.contains("chip")
            let label = stripHTML(body).trimmingCharacters(in: .whitespacesAndNewlines)
            if hasExplicit && label.isEmpty { continue }
            let safePath = "/page/\(pathSegments(subPath))"
            rawChapters.append((path: safePath, title: label.isEmpty ? "全一话" : label, hasButton: hasExplicit))
        }
        let filtered = rawChapters.contains(where: \.hasButton)
            ? rawChapters.filter(\.hasButton)
            : rawChapters
        var chapters: [ComicChapter] = []
        var seen = Set<String>()
        for entry in filtered {
            guard seen.insert(entry.path).inserted else { continue }
            chapters.append(ComicChapter(id: entry.path, title: entry.title))
            if chapters.count == 500 { break }
        }
        return chapters
    }

    static func parseEHentaiImagePageLinks(_ html: String, baseURL: URL) -> [String] {
        guard let regex = try? NSRegularExpression(pattern: #"(?is)<a\b([^>]*)>(.*?)</a>"#) else { return [] }
        let ns = html as NSString
        var links: [(number: Int, url: String)] = []
        var seen = Set<String>()
        for match in regex.matches(in: html, range: NSRange(location: 0, length: ns.length)) {
            let attributes = ns.substring(with: match.range(at: 1))
            guard let rawHref = attribute("href", in: attributes),
                  let url = URL(string: decodeHTML(rawHref), relativeTo: baseURL)?.absoluteURL,
                  url.host?.lowercased() == "e-hentai.org" || url.host?.lowercased().hasSuffix(".e-hentai.org") == true,
                  url.path.contains("/s/"), seen.insert(url.absoluteString).inserted else { continue }
            let pageToken = url.path.split(separator: "/").last.map(String.init) ?? ""
            let pageNumber = pageToken.split(separator: "-").last.flatMap { Int($0) } ?? links.count + 1
            links.append((pageNumber, url.absoluteString))
        }
        return links.sorted { $0.number < $1.number }.map(\.url)
    }

    static func parseEHentaiPageCount(_ html: String) -> Int? {
        guard let regex = try? NSRegularExpression(pattern: #"(?i)Length:\s*(\d+)\s+pages?"#) else { return nil }
        let plainText = html
            .replacingOccurrences(of: #"(?is)<[^>]+>"#, with: " ", options: .regularExpression)
            .replacingOccurrences(of: "&nbsp;", with: " ")
        let ns = plainText as NSString
        guard let match = regex.firstMatch(in: plainText, range: NSRange(location: 0, length: ns.length)) else { return nil }
        return Int(ns.substring(with: match.range(at: 1)))
    }

    static func parseEightMusesPageCount(_ html: String) -> Int? {
        guard let regex = try? NSRegularExpression(pattern: #"(?i)\"numberOfPages\"\s*:\s*(\d+)|(\d+)\s+pages"#) else { return nil }
        let ns = html as NSString
        guard let match = regex.firstMatch(in: html, range: NSRange(location: 0, length: ns.length)) else { return nil }
        let range = match.range(at: 1).location == NSNotFound ? match.range(at: 2) : match.range(at: 1)
        return Int(ns.substring(with: range))
    }

    static func eightMusesPageURLs(comicID: String, count: Int) -> [URL] {
        guard !comicID.isEmpty else { return [] }
        let pageCount = min(max(count, 0), 1_000)
        guard pageCount > 0 else { return [] }
        return (1...pageCount).compactMap { page in
            URL(string: "https://8muses.io/api/legacy-media/\(comicID)/\(page)")
        }
    }

    static func parseEHentaiOriginalImageURL(_ html: String, pageURL: URL) -> URL? {
        guard let imageRegex = try? NSRegularExpression(pattern: #"(?is)<img\b([^>]*\bid=['\"]img['\"][^>]*)>"#) else { return nil }
        let ns = html as NSString
        guard let match = imageRegex.firstMatch(in: html, range: NSRange(location: 0, length: ns.length)) else { return nil }
        let attributes = ns.substring(with: match.range(at: 1))
        guard let source = attribute("src", in: attributes),
              let url = URL(string: decodeHTML(source), relativeTo: pageURL)?.absoluteURL,
              url.scheme?.lowercased() == "https",
              url.host != nil else { return nil }
        return url
    }

    static func parseJMScrambleID(_ html: String) -> Int? {
        guard let regex = try? NSRegularExpression(pattern: #"var\s+scramble_id\s*=\s*(\d+)"#) else { return nil }
        let ns = html as NSString
        guard let match = regex.firstMatch(in: html, range: NSRange(location: 0, length: ns.length)) else { return nil }
        return Int(ns.substring(with: match.range(at: 1)))
    }

    /// 禁漫天堂动态反混淆分段计算公式（与 Android 端 JmImageScrambler 保持 100% 像素级一致；GIF 不分割）
    static func jmSegmentCount(scrambleID: Int, photoID: String, imageName: String) -> Int {
        if imageName.lowercased().hasSuffix(".gif") { return 0 }
        guard let id = Int(photoID), id >= scrambleID else { return 0 }
        if id < 268_850 { return 10 }
        let modulus = id < 421_926 ? 10 : 8
        let digest = ComicProtocolSecrets.md5Hex("\(id)\(imageName)")
        guard let lastChar = digest.last, let asciiVal = lastChar.asciiValue else { return 0 }
        return (Int(asciiVal) % modulus) * 2 + 2
    }

    static func parseImagePages(_ html: String, baseURL: URL, referer: String, sourceID: String) -> [ComicPage] {
        let pageHTML: String
        if sourceID == "gedecomix" {
            pageHTML = firstElementContents(tag: "div", classToken: "mc-rpages", in: html)
                ?? firstElementContents(tag: "div", classToken: "reading-content", in: html)
                ?? ""
        } else if sourceID == "jcomic" {
            pageHTML = firstElementContents(tag: "div", classToken: "reader-pages", in: html) ?? html
        } else {
            pageHTML = html
        }
        guard !pageHTML.isEmpty else { return [] }
        guard let regex = try? NSRegularExpression(pattern: #"(?is)<img\b([^>]*)>"#) else { return [] }
        let ns = pageHTML as NSString
        var pages: [ComicPage] = []
        var seen = Set<String>()
        for match in regex.matches(in: pageHTML, range: NSRange(location: 0, length: ns.length)) {
            let attributes = ns.substring(with: match.range(at: 1))
            if sourceID == "jcomic" {
                let hasJcomicClass = attributes.lowercased().contains("jcomic-img")
                    || !pageHTML.lowercased().contains("jcomic-img")
                guard hasJcomicClass,
                      let imgURLString = extractJComicImageURL(fromAttributes: attributes, baseURL: baseURL),
                      !imgURLString.lowercased().hasSuffix("logo.png"),
                      seen.insert(imgURLString).inserted else { continue }
                pages.append(ComicPage(imageUrl: imgURLString, referer: referer, headers: requestHeaders(sourceID: sourceID, referer: referer)))
                if pages.count == 500 { break }
                continue
            }
            let alt = attribute("alt", in: attributes) ?? ""
            let candidates = (sourceID == "manwa"
                ? ["data-r-src", "data-original", "data-src", "src"]
                : ["data-src", "data-original", "data-lazy-src", "src"])
                .compactMap { attribute($0, in: attributes) }
                .filter { candidate in
                    let lower = candidate.lowercased()
                    return !lower.hasPrefix("data:") && (sourceID != "manwa" || !isManwaPlaceholderImage(lower))
                }
            guard let raw = candidates.first,
                  let url = URL(string: decodeHTML(raw), relativeTo: baseURL)?.absoluteURL,
                  seen.insert(url.absoluteString).inserted else { continue }
            if sourceID == "dongman91" {
                guard alt.range(of: #"^第\d+页$"#, options: .regularExpression) != nil,
                      !raw.lowercased().contains("cover-placeholder"),
                      !raw.lowercased().contains("/static/web/images/reader/") else { continue }
            }
            let value = url.absoluteString.lowercased()
            guard ["jpg", "jpeg", "png", "webp", "avif", "mwappimgs.cc"].contains(where: value.contains) else { continue }
            pages.append(ComicPage(imageUrl: url.absoluteString, referer: referer, headers: requestHeaders(sourceID: sourceID, referer: referer)))
            if pages.count == 500 { break }
        }
        return pages
    }

    private static func firstElementContents(tag: String, classToken: String, in html: String) -> String? {
        let openingPattern = "(?is)<\(tag)\\b(?=[^>]*\\bclass=['\"][^'\"]*\\b\(NSRegularExpression.escapedPattern(for: classToken))\\b[^'\"]*['\"])[^>]*>"
        guard let openingRegex = try? NSRegularExpression(pattern: openingPattern),
              let opening = openingRegex.firstMatch(in: html, range: NSRange(html.startIndex..., in: html)),
              let openingRange = Range(opening.range, in: html),
              let tokenRegex = try? NSRegularExpression(pattern: "(?is)</?\(tag)\\b[^>]*>") else { return nil }
        let contentStart = openingRange.upperBound
        var depth = 1
        for token in tokenRegex.matches(in: html, range: NSRange(contentStart..., in: html)) {
            guard let tokenRange = Range(token.range, in: html) else { continue }
            let value = html[tokenRange]
            if value.hasPrefix("</") {
                depth -= 1
                if depth == 0 { return String(html[contentStart..<tokenRange.lowerBound]) }
            } else if !value.hasSuffix("/>") {
                depth += 1
            }
        }
        return nil
    }

    static func requestHeaders(sourceID: String, referer: String) -> [String: String] {
        var headers = ["User-Agent": userAgent, "Referer": referer]
        if sourceID == "jcomic" {
            headers["Cookie"] = "jcomic_access=verified_user"
        }
        if sourceID == "ehentai" {
            headers["Cookie"] = "nw=1"
            headers["Accept-Language"] = "zh-CN,zh;q=0.9,en;q=0.8"
        }
        if sourceID == "copy" {
            headers.merge(["User-Agent": "COPY/2.2.0", "source": "copyApp", "webp": "1", "region": "1", "version": "2.2.0", "authorization": "Token", "platform": "3"]) { _, new in new }
        }
        return headers
    }

    static func pathSegment(_ value: String) -> String {
        let decoded = value.removingPercentEncoding ?? value
        let unreserved = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-._~"))
        return decoded.addingPercentEncoding(withAllowedCharacters: unreserved) ?? decoded
    }

    static func pathSegments(_ value: String) -> String {
        value.split(separator: "/").map { pathSegment(String($0)) }.joined(separator: "/")
    }

    private static func extractJComicSlug(from href: String) -> String? {
        extractJComicSubPath(from: href, prefix: "/eps/")
            ?? extractJComicSubPath(from: href, prefix: "/page/")
    }

    private static func extractJComicSubPath(from href: String, prefix: String) -> String? {
        var path = href.trimmingCharacters(in: .whitespacesAndNewlines)
        if let hash = path.firstIndex(of: "#") { path = String(path[..<hash]) }
        if let query = path.firstIndex(of: "?") { path = String(path[..<query]) }
        if path.lowercased().hasPrefix("http://") || path.lowercased().hasPrefix("https://") {
            if let schemeRange = path.range(of: "://"),
               let slashIndex = path[schemeRange.upperBound...].firstIndex(of: "/") {
                path = String(path[slashIndex...])
            } else {
                return nil
            }
        }
        guard path.hasPrefix(prefix) else { return nil }
        let rawSub = String(path.dropFirst(prefix.count))
        let decoded = rawSub.removingPercentEncoding ?? rawSub
        let trimmed = decoded.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        return trimmed.isEmpty ? nil : trimmed
    }

    private static func extractJComicImageURL(from htmlBlock: String, baseURL: URL) -> String? {
        guard let imgRegex = try? NSRegularExpression(pattern: #"(?is)<img\b([^>]*)>"#) else { return nil }
        let ns = htmlBlock as NSString
        for match in imgRegex.matches(in: htmlBlock, range: NSRange(location: 0, length: ns.length)) {
            if let url = extractJComicImageURL(fromAttributes: ns.substring(with: match.range(at: 1)), baseURL: baseURL) {
                return url
            }
        }
        return nil
    }

    private static func extractJComicImageURL(fromAttributes attributes: String, baseURL: URL) -> String? {
        var candidates: [String] = []
        if let fallback = attribute("data-fallback", in: attributes), !fallback.isEmpty {
            candidates.append(decodeHTML(fallback))
        }
        if let onerror = attribute("onerror", in: attributes) {
            let unescaped = decodeHTML(onerror)
            if let regex = try? NSRegularExpression(pattern: #"(?i)this\.src\s*=\s*['"]([^'"]+)['"]"#) {
                let ns = unescaped as NSString
                if let m = regex.firstMatch(in: unescaped, range: NSRange(location: 0, length: ns.length)) {
                    candidates.append(ns.substring(with: m.range(at: 1)))
                }
            }
        }
        if let dataSrc = attribute("data-src", in: attributes), !dataSrc.isEmpty {
            candidates.append(decodeHTML(dataSrc))
        }
        if let src = attribute("src", in: attributes), !src.isEmpty {
            candidates.append(decodeHTML(src))
        }
        for raw in candidates where !raw.hasPrefix("data:") {
            if let resolved = URL(string: CoverImageLoader.encodeUnsafeURLCharacters(raw), relativeTo: baseURL)?.absoluteURL {
                return resolved.absoluteString
            }
        }
        return nil
    }

    private static func isManwaPlaceholderImage(_ lower: String) -> Bool {
        lower.contains("imagecover3.jpg")
            || lower.contains("imagecover_s.png")
            || lower.contains("cover-placeholder")
            || lower.contains("head_logo")
            || lower.contains("pv.gif")
            || lower.contains("loading.gif")
            || lower.hasSuffix("nopic.gif")
    }

    private static func query(_ value: String) -> String { queryValue(value) }

    static func queryValue(_ value: String) -> String {
        var allowed = CharacterSet.urlQueryAllowed
        allowed.remove(charactersIn: "&+=#?")
        return value.addingPercentEncoding(withAllowedCharacters: allowed) ?? value
    }

    private static func attribute(_ name: String, in html: String) -> String? {
        let pattern = "(?i)\\b\(NSRegularExpression.escapedPattern(for: name))\\s*=\\s*(['\\\"])(.*?)\\1"
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return nil }
        let ns = html as NSString
        guard let match = regex.firstMatch(in: html, range: NSRange(location: 0, length: ns.length)) else { return nil }
        return ns.substring(with: match.range(at: 2))
    }

    private static func textContent(matching pattern: String, in html: String) -> String? {
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return nil }
        let ns = html as NSString
        guard let match = regex.firstMatch(in: html, range: NSRange(location: 0, length: ns.length)),
              let range = Range(match.range(at: 1), in: html) else { return nil }
        return String(html[range])
    }

    private static func cardContext(in html: NSString, around range: NSRange) -> String {
        let before = NSRange(location: 0, length: range.location)
        let prevArticle = html.range(of: "<article", options: .backwards, range: before)
        let prevDiv = html.range(of: "<div", options: .backwards, range: before)
        if prevArticle.location != NSNotFound && (prevDiv.location == NSNotFound || prevArticle.location > prevDiv.location) {
            let articleStart = prevArticle.location
            let after = NSRange(location: NSMaxRange(range), length: html.length - NSMaxRange(range))
            let closing = html.range(of: "</article>", range: after)
            let end = closing.location == NSNotFound ? NSMaxRange(range) : NSMaxRange(closing)
            if end >= articleStart, end - articleStart < 8_000 {
                return html.substring(with: NSRange(location: articleStart, length: end - articleStart))
            }
        }
        let divStart = prevDiv.location == NSNotFound ? range.location : prevDiv.location
        let after = NSRange(location: NSMaxRange(range), length: html.length - NSMaxRange(range))
        let closing = html.range(of: "</div>", range: after)
        let end = closing.location == NSNotFound ? NSMaxRange(range) : NSMaxRange(closing)
        guard end >= divStart, end - divStart < 8_000 else { return html.substring(with: range) }
        return html.substring(with: NSRange(location: divStart, length: end - divStart))
    }

    private static func isChapterLink(_ href: String, sourceID: String, finalURL: URL) -> Bool {
        let value = href.lowercased()
        switch sourceID {
        case "baozi": return value.contains("chapter") || value.contains("page_direct")
        case "dongman91": return value.contains("/reader/")
        case "gedecomix":
            guard let chapterURL = URL(string: decodeHTML(href), relativeTo: finalURL)?.absoluteURL,
                  chapterURL.host?.lowercased() == finalURL.host?.lowercased(),
                  chapterURL.path.hasPrefix(finalURL.path) else { return false }
            return chapterURL.path.split(separator: "/").count > finalURL.path.split(separator: "/").count
        case "ehentai": return value.contains("/s/")
        case "manwa": return value.contains("/chapter/")
        default: return value.contains("chapter") || value.contains("reader")
        }
    }

    private static func stripHTML(_ value: String) -> String {
        guard let regex = try? NSRegularExpression(pattern: #"(?is)<script\b[^>]*>.*?</script>|<style\b[^>]*>.*?</style>|<[^>]+>"#) else { return value }
        let ns = value as NSString
        return decodeHTML(regex.stringByReplacingMatches(in: value, range: NSRange(location: 0, length: ns.length), withTemplate: " "))
            .replacingOccurrences(of: "\\s+", with: " ", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func decodeHTML(_ value: String) -> String {
        value.replacingOccurrences(of: "&amp;", with: "&")
            .replacingOccurrences(of: "&quot;", with: "\"")
            .replacingOccurrences(of: "&#39;", with: "'")
            .replacingOccurrences(of: "&lt;", with: "<")
            .replacingOccurrences(of: "&gt;", with: ">")
    }
}
