package com.aurorashelf.app.ui

import android.view.KeyEvent
import androidx.media3.common.PlaybackException
import com.aurorashelf.app.data.playback.ResilientLoadErrorHandlingPolicy
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerKeyboardAndResilienceTest {
    @Test
    fun keyboardMapperCoversPlaybackAndGuardsTextInputAndModifiers() {
        assertEquals(PlayerKeyAction.TogglePlayPause, HardwareKeyboardMapper.map(KeyEvent.KEYCODE_SPACE))
        assertEquals(PlayerKeyAction.TogglePlayPause, HardwareKeyboardMapper.map(KeyEvent.KEYCODE_K))
        assertEquals(PlayerKeyAction.SeekRelative(-5_000L), HardwareKeyboardMapper.map(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(PlayerKeyAction.SeekRelative(5_000L), HardwareKeyboardMapper.map(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(PlayerKeyAction.SeekRelative(-10_000L), HardwareKeyboardMapper.map(KeyEvent.KEYCODE_J))
        assertEquals(PlayerKeyAction.SeekRelative(10_000L), HardwareKeyboardMapper.map(KeyEvent.KEYCODE_L))
        assertEquals(PlayerKeyAction.AdjustVolume(0.1f), HardwareKeyboardMapper.map(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(PlayerKeyAction.AdjustVolume(-0.1f), HardwareKeyboardMapper.map(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(PlayerKeyAction.ToggleMute, HardwareKeyboardMapper.map(KeyEvent.KEYCODE_M))
        assertEquals(PlayerKeyAction.ToggleFullscreen, HardwareKeyboardMapper.map(KeyEvent.KEYCODE_F))
        assertEquals(PlayerKeyAction.ExitFullscreenOrDismiss, HardwareKeyboardMapper.map(KeyEvent.KEYCODE_ESCAPE))
        assertEquals(PlayerKeyAction.TogglePip, HardwareKeyboardMapper.map(KeyEvent.KEYCODE_P))
        assertEquals(PlayerKeyAction.ToggleFillMode, HardwareKeyboardMapper.map(KeyEvent.KEYCODE_C))
        assertEquals(PlayerKeyAction.AdjustSpeed(-1), HardwareKeyboardMapper.map(KeyEvent.KEYCODE_LEFT_BRACKET))
        assertEquals(PlayerKeyAction.AdjustSpeed(1), HardwareKeyboardMapper.map(KeyEvent.KEYCODE_RIGHT_BRACKET))
        assertEquals(PlayerKeyAction.NextEpisode, HardwareKeyboardMapper.map(KeyEvent.KEYCODE_N))
        assertEquals(PlayerKeyAction.SeekFraction(0.5f), HardwareKeyboardMapper.map(KeyEvent.KEYCODE_5))

        // Guards
        assertNull(HardwareKeyboardMapper.map(KeyEvent.KEYCODE_SPACE, isTextInputFocused = true))
        assertNull(HardwareKeyboardMapper.map(KeyEvent.KEYCODE_F, isCtrlOrMetaPressed = true))
        assertNull(HardwareKeyboardMapper.map(KeyEvent.KEYCODE_M, isAltPressed = true))
        assertNull(HardwareKeyboardMapper.map(KeyEvent.KEYCODE_SPACE, isPlayerActive = false))
    }

    @Test
    fun recoveryControllerPreservesPositionAndResetsAfterStablePlayback() {
        val controller = PlaybackRecoveryController(maxAttempts = 4)
        controller.updatePosition(84_500L, 300_000L)
        controller.updatePosition(0L, 0L)
        assertEquals(84_500L, controller.lastKnownGoodPositionMs)
        assertEquals(300_000L, controller.lastKnownDurationMs)

        assertNull(controller.nextRecoveryPlan(isLocalOffline = true))

        val p0 = controller.nextRecoveryPlan(isLocalOffline = false)
        val p1 = controller.nextRecoveryPlan(isLocalOffline = false)
        val p2 = controller.nextRecoveryPlan(isLocalOffline = false)
        val p3 = controller.nextRecoveryPlan(isLocalOffline = false)
        val p4 = controller.nextRecoveryPlan(isLocalOffline = false)
        assertNotNull(p0)
        assertEquals(0L, p0?.delayMs)
        assertEquals(1_500L, p1?.delayMs)
        assertEquals(1, p2?.alternateLineIndex)
        assertEquals(7_000L, p3?.delayMs)
        assertNull(p4)

        controller.recordStablePlayback(4_999L)
        assertEquals(4, controller.attemptCount)
        controller.recordStablePlayback(5_000L)
        assertEquals(0, controller.attemptCount)
    }

    @Test
    fun resilientLoadErrorPolicyRetriesDnsConnectEofAndTimeout() {
        assertTrue(ResilientLoadErrorHandlingPolicy.isRecoverablePlayerErrorCode(PlaybackException.ERROR_CODE_TIMEOUT))
        assertTrue(ResilientLoadErrorHandlingPolicy.isRecoverablePlayerErrorCode(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW))
        assertTrue(ResilientLoadErrorHandlingPolicy.isRetryableCause(UnknownHostException("offline")))
        assertTrue(ResilientLoadErrorHandlingPolicy.isRetryableCause(ConnectException("refused")))
        assertTrue(ResilientLoadErrorHandlingPolicy.isRetryableCause(EOFException("dropped")))

        assertEquals(1_000L, ResilientLoadErrorHandlingPolicy.retryDelayMsFor(IOException(UnknownHostException("dns failed")), 1))
        assertEquals(2_000L, ResilientLoadErrorHandlingPolicy.retryDelayMsFor(IOException(ConnectException("refused")), 2))
        assertEquals(5_000L, ResilientLoadErrorHandlingPolicy.retryDelayMsFor(EOFException("dropped"), 4))
        assertNull(ResilientLoadErrorHandlingPolicy.retryDelayMsFor(IOException("non-transient"), 1))
    }
}
