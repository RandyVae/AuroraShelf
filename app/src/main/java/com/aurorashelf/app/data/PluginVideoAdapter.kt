package com.aurorashelf.app.data

import com.aurorashelf.app.core.AuroraCoreManager
import com.aurorashelf.app.core.InstalledPluginInfo
import com.aurorashelf.app.core.PluginActionRequiredException
import com.aurorashelf.app.core.PluginSourceBridge
import com.aurorashelf.app.core.optNonNullString
import com.aurorashelf.app.model.VideoItem
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Bridges AuroraCore JS video plugins into Netgrey's native [VideoRepository],
 * [PlaybackResolver], and [com.aurorashelf.app.ui.NativeSitePlayer].
 */
object PluginVideoAdapter {
    suspend fun loadFeed(
        pluginKey: String,
        categoryId: String,
        page: Int,
    ): List<VideoItem> = withContext(Dispatchers.IO) {
        val plugin = PluginSourceBridge.findPlugin(pluginKey)
            ?: throw IOException("视频插件未安装或已停用：$pluginKey")
        val feedKey = categoryId.takeIf { it.isNotBlank() && !it.equals("all", ignoreCase = true) }
            ?: PluginSourceBridge.parseFeeds(plugin).firstOrNull()?.first
            ?: "default"
        val args = JSONArray()
            .put(feedKey)
            .put(JSONObject().put("page", page.coerceAtLeast(1)))
            .toString()
        val wrapper = AuroraCoreManager.browsePlugin(plugin.key, "feed", args).getOrThrow()
        if (!wrapper.optBoolean("ok", false)) {
            throw PluginSourceBridge.parsePluginError(wrapper, plugin.key)
        }
        mapItems(plugin, wrapper.optJSONObject("value"))
    }

    suspend fun search(
        pluginKey: String,
        query: String,
        page: Int,
    ): List<VideoItem> = withContext(Dispatchers.IO) {
        val plugin = PluginSourceBridge.findPlugin(pluginKey)
            ?: throw IOException("视频插件未安装或已停用：$pluginKey")
        val args = JSONArray()
            .put(
                JSONObject()
                    .put("keyword", query.trim())
                    .put("page", page.coerceAtLeast(1))
                    .put("filters", JSONObject()),
            )
            .toString()
        val wrapper = AuroraCoreManager.browsePlugin(plugin.key, "search", args).getOrThrow()
        if (!wrapper.optBoolean("ok", false)) {
            throw PluginSourceBridge.parsePluginError(wrapper, plugin.key)
        }
        mapItems(plugin, wrapper.optJSONObject("value"))
    }

    suspend fun resolveEpisodes(detailUrl: String): List<PlaybackEpisode> = withContext(Dispatchers.IO) {
        val (pluginKey, workId) = PluginSourceBridge.decodePluginUrl(detailUrl)
            ?: return@withContext listOf(PlaybackEpisode(1, "正片", detailUrl))
        val plugin = PluginSourceBridge.findPlugin(pluginKey)
            ?: return@withContext listOf(PlaybackEpisode(1, "正片", detailUrl))
        if (!plugin.hasDetail) {
            return@withContext listOf(PlaybackEpisode(1, "正片", detailUrl))
        }
        val args = JSONArray().put(workId).toString()
        val wrapper = AuroraCoreManager.browsePlugin(plugin.key, "detail", args).getOrNull()
        if (wrapper == null || !wrapper.optBoolean("ok", false)) {
            return@withContext listOf(PlaybackEpisode(1, "正片", detailUrl))
        }
        val value = wrapper.optJSONObject("value") ?: return@withContext listOf(PlaybackEpisode(1, "正片", detailUrl))
        val chapters = value.optJSONArray("chapters")
        if (chapters != null && chapters.length() > 0) {
            return@withContext buildList {
                for (i in 0 until chapters.length()) {
                    val ch = chapters.optJSONObject(i) ?: continue
                    val chId = ch.optNonNullString("id").ifBlank { continue }
                    val chTitle = ch.optNonNullString("title").ifBlank { "第 ${i + 1} 集" }
                    add(
                        PlaybackEpisode(
                            number = i + 1,
                            label = chTitle,
                            pageUrl = PluginSourceBridge.encodePluginUrl(
                                pluginKey = plugin.key,
                                workId = chId,
                                rawUrl = value.optNonNullString("url"),
                                homepage = plugin.homepage,
                            ),
                        ),
                    )
                }
            }.ifEmpty { listOf(PlaybackEpisode(1, "正片", detailUrl)) }
        }
        listOf(PlaybackEpisode(1, "正片", detailUrl))
    }

