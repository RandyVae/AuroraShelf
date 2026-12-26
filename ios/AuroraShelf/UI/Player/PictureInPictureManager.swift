import AVKit
import Network
import Observation
import UIKit

/// Pure-logic recovery state machine shared by `VideoDetailPlaybackScreen` and detached PiP playback.
public struct PlaybackRecoveryPolicy: Sendable, Equatable {
    public static let defaultBackoffSeconds: [Double] = [0.0, 1.5, 3.5, 7.0]
    public static let stablePlaybackResetSeconds: TimeInterval = 5.0

    public private(set) var attemptCount: Int = 0
    public let maxAttempts: Int
    public private(set) var lastKnownGoodPositionSec: Double = 0
    public private(set) var lastKnownDurationSec: Double = 0

    public init(maxAttempts: Int = 4) {
        self.maxAttempts = max(1, maxAttempts)
    }

    public mutating func updatePosition(_ pos: Double, duration: Double) {
        if pos.isFinite, pos > 0.5 {
            lastKnownGoodPositionSec = pos
        } else if lastKnownGoodPositionSec <= 0, pos.isFinite, pos >= 0 {
            lastKnownGoodPositionSec = pos
        }
        if duration.isFinite, duration > 0 {
            lastKnownDurationSec = duration
        }
    }

    public mutating func resetForNewVideo(initialPositionSec: Double = 0) {
        attemptCount = 0
        lastKnownGoodPositionSec = max(0, initialPositionSec.isFinite ? initialPositionSec : 0)
        lastKnownDurationSec = 0
    }

    public mutating func recordStablePlayback(elapsedSinceReady: TimeInterval) {
        if elapsedSinceReady >= Self.stablePlaybackResetSeconds {
            attemptCount = 0
        }
    }

    public mutating func resetForNetworkOrUserAction() {
        attemptCount = 0
    }

    public mutating func nextRecoveryPlan(isLocalOffline: Bool) -> (attemptIndex: Int, delaySeconds: Double, alternateLineIndex: Int)? {
        guard !isLocalOffline, attemptCount < maxAttempts else {
            return nil
        }
        let idx = attemptCount
        attemptCount += 1
        let delay = Self.defaultBackoffSeconds[min(idx, Self.defaultBackoffSeconds.count - 1)]
        let altLine = max(idx - 1, 0)
        return (attemptIndex: idx, delaySeconds: delay, alternateLineIndex: altLine)
    }

    /// Builds a consistently configured `AVPlayerItem` with resilient forward buffering and sanitized headers.
    public static func buildPlayerItem(
        url: URL,
        referer: String?,
        headers: [String: String] = [:],
        forwardBufferSeconds: TimeInterval = 25.0
    ) -> AVPlayerItem {
        var httpHeaders: [String: String] = [
            "User-Agent": PlaybackSourceResult.defaultUserAgent
        ]
        if let cleanRef = HLSLoopbackRelayServer.sanitizeRefererHeader(referer, for: url),
           let refURL = URL(string: cleanRef) {
            httpHeaders["Referer"] = refURL.absoluteString
            if refURL.host?.lowercased() == url.host?.lowercased() {
                let origin = (refURL.scheme.map { "\($0)://" } ?? "") + (refURL.host ?? "")
                if !origin.isEmpty {
                    httpHeaders["Origin"] = origin
                }
            }
        }
        for (k, v) in headers {
            if k.caseInsensitiveCompare("Origin") == .orderedSame,
               let originHost = URL(string: v)?.host?.lowercased(),
               let targetHost = url.host?.lowercased(),
               originHost != targetHost {
                continue
            }
            if k.caseInsensitiveCompare("Referer") == .orderedSame,
               HLSLoopbackRelayServer.sanitizeRefererHeader(v, for: url) == nil {
                continue
            }
            httpHeaders[k] = v
        }
        let asset = AVURLAsset(url: url, options: ["AVURLAssetHTTPHeaderFieldsKey": httpHeaders])
        let item = AVPlayerItem(asset: asset)
        item.preferredForwardBufferDuration = forwardBufferSeconds
        item.canUseNetworkResourcesForLiveStreamingWhilePaused = true
        return item
    }
}

