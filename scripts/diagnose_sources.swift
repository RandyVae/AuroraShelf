import Foundation

class PermissiveDelegate: NSObject, URLSessionDelegate {
    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge, completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        if challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust,
           let serverTrust = challenge.protectionSpace.serverTrust {
            completionHandler(.useCredential, URLCredential(trust: serverTrust))
        } else {
            completionHandler(.performDefaultHandling, nil)
        }
    }
}

let config = URLSessionConfiguration.default
config.timeoutIntervalForRequest = 12
config.timeoutIntervalForResource = 18
let session = URLSession(configuration: config, delegate: PermissiveDelegate(), delegateQueue: nil)

struct SourceProbe {
    let type: String
    let name: String
    let id: String
    let url: String
    var method: String = "GET"
    var body: Data? = nil
    var headers: [String: String] = [:]
    var expectedAntiBot: Bool = false
    var requiresAuthOrSecret: Bool = false
}

let probes: [SourceProbe] = [
    // 视频源 (19)
    SourceProbe(type: "视频", name: "华视影院", id: "huavod", url: "https://huavod.com/"),
    SourceProbe(type: "视频", name: "黄果短剧", id: "huangguo", url: "https://huangguoai.com/api/videos?page=1&size=20&sort=new", headers: ["Accept": "application/json", "Origin": "https://huangguoai.com", "Referer": "https://huangguoai.com/"]),
    SourceProbe(type: "视频", name: "91视频", id: "91porn", url: "https://h1014.sol148.com/index.php", headers: ["Referer": "https://h1014.sol148.com/"]),
    SourceProbe(type: "视频", name: "91动漫", id: "91dongman", url: "https://91dongman.net/"),
    SourceProbe(type: "视频", name: "Beeg", id: "beeg", url: "https://beeg.com/api/v6/index/main/0/pc"),
    SourceProbe(type: "视频", name: "134X", id: "134x", url: "https://134x.com/popular"),
    SourceProbe(type: "视频", name: "fanvide", id: "fanvide", url: "https://fans-video.com/"),
    SourceProbe(type: "视频", name: "XVideos", id: "xvideos", url: "https://www.xvideos.com/new/1/"),
    SourceProbe(type: "视频", name: "MissAV", id: "missav", url: "https://missav.media/new", expectedAntiBot: true),
    SourceProbe(type: "视频", name: "KissJAV", id: "kissjav", url: "https://kissjav.li/most-popular/?sort_by=rating"),
    SourceProbe(type: "视频", name: "85po", id: "85po", url: "https://www.85po.com/ja/latest-updates/", expectedAntiBot: true),
    SourceProbe(type: "视频", name: "Pornhub", id: "pornhub", url: "https://jp.pornhub.com/video?o=cm", headers: ["Cookie": "age_verified=1; has_access=1; accessAgeDisclaimerPH=1; platform=mobile;"]),
    SourceProbe(type: "视频", name: "TOKYO Motion", id: "tokyomotion", url: "https://www.tokyomotion.net/videos"),
    SourceProbe(type: "视频", name: "SpankBang", id: "spankbang", url: "https://www.spankbang.com/", headers: ["Cookie": "age_pass=1; pg_interstitial_v5=1; pg_pop_v5=1; player_quality=1080; preroll_skip=1; backend_version=main; videos_layout=four-col", "Accept-Language": "en-US,en;q=0.9"], expectedAntiBot: true),
    SourceProbe(type: "视频", name: "xHamster", id: "xhamster", url: "https://xhamster.com/best", expectedAntiBot: true),
    SourceProbe(type: "视频", name: "EPORNER", id: "eporner", url: "https://www.eporner.com/api/v2/video/search/?query=featured&per_page=24&page=1"),
    SourceProbe(type: "视频", name: "MRDOUGA", id: "mrdouga", url: "https://mrdouga.com/latest-updates/"),
    SourceProbe(type: "视频", name: "OHentai", id: "ohentai", url: "https://ohentai.org/"),
    SourceProbe(type: "视频", name: "XNXX", id: "xnxx", url: "https://www.xnxx.com/best/"),

    // 漫画源 (10 免登活跃源；ikmmh 已暂下架，picacg 需登录鉴权)
    SourceProbe(type: "漫画", name: "包子漫画", id: "baozi", url: "https://www.twmanga.com/api/bzmhq/amp_comic_list?type=all&region=all&state=all&filter=%2A&page=1&limit=36&language=cn"),
    SourceProbe(type: "漫画", name: "禁漫天堂", id: "jm", url: "https://www.cdngwc.net/categories/filter?o=mr&c=0&page=1", headers: ["Cookie": "AVS=1"], expectedAntiBot: true, requiresAuthOrSecret: true),
    SourceProbe(type: "漫画", name: "Komiic", id: "komiic", url: "https://komiic.com/api/query", method: "POST", body: "{\"query\":\"query recentUpdate($pagination: Pagination!) { recentUpdate(pagination: $pagination) { id title cover } }\",\"variables\":{\"pagination\":{\"limit\":20,\"offset\":0}}}".data(using: .utf8), headers: ["Content-Type": "application/json"]),
    SourceProbe(type: "漫画", name: "91动漫漫画", id: "dongman91_comic", url: "https://91dongman.net/manga/tongrenzhi/"),
    SourceProbe(type: "漫画", name: "8Muses", id: "8muses", url: "https://8muses.io/browse", expectedAntiBot: true),
    SourceProbe(type: "漫画", name: "GEDE Comix", id: "gedecomix", url: "https://gedecomix.com/porn-comics/"),
    SourceProbe(type: "漫画", name: "拷贝漫画", id: "copy", url: "https://api.mangacopy.com/api/v3/comics?limit=24&offset=0&ordering=-datetime_updated&theme=&top=&platform=3"),
    SourceProbe(type: "漫画", name: "JComic", id: "jcomic", url: "https://jcomic.net/", headers: ["Cookie": "jcomic_access=verified_user", "Referer": "https://jcomic.net/"]),
    SourceProbe(type: "漫画", name: "漫蛙漫画", id: "manwa", url: "https://manwa.me/booklist", headers: ["Referer": "https://manwa.me/"]),
    SourceProbe(type: "漫画", name: "E-Hentai", id: "ehentai", url: "https://e-hentai.org/"),

    // 直播源 (2)
    SourceProbe(type: "直播", name: "HornyStudents", id: "hornystudents", url: "https://www.hornystudents.com/"),
    SourceProbe(type: "直播", name: "Stripchat", id: "stripchat", url: "https://stripchat.com/api/front/v2/models?limit=5&primaryTag=girls"),

    // 论坛源 (2 主站覆盖 7 版块)
    SourceProbe(type: "论坛", name: "91自拍论坛", id: "91forum", url: "https://t924.sol140.com/forumdisplay.php?fid=4"),
    SourceProbe(type: "论坛", name: "草榴社区", id: "t66y", url: "https://t66y.com/thread0806.php?fid=7"),
]

