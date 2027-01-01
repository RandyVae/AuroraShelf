import CryptoKit
import Darwin
import Foundation
import Network
#if canImport(UIKit)
import UIKit
#endif

/// Authenticated loopback HTTP relay for HLS manifests, segments, and progressive MP4/media
/// streams backed by `URLSession.permissive` plus an in-RAM LRU prebuffer cache for instant playback.
public final class HLSLoopbackRelayServer: @unchecked Sendable {
    public static let shared = HLSLoopbackRelayServer()

    private struct RelayContext: Sendable {
        let referer: String?
        let headers: [String: String]
    }

    private final class ConnectionLifecycleBox: @unchecked Sendable {
        private let lock = NSLock()
        private var headerCompleted = false
        private var upstreamTask: Task<Void, Never>?

        func markHeaderCompleted() -> Bool {
            lock.lock()
            defer { lock.unlock() }
            if headerCompleted { return false }
            headerCompleted = true
            return true
        }

        var isHeaderCompleted: Bool {
            lock.lock()
            defer { lock.unlock() }
            return headerCompleted
        }

        func setUpstreamTask(_ task: Task<Void, Never>) {
            lock.lock()
            upstreamTask = task
            lock.unlock()
        }

        func cancelUpstreamTask() {
            lock.lock()
            let task = upstreamTask
            upstreamTask = nil
            lock.unlock()
            task?.cancel()
        }
    }

    public struct ByteRangeSpec: Equatable, Sendable {
        public let lowerBound: Int64
        public let upperBound: Int64
        public var length: Int64 { upperBound - lowerBound + 1 }
    }

    private enum PrebufferEntry: Sendable {
        case manifest(data: Data, finalURL: URL, contentType: String)
        case segment(data: Data, finalURL: URL, contentType: String)
        case mediaPrefix(headData: Data, totalLength: Int64?, supportsRanges: Bool, finalURL: URL, contentType: String)

        var byteCost: Int {
            switch self {
            case .manifest(let data, _, _),
                 .segment(let data, _, _),
                 .mediaPrefix(let data, _, _, _, _):
                return data.count
            }
        }
    }

    private final class MediaPrebufferCache: @unchecked Sendable {
        private struct Record: Sendable {
            let entry: PrebufferEntry
            let savedAt: TimeInterval
        }

        private let lock = NSLock()
        private let maxBytes = 32 * 1024 * 1024
        private let ttl: TimeInterval = 180
        private var records: [String: Record] = [:]
        private var order: [String] = []
        private var totalBytes = 0
        private var memoryObserver: NSObjectProtocol?

        init() {
            #if canImport(UIKit)
            memoryObserver = NotificationCenter.default.addObserver(
                forName: UIApplication.didReceiveMemoryWarningNotification,
                object: nil,
                queue: nil
            ) { [weak self] _ in
                self?.clear()
            }
            #endif
        }

        deinit {
            if let memoryObserver {
                NotificationCenter.default.removeObserver(memoryObserver)
            }
        }

        private func key(_ prefix: String, url: URL) -> String {
            "\(prefix):\(url.absoluteString)"
        }

        func clear() {
            lock.lock()
            records.removeAll()
            order.removeAll()
            totalBytes = 0
            lock.unlock()
        }

        func insertManifest(url: URL, data: Data, finalURL: URL, contentType: String) {
            store(key("m", url: url), entry: .manifest(data: data, finalURL: finalURL, contentType: contentType))
        }

        func insertSegment(url: URL, data: Data, finalURL: URL, contentType: String) {
            guard data.count <= 3 * 1024 * 1024 else { return }
            store(key("s", url: url), entry: .segment(data: data, finalURL: finalURL, contentType: contentType))
        }

        func insertMediaPrefix(url: URL, headData: Data, totalLength: Int64?, supportsRanges: Bool, finalURL: URL, contentType: String) {
            guard headData.count <= 2 * 1024 * 1024 else { return }
            store(
                key("p", url: url),
                entry: .mediaPrefix(
                    headData: headData,
                    totalLength: totalLength,
                    supportsRanges: supportsRanges,
                    finalURL: finalURL,
                    contentType: contentType
                )
            )
        }

        func manifest(for url: URL) -> (data: Data, finalURL: URL, contentType: String)? {
            guard case .manifest(let data, let finalURL, let ct)? = lookup(key("m", url: url)) else {
                return nil
            }
            return (data, finalURL, ct)
        }

        func segment(for url: URL) -> (data: Data, finalURL: URL, contentType: String)? {
            guard case .segment(let data, let finalURL, let ct)? = lookup(key("s", url: url)) else {
                return nil
            }
            return (data, finalURL, ct)
        }

        func mediaPrefix(for url: URL) -> (headData: Data, totalLength: Int64?, supportsRanges: Bool, finalURL: URL, contentType: String)? {
            guard case .mediaPrefix(let headData, let totalLength, let supportsRanges, let finalURL, let ct)? = lookup(key("p", url: url)) else {
                return nil
            }
            return (headData, totalLength, supportsRanges, finalURL, ct)
        }

        func hasEntry(for url: URL) -> Bool {
            manifest(for: url) != nil || segment(for: url) != nil || mediaPrefix(for: url) != nil
        }

        func clearEntries(for url: URL) {
            let keys = [key("m", url: url), key("s", url: url), key("p", url: url)]
            lock.lock()
            for k in keys {
                if records[k] != nil {
                    removeLocked(k)
                }
            }
            lock.unlock()
        }

        private func lookup(_ cacheKey: String) -> PrebufferEntry? {
            let now = Date().timeIntervalSinceReferenceDate
            lock.lock()
            defer { lock.unlock() }
            guard let rec = records[cacheKey] else { return nil }
            if now - rec.savedAt > ttl {
                removeLocked(cacheKey)
                return nil
            }
            if let idx = order.firstIndex(of: cacheKey) {
                order.remove(at: idx)
                order.append(cacheKey)
            }
            return rec.entry
        }

        private func store(_ cacheKey: String, entry: PrebufferEntry) {
            let cost = entry.byteCost
            guard cost > 0, cost <= maxBytes / 2 else { return }
            let now = Date().timeIntervalSinceReferenceDate
            lock.lock()
            if records[cacheKey] != nil {
                removeLocked(cacheKey)
            }
            while totalBytes + cost > maxBytes, let oldest = order.first {
                removeLocked(oldest)
            }
            records[cacheKey] = Record(entry: entry, savedAt: now)
            order.append(cacheKey)
            totalBytes += cost
            lock.unlock()
        }

        private func removeLocked(_ cacheKey: String) {
            if let removed = records.removeValue(forKey: cacheKey) {
                totalBytes = max(0, totalBytes - removed.entry.byteCost)
            }
            if let idx = order.firstIndex(of: cacheKey) {
                order.remove(at: idx)
            }
        }
    }

    private final class RelayStreamingCoordinator: NSObject, URLSessionDataDelegate, @unchecked Sendable {
        struct StreamFailure: Error {
            let statusCode: Int?
            let retryable: Bool
            let retryAfter: Double?
            let underlying: Error?
        }

        private final class BoundedPrefixOperation: @unchecked Sendable {
            private let lock = NSLock()
            private let byteLimit: Int
            private var response: HTTPURLResponse?
            private var buffer = Data()
            private var cancelledAtLimit = false
            private var continuation: CheckedContinuation<(Data, HTTPURLResponse), Error>?
            var task: URLSessionDataTask?

            init(byteLimit: Int, continuation: CheckedContinuation<(Data, HTTPURLResponse), Error>) {
                self.byteLimit = byteLimit
                self.continuation = continuation
            }

            func handleResponse(_ http: HTTPURLResponse, task: URLSessionDataTask) -> URLSession.ResponseDisposition {
                if let finalURL = http.url, HLSLoopbackRelayServer.isBlockedTargetHost(finalURL) {
                    finish(with: .failure(RelayHTTPError(statusCode: 403)))
                    return .cancel
                }
                if !(200...299).contains(http.statusCode) {
                    let retryable = http.statusCode == 408 || http.statusCode == 428 || http.statusCode == 429 || (500...599).contains(http.statusCode)
                    let retryAfter = http.value(forHTTPHeaderField: "Retry-After").flatMap(Double.init)
                    finish(with: .failure(StreamFailure(statusCode: http.statusCode, retryable: retryable, retryAfter: retryAfter, underlying: nil)))
                    return .cancel
                }
                lock.lock()
                self.response = http
                lock.unlock()
                return .allow
            }

            func handleData(_ chunk: Data, task: URLSessionDataTask) {
                var reachedLimit = false
                lock.lock()
                let remaining = byteLimit - buffer.count
                if remaining > 0 {
                    buffer.append(chunk.prefix(remaining))
                }
                if buffer.count >= byteLimit {
                    cancelledAtLimit = true
                    reachedLimit = true
                }
                lock.unlock()
                if reachedLimit {
                    task.cancel()
                }
            }