/// Owns the system Picture in Picture controller for the custom AVPlayer surface,
/// including detached PiP self-healing recovery across network drops, lid-close sleep,
/// loopback relay restarts, and expired signed URLs.
@Observable
@MainActor
public final class PictureInPictureManager: NSObject {
    public static let shared = PictureInPictureManager()
    @ObservationIgnored private var controller: AVPictureInPictureController?
    @ObservationIgnored private var possibleObserver: NSKeyValueObservation?
    @ObservationIgnored private var activeObserver: NSKeyValueObservation?
    @ObservationIgnored private var retainedPlayer: AVPlayer?
    @ObservationIgnored private var retainedDuration: Double = 0
    @ObservationIgnored private var retainedUpstreamURL: URL?
    @ObservationIgnored private var retainedRelayURL: URL?
    @ObservationIgnored private var retainedIsLocalOffline: Bool = false
    @ObservationIgnored private var retainedPlaybackRate: Float = 1.0
    @ObservationIgnored private var retainedWantsPlaying: Bool = true
    @ObservationIgnored private var recoveryPolicy = PlaybackRecoveryPolicy()
    @ObservationIgnored private var isRecoveringPiP: Bool = false
    @ObservationIgnored private var pipRecoveryTask: Task<Void, Never>?
    @ObservationIgnored private var pipStallWatchdogTask: Task<Void, Never>?
    @ObservationIgnored private var pipStablePlayTimer: Task<Void, Never>?
    @ObservationIgnored private var pipStatusObserver: NSKeyValueObservation?
    @ObservationIgnored private var pipTimeControlObserver: NSKeyValueObservation?
    @ObservationIgnored private var pipTimeObserverToken: Any?
    @ObservationIgnored private var pipNotificationTokens: [NSObjectProtocol] = []
    @ObservationIgnored private var pipItemNotificationTokens: [NSObjectProtocol] = []
    @ObservationIgnored private var pipNetworkMonitor: NWPathMonitor?
    @ObservationIgnored private var pipLastNetworkSatisfied: Bool = true
    @ObservationIgnored private var pipLastSavedSecond: Int = -1

    public private(set) var isPossible: Bool = false
    public private(set) var isActive: Bool = false
    public private(set) var isStartingPiP: Bool = false
    public private(set) var activePiPVideo: VideoItem?
    @ObservationIgnored public var onRestoreUserInterface: ((@escaping (Bool) -> Void) -> Void)?

    public var isPiPActiveOrStarting: Bool {
        isActive || isStartingPiP
    }

    public func attach(playerLayer: AVPlayerLayer) {
        guard AVPictureInPictureController.isPictureInPictureSupported() else { return }
        if controller?.playerLayer !== playerLayer {
            if controller?.isPictureInPictureActive == true {
                controller?.stopPictureInPicture()
            }
            possibleObserver?.invalidate()
            activeObserver?.invalidate()
            if let next = AVPictureInPictureController(playerLayer: playerLayer) {
                next.delegate = self
                next.canStartPictureInPictureAutomaticallyFromInline = true
                controller = next
                isPossible = next.isPictureInPicturePossible
                isActive = next.isPictureInPictureActive
                isStartingPiP = false
                possibleObserver = next.observe(\.isPictureInPicturePossible, options: [.new, .initial]) { [weak self] pip, _ in
                    let possible = pip.isPictureInPicturePossible
                    Task { @MainActor [weak self] in
                        self?.isPossible = possible
                    }
                }
                activeObserver = next.observe(\.isPictureInPictureActive, options: [.new, .initial]) { [weak self] pip, _ in
                    let active = pip.isPictureInPictureActive
                    Task { @MainActor [weak self] in
                        self?.isActive = active
                        if active {
                            self?.isStartingPiP = false
                        }
                    }
                }
            }
        }
    }

    public func toggle() {
        guard let controller else { return }
        if controller.isPictureInPictureActive {
            isStartingPiP = false
            controller.stopPictureInPicture()
        } else if controller.isPictureInPicturePossible {
            isStartingPiP = true
            controller.startPictureInPicture()
        }
    }