struct ProbeResult {
    let probe: SourceProbe
    let status: Int
    let bytes: Int
    let duration: Double
    let isGated: Bool
    let gateReason: String?
    let error: String?
}

func isAntiBotChallenge(status: Int, headers: [AnyHashable: Any], bodyPrefix: String, probe: SourceProbe) -> String? {
    let lowerHeaders = Dictionary(uniqueKeysWithValues: headers.map { (String(describing: $0.key).lowercased(), String(describing: $0.value)) })
    if lowerHeaders["cf-mitigated"]?.lowercased() == "challenge" {
        return "CF-Mitigated challenge"
    }
    if let waf = lowerHeaders["x-amzn-waf-action"], !waf.isEmpty {
        return "AWS WAF (\(waf))"
    }
    let lowerBody = bodyPrefix.lowercased()
    let hasChallengeMarker = lowerBody.contains("just a moment")
        || lowerBody.contains("cf-browser-verification")
        || lowerBody.contains("challenge-platform")
        || lowerBody.contains("__cf_chl_")
        || lowerBody.contains("ddos-guard")
    if (status == 403 || status == 503 || status == 202) && (hasChallengeMarker || probe.expectedAntiBot) {
        return "CF/WAF HTTP \(status)"
    }
    if probe.requiresAuthOrSecret && status == 401 {
        return "Auth/Secret HTTP 401"
    }
    return nil
}

