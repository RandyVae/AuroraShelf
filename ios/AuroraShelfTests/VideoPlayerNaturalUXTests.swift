import XCTest
import UIKit
@testable import AuroraShelf

@MainActor
final class VideoPlayerNaturalUXTests: XCTestCase {

    override func tearDown() {
        MainActor.assumeIsolated {
            PlayerOrientationCoordinator.shared.resetToPortraitIfNeeded()
        }
        super.tearDown()
    }

    func testAspectClassificationAndFullscreenDirection() {
        let wideAspect = VideoAspectProfile.resolvedAspectRatio(
            presentationSize: CGSize(width: 1920, height: 1080)
        )
        XCTAssertEqual(VideoAspectProfile.kind(forAspect: wideAspect), .landscape)
        XCTAssertTrue(
            VideoAspectProfile.prefersLandscapeFullscreen(aspectRatio: wideAspect, idiom: .phone),
            "16:9 横屏视频在 iPhone 点击全屏时必须自动进入横屏全屏"
        )
        XCTAssertFalse(
            VideoAspectProfile.prefersLandscapeFullscreen(aspectRatio: wideAspect, idiom: .pad),
            "iPad 遵循四向自然重力旋转，不强制锁死单一方向"
        )

        let verticalAspect = VideoAspectProfile.resolvedAspectRatio(
            presentationSize: CGSize(width: 1080, height: 1920)
        )
        XCTAssertEqual(VideoAspectProfile.kind(forAspect: verticalAspect), .portrait)
        XCTAssertFalse(
            VideoAspectProfile.prefersLandscapeFullscreen(aspectRatio: verticalAspect, idiom: .phone),
            "9:16 竖屏短剧在 iPhone 点击全屏时必须保持竖屏满铺，绝不横转留黑边"
        )

        let squareAspect = VideoAspectProfile.resolvedAspectRatio(
            presentationSize: CGSize(width: 1080, height: 1080)
        )
        XCTAssertEqual(VideoAspectProfile.kind(forAspect: squareAspect), .square)
        XCTAssertFalse(
            VideoAspectProfile.prefersLandscapeFullscreen(aspectRatio: squareAspect, idiom: .phone)
        )

        // 首帧未解码前的源特征预判
        let shortDramaFallback = VideoAspectProfile.resolvedAspectRatio(
            presentationSize: .zero,
            sourceName: "黄果短剧"
        )
        XCTAssertEqual(shortDramaFallback, 9.0 / 16.0, accuracy: 0.001)

        let movieFallback = VideoAspectProfile.resolvedAspectRatio(
            presentationSize: .zero,
            sourceName: "华视影院"
        )
        XCTAssertEqual(movieFallback, 16.0 / 9.0, accuracy: 0.001)
    }

    func testInlineStageHeightAdaptsAcrossFormFactorsAndCollapsesOnScroll() {
        let phoneSize = CGSize(width: 393, height: 852)
        let safeTop: CGFloat = 59

        let wideHeight = VideoAspectProfile.inlineContainerHeight(
            screenSize: phoneSize,
            playerColumnWidth: phoneSize.width,
            safeTop: safeTop,
            aspectRatio: 16.0 / 9.0,
            collapseProgress: 0,
            idiom: .phone,
            isSplitMode: false
        )
        XCTAssertEqual(wideHeight, 393.0 * 9.0 / 16.0 + safeTop, accuracy: 0.5)

        let portraitExpanded = VideoAspectProfile.inlineContainerHeight(
            screenSize: phoneSize,
            playerColumnWidth: phoneSize.width,
            safeTop: safeTop,
            aspectRatio: 9.0 / 16.0,
            collapseProgress: 0,
            idiom: .phone,
            isSplitMode: false
        )
        XCTAssertGreaterThan(portraitExpanded, wideHeight + 180, "竖屏视频在二级页初始应显著撑高舞台消除邮票黑边")

        let portraitCollapsed = VideoAspectProfile.inlineContainerHeight(
            screenSize: phoneSize,
            playerColumnWidth: phoneSize.width,
            safeTop: safeTop,
            aspectRatio: 9.0 / 16.0,
            collapseProgress: 1.0,
            idiom: .phone,
            isSplitMode: false
        )
        XCTAssertEqual(portraitCollapsed, wideHeight, accuracy: 0.5, "向上滑动列表到底时应平滑收折回 16:9 紧凑吸顶高度")

        // iPhone Duo 外屏折叠态（466×678）：确保竖片展开后仍为下方标题与胶囊工具栏留足至少 280pt 可视空间
        let duoFolded = CGSize(width: 466, height: 678)
        let duoPortraitHeight = VideoAspectProfile.inlineContainerHeight(
            screenSize: duoFolded,
            playerColumnWidth: duoFolded.width,
            safeTop: 59,
            aspectRatio: 9.0 / 16.0,
            collapseProgress: 0,
            idiom: .phone,
            isSplitMode: false
        )
        XCTAssertLessThanOrEqual(duoPortraitHeight, duoFolded.height - 280, "Duo 折叠屏外屏竖片高度不得遮没下方标题与操作胶囊")
    }

