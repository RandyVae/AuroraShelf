package com.aurorashelf.app.data.forum

import com.aurorashelf.app.core.AuroraCoreManager
import com.aurorashelf.app.core.InstalledPluginInfo
import com.aurorashelf.app.core.PluginSourceBridge
import com.aurorashelf.app.core.optNonNullString
import com.aurorashelf.app.model.ForumPost
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Adapts AuroraCore `type == "article"` plugins (51吃瓜, 黑料不打烊, Reddit, Telegram, X)
 * into Netgrey's native [ForumSource] and virtualized [ForumThreadDetail] reader.
 */
internal class PluginForumSource(
    private val plugin: InstalledPluginInfo,
) : ForumSource {
    override val id: String = "plugin:${plugin.key}"
    override val name: String = plugin.name

    override suspend fun load(page: Int): List<ForumPost> = withContext(Dispatchers.IO) {
        val feedKey = PluginSourceBridge.parseFeeds(plugin).firstOrNull()?.first ?: "latest"
        val args = JSONArray()
            .put(feedKey)
            .put(JSONObject().put("page", page.coerceAtLeast(1)))
            .toString()
        val wrapper = AuroraCoreManager.browsePlugin(plugin.key, "feed", args).getOrThrow()
        if (!wrapper.optBoolean("ok", false)) {
            throw PluginSourceBridge.parsePluginError(wrapper, plugin.key)
        }
        mapPosts(wrapper.optJSONObject("value"))
    }

    suspend fun search(query: String, page: Int = 1): List<ForumPost> = withContext(Dispatchers.IO) {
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
        mapPosts(wrapper.optJSONObject("value"))
    }

    private fun mapPosts(value: JSONObject?): List<ForumPost> {
        val arr = value?.optJSONArray("items") ?: JSONArray()
        val nowSec = System.currentTimeMillis() / 1000L
        return buildList {
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val itemId = row.optNonNullString("id")
                if (itemId.isBlank()) continue
                val title = row.optNonNullString("title", itemId).ifBlank { itemId }
                val author = row.optNonNullString("author").ifBlank { name }
                val rawUrl = row.optNonNullString("url")
                add(
                    ForumPost(
                        sourceId = id,
                        sourceName = name,
                        id = itemId,
                        title = title,
                        author = author,
                        replyCount = 0,
                        updatedLabel = row.optNonNullString("subtitle").ifBlank { name },
                        updatedEpochSeconds = nowSec - i,
                        url = PluginSourceBridge.encodePluginUrl(
                            pluginKey = plugin.key,
                            workId = itemId,
                            rawUrl = rawUrl,
                            homepage = plugin.homepage,
                        ),
                    ),
                )
            }
        }
    }

    companion object {
        suspend fun loadThreadDetail(post: ForumPost): ForumThreadDetail = withContext(Dispatchers.IO) {
            val decoded = PluginSourceBridge.decodePluginUrl(post.url)
                ?: if (post.sourceId.startsWith("plugin:")) {
                    post.sourceId.removePrefix("plugin:") to post.id
                } else {
                    throw IOException("无效的插件资讯链接")
                }
            val (pluginKey, workId) = decoded
            val plugin = PluginSourceBridge.findPlugin(pluginKey)
                ?: throw IOException("资讯插件未安装或已停用：$pluginKey")
            val method = if (plugin.hasTextChapter) "textChapter" else "detail"
            val args = JSONArray().put(workId).toString()
            val wrapper = AuroraCoreManager.browsePlugin(plugin.key, method, args).getOrThrow()
            if (!wrapper.optBoolean("ok", false)) {
                throw PluginSourceBridge.parsePluginError(wrapper, plugin.key)
            }
            val value = wrapper.optJSONObject("value") ?: JSONObject()
            buildThreadDetail(post, plugin, value)
        }

        internal fun buildThreadDetail(
            post: ForumPost,
            plugin: InstalledPluginInfo,
            value: JSONObject,
        ): ForumThreadDetail {
            val blocks = mutableListOf<ForumContentBlock>()
            val imageUrls = mutableListOf<String>()
            val seenImages = mutableSetOf<String>()

            fun addImage(raw: String?) {
                val clean = raw?.trim().orEmpty()
                if ((clean.startsWith("https://") || clean.startsWith("http://")) && seenImages.add(clean)) {
                    imageUrls += clean
                    blocks += ForumContentBlock.Image(clean)
                }
            }

            val text = value.optNonNullString("text")
            if (text.isNotBlank()) {
                text.split(Regex("""\n{2,}"""))
                    .map(String::trim)
                    .filter(String::isNotEmpty)
                    .forEach { blocks += ForumContentBlock.Paragraph(it) }
            }

            value.optJSONArray("images")?.let { imgs ->
                for (i in 0 until imgs.length()) {
                    addImage(imgs.optString(i))
                }
            }

            value.optJSONArray("blocks")?.let { rawBlocks ->
                for (i in 0 until rawBlocks.length()) {
                    val b = rawBlocks.optJSONObject(i) ?: continue
                    when (b.optNonNullString("type")) {
                        "text" -> {
                            val t = b.optNonNullString("text").trim()
                            if (t.isNotEmpty()) blocks += ForumContentBlock.Paragraph(t)
                        }
                        "image" -> addImage(b.optNonNullString("url"))
                    }
                }
            }

            if (blocks.isEmpty()) {
                val desc = value.optNonNullString("description").trim()
                if (desc.isNotEmpty()) {
                    blocks += ForumContentBlock.Paragraph(desc)
                }
            }
            val rawLink = value.optNonNullString("url")
            if (rawLink.startsWith("https://") || rawLink.startsWith("http://")) {
                blocks += ForumContentBlock.ExternalLink("查看原文", rawLink)
            }

            val title = value.optNonNullString("title").ifBlank { post.title }
            val author = value.optNonNullString("author").ifBlank { post.author.ifBlank { plugin.name } }
            val floor = ForumFloor(
                floorNumber = 1,
                author = author,
                timestamp = post.updatedLabel,
                isOp = true,
                blocks = blocks,
            )
            return ForumThreadDetail(
                title = title,
                floors = listOf(floor),
                allImageUrls = imageUrls,
                pageLinks = emptyList(),
            )
        }
    }
}