let group = DispatchGroup()
var results: [ProbeResult] = []
let lock = NSLock()

print("\n================================================================================")
print("Netgrey macOS URLSession/TLS 原生全源连通性诊断 (0 iOS Simulator)")
print("================================================================================\n")

for p in probes {
    group.enter()
    guard let targetURL = URL(string: p.url) else {
        lock.lock()
        results.append(ProbeResult(probe: p, status: 0, bytes: 0, duration: 0, isGated: false, gateReason: nil, error: "无效 URL"))
        lock.unlock()
        group.leave()
        continue
    }

    var req = URLRequest(url: targetURL)
    req.httpMethod = p.method
    req.httpBody = p.body
    req.setValue("Mozilla/5.0 (iPhone; CPU iPhone OS 18_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.5 Mobile/15E148 Safari/604.1", forHTTPHeaderField: "User-Agent")
    req.setValue("*/*", forHTTPHeaderField: "Accept")
    p.headers.forEach { req.setValue($0.value, forHTTPHeaderField: $0.key) }

    let start = Date()
    let task = session.dataTask(with: req) { data, response, error in
        let duration = Date().timeIntervalSince(start)
        let httpResp = response as? HTTPURLResponse
        let status = httpResp?.statusCode ?? 0
        let headers = httpResp?.allHeaderFields ?? [:]
        let bytes = data?.count ?? 0
        let prefix = data.flatMap { String(data: $0.prefix(4096), encoding: .utf8) } ?? ""
        let gateReason = isAntiBotChallenge(status: status, headers: headers, bodyPrefix: prefix, probe: p)
        let errStr = error?.localizedDescription

        lock.lock()
        results.append(ProbeResult(
            probe: p,
            status: status,
            bytes: bytes,
            duration: duration,
            isGated: gateReason != nil,
            gateReason: gateReason,
            error: errStr
        ))
        lock.unlock()
        group.leave()
    }
    task.resume()
}

group.wait()

var passCount = 0
var gatedCount = 0
var failCount = 0

for item in results.sorted(by: { $0.probe.type < $1.probe.type || ($0.probe.type == $1.probe.type && $0.probe.name < $1.probe.name) }) {
    let p = item.probe
    let isOk = item.status >= 200 && item.status < 400 && !item.isGated
    let mark: String
    if isOk {
        mark = "[PASS] "
        passCount += 1
    } else if item.isGated {
        mark = "[GATED]"
        gatedCount += 1
    } else {
        mark = "[FAIL] "
        failCount += 1
    }
    let statusDesc = item.status > 0 ? "HTTP \(item.status)" : "CONNECT_FAIL"
    let durMs = Int(item.duration * 1000)
    let suffix: String
    if let gate = item.gateReason {
        suffix = " [\(gate)]"
    } else if let err = item.error {
        suffix = " [错误: \(err)]"
    } else {
        suffix = ""
    }
    print(String(format: "%@ [%@] %-14@ -> %-12@ | %5d ms | %8d bytes%@", mark, p.type, p.name, statusDesc, durMs, item.bytes, suffix))
}

print("\n--------------------------------------------------------------------------------")
print("统计: 全部 \(probes.count) 项 | PASS: \(passCount) | GATED (CF/WAF): \(gatedCount) | FAIL: \(failCount)")
print("--------------------------------------------------------------------------------\n")

if failCount > 0 {
    exit(1)
}
