import XCTest
import AVFoundation
@testable import AuroraShelf

final class VideoPreloadManagerTests: XCTestCase {
    
    @MainActor
    func testPreloadManagerCacheAndClear() {
        let manager = VideoPreloadManager.shared
        manager.clearCache()
        
        let playbackUrl = "https://huavod.com/vodplay/test-1-1.html"
        XCTAssertNil(manager.cachedResult(for: playbackUrl))
        
        let dummyResult = PlaybackSourceResult(
            url: URL(string: "https://huavod.com/link/test.m3u8")!,
            referer: "https://huavod.com",
            title: "测试视频"
        )
        
        manager.cache(result: dummyResult, for: playbackUrl)
        let cached = manager.cachedResult(for: playbackUrl)
        XCTAssertNotNil(cached)
        XCTAssertEqual(cached?.url.absoluteString, "https://huavod.com/link/test.m3u8")
        XCTAssertEqual(cached?.title, "测试视频")
        
        manager.clearCache()
        XCTAssertNil(manager.cachedResult(for: playbackUrl))
    }

    @MainActor
    func testHuangguoEpisodeKeysDoNotAliasToEpisodeOne() {
        let first = Set(VideoPreloadManager.canonicalKeys(for: "https://huangguoai.com/video/123/"))
        let second = Set(VideoPreloadManager.canonicalKeys(for: "https://huangguoai.com/video/123/ep-2/"))
        XCTAssertTrue(first.contains("https://huangguoai.com/video/123/"))
        XCTAssertTrue(second.contains("https://huangguoai.com/video/123/ep-2/"))
        XCTAssertTrue(first.intersection(second).isEmpty)
    }
    
    @MainActor
    func testHuavodParserExtractsRatingAndIndependentCardCover() {
        let mockHtml = """
        <div class="public-list-box public-pic-a swiper-slide">
            <div class="public-list-div public-list-bj">
                <a target="_self" class="public-list-exp" href="/voddetail/9999.html" title="测试电影">
                    <img class="pic-fit lazy1 gen-movie-img mask-1" src="/upload/site/cover9999.jpg" />
                    <span class="public-prt">热映推荐</span>
                    <span class="public-list-prb"><i class="ft4">8.9</i></span>
                </a>
            </div>
            <div class="public-list-button">
                <a class="time-title" href="/voddetail/9999.html" title="测试电影">测试电影</a>
            </div>
        </div>
        """
        
        let items = VideoRepository.shared.parseHuavodHtml(mockHtml, category: "电影")
        XCTAssertEqual(items.count, 1)
        let first = items[0]
        XCTAssertEqual(first.id, "hua-9999")
        XCTAssertEqual(first.title, "测试电影")
        XCTAssertEqual(first.rating, "8.9")
        XCTAssertEqual(first.coverUrl, "https://huavod.com/upload/site/cover9999.jpg")
    }
    
    @MainActor
    func testDifferentiateShelfVideosEliminatesDuplicatesAcrossShelves() {
        let v1 = VideoItem(id: "v1", title: "温柔的妈妈被我弄哭了", subtitle: "", coverUrl: "c1", playbackUrl: "p1", duration: "", rating: "", tags: [], category: "精选", isTop10: true, rankNumber: 1, sourceName: "黄果短剧")
        let v2 = VideoItem(id: "v2", title: "热门短剧2", subtitle: "", coverUrl: "c2", playbackUrl: "p2", duration: "", rating: "", tags: [], category: "精选", isTop10: true, rankNumber: 2, sourceName: "黄果短剧")
        let v3 = VideoItem(id: "v3", title: "专属最新短剧A", subtitle: "", coverUrl: "c3", playbackUrl: "p3", duration: "", rating: "", tags: [], category: "最新", isTop10: false, rankNumber: nil, sourceName: "黄果短剧")
        let v4 = VideoItem(id: "v4", title: "专属最新短剧B", subtitle: "", coverUrl: "c4", playbackUrl: "p4", duration: "", rating: "", tags: [], category: "最新", isTop10: false, rankNumber: nil, sourceName: "黄果短剧")
        
        var allocated = Set<String>()
        // 模拟 Top 10 先占用了 v1 和 v2
        allocated.insert("v1")
        allocated.insert("v2")
        
        let candidates = [v1, v3, v4]
        let result = VideoRepository.differentiateShelfVideos(
            candidateVideos: candidates,
            allocatedIDs: &allocated,
            minShelfCount: 2
        )
        
        XCTAssertEqual(result.count, 2)
        XCTAssertEqual(result[0].id, "v3")
        XCTAssertEqual(result[1].id, "v4")
        XCTAssertTrue(allocated.contains("v3"))
        XCTAssertTrue(allocated.contains("v4"))
    }
    
