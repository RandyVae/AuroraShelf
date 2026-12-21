import XCTest
@testable import AuroraShelf

final class AuroraCoreManagerTests: XCTestCase {
    func testOpensIsolatedEngineAndMatchesWorkRefsAndTags() throws {
        let tmpDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("aurora_core_test_\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tmpDir) }

        let key = Data(repeating: 7, count: 32)
        let engine = try AuroraCoreEngine.open(dataDir: tmpDir.path, deviceKey: key, appVersion: "2.19.6")

        let spec = engine.contractSpec()
        XCTAssertTrue(spec.contains("sources"))
        XCTAssertTrue(spec.contains("tag-translations"))

        let dictJson = """
        [{"namespace":"female","name":"stockings","translation":"丝袜"}]
        """
        let loaded = try engine.loadTagDictionary(jsonText: dictJson)
        XCTAssertEqual(loaded, 1)
        let suggestions = engine.suggestTags(query: "絲襪", limit: 5)
        XCTAssertEqual(suggestions.first?.name, "stockings")

        let catalogJson = """
        [{"key":"plugin:nhentai","enabled":true,"detail":true,"category":"doujin","linkPatterns":["^https://nhentai\\\\.net/g/(\\\\d+)/?$"],"idPattern":"^(\\\\d+)$"}]
        """
        let refs = engine.matchWorkReferences(
            catalogJson: catalogJson,
            query: "https://nhentai.net/g/177013/",
            domain: "all",
            linksOnly: false
        )
        XCTAssertEqual(refs.first?.sourceKey, "plugin:nhentai")
        XCTAssertEqual(refs.first?.workId, "177013")
    }
}