            func handleCompletion(_ error: Error?) {
                lock.lock()
                let resp = response
                let data = buffer
                let capped = cancelledAtLimit
                lock.unlock()

                if let resp, capped || error == nil {
                    finish(with: .success((data, resp)))
                    return
                }
                if let nsErr = error as NSError?, nsErr.domain == NSURLErrorDomain, nsErr.code == NSURLErrorCancelled, capped, let resp {
                    finish(with: .success((data, resp)))
                    return
                }
                finish(with: .failure(error ?? URLError(.cannotLoadFromNetwork)))
            }

            private func finish(with result: Result<(Data, HTTPURLResponse), Error>) {
                lock.lock()
                let cont = continuation
                continuation = nil
                lock.unlock()
                cont?.resume(with: result)
            }
        }

        private final class SocketStreamOperation: @unchecked Sendable {
            private let lock = NSLock()
            private let connection: NWConnection
            private let headOnly: Bool
            private let fallbackURL: URL
            private let cleanupQueue: DispatchQueue
            private var httpResponse: HTTPURLResponse?
            private var sentHeader = false
            private var useChunked = false
            private var continuation: CheckedContinuation<Void, Error>?
            var task: URLSessionDataTask?

            init(
                connection: NWConnection,
                headOnly: Bool,
                fallbackURL: URL,
                cleanupQueue: DispatchQueue,
                continuation: CheckedContinuation<Void, Error>
            ) {
                self.connection = connection
                self.headOnly = headOnly
                self.fallbackURL = fallbackURL
                self.cleanupQueue = cleanupQueue
                self.continuation = continuation
            }

            func handleResponse(_ http: HTTPURLResponse) -> URLSession.ResponseDisposition {
                if let finalURL = http.url, HLSLoopbackRelayServer.isBlockedTargetHost(finalURL) {
                    finish(with: .failure(StreamFailure(statusCode: 403, retryable: false, retryAfter: nil, underlying: nil)))
                    return .cancel
                }
                if !(200...299).contains(http.statusCode) {
                    let retryable = http.statusCode == 408 || http.statusCode == 428 || http.statusCode == 429 || (500...599).contains(http.statusCode)
                    let retryAfter = http.value(forHTTPHeaderField: "Retry-After").flatMap(Double.init)
                    finish(with: .failure(StreamFailure(statusCode: http.statusCode, retryable: retryable, retryAfter: retryAfter, underlying: nil)))
                    return .cancel
                }

                let finalURL = http.url ?? fallbackURL
                let contentType = HLSLoopbackRelayServer.normalizedSegmentContentType(
                    upstream: http.value(forHTTPHeaderField: "Content-Type"),
                    url: finalURL
                )
                let headerLength = http.value(forHTTPHeaderField: "Content-Length").flatMap(Int64.init)
                let expected = (headerLength != nil && headerLength! >= 0) ? headerLength! : http.expectedContentLength
                let chunked = !headOnly && expected < 0

                let reason = HLSLoopbackRelayServer.statusReasonPhrase(for: http.statusCode)
                var header = "HTTP/1.1 \(http.statusCode) \(reason)\r\n"
                header += "Content-Type: \(contentType)\r\n"
                if headOnly {
                    header += "Content-Length: \(max(0, expected))\r\n"
                } else if expected >= 0 {
                    header += "Content-Length: \(expected)\r\n"
                } else {
                    header += "Transfer-Encoding: chunked\r\n"
                }
                header += "Connection: close\r\n"
                header += "Accept-Ranges: bytes\r\n"
                if let cr = http.value(forHTTPHeaderField: "Content-Range"), !cr.isEmpty {
                    header += "Content-Range: \(cr)\r\n"
                }
                header += "\r\n"

                lock.lock()
                self.httpResponse = http
                self.sentHeader = true
                self.useChunked = chunked
                lock.unlock()

                let headerData = Data(header.utf8)
                if headOnly {
                    let conn = connection
                    let q = cleanupQueue
                    conn.send(content: headerData, isComplete: true, completion: .contentProcessed { _ in
                        q.asyncAfter(deadline: .now() + 0.35) {
                            conn.cancel()
                        }
                    })
                    task?.cancel()
                    finish(with: .success(()))
                    return .cancel
                }
                connection.send(content: headerData, isComplete: false, completion: .idempotent)
                return .allow
            }

            func handleData(_ data: Data) {
                guard !data.isEmpty else { return }
                lock.lock()
                let isSentHeader = sentHeader
                let isChunked = useChunked
                lock.unlock()
                guard isSentHeader else { return }

                if isChunked {
                    let prefix = Data((String(data.count, radix: 16) + "\r\n").utf8)
                    var framed = Data()
                    framed.reserveCapacity(prefix.count + data.count + 2)
                    framed.append(prefix)
                    framed.append(data)
                    framed.append(contentsOf: [0x0D, 0x0A])
                    connection.send(content: framed, isComplete: false, completion: .idempotent)
                } else {
                    connection.send(content: data, isComplete: false, completion: .idempotent)
                }
            }

            func handleCompletion(_ error: Error?) {
                lock.lock()
                let isSentHeader = sentHeader
                let isChunked = useChunked
                let wasHeadOnly = headOnly
                lock.unlock()

                if isSentHeader {
                    if !wasHeadOnly {
                        if error != nil {
                            connection.cancel()
                        } else {
                            let tail = isChunked ? Data("0\r\n\r\n".utf8) : Data()
                            let conn = connection
                            let q = cleanupQueue
                            conn.send(content: tail, isComplete: true, completion: .contentProcessed { _ in
                                q.asyncAfter(deadline: .now() + 0.35) {
                                    conn.cancel()
                                }
                            })
                        }
                    }
                    finish(with: .success(()))
                    return
                }
                finish(with: .failure(StreamFailure(statusCode: nil, retryable: true, retryAfter: nil, underlying: error)))
            }

            private func finish(with result: Result<Void, Error>) {
                lock.lock()
                let cont = continuation
                continuation = nil
                lock.unlock()
                cont?.resume(with: result)
            }
        }

        private let lock = NSLock()
        private let delegateQueue: OperationQueue
        private var session: URLSession!
        private var prefixOps: [Int: BoundedPrefixOperation] = [:]
        private var streamOps: [Int: SocketStreamOperation] = [:]

        override init() {
            let queue = OperationQueue()
            queue.name = "com.aurorashelf.relay-stream-delegate"
            queue.maxConcurrentOperationCount = 1
            self.delegateQueue = queue
            super.init()

            let config = URLSessionConfiguration.default
            config.timeoutIntervalForRequest = 15
            config.timeoutIntervalForResource = 120
            config.httpMaximumConnectionsPerHost = 12
            config.httpAdditionalHeaders = [
                "User-Agent": PlaybackSourceResult.defaultUserAgent,
                "Accept": "*/*"
            ]
            self.session = URLSession(configuration: config, delegate: self, delegateQueue: queue)
        }

        func fetchBounded(request: URLRequest, byteLimit: Int) async throws -> (Data, HTTPURLResponse) {
            let holder = NSLockBox<URLSessionDataTask?>(nil)
            return try await withTaskCancellationHandler {
                try await withCheckedThrowingContinuation { cont in
                    let op = BoundedPrefixOperation(byteLimit: byteLimit, continuation: cont)
                    let task = session.dataTask(with: request)
                    op.task = task
                    holder.set(task)
                    lock.lock()
                    prefixOps[task.taskIdentifier] = op
                    lock.unlock()
                    task.resume()
                }
            } onCancel: {
                holder.get()?.cancel()
            }
        }

        func streamResponse(
            request: URLRequest,
            headOnly: Bool,
            to connection: NWConnection,
            cleanupQueue: DispatchQueue
        ) async throws {
            let holder = NSLockBox<URLSessionDataTask?>(nil)
            let fallbackURL = request.url ?? URL(string: "https://localhost/")!
            try await withTaskCancellationHandler {
                try await withCheckedThrowingContinuation { cont in
                    let op = SocketStreamOperation(
                        connection: connection,
                        headOnly: headOnly,
                        fallbackURL: fallbackURL,
                        cleanupQueue: cleanupQueue,
                        continuation: cont
                    )
                    let task = session.dataTask(with: request)
                    op.task = task
                    holder.set(task)
                    lock.lock()
                    streamOps[task.taskIdentifier] = op
                    lock.unlock()
                    task.resume()
                }
            } onCancel: {
                holder.get()?.cancel()
            }
        }

        func urlSession(
            _ session: URLSession,
            didReceive challenge: URLAuthenticationChallenge,
            completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
        ) {
            PermissiveURLSessionDelegate.handleChallenge(challenge, completionHandler: completionHandler)
        }

        func urlSession(
            _ session: URLSession,
            task: URLSessionTask,
            didReceive challenge: URLAuthenticationChallenge,
            completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
        ) {
            PermissiveURLSessionDelegate.handleChallenge(challenge, completionHandler: completionHandler)
        }

