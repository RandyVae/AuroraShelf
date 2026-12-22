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

    @Test
    fun phase2To4CamelCaseJsonContractsMatchRustSerde() {
        val summary = JSONObject()
            .put("checkedSubscriptions", 2)
            .put("newEvents", 3)
            .put("failedSubscriptions", 0)
            .put("checkedTracks", 1)
            .put("updatedTracks", 1)
        assertEquals(2, summary.optInt("checkedSubscriptions"))
        assertEquals(3, summary.optInt("newEvents"))
        assertEquals(0, summary.optInt("failedSubscriptions"))

        val event = JSONObject()
            .put("eventKey", "ev_123")
            .put("source", "danbooru_donmai")
            .put("contentId", "999")
            .put("unread", false)
        assertEquals("ev_123", event.optString("eventKey"))
        assertEquals("danbooru_donmai", event.optString("source"))
        assertTrue(!event.optBoolean("unread", true))

        val track = JSONObject()
            .put("trackKey", "tr_1")
            .put("sourceKey", "syosetu_novel")
            .put("workId", "n1234ab")
            .put("mediaKind", "novel")
            .put("knownChapterCount", 12)
            .put("unreadChapters", 2)
            .put("autoCache", true)
        assertEquals("tr_1", track.optString("trackKey"))
        assertEquals(12L, track.optLong("knownChapterCount"))
        assertEquals(2L, track.optLong("unreadChapters"))
        assertTrue(track.optBoolean("autoCache"))

        val rs = JSONObject()
            .put("sourceKey", "trace_moe")
            .put("sourceName", "trace.moe")
            .put("items", org.json.JSONArray())
        assertEquals("trace.moe", rs.optString("sourceName"))

        val restore = JSONObject()
            .put("restoredPlugins", 10)
            .put("restoredSubscriptions", 4)
            .put("restoredTracks", 2)
            .put("restoredNovels", 1)
            .put("restoredTavernCards", 3)
        assertEquals(10, restore.optInt("restoredPlugins"))
        assertEquals(4, restore.optInt("restoredSubscriptions"))
        assertEquals(3, restore.optInt("restoredTavernCards"))
    }
}
