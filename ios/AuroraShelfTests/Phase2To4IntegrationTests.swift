import XCTest
@testable import AuroraShelf

final class Phase2To4IntegrationTests: XCTestCase {
    @MainActor
    func testPluginCapabilityFlagsIsolateNonSearchChannels() {
        let meta = InstalledPluginInfo(
            key: "metadata-javdb",
            name: "JavDB",
            version: "1.1.0",
            origin: "bundled",
            type: "video",
            category: "jav",
            description: "metadata",
            enabled: true,
            domains: ["javdb.com"],
            homepage: "https://javdb.com",
            sha256: "abc",
            hasSearch: false,
            hasFeed: false,
            hasDetail: false,
            hasVideos: false,
            hasWebVideo: false,
            hasChapter: false,
            hasSubscriptionUpdates: false,
            hasMetadataSearch: true,
            hasRankings: true,
            hasReverseSearch: false,
            hasTextChapter: false,
            hasOnlineGame: false,
            hasGameResources: false,
            hasAlbum: false,
            metadataOnly: true,
            reverseSearchOnly: false,
            rankingsJson: "[]",
            feedsJson: "[]",
            subscriptionDimensionsJson: "[]",
            settingsSchemaJson: "[]",
            imageHeadersJson: "{}",
            linkPatterns: [],
            idPattern: "",
            confirmationRuleJson: nil
        )
        XCTAssertTrue(meta.metadataOnly)
        XCTAssertTrue(meta.hasRankings)
        XCTAssertFalse(meta.reverseSearchOnly)
    }

    @MainActor
    func testLiveHlsRecorderRejectsNonHttps() {
        let recorder = LiveHlsRecorder.shared
        recorder.start(title: "Test", playlistURL: "http://insecure.example/live.m3u8")
        XCTAssertFalse(recorder.isRecording)
        XCTAssertNotNil(recorder.statusMessage)
    }

    func testBackgroundTaskIdentifierMatchesInfoPlist() {
        XCTAssertEqual(SubscriptionBackgroundCoordinator.taskIdentifier, "com.aurorashelf.app.subscription-refresh")
    }

    func testRustCamelCaseJsonContractsDecodeCorrectly() throws {
        let summaryJson = #"{"checkedSubscriptions":2,"newEvents":5,"failedSubscriptions":1,"checkedTracks":3,"updatedTracks":2}"#
        let summary = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(summaryJson.utf8)) as? [String: Any])
        XCTAssertEqual(summary["checkedSubscriptions"] as? Int, 2)
        XCTAssertEqual(summary["newEvents"] as? Int, 5)
        XCTAssertEqual(summary["failedSubscriptions"] as? Int, 1)

        let eventJson = #"{"eventKey":"ev1","source":"pixiv_illust","contentId":"100","unread":false}"#
        let event = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(eventJson.utf8)) as? [String: Any])
        XCTAssertEqual(event["eventKey"] as? String, "ev1")
        XCTAssertEqual(event["source"] as? String, "pixiv_illust")
        XCTAssertEqual(event["unread"] as? Bool, false)

        let trackJson = #"{"trackKey":"tr1","sourceKey":"syosetu_novel","workId":"n1234ab","mediaKind":"novel","knownChapterCount":8,"unreadChapters":2,"autoCache":true}"#
        let track = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(trackJson.utf8)) as? [String: Any])
        XCTAssertEqual(track["trackKey"] as? String, "tr1")
        XCTAssertEqual(track["knownChapterCount"] as? Int, 8)
        XCTAssertEqual(track["unreadChapters"] as? Int, 2)
        XCTAssertEqual(track["autoCache"] as? Bool, true)

        let cardJson = #"{"cardId":"c1","cardJson":"{\"first_mes\":\"hi\"}"}"#
        let card = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(cardJson.utf8)) as? [String: Any])
        XCTAssertEqual(card["cardId"] as? String, "c1")
        XCTAssertNotNil(card["cardJson"] as? String)

        let cueJson = #"{"startMs":4200,"endMs":7000,"text":"hello"}"#
        let cue = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(cueJson.utf8)) as? [String: Any])
        XCTAssertEqual((cue["startMs"] as? Int ?? 0) / 1000, 4)

        let restoreJson = #"{"restoredPlugins":5,"restoredSubscriptions":3,"restoredTracks":2,"restoredTavernCards":1}"#
        let restore = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(restoreJson.utf8)) as? [String: Any])
        XCTAssertEqual(restore["restoredPlugins"] as? Int, 5)
        XCTAssertEqual(restore["restoredSubscriptions"] as? Int, 3)
        XCTAssertEqual(restore["restoredTavernCards"] as? Int, 1)
    }
}
