import SwiftUI
import WebKit

/// User-visible WKWebView sheet for manual login, Cloudflare verification, or 18+ site confirmation.
/// Locked strictly to the plugin's declared domains; syncs ONLY matching cookies into AuroraCore.
public struct SiteSessionWebSheet: View {
    public let sourceKey: String
    public let sourceName: String
    public let initialUrl: String
    public let declaredDomains: [String]
    public let confirmationRuleJson: String?
    public let onSessionSynced: (Int) -> Void

    @Environment(\.dismiss) private var dismiss
    @StateObject private var controller: SiteSessionWebController
    @State private var statusText: String = "plugins.session_hint".localized
    @State private var isLoading: Bool = true
    @State private var currentUrlString: String

    public init(
        sourceKey: String,
        sourceName: String,
        initialUrl: String,
        declaredDomains: [String],
        confirmationRuleJson: String? = nil,
        onSessionSynced: @escaping (Int) -> Void
    ) {
        self.sourceKey = sourceKey
        self.sourceName = sourceName
        self.initialUrl = initialUrl
        self.declaredDomains = declaredDomains
        self.confirmationRuleJson = confirmationRuleJson
        self.onSessionSynced = onSessionSynced
        self._currentUrlString = State(initialValue: initialUrl)
        self._controller = StateObject(
            wrappedValue: SiteSessionWebController(
                initialUrl: initialUrl,
                declaredDomains: declaredDomains,
                confirmationRuleJson: confirmationRuleJson
            )
        )
    }

    public var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                if isLoading {
                    ProgressView()
                        .progressViewStyle(.linear)
                        .tint(AuroraColor.brandSolid)
                }

                VStack(alignment: .leading, spacing: 2) {
                    Text(currentUrlString)
                        .font(.caption2)
                        .foregroundStyle(AuroraColor.textTertiary)
                        .lineLimit(1)
                    Text(statusText)
                        .font(.caption)
                        .foregroundStyle(AuroraColor.textSecondary)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, AuroraMetrics.contentInset)
                .padding(.vertical, 8)
                .background(AuroraColor.surface)

                SiteSessionWebViewRepresentable(
                    controller: controller,
                    onStateChange: { url, loading, status in
                        if let url { currentUrlString = url }
                        isLoading = loading
                        if let status { statusText = status }
                    }
                )
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            .navigationTitle(sourceName)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("common.close".localized) { dismiss() }
                        .frame(minHeight: AuroraMetrics.minTouchTarget)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("plugins.sync_session".localized) {
                        Task {
                            let extracted = await AppleSiteSessionBridge.extractCookieHeader(
                                from: controller.dataStore,
                                declaredDomains: declaredDomains
                            )
                            let result = AuroraCoreManager.shared.importSiteCookies(
                                key: sourceKey,
                                siteUrl: currentUrlString,
                                cookieHeader: extracted.header
                            )
                            switch result {
                            case .success:
                                onSessionSynced(extracted.count)
                                dismiss()
                            case .failure(let err):
                                statusText = err.localizedDescription
                            }
                        }
                    }
                    .font(.body.bold())
                    .foregroundStyle(AuroraColor.brandLabel)
                    .frame(minHeight: AuroraMetrics.minTouchTarget)
                }
            }
        }
    }
}

@MainActor
private final class SiteSessionWebController: ObservableObject {
    let initialUrl: String
    let declaredDomains: [String]
    let confirmationRuleJson: String?
    let dataStore: WKWebsiteDataStore
    var webView: WKWebView?
    var documentGeneration: Int = 0

    init(initialUrl: String, declaredDomains: [String], confirmationRuleJson: String?) {
        self.initialUrl = initialUrl
        self.declaredDomains = declaredDomains
        self.confirmationRuleJson = confirmationRuleJson
        self.dataStore = AppleSiteSessionBridge.makeIsolatedDataStore()
    }
}

private struct SiteSessionWebViewRepresentable: UIViewRepresentable {
    let controller: SiteSessionWebController
    let onStateChange: @MainActor (String?, Bool, String?) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(controller: controller, onStateChange: onStateChange)
    }

    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.websiteDataStore = controller.dataStore
        config.defaultWebpagePreferences.allowsContentJavaScript = true
        let wv = WKWebView(frame: .zero, configuration: config)
        wv.navigationDelegate = context.coordinator
        controller.webView = wv
        if let url = URL(string: controller.initialUrl) {
            wv.load(URLRequest(url: url))
        }
        return wv
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}

    final class Coordinator: NSObject, WKNavigationDelegate {
        let controller: SiteSessionWebController
        let onStateChange: @MainActor (String?, Bool, String?) -> Void

        init(controller: SiteSessionWebController, onStateChange: @escaping @MainActor (String?, Bool, String?) -> Void) {
            self.controller = controller
            self.onStateChange = onStateChange
        }

        func webView(
            _ webView: WKWebView,
            decidePolicyFor navigationAction: WKNavigationAction,
            decisionHandler: @escaping @MainActor @Sendable (WKNavigationActionPolicy) -> Void
        ) {
            if let url = navigationAction.request.url, navigationAction.targetFrame?.isMainFrame == true {
                guard let host = AgeConfirmationPolicy.allowedHttpsHost(url.absoluteString),
                      AgeConfirmationPolicy.hostMatchesDomains(host, declaredDomains: controller.declaredDomains) else {
                    decisionHandler(.cancel)
                    return
                }
            }
            decisionHandler(.allow)
        }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            let urlStr = webView.url?.absoluteString
            let ctrl = controller
            Task { @MainActor in
                ctrl.documentGeneration += 1
                onStateChange(urlStr, false, nil)
                if let rule = ctrl.confirmationRuleJson,
                   !rule.isEmpty,
                   AuroraCoreManager.shared.adultConfirmed {
                    AppleSiteSessionBridge.runDeclarativeAgeConfirmation(
                        webView: webView,
                        targetUrl: ctrl.initialUrl,
                        declaredDomains: ctrl.declaredDomains,
                        ruleJson: rule,
                        documentGeneration: { ctrl.documentGeneration }
                    ) { ok in
                        if ok {
                            self.onStateChange(urlStr, false, "plugins.age_ready".localized)
                        }
                    }
                }
            }
        }

        func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
            let urlStr = webView.url?.absoluteString
            Task { @MainActor in
                onStateChange(urlStr, true, nil)
            }
        }
    }
}