    @MainActor
    func testPrewarmSlidingWindowQueuesNextEpisodes() {
        let manager = VideoPreloadManager.shared
        manager.clearCache()
        
        let video = VideoItem(id: "v_series", title: "剧集", subtitle: "", coverUrl: "", playbackUrl: "https://site.com/ep1", duration: "", rating: "", tags: [], category: "", isTop10: false, rankNumber: nil, sourceName: "测试源")
        let eps = [
            PlaybackEpisode(number: 1, label: "第 1 集", pageUrl: "https://site.com/ep1"),
            PlaybackEpisode(number: 2, label: "第 2 集", pageUrl: "https://site.com/ep2"),
            PlaybackEpisode(number: 3, label: "第 3 集", pageUrl: "https://site.com/ep3"),
            PlaybackEpisode(number: 4, label: "第 4 集", pageUrl: "https://site.com/ep4")
        ]
        
        manager.prewarmSlidingWindow(video: video, episodes: eps, currentIndex: 1, windowSize: 2)
        XCTAssertNil(manager.cachedResult(for: "https://site.com/ep1"))
    }

    @MainActor
    func testHuavodBidirectionalAliasCache() {
        let manager = VideoPreloadManager.shared
        manager.clearCache()

        let playUrl = "https://huavod.com/vodplay/204772-1-1.html"
        let detailUrl = "https://huavod.com/voddetail/204772.html"

        let dummyResult = PlaybackSourceResult(
            url: URL(string: "https://huavod.com/link/penny-204772.m3u8")!,
            referer: "https://huavod.com/Player/ec?episode=204772-1-1",
            title: "测试华视电影"
        )

        // 存入 playUrl，通过 detailUrl 应能同时命中
        manager.cache(result: dummyResult, for: playUrl)
        XCTAssertNotNil(manager.cachedResult(for: playUrl))
        XCTAssertNotNil(manager.cachedResult(for: detailUrl))
        XCTAssertEqual(manager.cachedResult(for: detailUrl)?.url.absoluteString, "https://huavod.com/link/penny-204772.m3u8")

        manager.clearCache()

        // 存入 detailUrl，通过 playUrl 也应能同时命中
        manager.cache(result: dummyResult, for: detailUrl)
        XCTAssertNotNil(manager.cachedResult(for: playUrl))
        XCTAssertNotNil(manager.cachedResult(for: detailUrl))
        XCTAssertEqual(manager.cachedResult(for: playUrl)?.url.absoluteString, "https://huavod.com/link/penny-204772.m3u8")

        manager.invalidateCache(for: playUrl)
        XCTAssertNil(manager.cachedResult(for: playUrl))
        XCTAssertNil(manager.cachedResult(for: detailUrl))
    }

