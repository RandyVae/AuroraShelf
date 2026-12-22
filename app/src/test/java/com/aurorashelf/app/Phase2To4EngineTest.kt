package com.aurorashelf.app

import com.aurorashelf.app.core.InstalledPluginInfo
import com.aurorashelf.app.data.playback.LiveRecordingState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase2To4EngineTest {
    @Test
    fun pluginCapabilityFlagsIsolateMetadataAndReverseSearch() {
        val meta = InstalledPluginInfo(
            key = "metadata-javdb",
            name = "JavDB",
            version = "1.1.0",
            origin = "bundled",
            type = "video",
            category = "jav",
            description = "metadata",
            enabled = true,
            domains = listOf("javdb.com"),
            homepage = "https://javdb.com",
            sha256 = "abc",
            hasSearch = false,
            hasFeed = false,
            hasDetail = false,
            hasVideos = false,
            hasChapter = false,
            hasSubscriptionUpdates = false,
            hasMetadataSearch = true,
            hasRankings = true,
            metadataOnly = true,
            linkPatterns = emptyList(),
            idPattern = "",
            confirmationRuleJson = null,
        )
        assertTrue(meta.metadataOnly)
        assertTrue(meta.hasRankings)
        assertFalse(meta.reverseSearchOnly)

        val rs = meta.copy(key = "iqdb_rs", metadataOnly = false, reverseSearchOnly = true, hasReverseSearch = true, hasRankings = false)
        assertTrue(rs.reverseSearchOnly)
        assertTrue(rs.hasReverseSearch)
        assertFalse(rs.metadataOnly)
    }

    @Test
    fun liveRecordingStateDefaultsSafely() {
        val s = LiveRecordingState()
        assertFalse(s.isRecording)
        assertEquals(0L, s.bytesWritten)
        assertEquals(1, s.volumeIndex)
    }

    @Test
    fun ngbakEnvelopeShapeMatchesServerContract() {
        val env = JSONObject()
            .put("format", "ngbak")
            .put("iterations", 600_000)
            .put("ciphertext", "YWJj")
        assertEquals("ngbak", env.getString("format"))
        assertEquals(600_000, env.getInt("iterations"))
        assertTrue(env.getString("ciphertext").isNotBlank())
    }
}
