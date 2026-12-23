import SwiftUI
import WebKit

/// Inline sandboxed WKWebView stage for `webVideo` plugin sources rendered inside the native
/// VideoDetailPlaybackScreen so Portrait, Fullscreen, and iPad split-view stay intact.
struct PluginWebVideoView: UIViewRepresentable {
    let url: URL
    let headers: [String: String]

    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.allowsInlineMediaPlayback = true
        config.mediaTypesRequiringUserActionForPlayback = []
        config.websiteDataStore = .default()
        let webView = WKWebView(frame: .zero, configuration: config)
        webView.backgroundColor = .black
        webView.isOpaque = false
        webView.scrollView.backgroundColor = .black
        webView.scrollView.contentInsetAdjustmentBehavior = .never
        var request = URLRequest(url: url)
        for (k, v) in headers {
            request.setValue(v, forHTTPHeaderField: k)
        }
        webView.load(request)
        return webView
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {
        if uiView.url?.absoluteString != url.absoluteString {
            var request = URLRequest(url: url)
            for (k, v) in headers {
                request.setValue(v, forHTTPHeaderField: k)
            }
            uiView.load(request)
        }
    }

    static func dismantleUIView(_ uiView: WKWebView, coordinator: ()) {
        uiView.stopLoading()
    }
}
