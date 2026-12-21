import XCTest
@testable import AuroraShelf

final class AgeConfirmationTests: XCTestCase {
    private let domains = ["jable.tv", "fs1.app"]

    func testPolicyEnforcesAdultConsentHttps443AndSubmissionCap() {
        XCTAssertNil(AgeConfirmationPolicy.allowedHttpsHost("http://jable.tv/videos/1"))
        XCTAssertNil(AgeConfirmationPolicy.allowedHttpsHost("https://jable.tv:8443/videos/1"))
        XCTAssertNil(AgeConfirmationPolicy.allowedHttpsHost("https://u:p@jable.tv/videos/1"))
        XCTAssertEqual(AgeConfirmationPolicy.allowedHttpsHost("https://www.jable.tv/videos/1"), "www.jable.tv")

        XCTAssertFalse(
            AgeConfirmationPolicy.canRunDeclarativeConfirmation(
                adultConfirmed: false,
                targetUrl: "https://jable.tv/videos/1",
                currentUrl: "https://jable.tv/videos/1",
                declaredDomains: domains,
                submissionsSoFar: 0,
                alreadySubmittedThisGeneration: false
            )
        )
        XCTAssertFalse(
            AgeConfirmationPolicy.canRunDeclarativeConfirmation(
                adultConfirmed: true,
                targetUrl: "https://jable.tv/videos/1",
                currentUrl: "https://evil.example/videos/1",
                declaredDomains: domains,
                submissionsSoFar: 0,
                alreadySubmittedThisGeneration: false
            )
        )
        XCTAssertFalse(
            AgeConfirmationPolicy.canRunDeclarativeConfirmation(
                adultConfirmed: true,
                targetUrl: "https://jable.tv/videos/1",
                currentUrl: "https://jable.tv/videos/1",
                declaredDomains: domains,
                submissionsSoFar: AgeConfirmationPolicy.maxSubmissions,
                alreadySubmittedThisGeneration: false
            )
        )
        XCTAssertTrue(
            AgeConfirmationPolicy.requiredCookiesPresent(
                cookieHeader: "a=1; age_ok=yes",
                requiredCookieNames: ["age_ok"]
            )
        )
        XCTAssertFalse(
            AgeConfirmationPolicy.requiredCookiesPresent(
                cookieHeader: "age_ok=",
                requiredCookieNames: ["age_ok"]
            )
        )
    }
}
