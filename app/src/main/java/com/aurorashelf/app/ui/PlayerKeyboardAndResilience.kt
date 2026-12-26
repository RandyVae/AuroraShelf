package com.aurorashelf.app.ui

import android.view.KeyEvent

/**
 * Pure-logic hardware keyboard action definitions shared by Android tablets/foldables/desktop windows.
 */
internal sealed interface PlayerKeyAction {
    data object TogglePlayPause : PlayerKeyAction
    data class SeekRelative(val deltaMs: Long) : PlayerKeyAction
    data class SeekFraction(val fraction: Float) : PlayerKeyAction
    data class AdjustVolume(val delta: Float) : PlayerKeyAction
    data object ToggleMute : PlayerKeyAction
    data object ToggleFullscreen : PlayerKeyAction
    data object ExitFullscreenOrDismiss : PlayerKeyAction
    data object TogglePip : PlayerKeyAction
    data object ToggleFillMode : PlayerKeyAction
    data class AdjustSpeed(val step: Int) : PlayerKeyAction
    data object NextEpisode : PlayerKeyAction
    data class SpeedBoost(val active: Boolean) : PlayerKeyAction
}

internal object HardwareKeyboardMapper {
    val supportedSpeedSteps: List<Float> = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

    fun map(
        keyCode: Int,
        isShiftPressed: Boolean = false,
        isCtrlOrMetaPressed: Boolean = false,
        isAltPressed: Boolean = false,
        isPlayerActive: Boolean = true,
        isTextInputFocused: Boolean = false,
    ): PlayerKeyAction? {
        if (!isPlayerActive || isTextInputFocused) return null
        if (isCtrlOrMetaPressed || isAltPressed) return null

        return when (keyCode) {
            KeyEvent.KEYCODE_ESCAPE -> PlayerKeyAction.ExitFullscreenOrDismiss
            KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            -> if (!isShiftPressed) PlayerKeyAction.TogglePlayPause else null
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_K,
            -> PlayerKeyAction.TogglePlayPause
            KeyEvent.KEYCODE_DPAD_LEFT -> PlayerKeyAction.SeekRelative(-5_000L)
            KeyEvent.KEYCODE_DPAD_RIGHT -> PlayerKeyAction.SeekRelative(5_000L)
            KeyEvent.KEYCODE_J,
            KeyEvent.KEYCODE_MEDIA_REWIND,
            -> PlayerKeyAction.SeekRelative(-10_000L)
            KeyEvent.KEYCODE_L,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            -> PlayerKeyAction.SeekRelative(10_000L)
            KeyEvent.KEYCODE_DPAD_UP -> PlayerKeyAction.AdjustVolume(0.1f)
            KeyEvent.KEYCODE_DPAD_DOWN -> PlayerKeyAction.AdjustVolume(-0.1f)
            KeyEvent.KEYCODE_M -> PlayerKeyAction.ToggleMute
            KeyEvent.KEYCODE_F -> PlayerKeyAction.ToggleFullscreen
            KeyEvent.KEYCODE_P -> if (!isShiftPressed) PlayerKeyAction.TogglePip else null
            KeyEvent.KEYCODE_C -> PlayerKeyAction.ToggleFillMode
            KeyEvent.KEYCODE_LEFT_BRACKET,
            KeyEvent.KEYCODE_COMMA,
            -> PlayerKeyAction.AdjustSpeed(-1)
            KeyEvent.KEYCODE_RIGHT_BRACKET,
            KeyEvent.KEYCODE_PERIOD,
            -> PlayerKeyAction.AdjustSpeed(1)
            KeyEvent.KEYCODE_N -> PlayerKeyAction.NextEpisode
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                if (isShiftPressed) null
                else PlayerKeyAction.SeekFraction((keyCode - KeyEvent.KEYCODE_0) / 10f)
            }
            else -> null
        }
    }
}

/**
 * Pure-logic recovery controller mirroring iOS `PlaybackRecoveryPolicy` for weak networks,
 * PiP interruptions, sleep/wake socket drops, and expired signed URLs.
 */
internal class PlaybackRecoveryController(
    val maxAttempts: Int = 4,
) {
    var attemptCount: Int = 0
        private set
    var lastKnownGoodPositionMs: Long = 0L
        private set
    var lastKnownDurationMs: Long = 0L
        private set

    fun updatePosition(positionMs: Long, durationMs: Long = 0L) {
        if (positionMs > 500L) {
            lastKnownGoodPositionMs = positionMs
        } else if (lastKnownGoodPositionMs <= 0L && positionMs >= 0L) {
            lastKnownGoodPositionMs = positionMs
        }
        if (durationMs > 0L) {
            lastKnownDurationMs = durationMs
        }
    }

    fun resetForNewVideo(initialPositionMs: Long = 0L) {
        attemptCount = 0
        lastKnownGoodPositionMs = initialPositionMs.coerceAtLeast(0L)
        lastKnownDurationMs = 0L
    }

    fun recordStablePlayback(elapsedMs: Long) {
        if (elapsedMs >= STABLE_PLAYBACK_RESET_MS) {
            attemptCount = 0
        }
    }

    fun resetForNetworkOrUserAction() {
        attemptCount = 0
    }

    fun nextRecoveryPlan(isLocalOffline: Boolean): RecoveryPlan? {
        if (isLocalOffline || attemptCount >= maxAttempts) return null
        val index = attemptCount
        attemptCount += 1
        val delayMs = BACKOFF_MS[index.coerceAtMost(BACKOFF_MS.lastIndex)]
        val altLine = (index - 1).coerceAtLeast(0)
        return RecoveryPlan(attemptIndex = index, delayMs = delayMs, alternateLineIndex = altLine)
    }

    data class RecoveryPlan(
        val attemptIndex: Int,
        val delayMs: Long,
        val alternateLineIndex: Int,
    )

    companion object {
        const val STABLE_PLAYBACK_RESET_MS = 5_000L
        val BACKOFF_MS = longArrayOf(0L, 1_500L, 3_500L, 7_000L)
    }
}
