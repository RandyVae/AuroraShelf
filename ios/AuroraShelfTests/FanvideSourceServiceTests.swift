import XCTest
@testable import AuroraShelf

final class FanvideSourceServiceTests: XCTestCase {
    func testBuildsExpectedFeedAndTagURLs() {
        XCTAssertEqual(FanvideSourceService.feedURL(category: "热门", page: 1)?.absoluteString, "https://fans-video.com/")
        XCTAssertEqual(FanvideSourceService.feedURL(category: "热门", page: 2)?.absoluteString, "https://fans-video.com/popular-2")
        XCTAssertEqual(FanvideSourceService.feedURL(category: "最新", page: 1)?.absoluteString, "https://fans-video.com/new")
        XCTAssertEqual(FanvideSourceService.feedURL(category: "最新", page: 3)?.absoluteString, "https://fans-video.com/new-3")
        XCTAssertEqual(FanvideSourceService.feedURL(category: "巨乳", page: 1)?.absoluteString, "https://fans-video.com/tag/t-f7f4f352")
        XCTAssertEqual(FanvideSourceService.feedURL(category: "素人", page: 2)?.absoluteString, "https://fans-video.com/tag/t-efc8194a-2")
    }

    func testParsesFeedCardsAndFiltersSearchResults() throws {
        let baseURL = try XCTUnwrap(URL(string: "https://fans-video.com/tag/t-efc8194a"))
        let html = #"""
        <div class="grid">
          <a class="card" href="../v/Retsu_dao-2100529102017212564" data-k="烈 【本編完全顔出し】 素人 ハメ撮り" data-pv="https://video.twimg.com/amplify_video/210/vid/640x360/p.mp4" style="--ar:1.7778">
            <div class="th">
              <img src="https://pbs.twimg.com/amplify_video_thumb/210/img/thumb.jpg" alt="烈">
              <span class="vb"><svg viewBox="0 0 24 24"></svg>910万</span>
            </div>
            <div class="m"><span class="cn">烈</span></div>
          </a>
          <a class="card" href="v/pipipi_xo-2124128241749463201" data-k="りお♡ りお様専用のドM男" data-pv="https://video.twimg.com/amplify_video/212/vid/320x568/p2.mp4">
            <div class="th">
              <img src="https://pbs.twimg.com/amplify_video_thumb/212/img/thumb2.jpg" alt="りお♡">
              <span class="vb">206.4万</span>
            </div>
            <div class="m"><span class="cn">りお♡</span></div>
          </a>
        </div>
        """#

        let parsed = FanvideSourceService.parseFeedHTML(html, baseURL: baseURL, category: "素人")
        XCTAssertEqual(parsed.count, 2)
        XCTAssertEqual(parsed[0].item.id, "fanvide-Retsu_dao-2100529102017212564")
        XCTAssertEqual(parsed[0].item.playbackUrl, "https://fans-video.com/v/Retsu_dao-2100529102017212564")
        XCTAssertEqual(parsed[0].item.coverUrl, "https://pbs.twimg.com/amplify_video_thumb/210/img/thumb.jpg")
        XCTAssertEqual(parsed[0].item.rating, "910万")
        XCTAssertFalse(parsed[0].item.title.hasPrefix("烈 "))
        XCTAssertTrue(parsed[0].item.title.contains("本編完全顔出し"))

        let filtered = FanvideSourceService.filterSearchEntries(parsed, query: "ドm男", page: 1)
        XCTAssertEqual(filtered.map(\.id), ["fanvide-pipipi_xo-2124128241749463201"])
    }

    func testExtractsMP4AndHLSDetailURLs() throws {
        let baseURL = try XCTUnwrap(URL(string: "https://fans-video.com/v/Retsu_dao-2100529102017212564"))
        let mp4HTML = #"""
        <div class="player" style="--par:1.7778" data-src="https://video.twimg.com/amplify_video/1/vid/avc1/1920x1080/full.mp4?tag=29"></div>
        """#
        XCTAssertEqual(
            FanvideSourceService.extractStreamURL(from: mp4HTML, baseURL: baseURL)?.absoluteString,
            "https://video.twimg.com/amplify_video/1/vid/avc1/1920x1080/full.mp4?tag=29"
        )

        let hlsHTML = #"""
        <div class="player" data-src="https://video.twimg.com/amplify_video/1/pl/master.m3u8"></div>
        """#
        XCTAssertEqual(
            FanvideSourceService.extractStreamURL(from: hlsHTML, baseURL: baseURL)?.absoluteString,
            "https://video.twimg.com/amplify_video/1/pl/master.m3u8"
        )
    }

    func testCatalogRegistrationAndLiveFeedWhenOptedIn() async throws {
        XCTAssertEqual(VideoSourceCatalog.nativeSources.count, 19)
        XCTAssertTrue(VideoSourceCatalog.supportedSourceIDs.contains("fanvide"))
        XCTAssertTrue(VideoSourceCatalog.searchableSourceIDs.contains("fanvide"))
        XCTAssertEqual(VideoSourceCatalog.find(by: "fanvide").name, "fanvide")

        guard ProcessInfo.processInfo.environment["RUN_IOS_LIVE_SOURCE_AUDIT"] == "1" else {
            throw XCTSkip("Set RUN_IOS_LIVE_SOURCE_AUDIT=1 to test live fans-video.com endpoints.")
        }

        let popular = try await FanvideSourceService.shared.fetchFeed(category: "热门", page: 1)
        let popularP2 = try await FanvideSourceService.shared.fetchFeed(category: "热门", page: 2)
        let searched = try await FanvideSourceService.shared.search(query: "素人", page: 1)

        XCTAssertGreaterThanOrEqual(popular.count, 24)
        XCTAssertFalse(popularP2.isEmpty)
        XCTAssertTrue(Set(popular.map(\.id)).isDisjoint(with: Set(popularP2.map(\.id))))
        XCTAssertFalse(searched.isEmpty)

        let playback = try await FanvideSourceService.shared.resolvePlayback(
            pageUrl: popular[0].playbackUrl,
            title: popular[0].title
        )
        XCTAssertNil(playback.referer)
        XCTAssertTrue(playback.url.absoluteString.hasPrefix("https://"))
    }
}