    @MainActor
    func testParseHuavodHeroSlidesMatchesMultiClassSlideTags() {
        let html = """
        <div class="swiper-wrapper">
          <div class="slide-time-bj swiper-slide">
            <a href="/advertiser" target="_blank">
              <div class="slide-time-img3 slide-time-img3--ad" style="background-image: url('https://ad.example/ad.jpg')"></div>
            </a>
          </div>
          <div class="slide-time-bj swiper-slide">
            <a href="/voddetail/205123.html" title="你好星期六">
              <div class="slide-time-img3 mask-1" style="background-image: url('https://puui.qpic.cn/banner.jpg')"></div>
              <div class="slide-info">
                <div class="slide-info-type"><span>综艺</span></div>
                <h3 class="slide-info-title">你好星期六</h3>
              </div>
            </a>
          </div>
        </div>
        """
        let slides = VideoRepository.parseHuavodHeroSlides(from: html)
        XCTAssertEqual(slides.count, 1)
        XCTAssertEqual(slides.first?.vodId, "205123")
        XCTAssertEqual(slides.first?.bannerUrl, "https://puui.qpic.cn/banner.jpg")
        XCTAssertEqual(slides.first?.categoryLabel, "综艺")
    }

    @MainActor
    func testPictureInPictureConsumeRetainedPlayerClearsActivePiPVideo() {
        let pip = PictureInPictureManager.shared
        pip.stopAndReleasePiPIfNeeded()
        let video = VideoItem(
            id: "pip-test",
            title: "PiP Test",
            subtitle: "",
            coverUrl: "",
            playbackUrl: "https://example.com/pip-test.m3u8",
            duration: "",
            rating: "",
            tags: [],
            category: "",
            isTop10: false,
            rankNumber: nil,
            sourceName: "Test"
        )
        let dummyPlayer = AVPlayer()
        pip.retainPlayerForPiP(player: dummyPlayer, video: video)
        XCTAssertEqual(pip.activePiPVideo?.playbackUrl, video.playbackUrl)

        let consumed = pip.consumeRetainedPlayer(for: video)
        XCTAssertTrue(consumed === dummyPlayer)
        XCTAssertNil(pip.activePiPVideo, "恢复播放器后必须清空 activePiPVideo，防止再次退出残余错乱状态")
    }

    func testHeroPresentationStyleAlwaysUsesFullBleedForAllPosters() {
        let phoneHero = CGSize(width: 1179, height: 1485)
        XCTAssertEqual(
            HeroBanner.presentationStyle(imagePixelSize: CGSize(width: 2560, height: 650), containerSize: phoneHero),
            .fullBleed
        )
        XCTAssertEqual(
            HeroBanner.presentationStyle(imagePixelSize: CGSize(width: 1280, height: 720), containerSize: phoneHero),
            .fullBleed
        )
        XCTAssertEqual(
            HeroBanner.presentationStyle(imagePixelSize: CGSize(width: 362, height: 678), containerSize: phoneHero),
            .fullBleed
        )
        XCTAssertEqual(
            HeroBanner.presentationStyle(imagePixelSize: CGSize(width: 1080, height: 1512), containerSize: phoneHero),
            .fullBleed
        )
    }

    func testHuavodParsePlayLinesExtractsAlternateServerLinesForEpisode() {
        let html = """
        <div class="anthology-list-play">
            <a href="/vodplay/204173-1-1.html">第01集</a>
            <a href="/vodplay/204173-1-2.html">第02集</a>
            <a data-url="/vodplay/204173-2-1.html">第01集</a>
            <a data-url="/vodplay/204173-2-2.html">第02集</a>
            <a href="/vodplay/204173-3-1.html">第01集</a>
            <a href="/vodplay/888888-1-2.html">其他影片</a>
        </div>
        """
        let lines = VideoRepository.parseHuavodPlayLines(html: html, vodId: "204173", targetNid: 2)
        XCTAssertEqual(
            lines,
            [
                "https://huavod.com/vodplay/204173-1-2.html",
                "https://huavod.com/vodplay/204173-2-2.html",
                "https://huavod.com/vodplay/204173-3-1.html"
            ]
        )
    }

