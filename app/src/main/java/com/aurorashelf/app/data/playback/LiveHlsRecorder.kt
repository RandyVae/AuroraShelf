package com.aurorashelf.app.data.playback

import android.content.Context
import com.aurorashelf.app.core.AuroraCoreManager
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

data class LiveRecordingFile(
    val name: String,
    val absolutePath: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
)

data class LiveRecordingState(
    val isRecording: Boolean = false,
    val title: String = "",
    val bytesWritten: Long = 0L,
    val volumeIndex: Int = 1,
    val statusMessage: String? = null,
)

object LiveHlsRecorder {
    private const val MAX_VOLUME_BYTES = 250L * 1024L * 1024L
    private const val DIR_NAME = "live_recordings"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    private var job: Job? = null

    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(LiveRecordingState())
    val state: StateFlow<LiveRecordingState> = _state.asStateFlow()

    fun recordingsDir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }

    fun listRecordings(context: Context): List<LiveRecordingFile> {
        val root = recordingsDir(context)
        return root.listFiles()
            .orEmpty()
            .filter { it.isFile && (it.name.endsWith(".ts") || it.name.endsWith(".m4s")) }
            .sortedByDescending { it.lastModified() }
            .map {
                LiveRecordingFile(
                    name = it.name,
                    absolutePath = it.absolutePath,
                    sizeBytes = it.length(),
                    lastModifiedMs = it.lastModified(),
                )
            }
    }

    fun deleteRecording(path: String): Boolean = runCatching { File(path).delete() }.getOrDefault(false)

    fun start(context: Context, title: String, playlistUrl: String, headers: Map<String, String> = emptyMap()) {
        if (!playlistUrl.startsWith("https://", ignoreCase = true)) {
            _state.value = LiveRecordingState(statusMessage = "仅支持录制 HTTPS HLS 流")
            return
        }
        if (!running.compareAndSet(false, true)) return
        val safeTitle = title.replace(Regex("[^A-Za-z0-9_\\-\\u4e00-\\u9fff]+"), "_").take(36).ifBlank { "live" }
        val stamp = System.currentTimeMillis()
        val dir = recordingsDir(context)

        job = scope.launch {
            val seenSegments = LinkedHashSet<String>()
            var volume = 1
            var volumeBytes = 0L
            var totalBytes = 0L
            var currentFile = File(dir, "${safeTitle}_${stamp}_part${volume}.ts")
            var out: FileOutputStream? = null
            _state.value = LiveRecordingState(isRecording = true, title = title, volumeIndex = volume, statusMessage = "录制中")
            try {
                out = FileOutputStream(currentFile, true)
                var activeUrl = playlistUrl
                while (running.get()) {
                    val req = Request.Builder().url(activeUrl).apply {
                        headers.forEach { (k, v) -> header(k, v) }
                    }.build()
                    val m3u8 = runCatching {
                        http.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
                    }.getOrDefault("")
                    if (m3u8.isNotBlank()) {
                        val parsedRaw = AuroraCoreManager.parseHlsMediaPlaylistJson(activeUrl, m3u8)
                        val parsed = runCatching { JSONObject(parsedRaw) }.getOrNull()
                        val variant = parsed?.optString("variant_url").orEmpty()
                        if (variant.startsWith("https://")) {
                            activeUrl = variant
                            continue
                        }
                        val segs = parsed?.optJSONArray("segments")
                        var waitMs = ((parsed?.optDouble("target_duration_sec", 4.0) ?: 4.0) * 800.0).toLong().coerceIn(1500L, 6000L)
                        if (segs != null) {
                            for (i in 0 until segs.length()) {
                                if (!running.get()) break
                                val seg = segs.optJSONObject(i) ?: continue
                                val segUrl = seg.optString("url")
                                if (segUrl.isBlank() || !seenSegments.add(segUrl)) continue
                                if (seenSegments.size > 400) {
                                    val first = seenSegments.first()
                                    seenSegments.remove(first)
                                }
                                val segReq = Request.Builder().url(segUrl).apply {
                                    headers.forEach { (k, v) -> header(k, v) }
                                }.build()
                                val bytes = runCatching {
                                    http.newCall(segReq).execute().use { r -> if (r.isSuccessful) r.body?.bytes() else null }
                                }.getOrNull() ?: continue
                                if (volumeBytes + bytes.size > MAX_VOLUME_BYTES) {
                                    out?.flush()
                                    out?.close()
                                    volume += 1
                                    volumeBytes = 0L
                                    currentFile = File(dir, "${safeTitle}_${stamp}_part${volume}.ts")
                                    out = FileOutputStream(currentFile, true)
                                }
                                out?.write(bytes)
                                volumeBytes += bytes.size
                                totalBytes += bytes.size
                                _state.value = LiveRecordingState(
                                    isRecording = true,
                                    title = title,
                                    bytesWritten = totalBytes,
                                    volumeIndex = volume,
                                    statusMessage = "录制中 · 分卷 $volume",
                                )
                            }
                        }
                        if (parsed?.optBoolean("is_endlist", false) == true) break
                        delay(waitMs)
                    } else {
                        delay(2500L)
                    }
                }
                _state.value = LiveRecordingState(
                    isRecording = false,
                    title = title,
                    bytesWritten = totalBytes,
                    volumeIndex = volume,
                    statusMessage = "已保存 ${totalBytes / 1024} KB（$volume 卷）",
                )
            } catch (e: Throwable) {
                _state.value = LiveRecordingState(
                    isRecording = false,
                    title = title,
                    bytesWritten = totalBytes,
                    volumeIndex = volume,
                    statusMessage = "录制结束：${e.message ?: "未知原因"}",
                )
            } finally {
                runCatching { out?.flush() }
                runCatching { out?.close() }
                running.set(false)
            }
        }
    }

    fun stop() {
        running.set(false)
        job?.cancel()
        job = null
        _state.value = _state.value.copy(isRecording = false)
    }
}
