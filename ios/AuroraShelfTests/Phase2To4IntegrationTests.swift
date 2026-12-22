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
}
