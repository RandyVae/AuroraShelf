import XCTest
@testable import AuroraShelf

@MainActor
final class AggregateSearchEngineTests: XCTestCase {
    func testIndependentPaginationRetryAndConfirmationState() async {
        let targets = [
            UnifiedSourceDescriptor(
                key: "native-video:a",
                name: "Source A",
                domain: .video,
                category: "adult",
                isJsPlugin: false,
                baseUrl: "https://a.example",
                domains: [],
                linkPatterns: [],
                idPattern: "",
                enabled: true,
                confirmationRuleJson: nil
            ),
            UnifiedSourceDescriptor(
                key: "native-video:b",
                name: "Source B",
                domain: .video,
                category: "adult",
                isJsPlugin: false,
                baseUrl: "https://b.example",
                domains: ["b.example"],
                linkPatterns: [],
                idPattern: "",
                enabled: true,
                confirmationRuleJson: nil
            ),
        ]

        final class Flag: @unchecked Sendable {
            private let lock = NSLock()
            private var value = true
            func take() -> Bool {
                lock.lock()
                defer { lock.unlock() }
                let old = value
                value = false
                return old
            }
        }
        let failOnce = Flag()

        let engine = AggregateSearchEngine(
            maxConcurrency: 2,
            sourceExecutor: { key, _, page in
                try? await Task.sleep(nanoseconds: 25_000_000)
                if key == "native-video:b" && failOnce.take() {
                    throw NSError(domain: "Test", code: 403, userInfo: [NSLocalizedDescriptionKey: "CLOUDFLARE challenge"])
                }
                let item = VideoItem(
                    id: "\(key)-p\(page)",
                    title: "Work \(page)",
                    subtitle: key,
                    coverUrl: "",
                    playbackUrl: "https://example.com/\(page)",
                    sourceName: key
                )
                return AggregateSearchPageResult(items: [item], hasNext: page == 1)
            },
            targetsProvider: { targets }
        )

        engine.start(query: "demo")
        while engine.isSearching {
            try? await Task.sleep(nanoseconds: 20_000_000)
        }

        let secA = engine.sections.first(where: { $0.sourceKey == "native-video:a" })
        let secB = engine.sections.first(where: { $0.sourceKey == "native-video:b" })
        XCTAssertEqual(secA?.items.count, 1)
        XCTAssertTrue(secA?.hasNext == true)
        XCTAssertTrue(secB?.needsConfirmation == true)

        engine.loadMore(sourceKey: "native-video:a")
        engine.retry(sourceKey: "native-video:b")
        while engine.isSearching {
            try? await Task.sleep(nanoseconds: 20_000_000)
        }

        XCTAssertEqual(engine.sections.first(where: { $0.sourceKey == "native-video:a" })?.items.count, 2)
        XCTAssertEqual(engine.sections.first(where: { $0.sourceKey == "native-video:b" })?.items.count, 1)
        XCTAssertFalse(engine.sections.first(where: { $0.sourceKey == "native-video:b" })?.needsConfirmation ?? true)
    }
}