    suspend fun resolvePlayback(pageUrl: String): PlaybackSource = withContext(Dispatchers.IO) {
        val (pluginKey, workId) = PluginSourceBridge.decodePluginUrl(pageUrl)
            ?: throw IOException("无效的插件视频地址")
        val plugin = PluginSourceBridge.findPlugin(pluginKey)
            ?: throw IOException("视频插件未安装或已停用：$pluginKey")

        if (plugin.hasVideos) {
            val args = JSONArray().put(workId).toString()
            val wrapper = AuroraCoreManager.browsePlugin(plugin.key, "videos", args).getOrThrow()
            if (!wrapper.optBoolean("ok", false)) {
                val err = PluginSourceBridge.parsePluginError(wrapper, plugin.key)
                if (err is PluginActionRequiredException) throw err
                if (!plugin.hasWebVideo) throw err
            } else {
                parseDirectStream(plugin, wrapper.opt("value"))?.let { return@withContext it }
            }
        }

        if (plugin.hasWebVideo) {
            val args = JSONArray().put(workId).toString()
            val wrapper = AuroraCoreManager.browsePlugin(plugin.key, "webVideo", args).getOrThrow()
            if (!wrapper.optBoolean("ok", false)) {
                throw PluginSourceBridge.parsePluginError(wrapper, plugin.key)
            }
            val value = wrapper.optJSONObject("value") ?: JSONObject()
            val webUrl = value.optNonNullString("url")
            if (webUrl.startsWith("https://") || webUrl.startsWith("http://")) {
                val headers = parseHeadersMap(value.optJSONObject("headers"))
                val referer = headers["Referer"] ?: defaultReferer(plugin.homepage)
                return@withContext PlaybackSource(
                    url = webUrl,
                    referer = referer,
                    extraHeaders = headers,
                    isWebEmbed = true,
                )
            }
        }

        if (plugin.hasDetail) {
            val args = JSONArray().put(workId).toString()
            val wrapper = AuroraCoreManager.browsePlugin(plugin.key, "detail", args).getOrThrow()
            if (!wrapper.optBoolean("ok", false)) {
                throw PluginSourceBridge.parsePluginError(wrapper, plugin.key)
            }
            val detailUrl = wrapper.optJSONObject("value")?.optNonNullString("url").orEmpty()
            val targetUrl = detailUrl.ifBlank { pageUrl.substringBefore('#') }
            if (targetUrl.startsWith("https://") || targetUrl.startsWith("http://")) {
                return@withContext PlaybackSource(
                    url = targetUrl,
                    referer = defaultReferer(plugin.homepage),
                    extraHeaders = PluginSourceBridge.parseImageHeaders(plugin),
                    isWebEmbed = true,
                )
            }
        }

        throw IOException("插件「${plugin.name}」未返回可用播放地址")
    }

    internal fun parseDirectStream(plugin: InstalledPluginInfo, rawValue: Any?): PlaybackSource? {
        val arr = when (rawValue) {
            is JSONArray -> rawValue
            is JSONObject -> rawValue.optJSONArray("streams") ?: rawValue.optJSONArray("videos") ?: JSONArray().put(rawValue)
            else -> return null
        }
        val candidates = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optNonNullString("url")
                if (url.startsWith("https://") || url.startsWith("http://")) {
                    add(obj)
                }
            }
        }
        val chosen = candidates.firstOrNull { it.optBoolean("preferred", false) }
            ?: candidates.maxByOrNull { it.optInt("quality", 0) }
            ?: return null
        val streamUrl = chosen.optNonNullString("url")
        val headers = parseHeadersMap(chosen.optJSONObject("headers"))
        val referer = headers["Referer"] ?: headers["referer"] ?: defaultReferer(plugin.homepage)
        return PlaybackSource(
            url = streamUrl,
            referer = referer,
            extraHeaders = headers,
            isWebEmbed = false,
        )
    }

    private fun mapItems(plugin: InstalledPluginInfo, valueObj: JSONObject?): List<VideoItem> {
        val arr = valueObj?.optJSONArray("items") ?: JSONArray()
        return buildList {
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val id = row.optNonNullString("id")
                if (id.isBlank()) continue
                val rawUrl = row.optNonNullString("url")
                val cover = row.optNonNullString("cover").takeIf { it.isNotBlank() }
                add(
                    VideoItem(
                        id = "plugin:${plugin.key}:$id",
                        title = row.optNonNullString("title", id).ifBlank { id },
                        author = row.optNonNullString("author").ifBlank { plugin.name },
                        duration = row.optNonNullString("duration"),
                        views = row.optNonNullString("subtitle").ifBlank { plugin.name },
                        thumbnailUrl = cover,
                        pageUrl = PluginSourceBridge.encodePluginUrl(
                            pluginKey = plugin.key,
                            workId = id,
                            rawUrl = rawUrl,
                            homepage = plugin.homepage,
                        ),
                    ),
                )
            }
        }
    }

    private fun parseHeadersMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = linkedMapOf<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optNonNullString(k)
            if (k.isNotBlank() && v.isNotBlank()) out[k] = v
        }
        return out
    }

    private fun defaultReferer(homepage: String): String {
        val trimmed = homepage.trim()
        return if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
            if (trimmed.endsWith("/")) trimmed else "$trimmed/"
        } else {
            ""
        }
    }
}