    public func retainPlayerForPiP(
        player: AVPlayer,
        video: VideoItem,
        duration: Double = 0,
        positionSec: Double = 0,
        currentStreamURL: URL? = nil,
        currentRelayURL: URL? = nil,
        isLocalOffline: Bool = false,
        playbackRate: Float = 1.0,
        wantsPlaying: Bool = true
    ) {
        tearDownDetachedPiPObservers()
        retainedPlayer = player
        activePiPVideo = video
        retainedDuration = duration
        retainedUpstreamURL = currentStreamURL
        retainedRelayURL = currentRelayURL
        retainedIsLocalOffline = isLocalOffline
        retainedPlaybackRate = playbackRate > 0 ? playbackRate : 1.0
        retainedWantsPlaying = wantsPlaying
        let curPos = CMTimeGetSeconds(player.currentTime())
        let seedPos = (curPos.isFinite && curPos > 0.5) ? curPos : positionSec
        recoveryPolicy.resetForNewVideo(initialPositionSec: seedPos)
        recoveryPolicy.updatePosition(seedPos, duration: duration)
        if let relayURL = currentRelayURL {
            HLSLoopbackRelayServer.shared.touchContext(for: relayURL)
        }
        attachDetachedPiPObservers(to: player, video: video)
    }

    public func consumeRetainedPlayer(for video: VideoItem) -> AVPlayer? {
        guard let retainedPlayer else { return nil }
        if activePiPVideo?.playbackUrl == video.playbackUrl {
            tearDownDetachedPiPObservers()
            let handoff = retainedPlayer
            self.retainedPlayer = nil
            self.activePiPVideo = nil
            self.retainedDuration = 0
            self.retainedUpstreamURL = nil
            self.retainedRelayURL = nil
            self.retainedIsLocalOffline = false
            self.isRecoveringPiP = false
            return handoff
        }
        flushRetainedPlayerProgressIfNeeded()
        tearDownDetachedPiPObservers()
        controller?.stopPictureInPicture()
        retainedPlayer.pause()
        retainedPlayer.replaceCurrentItem(with: nil)
        self.retainedPlayer = nil
        self.activePiPVideo = nil
        self.retainedDuration = 0
        self.retainedUpstreamURL = nil
        self.retainedRelayURL = nil
        self.retainedIsLocalOffline = false
        self.isRecoveringPiP = false
        self.isStartingPiP = false
        return nil
    }

    public func stopAndReleasePiPIfNeeded() {
        flushRetainedPlayerProgressIfNeeded()
        tearDownDetachedPiPObservers()
        if controller?.isPictureInPictureActive == true {
            controller?.stopPictureInPicture()
        }
        retainedPlayer?.pause()
        retainedPlayer?.replaceCurrentItem(with: nil)
        retainedPlayer = nil
        activePiPVideo = nil
        retainedDuration = 0
        retainedUpstreamURL = nil
        retainedRelayURL = nil
        retainedIsLocalOffline = false
        isRecoveringPiP = false
        isActive = false
        isStartingPiP = false
    }

    public func detach() {
        guard controller?.isPictureInPictureActive != true && !isStartingPiP else { return }
        possibleObserver?.invalidate()
        possibleObserver = nil
        activeObserver?.invalidate()
        activeObserver = nil
        controller = nil
        isPossible = false
        isActive = false
        isStartingPiP = false
    }

    // MARK: - Detached PiP Self-Healing & Recovery

