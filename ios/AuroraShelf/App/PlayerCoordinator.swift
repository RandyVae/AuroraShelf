import Observation
import SwiftUI
#if canImport(UIKit)
import UIKit
#endif

public enum AppImmersiveRoute: Hashable {
    case video(VideoItem)
    case live(stream: LiveStreamItem, relatedStreams: [LiveStreamItem])
    case comic(ComicItem, initialChapterIndex: Int, restoreProgress: Bool = true)
    case forumPost(ForumPostItem)
    case game
}

public enum PlayerKeyAction: Equatable, Sendable {
    case togglePlayPause
    case seekRelative(Double)
    case seekFraction(Double)
    case adjustVolume(Float)
    case toggleMute
    case toggleFullScreen
    case exitFullscreenOrDismiss
    case togglePiP
    case toggleFillMode
    case adjustSpeed(Int)
    case nextEpisode
    case previousEpisode
    case speedBoost(Bool)
    case comicNextPage
    case comicPreviousPage
}

public struct KeyEventPacket: Equatable, Sendable {
    public let id: UInt64
    public let action: PlayerKeyAction
}

/// Pure-logic hardware keyboard mapper so routing stays deterministic and 100% unit-testable.
public enum HardwareKeyboardMapper {
    #if canImport(UIKit)
    public static func map(
        keyCode: UIKeyboardHIDUsage,
        input: String,
        modifiers: UIKeyModifierFlags,
        activeRoute: AppImmersiveRoute?,
        isTextInputActive: Bool,
        hasPresentedModal: Bool
    ) -> PlayerKeyAction? {
        guard !isTextInputActive, !hasPresentedModal, let route = activeRoute else {
            return nil
        }
        // System/Menu Bar chords belong to AuroraAppCommands or OS shortcuts.
        if modifiers.contains(.command) || modifiers.contains(.control) || modifiers.contains(.alternate) {
            return nil
        }
        let lower = input.lowercased()
        let isShift = modifiers.contains(.shift)

        if keyCode == .keyboardEscape || input == UIKeyCommand.inputEscape {
            return .exitFullscreenOrDismiss
        }

        switch route {
        case .video:
            if keyCode == .keyboardSpacebar || input == " " {
                return isShift ? nil : .togglePlayPause
            }
            if keyCode == .keyboardLeftArrow || input == UIKeyCommand.inputLeftArrow {
                return .seekRelative(-5)
            }
            if keyCode == .keyboardRightArrow || input == UIKeyCommand.inputRightArrow {
                return .seekRelative(5)
            }
            if keyCode == .keyboardUpArrow || input == UIKeyCommand.inputUpArrow {
                return .adjustVolume(0.1)
            }
            if keyCode == .keyboardDownArrow || input == UIKeyCommand.inputDownArrow {
                return .adjustVolume(-0.1)
            }
            switch lower {
            case "k": return .togglePlayPause
            case "j": return .seekRelative(-10)
            case "l": return .seekRelative(10)
            case "m": return .toggleMute
            case "f": return .toggleFullScreen
            case "p": return isShift ? .previousEpisode : .togglePiP
            case "n": return .nextEpisode
            case "c": return .toggleFillMode
            case "[", "<", ",": return .adjustSpeed(-1)
            case "]", ">", ".": return .adjustSpeed(1)
            default:
                if !isShift, lower.count == 1, let digit = Int(lower), (0...9).contains(digit) {
                    return .seekFraction(Double(digit) / 10.0)
                }
                return nil
            }

        case .live:
            if keyCode == .keyboardSpacebar || input == " " {
                return .togglePlayPause
            }
            if keyCode == .keyboardUpArrow || input == UIKeyCommand.inputUpArrow {
                return .adjustVolume(0.1)
            }
            if keyCode == .keyboardDownArrow || input == UIKeyCommand.inputDownArrow {
                return .adjustVolume(-0.1)
            }
            switch lower {
            case "k": return .togglePlayPause
            case "m": return .toggleMute
            case "f": return .toggleFullScreen
            case "c": return .toggleFillMode
            default: return nil
            }

        case .comic:
            if keyCode == .keyboardRightArrow || input == UIKeyCommand.inputRightArrow ||
                keyCode == .keyboardDownArrow || input == UIKeyCommand.inputDownArrow ||
                keyCode == .keyboardSpacebar || input == " " {
                return .comicNextPage
            }
            if keyCode == .keyboardLeftArrow || input == UIKeyCommand.inputLeftArrow ||
                keyCode == .keyboardUpArrow || input == UIKeyCommand.inputUpArrow {
                return .comicPreviousPage
            }
            return nil

        case .forumPost, .game:
            // Only Escape is handled so HTML5 game controls are never hijacked.
            return nil
        }
    }
    #endif
}

/// 全局播放与沉浸式详情路由协调器：唯一持有并管理超越 TabView/Sidebar 的全屏播放与阅读页
@Observable
@MainActor
public final class PlayerCoordinator {
    public static let shared = PlayerCoordinator()

    public var activeRoute: AppImmersiveRoute?
    public var requestedTab: MainTab?
    public var requestedSearchQuery: String?
    public var requestedSearchScope: String?
    public var openSearchTrigger: Int = 0
    public var openWatchlistTrigger: Int = 0
    public var refreshActiveTabTrigger: Int = 0
    public var togglePlayPauseTrigger: Int = 0
    public var toggleFullScreenTrigger: Int = 0
    @ObservationIgnored private var nextKeyEventID: UInt64 = 0
    public var latestKeyEvent: KeyEventPacket?

    public var activeVideo: VideoItem? {
        get {
            if case .video(let video) = activeRoute {
                return video
            }
            return nil
        }
        set {
            activeRoute = newValue.map { .video($0) }
        }
    }

    public init() {}

    public func play(_ video: VideoItem) {
        activeRoute = .video(video)
    }

    public func openLive(_ stream: LiveStreamItem, relatedStreams: [LiveStreamItem] = []) {
        activeRoute = .live(stream: stream, relatedStreams: relatedStreams)
    }

    public func openComic(_ comic: ComicItem, initialChapterIndex: Int = 0, restoreProgress: Bool = true) {
        activeRoute = .comic(comic, initialChapterIndex: max(0, initialChapterIndex), restoreProgress: restoreProgress)
    }

    public func openForumPost(_ post: ForumPostItem) {
        activeRoute = .forumPost(post)
    }

    public func openGame() {
        activeRoute = .game
    }

    public func dismiss() {
        activeRoute = nil
    }

    public func switchTab(_ tab: MainTab) {
        activeRoute = nil
        requestedTab = tab
    }

    public func openSearch(query: String = "", scopeRawValue: String? = nil) {
        activeRoute = nil
        requestedSearchQuery = query
        requestedSearchScope = scopeRawValue
        openSearchTrigger &+= 1
    }

    public func openWatchlist() {
        activeRoute = nil
        requestedTab = .profile
        openWatchlistTrigger &+= 1
    }

    public func triggerRefreshActiveTab() {
        refreshActiveTabTrigger &+= 1
    }

    public func triggerPlayPause() {
        togglePlayPauseTrigger &+= 1
        dispatchKeyAction(.togglePlayPause)
    }

    public func triggerToggleFullScreen() {
        toggleFullScreenTrigger &+= 1
        dispatchKeyAction(.toggleFullScreen)
    }

    public func dispatchKeyAction(_ action: PlayerKeyAction) {
        nextKeyEventID &+= 1
        latestKeyEvent = KeyEventPacket(id: nextKeyEventID, action: action)
    }
}
