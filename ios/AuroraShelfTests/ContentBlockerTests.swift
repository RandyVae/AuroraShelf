import XCTest
@testable import AuroraShelf

final class ContentBlockerTests: XCTestCase {
    func testFilterWorksJsonHandlesTagTitleWildcardAndInvalidRegex() throws {
        let tmpDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("aurora_filter_test_\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tmpDir) }

        let engine = try AuroraCoreEngine.open(
            dataDir: tmpDir.path,
            deviceKey: Data(repeating: 9, count: 32),
            appVersion: "2.19.6"
        )
        let config = """
        {"blockedTags":["tag:spam","title:forbidden*","regex:[invalid"],"blockedAuthors":[],"matchTitlesForPlain":true,"aliases":{},"presets":[]}
        """
        try engine.saveBlockRules(configJson: config)

        let works = """
        [
          {"id":"w1","title":"Normal Work","tags":["spam"],"authors":[]},
          {"id":"w2","title":"Forbidden Fruit","tags":[],"authors":[]},
          {"id":"w3","title":"Clean Work","tags":["ok"],"authors":[]}
        ]
        """
        let out = try engine.filterWorksJson(worksJson: works)
        let obj = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(out.utf8)) as? [String: Any])
        let blocked = Set((obj["blockedIds"] as? [String]) ?? [])
        XCTAssertEqual(blocked, Set(["w1", "w2"]))
    }
}