    func testYouTubeGravityStateMachineManualAndPhysicalTransitions() {
        var machine = PlayerGravityRotationStateMachine()

        // 1. 用户竖握手机手动点击 16:9 视频的「全屏」按钮：进入横屏全屏，且因手机尚未横握不会立即误退回竖屏
        machine.enterFullscreen(preferLandscape: true, triggeredByGravity: false)
        XCTAssertTrue(machine.isFullScreen)
        XCTAssertTrue(machine.isLandscapeLocked)
        XCTAssertFalse(machine.hasAlignedWithPhysicalLandscape)
        XCTAssertEqual(
            machine.handleDeviceOrientation(.portrait, videoKind: .landscape, idiom: .phone),
            .none,
            "竖握手动点全屏后，不能因为设备仍处于竖握姿态而立刻弹回二级页"
        )

        // 2. 用户随后把手机横过来观看，再竖回手机 -> 自动顺滑退出全屏回到二级页
        XCTAssertEqual(
            machine.handleDeviceOrientation(.landscapeLeft, videoKind: .landscape, idiom: .phone),
            .none
        )
        XCTAssertTrue(machine.hasAlignedWithPhysicalLandscape)
        XCTAssertEqual(
            machine.handleDeviceOrientation(.portrait, videoKind: .landscape, idiom: .phone),
            .exitToInlinePortrait
        )
        XCTAssertFalse(machine.isFullScreen)
        XCTAssertFalse(machine.isLandscapeLocked)

        // 3. 二级页内嵌播放横屏片时，直接把手机横握 -> 自动进横屏全屏；竖回 -> 自动退回二级页
        XCTAssertEqual(
            machine.handleDeviceOrientation(.landscapeRight, videoKind: .landscape, idiom: .phone),
            .enterLandscapeFullscreen
        )
        XCTAssertTrue(machine.isFullScreen)
        XCTAssertTrue(machine.isLandscapeLocked)
        XCTAssertEqual(
            machine.handleDeviceOrientation(.portrait, videoKind: .landscape, idiom: .phone),
            .exitToInlinePortrait
        )

        // 4. 二级页播放 9:16 竖屏短剧时横倾手机 -> 不自动强切横屏全屏
        XCTAssertEqual(
            machine.handleDeviceOrientation(.landscapeLeft, videoKind: .portrait, idiom: .phone),
            .none
        )
    }

    func testPlayerOrientationCoordinatorSupportsBidirectionalLandscapeAndReset() {
        let coordinator = PlayerOrientationCoordinator.shared
        coordinator.resetToPortraitIfNeeded()
        XCTAssertEqual(coordinator.supportedInterfaceOrientations(for: .phone), .portrait)
        XCTAssertEqual(coordinator.supportedInterfaceOrientations(for: .pad), .all)

        coordinator.applyPhoneOrientation(landscape: true)
        if UIDevice.current.userInterfaceIdiom != .pad {
            let mask = coordinator.supportedInterfaceOrientations(for: .phone)
            XCTAssertTrue(mask.contains(.landscapeLeft) && mask.contains(.landscapeRight), "横屏全屏必须同时放行左右双向横屏，杜绝反向横握倒置 180°")
        }

        coordinator.resetToPortraitIfNeeded()
        XCTAssertEqual(coordinator.supportedInterfaceOrientations(for: .phone), .portrait)
    }