        func urlSession(
            _ session: URLSession,
            task: URLSessionTask,
            willPerformHTTPRedirection response: HTTPURLResponse,
            newRequest request: URLRequest,
            completionHandler: @escaping (URLRequest?) -> Void
        ) {
            if let redirectURL = request.url, HLSLoopbackRelayServer.isBlockedTargetHost(redirectURL) {
                completionHandler(nil)
                return
            }
            var sanitized = request
            if let targetURL = request.url, let ref = sanitized.value(forHTTPHeaderField: "Referer") {
                if let cleanRef = HLSLoopbackRelayServer.sanitizeRefererHeader(ref, for: targetURL) {
                    sanitized.setValue(cleanRef, forHTTPHeaderField: "Referer")
                } else {
                    sanitized.setValue(nil, forHTTPHeaderField: "Referer")
                    sanitized.setValue(nil, forHTTPHeaderField: "Origin")
                }
            }
            completionHandler(sanitized)
        }

        func urlSession(
            _ session: URLSession,
            dataTask: URLSessionDataTask,
            didReceive response: URLResponse,
            completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
        ) {
            guard let http = response as? HTTPURLResponse else {
                completionHandler(.cancel)
                return
            }
            lock.lock()
            let pOp = prefixOps[dataTask.taskIdentifier]
            let sOp = streamOps[dataTask.taskIdentifier]
            lock.unlock()

            if let pOp {
                completionHandler(pOp.handleResponse(http, task: dataTask))
            } else if let sOp {
                completionHandler(sOp.handleResponse(http))
            } else {
                completionHandler(.cancel)
            }
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
            lock.lock()
            let pOp = prefixOps[dataTask.taskIdentifier]
            let sOp = streamOps[dataTask.taskIdentifier]
            lock.unlock()
            pOp?.handleData(data, task: dataTask)
            sOp?.handleData(data)
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
            lock.lock()
            let pOp = prefixOps.removeValue(forKey: task.taskIdentifier)
            let sOp = streamOps.removeValue(forKey: task.taskIdentifier)
            lock.unlock()
            pOp?.handleCompletion(error)
            sOp?.handleCompletion(error)
        }
    }

    private final class NSLockBox<T>: @unchecked Sendable {
        private let lock = NSLock()
        private var value: T

        init(_ value: T) {
            self.value = value
        }

        func get() -> T {
            lock.lock()
            defer { lock.unlock() }
            return value
        }

        func set(_ newValue: T) {
            lock.lock()
            value = newValue
            lock.unlock()
        }
    }

    private static let signingKey = SymmetricKey(size: .bits256)
    private static let maxContextCapacity = 256
    public static let didRebindPortNotification = Notification.Name("HLSLoopbackRelayServerDidRebindPort")

    private let queue = DispatchQueue(label: "com.aurorashelf.hls-relay-server", attributes: .concurrent)
    private let listenerQueue = DispatchQueue(label: "com.aurorashelf.hls-relay-listener")
    private let stateLock = NSLock()
    private let session: URLSession
    private let streamingCoordinator = RelayStreamingCoordinator()
    private let prebufferCache = MediaPrebufferCache()

    private var listener: NWListener?
    private var port: UInt16?
    private var lastBoundPort: UInt16?
    private var isListenerReady: Bool = false
    private var restartScheduled: Bool = false
    private var waiters: [CheckedContinuation<UInt16?, Never>] = []
    private var contexts: [String: RelayContext] = [:]
    private var contextOrder: [String] = []
    private var inFlightPrebuffers: [String: Task<Void, Never>] = [:]
    private var networkMonitor: NWPathMonitor?
    private var lastNetworkSatisfied: Bool = true
    private var lifecycleObservers: [NSObjectProtocol] = []

    private init() {
        let config = URLSessionConfiguration.default
        config.timeoutIntervalForRequest = 15
        config.timeoutIntervalForResource = 45
        config.httpMaximumConnectionsPerHost = 12
        config.httpAdditionalHeaders = [
            "User-Agent": PlaybackSourceResult.defaultUserAgent,
            "Accept": "*/*"
        ]
        self.session = URLSession.permissive(configuration: config)
        installResilienceMonitors()
    }

    deinit {
        networkMonitor?.cancel()
        for token in lifecycleObservers {
            NotificationCenter.default.removeObserver(token)
        }
    }

    private func installResilienceMonitors() {
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            let satisfied = (path.status == .satisfied)
            let transitionedToSatisfied = self.stateLock.withLock { () -> Bool in
                let prev = self.lastNetworkSatisfied
                self.lastNetworkSatisfied = satisfied
                return satisfied && !prev
            }
            if satisfied {
                if transitionedToSatisfied {
                    self.session.flush {}
                }
                Task { _ = await self.ensureHealthyOnWake() }
            }
        }
        monitor.start(queue: listenerQueue)
        networkMonitor = monitor