    private func attachDetachedPiPObservers(to player: AVPlayer, video: VideoItem) {
        tearDownDetachedPiPObservers()
        pipLastSavedSecond = -1

        attachCurrentItemObservers(to: player, video: video)

        pipTimeControlObserver = player.observe(\.timeControlStatus, options: [.new]) { [weak self] p, _ in
            let status = p.timeControlStatus
            let rate = p.rate
            Task { @MainActor [weak self] in
                guard let self, self.retainedPlayer === p, let activeVideo = self.activePiPVideo else { return }
                switch status {
                case .playing:
                    self.retainedWantsPlaying = true
                    if rate > 0 { self.retainedPlaybackRate = rate }
                    self.pipStallWatchdogTask?.cancel()
                    self.pipStallWatchdogTask = nil
                    self.pipStablePlayTimer?.cancel()
                    self.pipStablePlayTimer = Task { @MainActor [weak self] in
                        try? await Task.sleep(for: .seconds(PlaybackRecoveryPolicy.stablePlaybackResetSeconds))
                        guard let self, !Task.isCancelled, self.retainedPlayer?.timeControlStatus == .playing else { return }
                        self.recoveryPolicy.recordStablePlayback(elapsedSinceReady: PlaybackRecoveryPolicy.stablePlaybackResetSeconds)
                    }
                case .waitingToPlayAtSpecifiedRate:
                    self.retainedWantsPlaying = true
                    self.pipStablePlayTimer?.cancel()
                    self.pipStablePlayTimer = nil
                    let relayDead = self.retainedRelayURL.map { !HLSLoopbackRelayServer.shared.isRelayURLReachable($0) } ?? false
                    if !self.retainedIsLocalOffline && (relayDead || p.currentItem?.status == .failed || p.error != nil) {
                        self.recoveryPolicy.resetForNetworkOrUserAction()
                        self.schedulePiPRecovery(for: activeVideo, immediate: true)
                    } else if !self.retainedIsLocalOffline {
                        self.startPiPStallWatchdog(for: activeVideo, delaySeconds: 10.0)
                    }
                case .paused:
                    self.pipStablePlayTimer?.cancel()
                    self.pipStablePlayTimer = nil
                    self.pipStallWatchdogTask?.cancel()
                    self.pipStallWatchdogTask = nil
                    self.flushRetainedPlayerProgressIfNeeded()
                @unknown default:
                    break
                }
            }
        }

        let interval = CMTime(seconds: 2.0, preferredTimescale: CMTimeScale(NSEC_PER_SEC))
        pipTimeObserverToken = player.addPeriodicTimeObserver(forInterval: interval, queue: .main) { [weak self] time in
            let cur = CMTimeGetSeconds(time)
            Task { @MainActor [weak self] in
                guard let self, self.retainedPlayer === player, let activeVideo = self.activePiPVideo else { return }
                let itemDur = player.currentItem.map { CMTimeGetSeconds($0.duration) } ?? 0
                let effectiveDur = (itemDur.isFinite && itemDur > 0) ? itemDur : self.retainedDuration
                if effectiveDur.isFinite && effectiveDur > 0 {
                    self.retainedDuration = effectiveDur
                }
                if cur.isFinite && cur > 0.5 {
                    self.recoveryPolicy.updatePosition(cur, duration: effectiveDur)
                    let sec = Int(cur)
                    if sec != self.pipLastSavedSecond && effectiveDur > 5.0 {
                        self.pipLastSavedSecond = sec
                        PlaybackProgressStore.shared.updateProgress(
                            video: activeVideo,
                            positionMs: Int64(cur * 1000),
                            durationMs: Int64(effectiveDur * 1000)
                        )
                    }
                }
            }
        }

        let center = NotificationCenter.default
        let fgTok = center.addObserver(forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor [weak self] in
                await self?.handlePiPWakeOrForeground()
            }
        }
        let resignTok = center.addObserver(forName: UIApplication.willResignActiveNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.flushRetainedPlayerProgressIfNeeded()
            }
        }
        let rebindTok = center.addObserver(forName: HLSLoopbackRelayServer.didRebindPortNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self,
                      !self.retainedIsLocalOffline,
                      self.retainedRelayURL != nil,
                      let activeVideo = self.activePiPVideo else { return }
                self.recoveryPolicy.resetForNetworkOrUserAction()
                self.schedulePiPRecovery(for: activeVideo, immediate: true)
            }
        }
        let interTok = center.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] note in
            let rawType = (note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt) ?? 0
            let rawOpt = (note.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt) ?? 0
            Task { @MainActor [weak self] in
                guard let self, self.retainedPlayer != nil else { return }
                if let type = AVAudioSession.InterruptionType(rawValue: rawType) {
                    if type == .began {
                        self.flushRetainedPlayerProgressIfNeeded()
                    } else if type == .ended {
                        let shouldResume = AVAudioSession.InterruptionOptions(rawValue: rawOpt).contains(.shouldResume)
                        if shouldResume || self.retainedWantsPlaying {
                            await self.handlePiPWakeOrForeground(forceResume: true)
                        }
                    }
                }
            }
        }
        pipNotificationTokens.append(contentsOf: [fgTok, resignTok, rebindTok, interTok])

        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self] path in
            let satisfied = (path.status == .satisfied)
            Task { @MainActor [weak self] in
                guard let self else { return }
                let cameBack = satisfied && !self.pipLastNetworkSatisfied
                self.pipLastNetworkSatisfied = satisfied
                if cameBack,
                   !self.retainedIsLocalOffline,
                   let p = self.retainedPlayer,
                   let activeVideo = self.activePiPVideo,
                   (p.currentItem?.status == .failed || p.error != nil || p.timeControlStatus == .waitingToPlayAtSpecifiedRate || self.retainedWantsPlaying) {
                    self.recoveryPolicy.resetForNetworkOrUserAction()
                    self.schedulePiPRecovery(for: activeVideo, immediate: true)
                }
            }
        }
        monitor.start(queue: DispatchQueue(label: "com.aurorashelf.pip.netmonitor"))
        pipNetworkMonitor = monitor
    }

    private func attachCurrentItemObservers(to player: AVPlayer, video: VideoItem) {
        pipStatusObserver?.invalidate()
        pipStatusObserver = nil
        let center = NotificationCenter.default
        for tok in pipItemNotificationTokens {
            center.removeObserver(tok)
        }
        pipItemNotificationTokens.removeAll()
        guard let item = player.currentItem else { return }

        pipStatusObserver = item.observe(\.status, options: [.new]) { [weak self] observed, _ in
            let status = observed.status
            Task { @MainActor [weak self] in
                guard let self, self.retainedPlayer === player, self.retainedPlayer?.currentItem === observed else { return }
                if status == .failed, !self.retainedIsLocalOffline, let activeVideo = self.activePiPVideo {
                    self.schedulePiPRecovery(for: activeVideo, immediate: false)
                }
            }
        }

        let failTok = center.addObserver(forName: .AVPlayerItemFailedToPlayToEndTime, object: item, queue: .main) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self,
                      self.retainedPlayer?.currentItem === item,
                      !self.retainedIsLocalOffline,
                      let activeVideo = self.activePiPVideo else { return }
                self.schedulePiPRecovery(for: activeVideo, immediate: false)
            }
        }
        let stallTok = center.addObserver(forName: .AVPlayerItemPlaybackStalled, object: item, queue: .main) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self,
                      self.retainedPlayer?.currentItem === item,
                      !self.retainedIsLocalOffline,
                      let activeVideo = self.activePiPVideo else { return }
                self.startPiPStallWatchdog(for: activeVideo, delaySeconds: 3.5)
            }
        }
        pipItemNotificationTokens.append(contentsOf: [failTok, stallTok])
    }

    private func startPiPStallWatchdog(for video: VideoItem, delaySeconds: Double) {
        pipStallWatchdogTask?.cancel()
        pipStallWatchdogTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(delaySeconds))
            guard let self,
                  !Task.isCancelled,
                  let p = self.retainedPlayer,
                  !self.retainedIsLocalOffline,
                  self.activePiPVideo?.playbackUrl == video.playbackUrl else { return }
            if p.timeControlStatus == .waitingToPlayAtSpecifiedRate || p.currentItem?.status == .failed || p.error != nil {
                self.schedulePiPRecovery(for: video, immediate: true)
            }
        }
    }

    private func handlePiPWakeOrForeground(forceResume: Bool = false) async {
        guard let p = retainedPlayer, let activeVideo = activePiPVideo else { return }
        _ = await HLSLoopbackRelayServer.shared.ensureHealthyOnWake()
        guard !retainedIsLocalOffline else {
            if forceResume {
                try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback, options: [])
                try? AVAudioSession.sharedInstance().setActive(true)
                p.playImmediately(atRate: retainedPlaybackRate)
            }
            return
        }
        let relayBroken = retainedRelayURL.map { !HLSLoopbackRelayServer.shared.isRelayURLReachable($0) } ?? false
        if relayBroken || p.currentItem?.status == .failed || p.error != nil || p.currentItem == nil {
            recoveryPolicy.resetForNetworkOrUserAction()
            schedulePiPRecovery(for: activeVideo, immediate: true)
        } else if forceResume && retainedWantsPlaying {
            try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback, options: [])
            try? AVAudioSession.sharedInstance().setActive(true)
            p.playImmediately(atRate: retainedPlaybackRate)
        }
    }

    private func schedulePiPRecovery(for video: VideoItem, immediate: Bool) {
        guard !isRecoveringPiP, !retainedIsLocalOffline else { return }
        guard let plan = recoveryPolicy.nextRecoveryPlan(isLocalOffline: retainedIsLocalOffline) else {
            return
        }
        isRecoveringPiP = true
        pipRecoveryTask?.cancel()
        pipRecoveryTask = Task { @MainActor [weak self] in
            var shouldClearRecoveringFlag = true
            defer {
                if shouldClearRecoveringFlag {
                    self?.isRecoveringPiP = false
                }
            }
            let delay = immediate ? 0.0 : plan.delaySeconds
            if delay > 0 {
                try? await Task.sleep(for: .seconds(delay))
            }
            guard let self,
                  !Task.isCancelled,
                  let activePlayer = self.retainedPlayer,
                  self.activePiPVideo?.playbackUrl == video.playbackUrl else {
                return
            }
            _ = await HLSLoopbackRelayServer.shared.ensureHealthyOnWake()
            do {
                let result = try await VideoPreloadManager.shared.resolveFresh(
                    video: video,
                    alternateLineIndex: plan.alternateLineIndex
                )
                guard !Task.isCancelled,
                      self.retainedPlayer === activePlayer,
                      !result.isWebEmbed else { return }
                let isHLS = result.url.path.lowercased().hasSuffix(".m3u8") || result.url.absoluteString.lowercased().contains(".m3u8")
                let isTwimg = result.url.host?.lowercased().hasSuffix("twimg.com") == true
                let finalURL: URL
                let ref: String?
                let hdrs: [String: String]
                if (isHLS || isTwimg || self.retainedRelayURL != nil),
                   let relay = await HLSLoopbackRelayServer.shared.relayURL(
                       for: result.url,
                       referer: result.referer,
                       headers: result.headers,
                       isHLS: isHLS
                   ) {
                    finalURL = relay
                    ref = nil
                    hdrs = [:]
                    self.retainedRelayURL = relay
                } else {
                    finalURL = result.url
                    ref = result.referer
                    hdrs = result.headers
                    self.retainedRelayURL = nil
                }
                self.retainedUpstreamURL = result.url
                let freshItem = PlaybackRecoveryPolicy.buildPlayerItem(
                    url: finalURL,
                    referer: ref,
                    headers: hdrs,
                    forwardBufferSeconds: 25.0
                )
                let resumePos = self.recoveryPolicy.lastKnownGoodPositionSec
                let resumeRate = self.retainedPlaybackRate > 0 ? self.retainedPlaybackRate : 1.0
                try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback, options: [])
                try? AVAudioSession.sharedInstance().setActive(true)
                activePlayer.replaceCurrentItem(with: freshItem)
                self.attachCurrentItemObservers(to: activePlayer, video: video)
                if resumePos > 0.5 {
                    let cm = CMTime(seconds: resumePos, preferredTimescale: 600)
                    activePlayer.seek(to: cm, toleranceBefore: .zero, toleranceAfter: .zero) { _ in
                        Task { @MainActor in
                            if self.retainedPlayer === activePlayer && self.retainedWantsPlaying {
                                activePlayer.playImmediately(atRate: resumeRate)
                            }
                        }
                    }
                } else if self.retainedWantsPlaying {
                    activePlayer.playImmediately(atRate: resumeRate)
                }
            } catch {
                // Retry on next network/foreground event or backoff step.
                if !Task.isCancelled, self.retainedPlayer === activePlayer {
                    shouldClearRecoveringFlag = false
                    self.isRecoveringPiP = false
                    self.schedulePiPRecovery(for: video, immediate: false)
                }
            }
        }
    }

    private func tearDownDetachedPiPObservers() {
        pipRecoveryTask?.cancel()
        pipRecoveryTask = nil
        pipStallWatchdogTask?.cancel()
        pipStallWatchdogTask = nil
        pipStablePlayTimer?.cancel()
        pipStablePlayTimer = nil
        pipStatusObserver?.invalidate()
        pipStatusObserver = nil
        pipTimeControlObserver?.invalidate()
        pipTimeControlObserver = nil
        if let tok = pipTimeObserverToken, let p = retainedPlayer {
            p.removeTimeObserver(tok)
        }
        pipTimeObserverToken = nil
        for tok in pipNotificationTokens {
            NotificationCenter.default.removeObserver(tok)
        }
        pipNotificationTokens.removeAll()
        for tok in pipItemNotificationTokens {
            NotificationCenter.default.removeObserver(tok)
        }
        pipItemNotificationTokens.removeAll()
        pipNetworkMonitor?.cancel()
        pipNetworkMonitor = nil
    }

    private func flushRetainedPlayerProgressIfNeeded() {
        guard let player = retainedPlayer, let video = activePiPVideo else { return }
        let curPos = CMTimeGetSeconds(player.currentTime())
        let posSec = (curPos.isFinite && curPos > 0.5) ? curPos : recoveryPolicy.lastKnownGoodPositionSec
        let itemDur = player.currentItem.map { CMTimeGetSeconds($0.duration) } ?? 0
        let durSec = (itemDur.isFinite && itemDur > 0) ? itemDur : retainedDuration
        if posSec.isFinite && posSec > 2.0 && durSec.isFinite && durSec > 5.0 {
            if posSec >= durSec - 1.0 {
                PlaybackProgressStore.shared.markCompleted(for: video)
            } else {
                PlaybackProgressStore.shared.updateProgress(
                    video: video,
                    positionMs: Int64(posSec * 1000),
                    durationMs: Int64(durSec * 1000)
                )
                PlaybackProgressStore.shared.flushPendingPersist()
            }
        }
    }
}