    func testHLSLoopbackRelayRewritesSubPlaylistsKeysAndSegments() {
        let playlist = """
        #EXTM3U
        #EXT-X-KEY:METHOD=AES-128,URI="enc.key"
        #EXTINF:5.0,
        seg000.ts?token=abc
        #EXT-X-STREAM-INF:BANDWIDTH=800000
        720p/index.m3u8
        """
        let baseURL = URL(string: "https://cdn11.okhuaren.com/204173/index.m3u8")!
        let rewritten = HLSLoopbackRelayServer.rewriteM3U8(
            playlist,
            baseURL: baseURL,
            originPrefix: "http://127.0.0.1:45678",
            token: "tok1"
        )
        let lines = rewritten.components(separatedBy: "\n")
        func decodeRelayTarget(_ urlString: String) -> String? {
            guard let comps = URLComponents(string: urlString),
                  let uValue = comps.queryItems?.first(where: { $0.name == "u" })?.value else {
                return nil
            }
            var b64 = uValue.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
            let rem = b64.count % 4
            if rem != 0 { b64 += String(repeating: "=", count: 4 - rem) }
            guard let data = Data(base64Encoded: b64) else { return nil }
            return String(data: data, encoding: .utf8)
        }

        XCTAssertTrue(lines[1].contains("URI=\"http://127.0.0.1:45678/segment.key?"))
        let keyRangeStart = lines[1].range(of: "URI=\"")!.upperBound
        let keyRangeEnd = lines[1][keyRangeStart...].firstIndex(of: "\"")!
        XCTAssertEqual(
            decodeRelayTarget(String(lines[1][keyRangeStart..<keyRangeEnd])),
            "https://cdn11.okhuaren.com/204173/enc.key"
        )
        XCTAssertTrue(lines[3].hasPrefix("http://127.0.0.1:45678/segment.ts?"))
        XCTAssertEqual(
            decodeRelayTarget(lines[3]),
            "https://cdn11.okhuaren.com/204173/seg000.ts?token=abc"
        )
        XCTAssertTrue(lines[5].hasPrefix("http://127.0.0.1:45678/playlist.m3u8?"))
        XCTAssertEqual(
            decodeRelayTarget(lines[5]),
            "https://cdn11.okhuaren.com/204173/720p/index.m3u8"
        )
    }

    @MainActor
    func testParseHuangguoHtmlExcludesSearchSuggestAndHiddenTemplatesAndDeduplicates() {
        let html = """
        <html>
          <header>
            <div class="hg-search-suggest" id="hg-search-suggest" hidden="">
              <section class="hg-search-suggest__section">
                <div class="hg-search-suggest__guess">
                  <div class="hg-drama-card">
                    <a class="hg-drama-card__cover-link" href="/video/16616/"><img data-src="https://pic.qnlycc.cn/16616.jpg" alt="现代淫魔故事" /></a>
                  </div>
                  <div class="hg-drama-card">
                    <a class="hg-drama-card__cover-link" href="/video/17281/"><img data-src="https://pic.qnlycc.cn/17281.jpg" alt="猜你喜欢占位2" /></a>
                  </div>
                </div>
              </section>
            </div>
          </header>
          <main class="main">
            <section class="hg-list-page hg-channel-page">
              <div class="hg-card-grid" data-channel-panel="latest" hidden="">
                <template data-panel-cards="latest">
                  <div class="hg-drama-card">
                    <a class="hg-drama-card__cover-link" href="/video/9001/"><img data-src="https://pic.qnlycc.cn/9001.jpg" alt="隐藏模板剧" /></a>
                  </div>
                </template>
              </div>
              <div class="hg-card-grid is-active" data-channel-panel="hot">
                <div class="hg-drama-card">
                  <a class="hg-drama-card__cover-link" href="/video/2833/"><img data-src="https://pic.qnlycc.cn/2833.jpg" alt="正文热剧A" /></a>
                </div>
                <div class="hg-drama-card">
                  <a class="hg-drama-card__cover-link" href="/video/2833/"><img data-src="https://pic.qnlycc.cn/2833.jpg" alt="正文热剧A重复" /></a>
                </div>
                <div class="hg-drama-card">
                  <a class="hg-drama-card__cover-link" href="/video/10586/"><img data-src="https://pic.qnlycc.cn/10586.jpg" alt="正文热剧B" /></a>
                </div>
              </div>
            </section>
          </main>
        </html>
        """
        let parsed = VideoRepository.shared.parseHuangguoHtml(html, category: "短剧")
        XCTAssertEqual(parsed.map(\.id), ["hg-2833", "hg-10586"])
        XCTAssertEqual(parsed.map(\.title), ["正文热剧A", "正文热剧B"])
    }

