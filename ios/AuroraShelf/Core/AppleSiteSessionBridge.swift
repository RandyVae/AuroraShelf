import Foundation
import WebKit

/// Pure-Swift policy guards for compliant declarative 18+ age-gate confirmation.
/// Never handles or bypasses CAPTCHA / Cloudflare Turnstile challenges.
public enum AgeConfirmationPolicy {
    public static let maxSubmissions = 4
    public static let stabilityRequiredMs: Double = 500

    public static func allowedHttpsHost(_ rawUrl: String) -> String? {
        guard let components = URLComponents(string: rawUrl),
              components.scheme?.lowercased() == "https",
              components.user == nil,
              components.password == nil,
              components.port == nil || components.port == 443,
              let host = components.host?.lowercased(),
              host.contains(".") else {
            return nil
        }
        return host
    }

    public static func hostMatchesDomains(_ host: String, declaredDomains: [String]) -> Bool {
        let h = host.lowercased()
        return declaredDomains.contains { raw in
            let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
                .trimmingCharacters(in: CharacterSet(charactersIn: "."))
                .lowercased()
            return !clean.isEmpty && (h == clean || h.hasSuffix(".\(clean)"))
        }
    }

    public static func canRunDeclarativeConfirmation(
        adultConfirmed: Bool,
        targetUrl: String,
        currentUrl: String,
        declaredDomains: [String],
        submissionsSoFar: Int,
        alreadySubmittedThisGeneration: Bool
    ) -> Bool {
        guard adultConfirmed,
              submissionsSoFar < maxSubmissions,
              !alreadySubmittedThisGeneration,
              let targetHost = allowedHttpsHost(targetUrl),
              let currentHost = allowedHttpsHost(currentUrl),
              targetHost == currentHost else {
            return false
        }
        return hostMatchesDomains(currentHost, declaredDomains: declaredDomains)
    }

    public static func requiredCookiesPresent(cookieHeader: String, requiredCookieNames: [String]) -> Bool {
        if requiredCookieNames.isEmpty { return true }
        var present = Set<String>()
        for part in cookieHeader.split(separator: ";") {
            let trimmed = part.trimmingCharacters(in: .whitespaces)
            guard let eq = trimmed.firstIndex(of: "=") else { continue }
            let name = String(trimmed[..<eq]).trimmingCharacters(in: .whitespaces)
            let value = String(trimmed[trimmed.index(after: eq)...]).trimmingCharacters(in: .whitespaces)
            if !name.isEmpty && !value.isEmpty {
                present.insert(name)
            }
        }
        return requiredCookieNames.allSatisfy { !$0.isEmpty && present.contains($0) }
    }
}

@MainActor
public enum AppleSiteSessionBridge {
    /// Creates an isolated non-persistent website data store so site cookies never leak across plugins.
    public static func makeIsolatedDataStore() -> WKWebsiteDataStore {
        .nonPersistent()
    }

    public static func extractCookieHeader(
        from dataStore: WKWebsiteDataStore,
        declaredDomains: [String]
    ) async -> (header: String, count: Int) {
        let cookies = await dataStore.httpCookieStore.allCookies()
        let matching = cookies.filter { cookie in
            let normalized = cookie.domain.trimmingCharacters(in: CharacterSet(charactersIn: ".")).lowercased()
            return AgeConfirmationPolicy.hostMatchesDomains(normalized, declaredDomains: declaredDomains)
        }
        let header = matching.map { "\($0.name)=\($0.value)" }.joined(separator: "; ")
        return (header, matching.count)
    }

    /// Runs declarative same-origin 18+ age-gate confirmation ONLY when `adultConfirmed == true`.
    public static func runDeclarativeAgeConfirmation(
        webView: WKWebView,
        targetUrl: String,
        declaredDomains: [String],
        ruleJson: String,
        documentGeneration: @escaping @MainActor () -> Int,
        onDone: @escaping @MainActor (Bool) -> Void
    ) {
        guard AuroraCoreManager.shared.adultConfirmed,
              let scriptFn = AuroraCoreManager.shared.ageConfirmationCheckScript(),
              let ruleData = ruleJson.data(using: .utf8),
              let ruleObj = try? JSONSerialization.jsonObject(with: ruleData) as? [String: Any] else {
            onDone(false)
            return
        }
        let requiredNames = (ruleObj["requiredCookies"] as? [String]) ?? []
        let deadline = Date().addingTimeInterval(15)
        var submittedGeneration: Int?
        var submissions = 0
        var stableMarker: String?
        var stableSince: Date?
        var finished = false

        func finish(_ ok: Bool) {
            guard !finished else { return }
            finished = true
            onDone(ok)
        }

        func step() {
            guard !finished, Date() < deadline else {
                finish(false)
                return
            }
            let gen = documentGeneration()
            let curUrl = webView.url?.absoluteString ?? ""
            guard AgeConfirmationPolicy.canRunDeclarativeConfirmation(
                adultConfirmed: AuroraCoreManager.shared.adultConfirmed,
                targetUrl: targetUrl,
                currentUrl: curUrl,
                declaredDomains: declaredDomains,
                submissionsSoFar: submissions,
                alreadySubmittedThisGeneration: submittedGeneration == gen
            ) else {
                // Still poll readiness if we already submitted in this generation.
                if let currentHost = AgeConfirmationPolicy.allowedHttpsHost(curUrl),
                   AgeConfirmationPolicy.hostMatchesDomains(currentHost, declaredDomains: declaredDomains) {
                    evaluate(gen: gen, curUrl: curUrl, alreadySubmitted: true)
                } else {
                    finish(false)
                }
                return
            }
            evaluate(gen: gen, curUrl: curUrl, alreadySubmitted: false)
        }

        func evaluate(gen: Int, curUrl: String, alreadySubmitted: Bool) {
            let escapedTarget = (try? JSONSerialization.data(withJSONObject: [targetUrl]))
                .flatMap { String(data: $0, encoding: .utf8) }
                .map { String($0.dropFirst().dropLast()) } ?? "\"\""
            let js = "(\(scriptFn))(\(ruleJson), \(escapedTarget), \(alreadySubmitted ? "true" : "false"))"
            webView.evaluateJavaScript(js) { raw, _ in
                Task { @MainActor in
                    guard !finished else { return }
                    let state = (raw as? String) ?? ""
                    if state == "SUBMITTED" {
                        submittedGeneration = gen
                        submissions += 1
                    }
                    let store = webView.configuration.websiteDataStore
                    let cookieInfo = await extractCookieHeader(from: store, declaredDomains: declaredDomains)
                    if state.hasPrefix("READY:") && AgeConfirmationPolicy.requiredCookiesPresent(
                        cookieHeader: cookieInfo.header,
                        requiredCookieNames: requiredNames
                    ) {
                        let marker = "\(gen):\(curUrl):\(state)"
                        let now = Date()
                        if stableMarker != marker {
                            stableMarker = marker
                            stableSince = now
                        }
                        if let start = stableSince, now.timeIntervalSince(start) * 1000 >= AgeConfirmationPolicy.stabilityRequiredMs {
                            finish(true)
                            return
                        }
                    } else {
                        stableMarker = nil
                    }
                    let delayMs: UInt64 = state == "SUBMITTED" ? 350_000_000 : 250_000_000
                    try? await Task.sleep(nanoseconds: delayMs)
                    step()
                }
            }
        }

        step()
    }
}