// MARK: - AVPictureInPictureControllerDelegate
extension PictureInPictureManager: @preconcurrency AVPictureInPictureControllerDelegate {
    public func pictureInPictureControllerWillStartPictureInPicture(_ pictureInPictureController: AVPictureInPictureController) {
        isStartingPiP = true
    }

    public func pictureInPictureControllerDidStartPictureInPicture(_ pictureInPictureController: AVPictureInPictureController) {
        isStartingPiP = false
        isActive = true
    }

    public func pictureInPictureControllerDidStopPictureInPicture(_ pictureInPictureController: AVPictureInPictureController) {
        isStartingPiP = false
        isActive = false
        if let player = retainedPlayer {
            flushRetainedPlayerProgressIfNeeded()
            tearDownDetachedPiPObservers()
            player.pause()
            player.replaceCurrentItem(with: nil)
            retainedPlayer = nil
            activePiPVideo = nil
            retainedDuration = 0
            retainedUpstreamURL = nil
            retainedRelayURL = nil
            retainedIsLocalOffline = false
            isRecoveringPiP = false
            Task.detached(priority: .utility) {
                try? AVAudioSession.sharedInstance().setActive(false, options: [.notifyOthersOnDeactivation])
            }
        }
    }

    public func pictureInPictureController(_ pictureInPictureController: AVPictureInPictureController, failedToStartPictureInPictureWithError error: any Error) {
        isStartingPiP = false
        isActive = false
        tearDownDetachedPiPObservers()
        retainedPlayer = nil
        activePiPVideo = nil
        retainedDuration = 0
        retainedUpstreamURL = nil
        retainedRelayURL = nil
        retainedIsLocalOffline = false
        isRecoveringPiP = false
    }

    public func pictureInPictureController(
        _ pictureInPictureController: AVPictureInPictureController,
        restoreUserInterfaceForPictureInPictureStopWithCompletionHandler completionHandler: @escaping (Bool) -> Void
    ) {
        if let restore = self.onRestoreUserInterface {
            restore(completionHandler)
        } else {
            completionHandler(true)
        }
    }
}
