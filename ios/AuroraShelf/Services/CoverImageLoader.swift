import UIKit
import CommonCrypto
import CryptoKit

/// 全局封面安全加解密与高性能雙層緩存加載器（1:1 對齊 Android 端 CoverImageLoader）
public actor CoverImageLoader {
    public static let shared = CoverImageLoader()

    private let memoryCache = NSCache<NSString, UIImage>()
    private let fileManager = FileManager.default
    private let cacheDirectory: URL
    private let session: URLSession
    private var inFlightTasks: [String: (id: UUID, task: Task<UIImage?, Never>)] = [:]

    // 91動漫 / 黃果 AES-128-CBC 解密密鑰與 IV
    private let aesKey = "f5d965df75336270"
    private let aesIv = "97b60394abc2fbe1"

    private init() {
        let paths = fileManager.urls(for: .cachesDirectory, in: .userDomainMask)
        self.cacheDirectory = paths[0].appendingPathComponent("AuroraCovers", isDirectory: true)
        try? fileManager.createDirectory(at: cacheDirectory, withIntermediateDirectories: true)

        let config = URLSessionConfiguration.default
        config.timeoutIntervalForRequest = 15
        config.timeoutIntervalForResource = 30
        config.urlCache = URLCache(memoryCapacity: 64 * 1024 * 1024, diskCapacity: 256 * 1024 * 1024)
        config.requestCachePolicy = .returnCacheDataElseLoad
        self.session = URLSession.permissive(configuration: config)

        // 限制內存緩存最大 120 張封面
        memoryCache.countLimit = 120
        memoryCache.totalCostLimit = 64 * 1024 * 1024
    }

    /// 静默预热图片到磁盘与内存缓存
    nonisolated public func preload(url: String, baseURL: URL? = nil) {
        Task {
            _ = await loadImage(from: url, baseURL: baseURL)
        }
    }

    public func loadRawData(from urlString: String, requestReferer: String? = nil) async -> Data? {
        let rawNormalized = Self.normalizeUrl(urlString)
        let normalized = DoubanPosterResolver.upgradePosterURL(rawNormalized) ?? rawNormalized
        guard let url = URL(string: normalized), !normalized.isEmpty else { return nil }

        let cacheKey = Self.cacheKey(for: normalized)
        let diskPath = cacheDirectory.appendingPathComponent(cacheKey)
        if let diskData = try? Data(contentsOf: diskPath), !diskData.isEmpty {
            return diskData
        }

        guard let (_, finalData) = await Self.fetchAndDecodeCover(
            url: url,
            referer: requestReferer,
            session: session,
            aesKey: aesKey,
            aesIv: aesIv
        ) else {
            return nil
        }
        try? finalData.write(to: diskPath, options: .atomic)
        return finalData
    }

    /// 仅针对华人影视（huavod）及关联主流影视域名允许调用豆瓣电影海报解析，严禁向豆瓣泄露成人视频/漫画/直播/论坛标题
    static func allowsDoubanPosterFallback(urlString: String, baseURL: URL?, requestReferer: String?) -> Bool {
        let mainstreamHosts = [
            "huavod.com", "dbzy.tv", "dbzy5.com", "douban.com", "doubanio.com",
            "huarenlivewebsite", "okokserver", "qpic.cn", "iqiyipic.com",
            "hitv.com", "alicdn.com", "hhmage.com"
        ]
        if let baseHost = baseURL?.host?.lowercased(),
           mainstreamHosts.contains(where: { baseHost == $0 || baseHost.hasSuffix(".\($0)") || baseHost.contains($0) }) {
            return true
        }
        if let ref = requestReferer?.lowercased(),
           mainstreamHosts.contains(where: { ref.contains($0) }) {
            return true
        }
        if let urlHost = URL(string: urlString)?.host?.lowercased(),
           mainstreamHosts.contains(where: { urlHost == $0 || urlHost.hasSuffix(".\($0)") || urlHost.contains($0) }) {
            return true
        }
        return false
    }

    public func loadImage(
        from urlString: String,
        title: String? = nil,
        baseURL: URL? = nil,
        requestReferer: String? = nil,
        customHeaders: [String: String]? = nil
    ) async -> UIImage? {
        let rawNormalized = Self.normalizeUrl(urlString, baseURL: baseURL)
        let normalized = DoubanPosterResolver.upgradePosterURL(rawNormalized) ?? rawNormalized
        let canUseDouban = Self.allowsDoubanPosterFallback(urlString: normalized, baseURL: baseURL, requestReferer: requestReferer)
        let isPlaceholderDouban = normalized.lowercased().contains("tv_default_small")
            || normalized.lowercased().contains("movie_default_small")
            || normalized.lowercased().contains("/cuphead/movie-static/pics/")
        guard !isPlaceholderDouban, let url = URL(string: normalized), !normalized.isEmpty else {
            if canUseDouban, let title, !title.isEmpty {
                if let fallbackUrl = await DoubanPosterResolver.shared.resolvePosterURL(for: title) {
                    return await loadImage(from: fallbackUrl, title: nil, baseURL: nil, requestReferer: nil)
                }
            }
            return nil
        }

        // 对已确认为无效/死链的 CDN 域名（如 dbzy.tv / dbzy5.com）优先调用豆瓣电影海报引擎重定向
        if let host = url.host?.lowercased(), host == "dbzy.tv" || host == "dbzy5.com" {
            if canUseDouban, let title, !title.isEmpty {
                if let fallbackUrl = await DoubanPosterResolver.shared.resolvePosterURL(for: title) {
                    return await loadImage(from: fallbackUrl, title: nil, baseURL: nil, requestReferer: nil)
                }
            }
            return nil
        }

        let cacheKey = Self.cacheKey(for: normalized)

        // 1. 內存緩存命中
        if let cachedImage = memoryCache.object(forKey: cacheKey as NSString) {
            return cachedImage
        }

        // 2. 磁盤緩存命中
        let diskPath = cacheDirectory.appendingPathComponent(cacheKey)
        if let diskData = try? Data(contentsOf: diskPath), let diskImage = Self.decodeForDisplay(diskData) {
            memoryCache.setObject(diskImage, forKey: cacheKey as NSString)
            return diskImage
        }

        // 3. 正在進行的相同下載任務（防擊穿防重入）
        if let ongoing = inFlightTasks[cacheKey] {
            return await ongoing.task.value
        }

        // 4. 網絡拉取並解密（去重任務）
        let taskToken = UUID()
        let session = self.session
        let aesKey = self.aesKey
        let aesIv = self.aesIv
        let task = Task<UIImage?, Never> {
            let initialReferer = requestReferer ?? baseURL?.absoluteString
            guard let (image, finalData) = await Self.fetchAndDecodeCover(
                url: url,
                referer: initialReferer,
                customHeaders: customHeaders,
                session: session,
                aesKey: aesKey,
                aesIv: aesIv
            ) else {
                return nil
            }
            try? finalData.write(to: diskPath, options: .atomic)
            return image
        }

        inFlightTasks[cacheKey] = (id: taskToken, task: task)
        defer {
            if inFlightTasks[cacheKey]?.id == taskToken {
                inFlightTasks[cacheKey] = nil
            }
        }

        if let image = await task.value {
            memoryCache.setObject(image, forKey: cacheKey as NSString, cost: Self.imageCost(image))
            return image
        } else if canUseDouban, let title, !title.isEmpty {
            if let fallbackUrl = await DoubanPosterResolver.shared.resolvePosterURL(for: title), fallbackUrl != normalized {
                if let fallbackImage = await loadImage(from: fallbackUrl, title: nil, baseURL: nil, requestReferer: nil) {
                    memoryCache.setObject(fallbackImage, forKey: cacheKey as NSString, cost: Self.imageCost(fallbackImage))
                    return fallbackImage
                }
            }
        }
        return nil
    }

    // MARK: - 輔助方法

    static func normalizeUrl(_ url: String, baseURL: URL? = nil) -> String {
        var clean = url.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return "" }
        // HTML feeds commonly escape URLs as JSON-style strings and some older
        // sources include literal spaces in relative image paths. Normalize those
        // transport artifacts before URL resolution so the image request reaches
        // the actual asset rather than failing URL(string:).
        clean = clean
            .replacingOccurrences(of: "\\/", with: "/")
            .replacingOccurrences(of: "\\u002F", with: "/", options: .caseInsensitive)
            .replacingOccurrences(of: "\\u0026", with: "&", options: .caseInsensitive)
            .replacingOccurrences(of: "&amp;", with: "&")
        if clean.hasPrefix("//") { clean = "https:\(clean)" }
        if let schemeRange = clean.range(of: "://") {
            let schemePrefix = String(clean[..<schemeRange.upperBound])
            var rest = String(clean[schemeRange.upperBound...])
            while rest.contains("//") {
                rest = rest.replacingOccurrences(of: "//", with: "/")
            }
            clean = schemePrefix + rest
        }
        clean = encodeUnsafeURLCharacters(clean)
        if URL(string: clean)?.scheme == nil, let baseURL,
           let resolved = URL(string: clean, relativeTo: baseURL)?.absoluteURL {
            clean = resolved.absoluteString
        }
        if clean.contains("THUMBNUM") {
            clean = clean.replacingOccurrences(of: "THUMBNUM", with: "1")
        }
        if var components = URLComponents(string: clean),
           let host = components.host?.lowercased(),
           (host == "baozimh.com" || host.hasSuffix(".baozimh.com") || host == "webmota.com" || host.hasSuffix(".webmota.com") || host == "ttkan.co" || host.hasSuffix(".ttkan.co")),
           components.path.contains("/cover/") {
            components.host = "s1.bzcdn.net"
            components.query = nil
            clean = components.string ?? clean
        }
        return clean
    }

    static func encodeUnsafeURLCharacters(_ raw: String) -> String {
        let unsafeAscii: Set<UInt32> = [0x3C, 0x3E, 0x22, 0x7B, 0x7D, 0x7C, 0x5C, 0x5E, 0x60, 0x5B, 0x5D] // < > " { } | \ ^ ` [ ]
        var out = ""
        out.reserveCapacity(raw.utf8.count)
        for scalar in raw.unicodeScalars {
            if scalar.value <= 0x20 || scalar.value >= 0x7F || unsafeAscii.contains(scalar.value) {
                for byte in String(scalar).utf8 {
                    out.append(String(format: "%%%02X", byte))
                }
            } else {
                out.unicodeScalars.append(scalar)
            }
        }
        return out
    }

    static func missAvFallbackURLs(for url: URL) -> [URL] {
        guard let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
              let host = components.host?.lowercased() else {
            return []
        }
        let path = components.path
        let lowerPath = path.lowercased()
        let swappedPath: String?
        if lowerPath.hasSuffix("/cover-n.jpg") {
            swappedPath = String(path.dropLast("cover-n.jpg".count)) + "cover-t.jpg"
        } else if lowerPath.hasSuffix("/cover-t.jpg") {
            swappedPath = String(path.dropLast("cover-t.jpg".count)) + "cover-n.jpg"
        } else {
            swappedPath = nil
        }

        func makeURL(host candidateHost: String, path candidatePath: String) -> URL? {
            var copy = components
            copy.host = candidateHost
            copy.path = candidatePath
            return copy.url
        }

        var ordered: [URL] = []
        func appendUnique(_ candidate: URL?) {
            guard let candidate,
                  candidate.absoluteString != url.absoluteString,
                  !ordered.contains(where: { $0.absoluteString == candidate.absoluteString }) else {
                return
            }
            ordered.append(candidate)
        }

        if host == "d.surrit.com" || host.hasSuffix(".surrit.com") || host == "d-surrit.mrstcdn.store" {
            appendUnique(makeURL(host: "fourhoi.com", path: path))
            appendUnique(makeURL(host: "fourhoi.mrstcdn.store", path: path))
            if let swappedPath {
                appendUnique(makeURL(host: "fourhoi.com", path: swappedPath))
                appendUnique(makeURL(host: host, path: swappedPath))
            }
        } else if host == "fourhoi.com" || host.hasSuffix(".fourhoi.com") {
            appendUnique(makeURL(host: "fourhoi.mrstcdn.store", path: path))
            appendUnique(makeURL(host: "d-surrit.mrstcdn.store", path: path))
            if let swappedPath {
                appendUnique(makeURL(host: host, path: swappedPath))
                appendUnique(makeURL(host: "fourhoi.mrstcdn.store", path: swappedPath))
            }
        } else if host == "fourhoi.mrstcdn.store" {
            appendUnique(makeURL(host: "fourhoi.com", path: path))
            appendUnique(makeURL(host: "d-surrit.mrstcdn.store", path: path))
            if let swappedPath {
                appendUnique(makeURL(host: "fourhoi.com", path: swappedPath))
            }
        } else if let swappedPath {
            appendUnique(makeURL(host: host, path: swappedPath))
        }
        return ordered
    }

    static func missAvFallbackURL(for url: URL) -> URL? {
        missAvFallbackURLs(for: url).first
    }

    static func huangguoWebpFallbackURL(for url: URL) -> URL? {
        guard let scheme = url.scheme?.lowercased(),
              ["http", "https"].contains(scheme),
              url.user == nil,
              url.password == nil,
              let host = url.host?.lowercased(),
              ["pic.qnlycc.cn", "new.qnlycc.cn", "image.qnlycc.cn", "pic.aluxvl.cn", "huangguoai.com"].contains(host),
              host != "new2.qnlycc.cn" else {
            return nil
        }
        let path = url.path
        let lowerPath = path.lowercased()
        guard path.range(of: #"\.(jpe?g|png|bmp)$"#, options: [.regularExpression, .caseInsensitive]) != nil else {
            return nil
        }
        guard !lowerPath.hasPrefix("/static/") else { return nil }
        if host == "huangguoai.com" && lowerPath.hasPrefix("/upload/") {
            return nil
        }
        return URL(string: "https://new2.qnlycc.cn\(path).webp")
    }

    static func spankBangFallbackURL(for url: URL) -> URL? {
        guard var components = URLComponents(url: url, resolvingAgainstBaseURL: false),
              let host = components.host?.lowercased(),
              host.contains("sb-cd.com") else {
            return nil
        }
        let path = components.path
        let updated = path.replacingOccurrences(of: #"/t(\d+)-enh/"#, with: "/t$1/", options: .regularExpression)
        guard updated != path else { return nil }
        components.path = updated
        return components.url
    }

    private static func candidateCoverURLs(for url: URL, referer: String?) -> [(url: URL, referer: String?)] {
        let lowerPath = url.path.lowercased()
        let lowerHost = url.host?.lowercased() ?? ""
        let lowerRef = referer?.lowercased() ?? ""
        let is91Dongman = lowerRef.contains("91dongman")
            || lowerHost.contains("drleao.cn")
            || lowerPath.contains("/md-204/")
        let isHuangguo = !is91Dongman && (
            lowerRef.contains("huangguo")
                || lowerHost == "qnlycc.cn" || lowerHost.hasSuffix(".qnlycc.cn")
                || lowerHost == "aluxvl.cn" || lowerHost.hasSuffix(".aluxvl.cn")
                || lowerHost == "efzstic.cn" || lowerHost.hasSuffix(".efzstic.cn")
                || lowerHost.contains("cuinhri.cn")
                || lowerHost.contains("zdmhyg.cn")
                || lowerHost.contains("fisawck.cn")
        )

        var candidates: [(url: URL, referer: String?)] = []
        let webpFallback = huangguoWebpFallbackURL(for: url)
        if isHuangguo, let webpURL = webpFallback {
            candidates.append((webpURL, referer ?? "https://huangguoai.com/"))
            candidates.append((url, referer))
        } else {
            candidates.append((url, referer))
            if let webpURL = webpFallback {
                candidates.append((webpURL, referer))
            }
        }
        if let sbURL = spankBangFallbackURL(for: url) {
            candidates.append((sbURL, referer))
        }
        for missAvURL in missAvFallbackURLs(for: url) {
            candidates.append((missAvURL, "https://missav.media/"))
        }
        return candidates
    }

    private static func fetchCandidateBytes(
        session: URLSession,
        url: URL,
        referer: String?,
        customHeaders: [String: String]? = nil
    ) async -> Data? {
        let requests = [
            imageRequest(for: url, referer: referer, customHeaders: customHeaders),
            imageRequest(for: url, referer: nil, forceNoReferer: true),
        ]
        for request in requests {
            for attempt in 0..<2 {
                if let (data, response) = try? await session.data(for: request),
                   let httpResp = response as? HTTPURLResponse {
                    if (200...299).contains(httpResp.statusCode), !data.isEmpty {
                        return data
                    }
                    let transient = [408, 429, 500, 502, 503, 504].contains(httpResp.statusCode)
                    if !transient {
                        break
                    }
                }
                if attempt == 0 {
                    try? await Task.sleep(for: .milliseconds(400))
                }
            }
        }
        return nil
    }

    private static func decodeCoverData(
        _ data: Data,
        sourceURL: URL,
        aesKey: String,
        aesIv: String
    ) -> (image: UIImage, data: Data)? {
        if requiresAESDecryption(url: sourceURL),
           isPossibleEncryptedImage(data),
           let decrypted = decryptCoverPayload(data: data, url: sourceURL, aesKey: aesKey, aesIv: aesIv),
           let decImg = decodeForDisplay(decrypted) {
            return (decImg, decrypted)
        }
        if let plain = decodeForDisplay(data) {
            return (plain, data)
        }
        if isPossibleEncryptedImage(data),
           let decrypted = decryptCoverPayload(data: data, url: sourceURL, aesKey: aesKey, aesIv: aesIv),
           let decImg = decodeForDisplay(decrypted) {
            return (decImg, decrypted)
        }
        return nil
    }

    private static func decryptCoverPayload(data: Data, url: URL, aesKey: String, aesIv: String) -> Data? {
        let host = url.host?.lowercased() ?? ""
        let defaultCandidates: [(String, String, CCOptions)] = [
            (aesKey, aesIv, CCOptions(kCCOptionPKCS7Padding)),
            (aesKey, aesIv, 0),
        ]
        let manwaCandidates: [(String, String, CCOptions)] = [
            ("my2ecret782ecret", "my2ecret782ecret", CCOptions(kCCOptionPKCS7Padding)),
            ("my2ecret782ecret", "my2ecret782ecret", 0),
        ]
        let candidates = (host.contains("mwappimgs") || host.contains("manwa"))
            ? (manwaCandidates + defaultCandidates)
            : (defaultCandidates + manwaCandidates)
        for (key, iv, opts) in candidates {
            if let out = decryptAES128CBC(data: data, key: key, iv: iv, options: opts),
               looksLikeImageBytes(out) {
                return out
            }
        }
        return nil
    }

    private static func fetchAndDecodeCover(
        url: URL,
        referer: String?,
        customHeaders: [String: String]? = nil,
        session: URLSession,
        aesKey: String,
        aesIv: String
    ) async -> (image: UIImage, data: Data)? {
        for candidate in candidateCoverURLs(for: url, referer: referer) {
            guard let rawData = await fetchCandidateBytes(
                session: session,
                url: candidate.url,
                referer: candidate.referer,
                customHeaders: customHeaders
            ) else {
                continue
            }
            if let decoded = decodeCoverData(rawData, sourceURL: candidate.url, aesKey: aesKey, aesIv: aesIv) {
                return decoded
            }
        }
        return nil
    }

    static func cacheKey(for url: String) -> String {
        let digest = SHA256.hash(data: Data(url.utf8))
        return "cover_\(digest.map { String(format: "%02x", $0) }.joined()).img"
    }

    private static func decodeForDisplay(_ data: Data, maxPixelSize: Int = 2200) -> UIImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: maxPixelSize,
            kCGImageSourceShouldCacheImmediately: true,
        ]
        guard let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else { return nil }
        return UIImage(cgImage: image)
    }

    private static func imageCost(_ image: UIImage) -> Int {
        guard let cgImage = image.cgImage else { return 0 }
        return cgImage.bytesPerRow * cgImage.height
    }

    static func imageRequest(
        for url: URL,
        referer suppliedReferer: String? = nil,
        forceNoReferer: Bool = false,
        customHeaders: [String: String]? = nil
    ) -> URLRequest {
        var request = URLRequest(url: url)
        request.setValue("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1", forHTTPHeaderField: "User-Agent")
        request.setValue("image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8", forHTTPHeaderField: "Accept")
        if forceNoReferer {
            return request
        }
        let host = url.host?.lowercased() ?? ""
        let defaultReferer: String?
        if host == "91dongman.net" || host == "drleao.cn" || host.hasSuffix(".drleao.cn") || host.hasSuffix(".91dongman.net") {
            defaultReferer = "https://91dongman.net/"
        } else if host == "qnlycc.cn" || host.hasSuffix(".qnlycc.cn") || host == "aluxvl.cn" || host.hasSuffix(".aluxvl.cn") {
            defaultReferer = url.path.lowercased().contains("/md-204/") ? "https://91dongman.net/" : "https://huangguoai.com/"
        } else if host == "efzstic.cn" || host.hasSuffix(".efzstic.cn") {
            defaultReferer = "https://huangguoai.com/"
        } else if ["bzcdn.net", "webmota.com", "baozimh.com", "twmanga.com", "twbzmg.com", "czmanga.com"].contains(where: { host == $0 || host.hasSuffix(".\($0)") }) {
            defaultReferer = "https://www.twmanga.com/"
        } else if host == "jcomic.net" || host.hasSuffix(".jcomic.net") {
            defaultReferer = "https://jcomic.net/"
        } else if ["externulls.com", "beeg.com"].contains(where: { host == $0 || host.hasSuffix(".\($0)") }) {
            defaultReferer = "https://beeg.com/"
        } else if host == "eporner.com" || host.hasSuffix(".eporner.com") {
            defaultReferer = "https://www.eporner.com/"
        } else if host == "komiic.com" || host.hasSuffix(".komiic.com") {
            defaultReferer = "https://komiic.com/"
        } else if host == "e-hentai.org" || host.hasSuffix(".e-hentai.org") {
            defaultReferer = "https://e-hentai.org/"
        } else if host == "huavod.com" || host.hasSuffix(".huavod.com") {
            defaultReferer = "https://huavod.com/"
        } else if host.contains("doubanio.com") || host.contains("douban.com") {
            defaultReferer = "https://movie.douban.com/"
        } else if ["chaturbate.com", "hornystudents.com", "mmcdn.com"].contains(where: { host == $0 || host.hasSuffix(".\($0)") }) {
            defaultReferer = "https://chaturbate.com/"
        } else if host == "ohentai.org" || host.hasSuffix(".ohentai.org") {
            defaultReferer = "https://ohentai.org/"
        } else if host == "pornhub.com" || host.hasSuffix(".pornhub.com") || host.hasSuffix(".phncdn.com") {
            defaultReferer = "https://jp.pornhub.com/"
        } else if ["fourhoi.com", "mrstcdn.store", "surrit.com", "missav.media", "missav.ws", "missav.ai", "missav123.com"].contains(where: { host == $0 || host.hasSuffix(".\($0)") }) {
            defaultReferer = "https://missav.media/"
        } else if ["sol140.com", "sol148.com", "23img.com", "cdn77.org"].contains(where: { host == $0 || host.hasSuffix(".\($0)") }) || host.contains("sol") {
            defaultReferer = "https://h1014.sol148.com/"
        } else if host.contains("huarenlivewebsite")
            || host.contains("hitv.com")
            || host.contains("okokserver")
            || host.contains("weserv.nl")
            || host.contains("qpic.cn")
            || host.contains("iqiyipic.com")
            || host.contains("alicdn.com")
            || host.contains("hhmage.com") {
            defaultReferer = "https://huavod.com/"
        } else if host == "t66y.com" || host.hasSuffix(".t66y.com") {
            defaultReferer = "https://t66y.com/"
        } else if host.contains("jmapiproxy") || host.contains("jmapinode") {
            defaultReferer = "https://www.cdnhjk.net/"
        } else if host.contains("xvideos") {
            defaultReferer = "https://www.xvideos.com/"
        } else if host == "jcomic.net" || host.hasSuffix(".jcomic.net") {
            defaultReferer = "https://jcomic.net/"
        } else if host == "manwa.me" || host.hasSuffix(".manwa.me") || host == "mwappimgs.cc" || host.hasSuffix(".mwappimgs.cc") {
            defaultReferer = "https://manwa.me/"
        } else {
            defaultReferer = nil
        }
        let pluginHeaders = (customHeaders?.isEmpty == false)
            ? customHeaders!
            : PluginSourceBridge.imageHeadersSnapshot(for: url)
        for (k, v) in pluginHeaders {
            if k.caseInsensitiveCompare("Referer") != .orderedSame {
                request.setValue(v, forHTTPHeaderField: k)
            }
        }
        let pluginReferer = pluginHeaders.first(where: { $0.key.caseInsensitiveCompare("Referer") == .orderedSame })?.value
        // If explicit plugin headers omit Referer (e.g. danbooru_donmai requires UA-only without Referer),
        // do NOT inject suppliedReferer or defaultReferer.
        let effectiveReferer: String? = pluginHeaders.isEmpty
            ? (suppliedReferer ?? defaultReferer)
            : pluginReferer
        if let rawReferer = effectiveReferer {
            let trimmedReferer = rawReferer.trimmingCharacters(in: .whitespacesAndNewlines)
            let safeReferer = Self.encodeUnsafeURLCharacters(trimmedReferer)
            if let refererURL = URL(string: safeReferer),
               ["https", "http"].contains(refererURL.scheme?.lowercased() ?? ""),
               refererURL.host != nil {
                request.setValue(refererURL.absoluteString, forHTTPHeaderField: "Referer")
            }
        }
        return request
    }

    public func clearDiskAndMemoryCache() {
        memoryCache.removeAllObjects()
        URLCache.shared.removeAllCachedResponses()
        session.configuration.urlCache?.removeAllCachedResponses()
        if let files = try? fileManager.contentsOfDirectory(at: cacheDirectory, includingPropertiesForKeys: nil) {
            for file in files {
                try? fileManager.removeItem(at: file)
            }
        }
    }

    static func requiresAESDecryption(url: URL) -> Bool {
        let host = url.host?.lowercased() ?? ""
        return host.contains("91dongman") ||
            host.hasSuffix(".drleao.cn") || host == "drleao.cn" ||
            host.hasSuffix(".qnlycc.cn") || host == "qnlycc.cn" ||
            host.hasSuffix(".aluxvl.cn") || host == "aluxvl.cn" ||
            host.hasSuffix(".efzstic.cn") || host == "efzstic.cn" ||
            host.contains("huangguo") ||
            host.contains("cuinhri.cn") ||
            host.contains("zdmhyg.cn") ||
            host.contains("fisawck.cn") ||
            host.contains("ksfwni.cn") ||
            host.contains("biacea.cn") ||
            host.contains("mwappimgs.cc") ||
            host.contains("manwa.me")
    }

    static func looksLikeImageBytes(_ data: Data) -> Bool {
        if data.count >= 3 && data[0] == 0xFF && data[1] == 0xD8 && data[2] == 0xFF { return true } // JPEG
        if data.count >= 8 && data.prefix(8) == Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]) { return true } // PNG
        if data.count >= 4 && data.prefix(4) == Data([0x47, 0x49, 0x46, 0x38]) { return true } // GIF
        if data.count >= 12 && data.prefix(4) == Data("RIFF".utf8) && data.subdata(in: 8..<12) == Data("WEBP".utf8) { return true } // WEBP
        if data.count >= 12 && data.subdata(in: 4..<8) == Data("ftyp".utf8) {
            let brand = String(data: data.subdata(in: 8..<12), encoding: .ascii)?.lowercased() ?? ""
            if ["avif", "avis", "miaf", "heic", "heix", "hevc", "hevx", "mif1", "msf1"].contains(brand) { return true }
        }
        return false
    }

    private static func isPossibleEncryptedImage(_ data: Data) -> Bool {
        guard data.count >= 16, data.count % 16 == 0, !looksLikeImageBytes(data) else { return false }
        let b0 = data[0]
        return b0 != 0x3C && b0 != 0x7B && b0 != 0x5B // skip HTML/JSON/XML
    }

    private static func decryptAES128CBC(data: Data, key: String, iv: String, options: CCOptions = 0) -> Data? {
        guard let keyData = key.data(using: .utf8),
              let ivData = iv.data(using: .utf8) else { return nil }

        let bufferSize = data.count + kCCBlockSizeAES128
        var decryptedData = Data(count: bufferSize)
        var numBytesDecrypted: size_t = 0

        let cryptStatus = keyData.withUnsafeBytes { keyBytes in
            ivData.withUnsafeBytes { ivBytes in
                data.withUnsafeBytes { dataBytes in
                    decryptedData.withUnsafeMutableBytes { decryptedBytes in
                        CCCrypt(
                            CCOperation(kCCDecrypt),
                            CCAlgorithm(kCCAlgorithmAES),
                            options,
                            keyBytes.baseAddress, kCCKeySizeAES128,
                            ivBytes.baseAddress,
                            dataBytes.baseAddress, data.count,
                            decryptedBytes.baseAddress, bufferSize,
                            &numBytesDecrypted
                        )
                    }
                }
            }
        }

        guard cryptStatus == kCCSuccess else { return nil }
        decryptedData.count = numBytesDecrypted
        return decryptedData
    }
}