        #if canImport(UIKit)
        let center = NotificationCenter.default
        for name in [UIApplication.willEnterForegroundNotification, UIApplication.didBecomeActiveNotification] {
            let tok = center.addObserver(forName: name, object: nil, queue: nil) { [weak self] _ in
                guard let self else { return }
                Task { _ = await self.ensureHealthyOnWake() }
            }
            lifecycleObservers.append(tok)
        }
        #endif
    }

    /// Removes stale cached manifests, segments, or MP4 head prefixes for `upstreamURL`.
    public func clearPrebuffer(for upstreamURL: URL) {
        prebufferCache.clearEntries(for: upstreamURL)
    }

    /// Refreshes LRU recency for an active PiP/paused session token so it is never evicted.
    public func touchContext(for relayURL: URL) {
        guard let comps = URLComponents(url: relayURL, resolvingAgainstBaseURL: false),
              let token = comps.queryItems?.first(where: { $0.name == "t" })?.value else {
            return
        }
        _ = context(for: token)
    }

    /// Returns whether a loopback relay URL still points at a live listener port and valid token.
    public func isRelayURLReachable(_ url: URL) -> Bool {
        guard let host = url.host?.lowercased(), host == "127.0.0.1" || host == "localhost" else {
            return true
        }
        guard let targetPort = url.port, targetPort > 0 else {
            return false
        }
        let comps = URLComponents(url: url, resolvingAgainstBaseURL: false)
        let token = comps?.queryItems?.first(where: { $0.name == "t" })?.value
        return stateLock.withLock {
            guard isListenerReady, let activePort = port, Int(activePort) == targetPort else {
                return false
            }
            if let token, !token.isEmpty {
                return contexts[token] != nil
            }
            return true
        }
    }

    /// Ensures the loopback listener is alive after sleep/lid-close or network transitions.
    @discardableResult
    public func ensureHealthyOnWake() async -> UInt16? {
        let needsRestart = stateLock.withLock { !isListenerReady || listener == nil || port == nil }
        if !needsRestart {
            return currentPort()
        }
        session.flush {}
        return await ensureRunningPort()
    }

    /// Pre-starts the loopback listener so first playback tap binds in <1ms.
    public func warmUp() async {
        _ = await ensureRunningPort()
    }

    /// Returns whether RAM prebuffer cache holds fresh bytes or manifest for `url`.
    public func hasPrebufferedData(for url: URL) -> Bool {
        prebufferCache.hasEntry(for: url)
    }

    /// Returns a localhost `http://127.0.0.1:<port>/(playlist|media)?...` URL proxying `streamURL`.
    public func relayURL(
        for streamURL: URL,
        referer: String?,
        headers: [String: String],
        isHLS: Bool? = nil
    ) async -> URL? {
        guard !Self.isBlockedTargetHost(streamURL) else { return nil }
        guard let activePort = await ensureRunningPort() else { return nil }
        let token = registerContext(referer: referer, headers: headers)
        let resolvedIsHLS = isHLS ?? Self.isLikelyHLSURL(streamURL)
        return Self.buildEndpointURL(
            originPrefix: "http://127.0.0.1:\(activePort)",
            endpoint: resolvedIsHLS ? "playlist" : "media",
            targetURL: streamURL,
            token: token
        )
    }

    /// Prebuffers HLS manifests + first 2 segments (<= 2.5 MB) or MP4 768 KB head bytes into RAM.
    public func prebuffer(result: PlaybackSourceResult) async {
        guard !Self.isBlockedTargetHost(result.url) else { return }
        if prebufferCache.hasEntry(for: result.url) { return }

        let key = result.url.absoluteString
        let joinedTask = acquireOrStartPrebufferTask(key: key, result: result)
        await joinedTask.value
    }

    private func acquireOrStartPrebufferTask(key: String, result: PlaybackSourceResult) -> Task<Void, Never> {
        stateLock.withLock {
            if let existing = inFlightPrebuffers[key] {
                return existing
            }
            let task = Task.detached(priority: .utility) { [weak self] in
                guard let self else { return }
                await self.performPrebuffer(result: result)
                self.finishPrebufferTask(key: key)
            }
            inFlightPrebuffers[key] = task
            return task
        }
    }

    private func finishPrebufferTask(key: String) {
        stateLock.withLock {
            _ = inFlightPrebuffers.removeValue(forKey: key)
        }
    }

    private func performPrebuffer(result: PlaybackSourceResult) async {
        Task { _ = await self.ensureRunningPort() }
        let ctx = RelayContext(referer: result.referer, headers: result.headers)

        if Self.isLikelyHLSURL(result.url) {
            do {
                let (masterData, masterResp) = try await fetchWithRetries(
                    url: result.url,
                    method: "GET",
                    rangeHeader: nil,
                    context: ctx,
                    maxAttempts: 2
                )
                guard let masterText = String(data: masterData, encoding: .utf8),
                      masterText.contains("#EXTM3U") else {
                    return
                }
                let masterFinalURL = masterResp.url ?? result.url
                let masterCT = masterResp.value(forHTTPHeaderField: "Content-Type") ?? "application/vnd.apple.mpegurl"
                prebufferCache.insertManifest(url: result.url, data: masterData, finalURL: masterFinalURL, contentType: masterCT)
                if masterFinalURL != result.url {
                    prebufferCache.insertManifest(url: masterFinalURL, data: masterData, finalURL: masterFinalURL, contentType: masterCT)
                }

                let mediaPlaylistText: String
                let mediaPlaylistBaseURL: URL
                if let variantURL = Self.parseFirstVariantPlaylistURL(from: masterText, baseURL: masterFinalURL),
                   !Self.isBlockedTargetHost(variantURL) {
                    let (variantData, variantResp) = try await fetchWithRetries(
                        url: variantURL,
                        method: "GET",
                        rangeHeader: nil,
                        context: ctx,
                        maxAttempts: 2
                    )
                    guard let variantText = String(data: variantData, encoding: .utf8),
                          variantText.contains("#EXT") else {
                        return
                    }
                    let variantFinal = variantResp.url ?? variantURL
                    let variantCT = variantResp.value(forHTTPHeaderField: "Content-Type") ?? "application/vnd.apple.mpegurl"
                    prebufferCache.insertManifest(url: variantURL, data: variantData, finalURL: variantFinal, contentType: variantCT)
                    mediaPlaylistText = variantText
                    mediaPlaylistBaseURL = variantFinal
                } else {
                    mediaPlaylistText = masterText
                    mediaPlaylistBaseURL = masterFinalURL
                }

                let resources = Self.parseInitialHLSResources(from: mediaPlaylistText, baseURL: mediaPlaylistBaseURL, maxSegments: 2)
                var remainingBudget = 2_621_440

                for auxURL in resources.initAndKeyURLs {
                    guard !Task.isCancelled, !Self.isBlockedTargetHost(auxURL), remainingBudget > 0 else { break }
                    if prebufferCache.segment(for: auxURL) != nil { continue }
                    if let (segData, segResp) = try? await fetchBoundedResource(url: auxURL, context: ctx, byteLimit: min(1_048_576, remainingBudget)),
                       !segData.isEmpty,
                       segData.count < 1_048_576 {
                        let segCT = Self.normalizedSegmentContentType(
                            upstream: segResp.value(forHTTPHeaderField: "Content-Type"),
                            url: segResp.url ?? auxURL
                        )
                        prebufferCache.insertSegment(url: auxURL, data: segData, finalURL: segResp.url ?? auxURL, contentType: segCT)
                        remainingBudget -= segData.count
                    }
                }

                for segURL in resources.segmentURLs {
                    guard !Task.isCancelled, !Self.isBlockedTargetHost(segURL), remainingBudget > 256_000 else { break }
                    if prebufferCache.segment(for: segURL) != nil { continue }
                    let cap = min(remainingBudget, 2_621_440)
                    guard let (segData, segResp) = try? await fetchBoundedResource(url: segURL, context: ctx, byteLimit: cap + 1) else {
                        continue
                    }
                    if segData.count > cap || segData.isEmpty {
                        continue
                    }
                    let segCT = Self.normalizedSegmentContentType(
                        upstream: segResp.value(forHTTPHeaderField: "Content-Type"),
                        url: segResp.url ?? segURL
                    )
                    prebufferCache.insertSegment(url: segURL, data: segData, finalURL: segResp.url ?? segURL, contentType: segCT)
                    remainingBudget -= segData.count
                }
            } catch {
                // Non-fatal speculative prebuffer
            }
            return
        }

        // Progressive MP4 / direct stream prefix prebuffer (bytes 0..768KB)
        do {
            var request = Self.buildUpstreamRequest(
                url: result.url,
                method: "GET",
                rangeHeader: "bytes=0-786431",
                context: ctx,
                timeout: 12
            )
            request.httpMethod = "GET"
            let (headData, httpResp) = try await streamingCoordinator.fetchBounded(request: request, byteLimit: 786_432)
            guard !headData.isEmpty else { return }
            let meta = Self.parseMediaLengthMetadata(from: httpResp, receivedCount: headData.count)
            let ct = httpResp.value(forHTTPHeaderField: "Content-Type") ?? "video/mp4"
            let finalURL = httpResp.url ?? result.url
            prebufferCache.insertMediaPrefix(
                url: result.url,
                headData: headData,
                totalLength: meta.totalLength,
                supportsRanges: meta.supportsRanges,
                finalURL: finalURL,
                contentType: ct
            )
        } catch {
            // Non-fatal speculative prebuffer
        }
    }

    private func fetchBoundedResource(url: URL, context: RelayContext, byteLimit: Int) async throws -> (Data, HTTPURLResponse) {
        let request = Self.buildUpstreamRequest(url: url, method: "GET", rangeHeader: nil, context: context, timeout: 12)
        return try await streamingCoordinator.fetchBounded(request: request, byteLimit: byteLimit)
    }

    // Test hooks
    func resetPrebufferCacheForTesting() {
        prebufferCache.clear()
    }

    func seedMediaPrefixForTesting(
        url: URL,
        headData: Data,
        totalLength: Int64?,
        contentType: String = "video/mp4",
        supportsRanges: Bool = true
    ) {
        prebufferCache.insertMediaPrefix(
            url: url,
            headData: headData,
            totalLength: totalLength,
            supportsRanges: supportsRanges,
            finalURL: url,
            contentType: contentType
        )
    }

    func seedPlaylistForTesting(url: URL, content: String, contentType: String = "application/vnd.apple.mpegurl") {
        prebufferCache.insertManifest(url: url, data: Data(content.utf8), finalURL: url, contentType: contentType)
    }

    // MARK: - Playlist Rewriting & Signing (Pure / Unit-Testable)

    static func rewriteM3U8(
        _ content: String,
        baseURL: URL,
        originPrefix: String,
        token: String
    ) -> String {
        let lines = content.components(separatedBy: .newlines)
        var output: [String] = []
        output.reserveCapacity(lines.count)
        var expectingStreamInfURI = false

        for rawLine in lines {
            let trimmed = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.isEmpty {
                output.append(rawLine)
                continue
            }
            if trimmed.hasPrefix("#") {
                if trimmed.uppercased().hasPrefix("#EXT-X-STREAM-INF") {
                    expectingStreamInfURI = true
                }
                output.append(rewriteAttributeURIs(in: rawLine, baseURL: baseURL, originPrefix: originPrefix, token: token))
                continue
            }

            let forcePlaylist = expectingStreamInfURI
            expectingStreamInfURI = false

            if let resolved = URL(string: trimmed, relativeTo: baseURL)?.absoluteURL,
               let proxied = buildEndpointURL(
                   originPrefix: originPrefix,
                   endpoint: (forcePlaylist || isPlaylistURL(resolved)) ? "playlist" : "segment",
                   targetURL: resolved,
                   token: token
               ) {
                output.append(proxied.absoluteString)
            } else {
                output.append(rawLine)
            }
        }
        return output.joined(separator: "\n")
    }

    private static func rewriteAttributeURIs(
        in line: String,
        baseURL: URL,
        originPrefix: String,
        token: String
    ) -> String {
        guard line.contains("URI=\"") else { return line }
        guard let regex = try? NSRegularExpression(pattern: #"URI="([^"]+)""#) else { return line }
        let nsLine = line as NSString
        let matches = regex.matches(in: line, range: NSRange(location: 0, length: nsLine.length))
        guard !matches.isEmpty else { return line }

        let upperTrimmed = line.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        let fixedEndpoint: String?
        if upperTrimmed.hasPrefix("#EXT-X-MEDIA") || upperTrimmed.hasPrefix("#EXT-X-I-FRAME-STREAM-INF") {
            fixedEndpoint = "playlist"
        } else if upperTrimmed.hasPrefix("#EXT-X-KEY") || upperTrimmed.hasPrefix("#EXT-X-MAP") {
            fixedEndpoint = "segment"
        } else {
            fixedEndpoint = nil
        }

        var mutable = line
        for match in matches.reversed() {
            let uriRange = match.range(at: 1)
            let rawURI = nsLine.substring(with: uriRange)
            guard let resolved = URL(string: rawURI, relativeTo: baseURL)?.absoluteURL else { continue }
            let endpoint = fixedEndpoint ?? (isPlaylistURL(resolved) ? "playlist" : "segment")
            guard let proxied = buildEndpointURL(originPrefix: originPrefix, endpoint: endpoint, targetURL: resolved, token: token),
                  let swiftRange = Range(uriRange, in: mutable) else {
                continue
            }
            mutable.replaceSubrange(swiftRange, with: proxied.absoluteString)
        }
        return mutable
    }

    static func normalizedSegmentContentType(upstream: String?, url: URL) -> String {
        let trimmed = upstream?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let mediaType = trimmed.split(separator: ";", maxSplits: 1).first?
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased() ?? ""
        let isGeneric = mediaType.isEmpty
            || mediaType == "binary/octet-stream"
            || mediaType == "application/octet-stream"
            || mediaType == "text/plain"
        if !isGeneric {
            return trimmed
        }
        let pathLower = url.path.lowercased()
        if pathLower.hasSuffix(".ts") { return "video/mp2t" }
        if pathLower.hasSuffix(".m4s") || pathLower.hasSuffix(".mp4") { return "video/mp4" }
        if pathLower.hasSuffix(".aac") { return "audio/aac" }
        if pathLower.hasSuffix(".mp3") { return "audio/mpeg" }
        if pathLower.hasSuffix(".vtt") { return "text/vtt" }
        return "application/octet-stream"
    }

    static func isPlaylistURL(_ url: URL) -> Bool {
        let path = url.path.lowercased()
        return path.hasSuffix(".m3u8") || path.hasSuffix(".m3u")
    }

    static func isLikelyHLSURL(_ url: URL) -> Bool {
        isPlaylistURL(url) || url.absoluteString.lowercased().contains(".m3u8")
    }

    private static func isTwitterMediaHost(_ url: URL) -> Bool {
        guard let host = url.host?.lowercased() else { return false }
        return host == "twimg.com" || host.hasSuffix(".twimg.com")
    }

    private static func isTwitterFamilyHost(_ host: String) -> Bool {
        let h = host.lowercased()
        return h == "twitter.com" || h.hasSuffix(".twitter.com")
            || h == "x.com" || h.hasSuffix(".x.com")
            || h == "twimg.com" || h.hasSuffix(".twimg.com")
    }

    /// Strips foreign Referer headers on Twitter CDN (`*.twimg.com`) requests that otherwise reject 403.
    static func sanitizeRefererHeader(_ referer: String?, for targetURL: URL) -> String? {
        guard let raw = referer?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
            return nil
        }
        if isTwitterMediaHost(targetURL) {
            if let refHost = URL(string: raw)?.host?.lowercased(), isTwitterFamilyHost(refHost) {
                return raw
            }
            return nil
        }
        return raw
    }

    static func parseByteRange(_ header: String, totalLength: Int64) -> ByteRangeSpec? {
        guard totalLength > 0 else { return nil }
        let trimmed = header.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.lowercased().hasPrefix("bytes=") else { return nil }
        let specPart = String(trimmed.dropFirst(6)).split(separator: ",", maxSplits: 1).first.map(String.init) ?? ""
        let parts = specPart.split(separator: "-", omittingEmptySubsequences: false).map(String.init)
        guard parts.count == 2 else { return nil }
        if parts[0].isEmpty {
            guard let suffix = Int64(parts[1]), suffix > 0 else { return nil }
            let start = max(0, totalLength - suffix)
            return ByteRangeSpec(lowerBound: start, upperBound: totalLength - 1)
        }
        guard let start = Int64(parts[0]), start >= 0, start < totalLength else { return nil }
        if parts[1].isEmpty {
            return ByteRangeSpec(lowerBound: start, upperBound: totalLength - 1)
        }
        guard let end = Int64(parts[1]), end >= start else { return nil }
        return ByteRangeSpec(lowerBound: start, upperBound: min(end, totalLength - 1))
    }

    private static func parseMediaLengthMetadata(from http: HTTPURLResponse, receivedCount: Int) -> (totalLength: Int64?, supportsRanges: Bool) {
        let acceptRanges = (http.value(forHTTPHeaderField: "Accept-Ranges") ?? "").lowercased() == "bytes"
        if http.statusCode == 206, let contentRange = http.value(forHTTPHeaderField: "Content-Range") {
            if let slashIdx = contentRange.lastIndex(of: "/") {
                let totalStr = contentRange[contentRange.index(after: slashIdx)...].trimmingCharacters(in: .whitespaces)
                if let total = Int64(totalStr), total > 0 {
                    return (total, true)
                }
            }
            return (nil, true)
        }
        if http.statusCode == 200 {
            if let cl = http.value(forHTTPHeaderField: "Content-Length").flatMap(Int64.init), cl > 0 {
                return (cl, acceptRanges)
            }
            if http.expectedContentLength > 0 {
                return (http.expectedContentLength, acceptRanges)
            }
            return (Int64(receivedCount), acceptRanges)
        }
        return (nil, acceptRanges)
    }

    static func parseFirstVariantPlaylistURL(from manifest: String, baseURL: URL) -> URL? {
        let lines = manifest.components(separatedBy: .newlines)
        var expectURI = false
        for rawLine in lines {
            let trimmed = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.isEmpty { continue }
            if trimmed.hasPrefix("#") {
                if trimmed.uppercased().hasPrefix("#EXT-X-STREAM-INF") {
                    expectURI = true
                }
                continue
            }
            if expectURI {
                expectURI = false
                if let resolved = URL(string: trimmed, relativeTo: baseURL)?.absoluteURL {
                    return resolved
                }
            }
        }
        return nil
    }

    static func parseInitialHLSResources(
        from mediaPlaylist: String,
        baseURL: URL,
        maxSegments: Int = 2
    ) -> (initAndKeyURLs: [URL], segmentURLs: [URL]) {
        let lines = mediaPlaylist.components(separatedBy: .newlines)
        var initAndKeys: [URL] = []
        var segments: [URL] = []
        var hasByteRange = false
        guard let uriRegex = try? NSRegularExpression(pattern: #"URI="([^"]+)""#) else {
            return ([], [])
        }
        for rawLine in lines {
            let trimmed = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.isEmpty { continue }
            if trimmed.hasPrefix("#") {
                let upper = trimmed.uppercased()
                if upper.hasPrefix("#EXT-X-BYTERANGE") {
                    hasByteRange = true
                } else if (upper.hasPrefix("#EXT-X-KEY") || upper.hasPrefix("#EXT-X-MAP")),
                          trimmed.contains("URI=\"") {
                    let ns = trimmed as NSString
                    if let match = uriRegex.firstMatch(in: trimmed, range: NSRange(location: 0, length: ns.length)) {
                        let rawURI = ns.substring(with: match.range(at: 1))
                        if let resolved = URL(string: rawURI, relativeTo: baseURL)?.absoluteURL,
                           !initAndKeys.contains(resolved) {
                            initAndKeys.append(resolved)
                        }
                    }
                }
                continue
            }
            if hasByteRange {
                // Single-file fMP4 byte-range HLS streams must not pull full multi-hundred-MB bodies during prebuffer
                continue
            }
            if segments.count < maxSegments,
               let resolved = URL(string: trimmed, relativeTo: baseURL)?.absoluteURL {
                segments.append(resolved)
            }
            if segments.count >= maxSegments {
                break
            }
        }
        return (initAndKeys, segments)
    }

    private static func buildUpstreamRequest(
        url: URL,
        method: String,
        rangeHeader: String?,
        context: RelayContext,
        timeout: TimeInterval = 15
    ) -> URLRequest {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
        request.httpMethod = method == "HEAD" ? "HEAD" : "GET"
        let isTwimg = isTwitterMediaHost(url)
        let targetHost = url.host?.lowercased()
        for (k, v) in context.headers {
            if k.caseInsensitiveCompare("Origin") == .orderedSame {
                if let originHost = URL(string: v)?.host?.lowercased() {
                    if isTwimg && !isTwitterFamilyHost(originHost) {
                        continue
                    }
                    if !isTwimg && originHost != targetHost {
                        continue
                    }
                }
            }
            if k.caseInsensitiveCompare("Referer") == .orderedSame {
                guard let clean = sanitizeRefererHeader(v, for: url) else {
                    continue
                }
                request.setValue(clean, forHTTPHeaderField: "Referer")
                continue
            }
            request.setValue(v, forHTTPHeaderField: k)
        }
        if let ref = sanitizeRefererHeader(context.referer, for: url) {
            request.setValue(ref, forHTTPHeaderField: "Referer")
        }
        if let rangeHeader, !rangeHeader.isEmpty {
            request.setValue(rangeHeader, forHTTPHeaderField: "Range")
        }
        return request
    }

    static func endpointPath(for endpoint: String, targetURL: URL) -> String {
        switch endpoint {
        case "playlist":
            return "/playlist.m3u8"
        case "segment":
            let ext = targetURL.pathExtension.lowercased()
            if ["ts", "m4s", "mp4", "aac", "mp3", "vtt", "key"].contains(ext) {
                return "/segment.\(ext)"
            }
            return "/segment"
        case "media":
            let ext = targetURL.pathExtension.lowercased()
            if ["mp4", "m4v", "mov", "webm", "ts"].contains(ext) {
                return "/media.\(ext)"
            }
            return "/media"
        default:
            return "/\(endpoint)"
        }
    }

    static func canonicalEndpointName(for path: String) -> String {
        if path == "/playlist" || path.hasPrefix("/playlist.") { return "playlist" }
        if path == "/segment" || path.hasPrefix("/segment.") { return "segment" }
        if path == "/media" || path.hasPrefix("/media.") { return "media" }
        return ""
    }

    static func buildEndpointURL(
        originPrefix: String,
        endpoint: String,
        targetURL: URL,
        token: String
    ) -> URL? {
        let targetString = targetURL.absoluteString
        let encodedURL = base64URLEncode(Data(targetString.utf8))
        let signature = computeSignature(endpoint: endpoint, targetURLString: targetString, token: token)
        var components = URLComponents(string: "\(originPrefix)\(endpointPath(for: endpoint, targetURL: targetURL))")
        components?.queryItems = [
            URLQueryItem(name: "u", value: encodedURL),
            URLQueryItem(name: "t", value: token),
            URLQueryItem(name: "s", value: signature)
        ]
        return components?.url
    }

    static func computeSignature(endpoint: String, targetURLString: String, token: String) -> String {
        let message = Data("\(endpoint)|\(targetURLString)|\(token)".utf8)
        let mac = HMAC<SHA256>.authenticationCode(for: message, using: signingKey)
        return base64URLEncode(Data(mac))
    }

    static func verifySignature(_ signature: String, endpoint: String, targetURLString: String, token: String) -> Bool {
        guard let sigData = base64URLDecodeData(signature) else { return false }
        let message = Data("\(endpoint)|\(targetURLString)|\(token)".utf8)
        return HMAC<SHA256>.isValidAuthenticationCode(sigData, authenticating: message, using: signingKey)
    }

    /// Blocks loopback, RFC1918 private, link-local, CGNAT, and unspecified target addresses to prevent SSRF.
    static func isBlockedTargetHost(_ url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https" else {
            return true
        }
        guard var host = url.host?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
              !host.isEmpty else {
            return true
        }
        if host.hasPrefix("[") && host.hasSuffix("]") {
            host = String(host.dropFirst().dropLast())
        }
        if let zoneIdx = host.firstIndex(of: "%") {
            host = String(host[..<zoneIdx])
        }
        if host == "localhost" || host.hasSuffix(".localhost") || host.hasSuffix(".local") || host == "0.0.0.0" || host == "::" || host == "::1" {
            return true
        }

        var addr4 = in_addr()
        if inet_pton(AF_INET, host, &addr4) == 1 {
            return isBlockedIPv4(UInt32(bigEndian: addr4.s_addr))
        }

        var addr6 = in6_addr()
        if inet_pton(AF_INET6, host, &addr6) == 1 {
            let bytes = withUnsafeBytes(of: &addr6) { Array($0) }
            guard bytes.count == 16 else { return true }
            let first15Zero = bytes[0..<15].allSatisfy { $0 == 0 }
            if first15Zero && (bytes[15] == 0 || bytes[15] == 1) {
                return true // :: or ::1
            }
            if bytes[0] == 0xFE && (bytes[1] & 0xC0) == 0x80 {
                return true // fe80::/10 link-local
            }
            if (bytes[0] & 0xFE) == 0xFC {
                return true // fc00::/7 unique-local
            }
            if bytes[0] == 0xFF {
                return true // multicast
            }
            // ::ffff:a.b.c.d IPv4-mapped IPv6
            if bytes[0..<10].allSatisfy({ $0 == 0 }) && bytes[10] == 0xFF && bytes[11] == 0xFF {
                let mapped = (UInt32(bytes[12]) << 24)
                    | (UInt32(bytes[13]) << 16)
                    | (UInt32(bytes[14]) << 8)
                    | UInt32(bytes[15])
                return isBlockedIPv4(mapped)
            }
        }
        return false
    }

    private static func isBlockedIPv4(_ ip: UInt32) -> Bool {
        let firstOctet = ip >> 24
        if firstOctet == 0 || firstOctet == 10 || firstOctet == 127 || firstOctet >= 224 {
            return true
        }
        if (ip >> 16) == 0xA9FE { // 169.254.0.0/16
            return true
        }
        if (ip & 0xFFF0_0000) == 0xAC10_0000 { // 172.16.0.0/12
            return true
        }
        if (ip >> 16) == 0xC0A8 { // 192.168.0.0/16
            return true
        }
        if (ip & 0xFFC0_0000) == 0x6440_0000 { // 100.64.0.0/10
            return true
        }
        return false
    }

    private static func base64URLEncode(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    private static func base64URLDecodeData(_ encoded: String) -> Data? {
        var b64 = encoded
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        let remainder = b64.count % 4
        if remainder != 0 {
            b64 += String(repeating: "=", count: 4 - remainder)
        }
        return Data(base64Encoded: b64)
    }

    private static func base64URLDecode(_ encoded: String) -> String? {
        guard let data = base64URLDecodeData(encoded) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    // MARK: - Context Registry (LRU = 128)

    func registerContextForTesting(referer: String? = nil, headers: [String: String] = [:]) -> String {
        registerContext(referer: referer, headers: headers)
    }

    private func registerContext(referer: String?, headers: [String: String]) -> String {
        let token = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        stateLock.lock()
        contexts[token] = RelayContext(referer: referer, headers: headers)
        contextOrder.append(token)
        while contextOrder.count > Self.maxContextCapacity {
            let evicted = contextOrder.removeFirst()
            contexts.removeValue(forKey: evicted)
        }
        stateLock.unlock()
        return token
    }

    private func context(for token: String?) -> RelayContext? {
        guard let token, !token.isEmpty else { return nil }
        stateLock.lock()
        defer { stateLock.unlock() }
        guard let ctx = contexts[token] else { return nil }
        if let idx = contextOrder.firstIndex(of: token) {
            contextOrder.remove(at: idx)
            contextOrder.append(token)
        }
        return ctx
    }

    // MARK: - Listener Lifecycle

    private func currentPort() -> UInt16? {
        stateLock.withLock { port }
    }

    private func ensureRunningPort() async -> UInt16? {
        if let activePort = currentPort() {
            return activePort
        }

        return await withCheckedContinuation { (cont: CheckedContinuation<UInt16?, Never>) in
            let preferred: UInt16?
            stateLock.lock()
            if isListenerReady, let activePort = port {
                stateLock.unlock()
                cont.resume(returning: activePort)
                return
            }
            preferred = lastBoundPort
            waiters.append(cont)
            let needsStart = (listener == nil)
            stateLock.unlock()

            if needsStart {
                listenerQueue.async { [weak self] in
                    self?.startListenerIfNeeded(preferredPort: preferred)
                }
            }

            listenerQueue.asyncAfter(deadline: .now() + 2.5) { [weak self] in
                guard let self else { return }
                self.stateLock.lock()
                if self.port == nil, !self.waiters.isEmpty {
                    let pending = self.waiters
                    self.waiters.removeAll()
                    self.stateLock.unlock()
                    pending.forEach { $0.resume(returning: nil) }
                } else {
                    self.stateLock.unlock()
                }
            }
        }
    }

    private func startListenerIfNeeded(preferredPort: UInt16? = nil) {
        let shouldStart: Bool = stateLock.withLock {
            if listener != nil { return false }
            return true
        }
        guard shouldStart else { return }

        do {
            let params = NWParameters.tcp
            params.allowLocalEndpointReuse = true
            let nwPort: NWEndpoint.Port = preferredPort.flatMap { NWEndpoint.Port(rawValue: $0) } ?? .any
            params.requiredLocalEndpoint = NWEndpoint.hostPort(host: .ipv4(.loopback), port: nwPort)
            let newListener = try NWListener(using: params)
            let triedPreferred = (preferredPort != nil && nwPort != .any)
            newListener.stateUpdateHandler = { [weak self] state in
                guard let self else { return }
                switch state {
                case .ready:
                    if let assignedPort = newListener.port?.rawValue {
                        let (pending, previousPort) = self.stateLock.withLock { () -> ([CheckedContinuation<UInt16?, Never>], UInt16?) in
                            let prev = self.lastBoundPort
                            self.port = assignedPort
                            self.lastBoundPort = assignedPort
                            self.isListenerReady = true
                            self.restartScheduled = false
                            let p = self.waiters
                            self.waiters.removeAll()
                            return (p, prev)
                        }
                        pending.forEach { $0.resume(returning: assignedPort) }
                        if let prev = previousPort, prev != assignedPort {
                            DispatchQueue.main.async {
                                NotificationCenter.default.post(
                                    name: Self.didRebindPortNotification,
                                    object: nil,
                                    userInfo: ["oldPort": prev, "newPort": assignedPort]
                                )
                            }
                        }
                    }
                case .failed, .cancelled:
                    let (shouldRetryAny, shouldAutoRestart, pending) = self.stateLock.withLock { () -> (Bool, Bool, [CheckedContinuation<UInt16?, Never>]) in
                        let wasReady = self.isListenerReady
                        self.listener = nil
                        self.port = nil
                        self.isListenerReady = false
                        if triedPreferred && !wasReady {
                            return (true, false, [])
                        }
                        let needRestart = !self.restartScheduled
                        if needRestart { self.restartScheduled = true }
                        let p = self.waiters
                        self.waiters.removeAll()
                        return (false, needRestart, p)
                    }
                    if shouldRetryAny {
                        self.listenerQueue.async { [weak self] in
                            self?.startListenerIfNeeded(preferredPort: nil)
                        }
                        return
                    }
                    pending.forEach { $0.resume(returning: nil) }
                    if shouldAutoRestart {
                        self.listenerQueue.asyncAfter(deadline: .now() + 0.5) { [weak self] in
                            guard let self else { return }
                            let pref = self.stateLock.withLock { () -> UInt16? in
                                self.restartScheduled = false
                                return self.lastBoundPort
                            }
                            self.startListenerIfNeeded(preferredPort: pref)
                        }
                    }
                default:
                    break
                }
            }
            newListener.newConnectionHandler = { [weak self] connection in
                self?.handleConnection(connection)
            }
            stateLock.withLock {
                self.listener = newListener
            }
            newListener.start(queue: listenerQueue)
        } catch {
            if preferredPort != nil {
                startListenerIfNeeded(preferredPort: nil)
                return
            }
            let pending = stateLock.withLock { () -> [CheckedContinuation<UInt16?, Never>] in
                let p = waiters
                waiters.removeAll()
                return p
            }
            pending.forEach { $0.resume(returning: nil) }
        }
    }

    // MARK: - HTTP Connection Handling

    private func handleConnection(_ connection: NWConnection) {
        let lifecycle = ConnectionLifecycleBox()
        connection.stateUpdateHandler = { state in
            switch state {
            case .failed, .cancelled:
                lifecycle.cancelUpstreamTask()
            default:
                break
            }
        }
        connection.start(queue: queue)

        // 5-second header read timeout to prevent stalled loopback sockets
        queue.asyncAfter(deadline: .now() + 5.0) {
            if !lifecycle.isHeaderCompleted {
                connection.cancel()
            }
        }

        receiveRequestHeader(on: connection, buffer: Data(), lifecycle: lifecycle)
    }

    private func receiveRequestHeader(on connection: NWConnection, buffer: Data, lifecycle: ConnectionLifecycleBox) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 8192) { [weak self] data, _, isComplete, error in
            guard let self else {
                connection.cancel()
                return
            }
            if error != nil {
                connection.cancel()
                return
            }
            var accumulated = buffer
            if let data { accumulated.append(data) }

            let headerEndMarker = Data("\r\n\r\n".utf8)
            if let range = accumulated.range(of: headerEndMarker),
               let headerText = String(data: accumulated[..<range.lowerBound], encoding: .utf8) {
                guard lifecycle.markHeaderCompleted() else { return }
                let task = Task.detached(priority: .userInitiated) {
                    await self.processHTTPRequest(headerText: headerText, on: connection)
                }
                lifecycle.setUpstreamTask(task)
                return
            }

            if isComplete || accumulated.count > 16384 {
                connection.cancel()
                return
            }
            self.receiveRequestHeader(on: connection, buffer: accumulated, lifecycle: lifecycle)
        }
    }

    private func processHTTPRequest(headerText: String, on connection: NWConnection) async {
        let lines = headerText.components(separatedBy: "\r\n")
        guard let requestLine = lines.first else {
            sendSimpleError(statusCode: 400, reason: "Bad Request", on: connection)
            return
        }
        let parts = requestLine.split(separator: " ", omittingEmptySubsequences: true)
        guard parts.count >= 2 else {
            sendSimpleError(statusCode: 400, reason: "Bad Request", on: connection)
            return
        }
        let method = String(parts[0]).uppercased()
        guard method == "GET" || method == "HEAD" else {
            sendSimpleError(statusCode: 405, reason: "Method Not Allowed", on: connection)
            return
        }
        let rawTarget = String(parts[1])

        guard let components = URLComponents(string: "http://127.0.0.1\(rawTarget)"),
              let encodedURL = components.queryItems?.first(where: { $0.name == "u" })?.value,
              let decodedURLString = Self.base64URLDecode(encodedURL),
              let upstreamURL = URL(string: decodedURLString),
              upstreamURL.scheme == "https" || upstreamURL.scheme == "http" else {
            sendSimpleError(statusCode: 400, reason: "Invalid Target", on: connection)
            return
        }

        let token = components.queryItems?.first(where: { $0.name == "t" })?.value ?? ""
        let signature = components.queryItems?.first(where: { $0.name == "s" })?.value ?? ""
        let path = components.path
        let endpointName = Self.canonicalEndpointName(for: path)

        guard !endpointName.isEmpty,
              let ctx = context(for: token),
              Self.verifySignature(signature, endpoint: endpointName, targetURLString: decodedURLString, token: token),
              !Self.isBlockedTargetHost(upstreamURL) else {
            sendSimpleError(statusCode: 403, reason: "Forbidden", on: connection)
            return
        }

        var rangeHeader: String?
        for line in lines.dropFirst() {
            if let colon = line.firstIndex(of: ":") {
                let name = line[..<colon].trimmingCharacters(in: .whitespaces).lowercased()
                if name == "range" {
                    rangeHeader = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
                }
            }
        }

        guard let activePort = currentPort() else {
            sendSimpleError(statusCode: 503, reason: "Service Unavailable", on: connection)
            return
        }
        let originPrefix = "http://127.0.0.1:\(activePort)"
        let upstreamMethod = (endpointName == "playlist") ? "GET" : method

        // Fast-path RAM hits from MediaPrebufferCache (<1ms loopback response)
        if endpointName == "playlist", let cachedManifest = prebufferCache.manifest(for: upstreamURL),
           let playlistText = String(data: cachedManifest.data, encoding: .utf8) {
            let rewritten = Self.rewriteM3U8(
                playlistText,
                baseURL: cachedManifest.finalURL,
                originPrefix: originPrefix,
                token: token
            )
            let outData = Data(rewritten.utf8)
            sendPlaylistResponse(outData: outData, method: method, rangeHeader: rangeHeader, on: connection)
            return
        }

        if endpointName == "segment", let cachedSeg = prebufferCache.segment(for: upstreamURL) {
            let total = Int64(cachedSeg.data.count)
            if let rangeHeader, !rangeHeader.isEmpty {
                if let spec = Self.parseByteRange(rangeHeader, totalLength: total) {
                    let slice = cachedSeg.data.subdata(in: Int(spec.lowerBound)..<Int(spec.upperBound + 1))
                    sendResponse(
                        statusCode: 206,
                        contentType: cachedSeg.contentType,
                        body: method == "HEAD" ? Data() : slice,
                        contentLength: slice.count,
                        extraHeaders: [
                            "Accept-Ranges": "bytes",
                            "Content-Range": "bytes \(spec.lowerBound)-\(spec.upperBound)/\(total)"
                        ],
                        on: connection
                    )
                    return
                }
            } else {
                sendResponse(
                    statusCode: 200,
                    contentType: cachedSeg.contentType,
                    body: method == "HEAD" ? Data() : cachedSeg.data,
                    contentLength: cachedSeg.data.count,
                    extraHeaders: ["Accept-Ranges": "bytes"],
                    on: connection
                )
                return
            }
        }

        if endpointName == "media", let cachedMedia = prebufferCache.mediaPrefix(for: upstreamURL) {
            if method == "HEAD", let total = cachedMedia.totalLength {
                sendResponse(
                    statusCode: 200,
                    contentType: cachedMedia.contentType,
                    body: Data(),
                    contentLength: Int(clamping: total),
                    extraHeaders: ["Accept-Ranges": "bytes"],
                    on: connection
                )
                return
            }
            if method == "GET" {
                if let rangeHeader, !rangeHeader.isEmpty, let total = cachedMedia.totalLength,
                   let spec = Self.parseByteRange(rangeHeader, totalLength: total),
                   spec.upperBound < Int64(cachedMedia.headData.count) {
                    let slice = cachedMedia.headData.subdata(in: Int(spec.lowerBound)..<Int(spec.upperBound + 1))
                    sendResponse(
                        statusCode: 206,
                        contentType: cachedMedia.contentType,
                        body: slice,
                        contentLength: slice.count,
                        extraHeaders: [
                            "Accept-Ranges": "bytes",
                            "Content-Range": "bytes \(spec.lowerBound)-\(spec.upperBound)/\(total)"
                        ],
                        on: connection
                    )
                    return
                }
                if rangeHeader == nil, let total = cachedMedia.totalLength, total == Int64(cachedMedia.headData.count) {
                    sendResponse(
                        statusCode: 200,
                        contentType: cachedMedia.contentType,
                        body: cachedMedia.headData,
                        contentLength: cachedMedia.headData.count,
                        extraHeaders: ["Accept-Ranges": "bytes"],
                        on: connection
                    )
                    return
                }
            }
        }

        if endpointName == "media" || endpointName == "segment" {
            await streamMediaUpstream(
                url: upstreamURL,
                method: method,
                rangeHeader: rangeHeader,
                context: ctx,
                connection: connection
            )
            return
        }

        do {
            try Task.checkCancellation()
            let (data, httpResp) = try await fetchWithRetries(
                url: upstreamURL,
                method: upstreamMethod,
                rangeHeader: nil,
                context: ctx
            )
            try Task.checkCancellation()
            let status = httpResp.statusCode
            let finalURL = httpResp.url ?? upstreamURL

            if endpointName == "playlist" {
                guard let playlistText = String(data: data, encoding: .utf8) else {
                    sendSimpleError(statusCode: 502, reason: "Bad Gateway", on: connection)
                    return
                }
                let playlistCT = httpResp.value(forHTTPHeaderField: "Content-Type") ?? "application/vnd.apple.mpegurl"
                prebufferCache.insertManifest(url: upstreamURL, data: data, finalURL: finalURL, contentType: playlistCT)
                let rewritten = Self.rewriteM3U8(
                    playlistText,
                    baseURL: finalURL,
                    originPrefix: originPrefix,
                    token: token
                )
                let outData = Data(rewritten.utf8)
                sendPlaylistResponse(outData: outData, method: method, rangeHeader: rangeHeader, on: connection)
                return
            }

            // /segment response (preserving 200 / 206 partial content & upstream Content-Length on HEAD)
            let contentType = Self.normalizedSegmentContentType(
                upstream: httpResp.value(forHTTPHeaderField: "Content-Type"),
                url: finalURL
            )
            var extra: [String: String] = ["Accept-Ranges": "bytes"]
            if let cr = httpResp.value(forHTTPHeaderField: "Content-Range") {
                extra["Content-Range"] = cr
            }
            let effectiveContentLength: Int
            if method == "HEAD" {
                if let headerLen = httpResp.value(forHTTPHeaderField: "Content-Length").flatMap(Int.init), headerLen >= 0 {
                    effectiveContentLength = headerLen
                } else if httpResp.expectedContentLength > 0 {
                    effectiveContentLength = Int(httpResp.expectedContentLength)
                } else {
                    effectiveContentLength = data.count
                }
            } else {
                effectiveContentLength = data.count
            }
            sendResponse(
                statusCode: status,
                contentType: contentType,
                body: method == "HEAD" ? Data() : data,
                contentLength: effectiveContentLength,
                extraHeaders: extra,
                on: connection
            )
        } catch is CancellationError {
            connection.cancel()
        } catch let error as RelayHTTPError {
            sendSimpleError(statusCode: error.statusCode, reason: Self.statusReasonPhrase(for: error.statusCode), on: connection)
        } catch {
            sendSimpleError(statusCode: 502, reason: "Bad Gateway", on: connection)
        }
    }

    private struct RelayHTTPError: Error {
        let statusCode: Int
    }

    private func streamMediaUpstream(
        url: URL,
        method: String,
        rangeHeader: String?,
        context: RelayContext,
        connection: NWConnection
    ) async {
        let maxAttempts = 4
        for attempt in 0..<maxAttempts {
            do {
                try Task.checkCancellation()
                let request = Self.buildUpstreamRequest(
                    url: url,
                    method: method,
                    rangeHeader: rangeHeader,
                    context: context,
                    timeout: 15
                )
                try await streamingCoordinator.streamResponse(
                    request: request,
                    headOnly: method == "HEAD",
                    to: connection,
                    cleanupQueue: queue
                )
                return
            } catch is CancellationError {
                connection.cancel()
                return
            } catch let fail as RelayStreamingCoordinator.StreamFailure {
                if !fail.retryable || attempt == maxAttempts - 1 {
                    let code = fail.statusCode ?? 502
                    sendSimpleError(statusCode: code, reason: Self.statusReasonPhrase(for: code), on: connection)
                    return
                }
                let backoff = fail.retryAfter ?? [0.6, 1.4, 2.2][min(attempt, 2)]
                do {
                    try await Task.sleep(for: .seconds(min(max(backoff, 0.3), 5.0)))
                } catch {
                    connection.cancel()
                    return
                }
            } catch {
                if attempt == maxAttempts - 1 {
                    sendSimpleError(statusCode: 502, reason: "Bad Gateway", on: connection)
                    return
                }
                do {
                    try await Task.sleep(for: .seconds([0.6, 1.4, 2.2][min(attempt, 2)]))
                } catch {
                    connection.cancel()
                    return
                }
            }
        }
    }

    private func fetchWithRetries(
        url: URL,
        method: String,
        rangeHeader: String?,
        context: RelayContext,
        maxAttempts: Int = 4
    ) async throws -> (Data, HTTPURLResponse) {
        var lastError: Error?

        for attempt in 0..<maxAttempts {
            try Task.checkCancellation()
            let request = Self.buildUpstreamRequest(
                url: url,
                method: method,
                rangeHeader: rangeHeader,
                context: context,
                timeout: 15
            )

            do {
                let (data, response) = try await session.data(for: request)
                guard let http = response as? HTTPURLResponse else {
                    throw URLError(.badServerResponse)
                }
                if let finalURL = http.url, Self.isBlockedTargetHost(finalURL) {
                    throw RelayHTTPError(statusCode: 403)
                }
                if (200...299).contains(http.statusCode) {
                    return (data, http)
                }
                let retryable = http.statusCode == 408 || http.statusCode == 428 || http.statusCode == 429 || (500...599).contains(http.statusCode)
                if !retryable || attempt == maxAttempts - 1 {
                    throw RelayHTTPError(statusCode: http.statusCode)
                }
                let retryAfter = (http.value(forHTTPHeaderField: "Retry-After")).flatMap(Double.init)
                let backoff = retryAfter ?? [0.8, 1.6, 2.5][min(attempt, 2)]
                try await Task.sleep(for: .seconds(min(max(backoff, 0.4), 5.0)))
            } catch is CancellationError {
                throw CancellationError()
            } catch let httpErr as RelayHTTPError {
                throw httpErr
            } catch {
                lastError = error
                if attempt == maxAttempts - 1 {
                    throw error
                }
                let backoff = [0.6, 1.4, 2.2][min(attempt, 2)]
                try await Task.sleep(for: .seconds(backoff))
            }
        }
        throw lastError ?? URLError(.cannotLoadFromNetwork)
    }

    static func statusReasonPhrase(for statusCode: Int) -> String {
        switch statusCode {
        case 200: return "OK"
        case 206: return "Partial Content"
        case 400: return "Bad Request"
        case 403: return "Forbidden"
        case 404: return "Not Found"
        case 405: return "Method Not Allowed"
        case 416: return "Range Not Satisfiable"
        case 502: return "Bad Gateway"
        case 503: return "Service Unavailable"
        default:
            let localized = HTTPURLResponse.localizedString(forStatusCode: statusCode)
            return localized.isEmpty ? "Error" : localized.capitalized
        }
    }

    private func sendPlaylistResponse(
        outData: Data,
        method: String,
        rangeHeader: String?,
        on connection: NWConnection
    ) {
        if let rangeHeader, !rangeHeader.isEmpty,
           let spec = Self.parseByteRange(rangeHeader, totalLength: Int64(outData.count)) {
            let slice = outData.subdata(in: Int(spec.lowerBound)..<Int(spec.upperBound + 1))
            sendResponse(
                statusCode: 206,
                contentType: "application/vnd.apple.mpegurl",
                body: method == "HEAD" ? Data() : slice,
                contentLength: slice.count,
                extraHeaders: [
                    "Accept-Ranges": "bytes",
                    "Content-Range": "bytes \(spec.lowerBound)-\(spec.upperBound)/\(outData.count)",
                    "Cache-Control": "no-store"
                ],
                on: connection
            )
            return
        }
        sendResponse(
            statusCode: 200,
            contentType: "application/vnd.apple.mpegurl",
            body: method == "HEAD" ? Data() : outData,
            contentLength: outData.count,
            extraHeaders: [
                "Accept-Ranges": "bytes",
                "Cache-Control": "no-store"
            ],
            on: connection
        )
    }

    private func sendSimpleError(statusCode: Int, reason: String, on connection: NWConnection) {
        let body = Data(reason.utf8)
        sendResponse(
            statusCode: statusCode,
            contentType: "text/plain; charset=utf-8",
            body: body,
            contentLength: body.count,
            extraHeaders: [:],
            on: connection
        )
    }

    private func sendResponse(
        statusCode: Int,
        contentType: String,
        body: Data,
        contentLength: Int,
        extraHeaders: [String: String],
        on connection: NWConnection
    ) {
        let reason = Self.statusReasonPhrase(for: statusCode)
        var header = "HTTP/1.1 \(statusCode) \(reason)\r\n"
        header += "Content-Type: \(contentType)\r\n"
        header += "Content-Length: \(contentLength)\r\n"
        header += "Connection: close\r\n"
        for (k, v) in extraHeaders {
            header += "\(k): \(v)\r\n"
        }
        header += "\r\n"

        let headerData = Data(header.utf8)
        let cleanupQueue = self.queue
        if body.isEmpty {
            connection.send(content: headerData, isComplete: true, completion: .contentProcessed { _ in
                cleanupQueue.asyncAfter(deadline: .now() + 0.35) {
                    connection.cancel()
                }
            })
        } else {
            // Stream header and body in separate frames to avoid reallocating/copying large segment Data
            connection.send(content: headerData, isComplete: false, completion: .idempotent)
            connection.send(content: body, isComplete: true, completion: .contentProcessed { _ in
                cleanupQueue.asyncAfter(deadline: .now() + 0.35) {
                    connection.cancel()
                }
            })
        }
    }
}