    func testHardwareKeyboardMapperRoutesAcrossVideoLiveComicAndGuardsTextInput() {
        let sampleVideo = VideoItem(
            id: "v1",
            title: "Test",
            subtitle: "",
            coverUrl: "",
            playbackUrl: "https://example.com/v1",
            duration: "10:00",
            rating: "",
            tags: [],
            category: "all",
            isTop10: false,
            rankNumber: nil,
            sourceName: "test"
        )
        let sampleLive = LiveStreamItem(
            id: "l1",
            sourceID: "hornystudents",
            username: "live1",
            title: "Live",
            roomUrl: "https://example.com/live/1",
            avatarUrl: "",
            snapshotUrl: "",
            viewCount: 10
        )
        let sampleComic = ComicItem(
            id: "c1",
            sourceId: "jm",
            title: "Comic",
            author: "A",
            coverUrl: "",
            category: "all",
            tags: [],
            chapters: []
        )

        // Video route shortcuts
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardSpacebar, input: " ", modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .togglePlayPause)
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardK, input: "k", modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .togglePlayPause)
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardLeftArrow, input: UIKeyCommand.inputLeftArrow, modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .seekRelative(-5))
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardRightArrow, input: UIKeyCommand.inputRightArrow, modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .seekRelative(5))
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardJ, input: "j", modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .seekRelative(-10))
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardL, input: "l", modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .seekRelative(10))
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardUpArrow, input: UIKeyCommand.inputUpArrow, modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .adjustVolume(0.1))
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardDownArrow, input: UIKeyCommand.inputDownArrow, modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .adjustVolume(-0.1))
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardF, input: "f", modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .toggleFullScreen)
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardM, input: "m", modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .toggleMute)
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardEscape, input: UIKeyCommand.inputEscape, modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .exitFullscreenOrDismiss)
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardP, input: "p", modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .togglePiP)
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardP, input: "P", modifiers: [.shift], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .previousEpisode)
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardN, input: "n", modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .nextEpisode)
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardC, input: "c", modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .toggleFillMode)
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardOpenBracket, input: "[", modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .adjustSpeed(-1))
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardCloseBracket, input: "]", modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .adjustSpeed(1))
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboard5, input: "5", modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false), .seekFraction(0.5))

        // Guards: text input, modal, Command/Control modifiers
        XCTAssertNil(HardwareKeyboardMapper.map(keyCode: .keyboardSpacebar, input: " ", modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: true, hasPresentedModal: false))
        XCTAssertNil(HardwareKeyboardMapper.map(keyCode: .keyboardF, input: "f", modifiers: [], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: true))
        XCTAssertNil(HardwareKeyboardMapper.map(keyCode: .keyboardF, input: "f", modifiers: [.command], activeRoute: .video(sampleVideo), isTextInputActive: false, hasPresentedModal: false))

        // Live route
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardSpacebar, input: " ", modifiers: [], activeRoute: .live(stream: sampleLive, relatedStreams: []), isTextInputActive: false, hasPresentedModal: false), .togglePlayPause)
        XCTAssertNil(HardwareKeyboardMapper.map(keyCode: .keyboardRightArrow, input: UIKeyCommand.inputRightArrow, modifiers: [], activeRoute: .live(stream: sampleLive, relatedStreams: []), isTextInputActive: false, hasPresentedModal: false))

        // Comic route
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardRightArrow, input: UIKeyCommand.inputRightArrow, modifiers: [], activeRoute: .comic(sampleComic, initialChapterIndex: 0), isTextInputActive: false, hasPresentedModal: false), .comicNextPage)
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardLeftArrow, input: UIKeyCommand.inputLeftArrow, modifiers: [], activeRoute: .comic(sampleComic, initialChapterIndex: 0), isTextInputActive: false, hasPresentedModal: false), .comicPreviousPage)

        // Game route: never hijack WASD/Space/Arrows, only Escape
        XCTAssertNil(HardwareKeyboardMapper.map(keyCode: .keyboardSpacebar, input: " ", modifiers: [], activeRoute: .game, isTextInputActive: false, hasPresentedModal: false))
        XCTAssertEqual(HardwareKeyboardMapper.map(keyCode: .keyboardEscape, input: UIKeyCommand.inputEscape, modifiers: [], activeRoute: .game, isTextInputActive: false, hasPresentedModal: false), .exitFullscreenOrDismiss)
    }

    func testPlaybackRecoveryPolicyAndSignedURLTTL() {
        var policy = PlaybackRecoveryPolicy(maxAttempts: 4)
        policy.updatePosition(125.4, duration: 600.0)
        // Transient zero reading during item swap must never erase valid resume position.
        policy.updatePosition(0.0, duration: 0.0)
        XCTAssertEqual(policy.lastKnownGoodPositionSec, 125.4, accuracy: 0.01)
        XCTAssertEqual(policy.lastKnownDurationSec, 600.0, accuracy: 0.01)

        // Local offline files must never trigger network re-resolution loops.
        XCTAssertNil(policy.nextRecoveryPlan(isLocalOffline: true))

        let p0 = policy.nextRecoveryPlan(isLocalOffline: false)
        let p1 = policy.nextRecoveryPlan(isLocalOffline: false)
        let p2 = policy.nextRecoveryPlan(isLocalOffline: false)
        let p3 = policy.nextRecoveryPlan(isLocalOffline: false)
        let p4 = policy.nextRecoveryPlan(isLocalOffline: false)
        XCTAssertEqual(p0?.attemptIndex, 0)
        XCTAssertEqual(p0?.delaySeconds, 0.0)
        XCTAssertEqual(p1?.delaySeconds, 1.5)
        XCTAssertEqual(p2?.alternateLineIndex, 1)
        XCTAssertEqual(p3?.delaySeconds, 7.0)
        XCTAssertNil(p4)

        // Stable playback >= 5s resets recovery budget cleanly.
        policy.recordStablePlayback(elapsedSinceReady: 4.9)
        XCTAssertEqual(policy.attemptCount, 4)
        policy.recordStablePlayback(elapsedSinceReady: 5.0)
        XCTAssertEqual(policy.attemptCount, 0)

        // Signed URL TTL tightening vs standard remote URLs
        let penny = PlaybackSourceResult(url: URL(string: "https://huavod.com/link/penny-abc.m3u8")!, referer: nil, title: "Penny")
        let signed = PlaybackSourceResult(url: URL(string: "https://cdn.example.com/v.m3u8?token=xyz&expires=999")!, referer: nil, title: "Signed")
        let plain = PlaybackSourceResult(url: URL(string: "https://cdn.example.com/v.mp4")!, referer: nil, title: "Plain")
        XCTAssertEqual(VideoPreloadManager.shared.effectiveTTL(for: penny, requestedTTL: nil), 90)
        XCTAssertEqual(VideoPreloadManager.shared.effectiveTTL(for: signed, requestedTTL: nil), 300)
        XCTAssertEqual(VideoPreloadManager.shared.effectiveTTL(for: plain, requestedTTL: nil), 900)

        // Dead loopback relay URL detection
        XCTAssertFalse(HLSLoopbackRelayServer.shared.isRelayURLReachable(URL(string: "http://127.0.0.1:1/playlist?t=dead")!))
        XCTAssertTrue(HLSLoopbackRelayServer.shared.isRelayURLReachable(URL(string: "https://cdn.example.com/video.mp4")!))
    }
}