    @MainActor
    func testBuildOverviewLayoutHasZeroOverlapAcrossHeroTop10ShelvesAndGrid() {
        func makeItem(_ idNum: Int, cat: String = "全部") -> VideoItem {
            VideoItem(
                id: "hg-\(idNum)",
                title: "短剧-\(idNum)",
                subtitle: "黄果短剧",
                coverUrl: "https://pic.qnlycc.cn/\(idNum).jpg",
                playbackUrl: "https://huangguoai.com/video/\(idNum)/",
                duration: "10:00",
                rating: "9.5",
                tags: ["短剧", cat],
                category: cat,
                isTop10: false,
                rankNumber: nil,
                sourceName: "黄果短剧"
            )
        }

        let feed = (1...36).map { makeItem($0, cat: "全部") }
        let shelfCandidates: [String: [VideoItem]] = [
            "最近上新": (1...24).map { makeItem($0, cat: "最近上新") },
            "热门推荐": (Array(1...6) + Array(101...114)).map { makeItem($0, cat: "热门推荐") },
            "黄果原创": (Array(101...104) + Array(201...235)).map { makeItem($0, cat: "黄果原创") },
            "短剧": (Array(1...13) + Array(301...311)).map { makeItem($0, cat: "短剧") },
            "漫剧": (Array(101...102) + Array(401...422)).map { makeItem($0, cat: "漫剧") }
        ]
        let categories = ["最近上新", "热门推荐", "黄果原创", "短剧", "漫剧"]

        let layout = VideoRepository.buildOverviewLayout(
            feedVideos: feed,
            shelfCategories: categories,
            shelfCandidates: shelfCandidates,
            shelfLimit: 10
        )

        XCTAssertEqual(layout.spotlightCount, 4)
        XCTAssertEqual(layout.top10.count, 10)
        XCTAssertEqual(layout.shelves.count, 5)
        for shelf in layout.shelves {
            XCTAssertFalse(shelf.videos.isEmpty, "Shelf \(shelf.category) should not be empty")
        }

        let heroIDs = Array(feed.prefix(layout.spotlightCount)).map(\.id)
        let top10IDs = layout.top10.map(\.id)
        let shelfIDs = layout.shelves.flatMap { $0.videos.map(\.id) }

        var excluded = Set(heroIDs)
        excluded.formUnion(top10IDs)
        excluded.formUnion(shelfIDs)
        let remainingGridIDs = feed.filter { !excluded.contains($0.id) }.map(\.id)

        let allVisibleIDs = heroIDs + top10IDs + shelfIDs + remainingGridIDs
        XCTAssertEqual(allVisibleIDs.count, Set(allVisibleIDs).count, "Home overview sections must have 0 duplicate videos")
        XCTAssertEqual(remainingGridIDs.count, 12)
    }

    func testXHamsterWindowInitialsFeedParsesFullList() {
        let thumbProps = (1...10).map { idx in
            """
            {"id":"\(1000 + idx)","title":"xHamster Video \(idx)","pageURL":"https://xhamster.com/videos/demo-\(idx)","thumbURL":"https://ic-nss.xhcdn.com/a/\(idx).jpg","duration":\(120 + idx)}
            """
        }.joined(separator: ",")
        let html = """
        <html>
        <head><title>xHamster</title></head>
        <body>
        <script id="initials-script">window.initials={"layoutPage":{"videoListProps":{"videoThumbProps":[\(thumbProps)]}}};</script>
        </body>
        </html>
        """
        let parsed = HTMLVideoSourceAdapter.parseHTMLFeed(html, source: VideoSourceCatalog.xhamster, category: "全部")
        XCTAssertEqual(parsed.count, 10)
        XCTAssertEqual(parsed.first?.title, "xHamster Video 1")
        XCTAssertEqual(parsed.last?.playbackUrl, "https://xhamster.com/videos/demo-10")
    }

