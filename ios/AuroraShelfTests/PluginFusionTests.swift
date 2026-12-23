import XCTest
@testable import AuroraShelf

@MainActor
final class PluginFusionTests: XCTestCase {
    private func fakePlugin(
        key: String,
        type: String,
        category: String = "general",
        homepage: String = "https://example.com",
        domains: [String] = ["example.com"],
        imageHeadersJson: String = "{}"
    ) -> InstalledPluginInfo {
        InstalledPluginInfo(
            key: key,
            name: key,
            version: "1.0.0",
            origin: "bundled",
            type: type,
            category: category,
            description: "",
            enabled: true,
            domains: domains,
            homepage: homepage,
            sha256: "",
            hasSearch: true,
            hasFeed: true,
            hasDetail: true,
            hasVideos: type == "video",
            hasWebVideo: false,
            hasChapter: type == "comic",
            hasSubscriptionUpdates: false,
            hasMetadataSearch: false,
            hasRankings: false,
            hasReverseSearch: false,
            hasTextChapter: type == "article",
            hasOnlineGame: false,
            hasGameResources: false,
            hasAlbum: false,
            metadataOnly: false,
            reverseSearchOnly: false,
            rankingsJson: "[]",
            feedsJson: "[]",
            subscriptionDimensionsJson: "[]",
            settingsSchemaJson: "[]",
            imageHeadersJson: imageHeadersJson,
            linkPatterns: [],
            idPattern: "",
            confirmationRuleJson: nil
        )
    }

    func testEncodeAndDecodePluginURLRoundTrip() {
        let encoded = PluginSourceBridge.encodePluginURL(
            pluginKey: "koreanbj_vod",
            workId: "video/2026 clip #1",
            rawUrl: "https://koreanbj.club/video/1#old",
            homepage: "https://koreanbj.club"
        )
        XCTAssertTrue(encoded.hasPrefix("https://koreanbj.club/video/1#aurora_plugin=koreanbj_vod/"))
        let decoded = PluginSourceBridge.decodePluginURL(encoded)
        XCTAssertEqual(decoded?.pluginKey, "koreanbj_vod")
        XCTAssertEqual(decoded?.workId, "video/2026 clip #1")
        XCTAssertNil(PluginSourceBridge.decodePluginURL("https://huangguoai.com/videos/1"))
    }

    func testDeduplicationAndModuleClassification() {
        let sample: [InstalledPluginInfo] = [
            fakePlugin(key: "jable", type: "video", category: "jav"),
            fakePlugin(key: "cam4_live", type: "video", category: "live"),
            fakePlugin(key: "koreanbj_vod", type: "video", category: "recording"),
            fakePlugin(key: "ehentai_org", type: "comic", category: "doujin"),
            fakePlugin(key: "nhentai", type: "comic", category: "doujin"),
            fakePlugin(key: "cg51_article", type: "article", category: "feed"),
            fakePlugin(key: "ao3_novel", type: "novel", category: "novel"),
            fakePlugin(key: "asmr_one", type: "voice", category: "asmr"),
            fakePlugin(key: "chub_ai_tavern", type: "tavern", category: "tavern"),
            fakePlugin(key: "gamcore_online", type: "game", category: "onlineGame"),
        ]
        XCTAssertEqual(PluginSourceBridge.enabledVideoPlugins(from: sample).map(\.key), ["jable", "koreanbj_vod"])
        XCTAssertEqual(PluginSourceBridge.enabledLivePlugins(from: sample).map(\.key), ["cam4_live"])
        XCTAssertEqual(PluginSourceBridge.enabledComicPlugins(from: sample).map(\.key), ["nhentai"])
        XCTAssertEqual(PluginSourceBridge.enabledForumPlugins(from: sample).map(\.key), ["cg51_article"])
        XCTAssertEqual(PluginSourceBridge.enabledExtensionPlugins(from: sample).count, 4)
        XCTAssertEqual(PluginSourceBridge.moduleBadgeLabel(for: sample[3]), "漫画源（已去重）")
    }

    func testImageHeadersSnapshotMatchesSubdomain() {
        let original = PluginSourceBridge.pluginsSnapshot()
        defer { PluginSourceBridge.updateSnapshot(original) }

        PluginSourceBridge.updateSnapshot([
            fakePlugin(
                key: "pixiv_illust",
                type: "comic",
                category: "illustration",
                homepage: "https://www.pixiv.net",
                domains: ["www.pixiv.net", "pixiv.net", "i.pximg.net"],
                imageHeadersJson: #"{"Referer":"https://www.pixiv.net/"}"#
            )
        ])
        let headers = PluginSourceBridge.imageHeadersSnapshot(for: URL(string: "https://i.pximg.net/img-original/123.jpg")!)
        XCTAssertEqual(headers["Referer"], "https://www.pixiv.net/")
    }

    func testComicSingleChapterAndDualPageShapes() {
        XCTAssertEqual(PluginSourceBridge.resolveSingleChapterId(singleChapterId: "_", workId: "177013"), "177013")
        XCTAssertEqual(PluginSourceBridge.resolveSingleChapterId(singleChapterId: "1", workId: "177013"), "177013")
        XCTAssertEqual(PluginSourceBridge.resolveSingleChapterId(singleChapterId: "ch-99", workId: "manga-1"), "ch-99")

        let wrapped: [String: Any] = ["pages": [["url": "https://i.nhentai.net/galleries/1/1.jpg", "headers": ["Referer": "https://nhentai.net/"]]]]
        let p1 = ComicRepository.parsePluginComicPages(rawValue: wrapped, defaultHeaders: [:], fallbackRef: "https://nhentai.net/")
        XCTAssertEqual(p1.count, 1)
        XCTAssertEqual(p1[0].referer, "https://nhentai.net/")

        let rawArray: [[String: Any]] = [["url": "https://downloads.fanbox.cc/1.png"]]
        let p2 = ComicRepository.parsePluginComicPages(rawValue: rawArray, defaultHeaders: ["Referer": "https://www.fanbox.cc/"], fallbackRef: "https://www.fanbox.cc/")
        XCTAssertEqual(p2.count, 1)
        XCTAssertEqual(p2[0].referer, "https://www.fanbox.cc/")
    }

    func testArticleExtractionMergesTextAndImages() {
        let extracted = PluginSourceBridge.extractArticleBodyAndImages(from: [
            "title": "快讯",
            "text": "第一段正文",
            "images": ["https://img.example/a.jpg"],
            "blocks": [["type": "image", "url": "https://img.example/b.jpg"]],
        ])
        XCTAssertEqual(extracted.title, "快讯")
        XCTAssertEqual(extracted.text, "第一段正文")
        XCTAssertEqual(extracted.images, ["https://img.example/a.jpg", "https://img.example/b.jpg"])
    }
}