    func test91PornNormalizesDoubleSlashMediaPath() {
        XCTAssertEqual(
            VideoRepository.normalizeMediaStreamPath("https://la.btc620.com//mp43/613655.mp4?st=abc&e=123"),
            "https://la.btc620.com/mp43/613655.mp4?st=abc&e=123"
        )
        XCTAssertEqual(
            VideoRepository.normalizeMediaStreamPath("https://cdn.example.com/a//b///c.mp4"),
            "https://cdn.example.com/a/b/c.mp4"
        )
    }

    func testHLSLoopbackRelayMediaPrebufferByteRangeAndTwimgHeaders() async throws {
        let twimgURL = URL(string: "https://video.twimg.com/amplify_video/1/vid/test.mp4")!
        XCTAssertNil(HLSLoopbackRelayServer.sanitizeRefererHeader("https://fans-video.com/v/demo", for: twimgURL))
        XCTAssertEqual(HLSLoopbackRelayServer.sanitizeRefererHeader("https://x.com/watch", for: twimgURL), "https://x.com/watch")

        XCTAssertEqual(
            HLSLoopbackRelayServer.parseByteRange("bytes=0-3", totalLength: 100),
            HLSLoopbackRelayServer.ByteRangeSpec(lowerBound: 0, upperBound: 3)
        )
        XCTAssertEqual(
            HLSLoopbackRelayServer.parseByteRange("bytes=-10", totalLength: 100),
            HLSLoopbackRelayServer.ByteRangeSpec(lowerBound: 90, upperBound: 99)
        )

        let master = """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=1200000
        high/index.m3u8
        """
        let masterURL = URL(string: "https://cdn.example.com/v/master.m3u8")!
        XCTAssertEqual(
            HLSLoopbackRelayServer.parseFirstVariantPlaylistURL(from: master, baseURL: masterURL)?.absoluteString,
            "https://cdn.example.com/v/high/index.m3u8"
        )

        let normalMedia = """
        #EXTM3U
        #EXT-X-MAP:URI="init.mp4"
        #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
        #EXTINF:4.0,
        seg0.m4s
        #EXTINF:4.0,
        seg1.m4s
        #EXTINF:4.0,
        seg2.m4s
        """
        let resources = HLSLoopbackRelayServer.parseInitialHLSResources(
            from: normalMedia,
            baseURL: URL(string: "https://cdn.example.com/v/high/index.m3u8")!,
            maxSegments: 2
        )
        XCTAssertEqual(resources.initAndKeyURLs.map(\.lastPathComponent), ["init.mp4", "key.bin"])
        XCTAssertEqual(resources.segmentURLs.map(\.lastPathComponent), ["seg0.m4s", "seg1.m4s"])

        let byteRangeMedia = """
        #EXTM3U
        #EXTINF:4.0,
        #EXT-X-BYTERANGE:1000@0
        single_file.mp4
        """
        let byteRangeRes = HLSLoopbackRelayServer.parseInitialHLSResources(
            from: byteRangeMedia,
            baseURL: URL(string: "https://cdn.example.com/v/high/index.m3u8")!,
            maxSegments: 2
        )
        XCTAssertTrue(byteRangeRes.segmentURLs.isEmpty)

        // End-to-end loopback /media RAM prebuffer byte-range verification
        HLSLoopbackRelayServer.shared.resetPrebufferCacheForTesting()
        let mp4URL = URL(string: "https://cdn.example.com/video/prebuf.mp4")!
        let head = Data([0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07])
        HLSLoopbackRelayServer.shared.seedMediaPrefixForTesting(url: mp4URL, headData: head, totalLength: 1024)
        XCTAssertTrue(HLSLoopbackRelayServer.shared.hasPrebufferedData(for: mp4URL))

        guard let proxied = await HLSLoopbackRelayServer.shared.relayURL(for: mp4URL, referer: nil, headers: [:], isHLS: false) else {
            XCTFail("relayURL returned nil")
            return
        }
        XCTAssertEqual(proxied.path, "/media.mp4")
        var req = URLRequest(url: proxied)
        req.setValue("bytes=1-4", forHTTPHeaderField: "Range")
        let (data, resp) = try await URLSession.shared.data(for: req)
        let http = try XCTUnwrap(resp as? HTTPURLResponse)
        XCTAssertEqual(http.statusCode, 206)
        XCTAssertEqual(http.value(forHTTPHeaderField: "Content-Range"), "bytes 1-4/1024")
        XCTAssertEqual(data, Data([0x01, 0x02, 0x03, 0x04]))
        HLSLoopbackRelayServer.shared.resetPrebufferCacheForTesting()
    }

    @MainActor
    func testHuavodTokenSingleUseConsumeAndCountdownCalculation() {
        VideoPreloadManager.shared.clearCache()
        let ep = "999888-1-1"
        let liveIssuedAt = Date()
        VideoPreloadManager.shared.cacheHuavodToken(
            episode: ep,
            token: "mt_secret_once",
            adDurationMs: 8_000,
            directChannelURL: nil,
            issuedAt: liveIssuedAt
        )
        XCTAssertTrue(VideoPreloadManager.shared.hasValidHuavodToken(episode: ep))
        let first = VideoPreloadManager.shared.consumeHuavodToken(episode: ep)
        XCTAssertEqual(first?.token, "mt_secret_once")
        XCTAssertNil(VideoPreloadManager.shared.consumeHuavodToken(episode: ep), "Single-use mt token must be consumed atomically")

        let base = Date(timeIntervalSince1970: 1_000)
        XCTAssertEqual(
            VideoRepository.huavodRemainingWaitMs(
                adDurationMs: 8_000,
                issuedAt: base,
                now: Date(timeIntervalSince1970: 1_005)
            ),
            4_200
        )
        XCTAssertEqual(
            VideoRepository.huavodRemainingWaitMs(
                adDurationMs: 8_000,
                issuedAt: base,
                now: Date(timeIntervalSince1970: 1_010)
            ),
            0
        )
    }

    @MainActor
    func testHuangguoAuthKeyUrlUsesShortSignedTTL() {
        let signed = PlaybackSourceResult(
            url: URL(string: "https://yd-lphu-hls.bustvg.cn/videos5/demo/demo.m3u8?auth_key=1798813695-0-0-abc&v=3")!,
            headers: [:],
            referer: "https://huangguoai.com/",
            title: "黄果短剧"
        )
        XCTAssertTrue(VideoPreloadManager.isSignedEphemeralURL(signed.url))
        XCTAssertEqual(VideoPreloadManager.shared.effectiveTTL(for: signed, requestedTTL: nil), 300)
    }

    func testNormalizedSegmentContentTypeFixesBinaryOctetStream() {
        let tsURL = URL(string: "https://tp3.efzstic.cn/videos5/demo/seg0.ts?auth_key=abc")!
        let keyURL = URL(string: "https://tp3.efzstic.cn/videos5/demo/crypt.key?auth_key=abc")!
        let m4sURL = URL(string: "https://cdn.example.com/stream/init.m4s")!
        XCTAssertEqual(
            HLSLoopbackRelayServer.normalizedSegmentContentType(upstream: "binary/octet-stream", url: tsURL),
            "video/mp2t"
        )
        XCTAssertEqual(
            HLSLoopbackRelayServer.normalizedSegmentContentType(upstream: "binary/octet-stream", url: keyURL),
            "application/octet-stream"
        )
        XCTAssertEqual(
            HLSLoopbackRelayServer.normalizedSegmentContentType(upstream: "application/octet-stream", url: m4sURL),
            "video/mp4"
        )
        XCTAssertEqual(
            HLSLoopbackRelayServer.normalizedSegmentContentType(upstream: "video/mp2t", url: tsURL),
            "video/mp2t"
        )
    }
}
