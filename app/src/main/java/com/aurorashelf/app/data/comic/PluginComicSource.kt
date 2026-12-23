package com.aurorashelf.app.data.comic

import com.aurorashelf.app.core.AuroraCoreManager
import com.aurorashelf.app.core.InstalledPluginInfo
import com.aurorashelf.app.core.PluginSourceBridge
import com.aurorashelf.app.core.optNonNullString
import com.aurorashelf.app.model.ComicCategory
import com.aurorashelf.app.model.ComicChapter
import com.aurorashelf.app.model.ComicDetails
import com.aurorashelf.app.model.ComicPage
import com.aurorashelf.app.model.ComicSourceInfo
import com.aurorashelf.app.model.ComicSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Adapts an AuroraCore JS comic / doujin / illustration / gallery plugin into Netgrey's native
 * [ComicSource] interface so it appears inside the Comics module and uses the native reader.
 */
internal class PluginComicSource(
    private val plugin: InstalledPluginInfo,
) : ComicSource {
    override val info: ComicSourceInfo by lazy {
        val feeds = PluginSourceBridge.parseFeeds(plugin)
        val categories = if (feeds.isNotEmpty()) {
            feeds.map { (key, label) -> ComicCategory(id = key, label = label) }
        } else {
            listOf(ComicCategory(id = "default", label = "最新"))
        }
        ComicSourceInfo(
            id = "plugin:${plugin.key}",
            name = plugin.name,
            description = plugin.description.ifBlank { "插件漫画/图库源 · AuroraCore" },
            categories = categories,
            requiresAuthentication = false,
        )
    }

    override suspend fun browse(categoryId: String, page: Int): List<ComicSummary> = withContext(Dispatchers.IO) {
        val feedKey = categoryId.takeIf { it.isNotBlank() }
            ?: info.categories.firstOrNull()?.id
            ?: "default"
        val args = JSONArray()
            .put(feedKey)
            .put(JSONObject().put("page", page.coerceAtLeast(1)))
            .toString()
        val wrapper = AuroraCoreManager.browsePlugin(plugin.key, "feed", args).getOrThrow()
        if (!wrapper.optBoolean("ok", false)) {
            throw PluginSourceBridge.parsePluginError(wrapper, plugin.key)
        }
        mapSummaries(wrapper.optJSONObject("value"))
    }

    override suspend fun search(query: String, page: Int): List<ComicSummary> = withContext(Dispatchers.IO) {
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
        mapSummaries(wrapper.optJSONObject("value"))
    }

    override suspend fun details(comic: ComicSummary): ComicDetails = withContext(Dispatchers.IO) {
        if (!plugin.hasDetail) {
            return@withContext ComicDetails(
                comic = comic,
                chapters = listOf(ComicChapter(id = comic.id, title = "全图集 / 正片")),
            )
        }
        val args = JSONArray().put(comic.id).toString()
        val wrapper = AuroraCoreManager.browsePlugin(plugin.key, "detail", args).getOrThrow()
        if (!wrapper.optBoolean("ok", false)) {
            throw PluginSourceBridge.parsePluginError(wrapper, plugin.key)
        }
        val value = wrapper.optJSONObject("value") ?: JSONObject()
        val rawChapters = value.optJSONArray("chapters")
        val chapters = if (rawChapters != null && rawChapters.length() > 0) {
            buildList {
                for (i in 0 until rawChapters.length()) {
                    val row = rawChapters.optJSONObject(i) ?: continue
                    val chId = row.optNonNullString("id").ifBlank { continue }
                    val chTitle = row.optNonNullString("title").ifBlank { "第 ${i + 1} 话" }
                    add(ComicChapter(id = chId, title = chTitle))
                }
            }
        } else {
            emptyList()
        }
        val finalChapters = if (chapters.isNotEmpty()) {
            chapters
        } else {
            val singleId = PluginSourceBridge.resolveSingleChapterId(
                singleChapterId = value.optNonNullString("singleChapterId"),
                workId = comic.id,
            )
            listOf(ComicChapter(id = singleId, title = "全图集 / 正片"))
        }
        val updatedComic = comic.copy(
            title = value.optNonNullString("title").ifBlank { comic.title },
            coverUrl = value.optNonNullString("cover").takeIf { it.isNotBlank() } ?: comic.coverUrl,
            tags = parseStringArray(value.optJSONArray("tags")).ifEmpty { comic.tags },
            coverReferer = defaultReferer(),
        )
        ComicDetails(
            comic = updatedComic,
            description = value.optNonNullString("description"),
            chapters = finalChapters,
        )
    }

    override suspend fun chapter(comic: ComicSummary, chapterId: String): List<ComicPage> = withContext(Dispatchers.IO) {
        val defaultHeaders = PluginSourceBridge.parseImageHeaders(plugin)
        val primaryId = PluginSourceBridge.resolveSingleChapterId(chapterId, comic.id)
        val firstAttempt = invokeChapter(primaryId, defaultHeaders)
        if (firstAttempt.isSuccess && firstAttempt.getOrNull()?.isNotEmpty() == true) {
            return@withContext firstAttempt.getOrThrow()
        }
        if (primaryId != comic.id) {
            val fallbackAttempt = invokeChapter(comic.id, defaultHeaders)
            if (fallbackAttempt.isSuccess && fallbackAttempt.getOrNull()?.isNotEmpty() == true) {
                return@withContext fallbackAttempt.getOrThrow()
            }
        }
        firstAttempt.getOrThrow()
    }

    private fun invokeChapter(targetId: String, defaultHeaders: Map<String, String>): Result<List<ComicPage>> {
        val args = JSONArray().put(targetId).toString()
        val call = AuroraCoreManager.browsePlugin(plugin.key, "chapter", args)
        val wrapper = call.getOrElse { return Result.failure(it) }
        if (!wrapper.optBoolean("ok", false)) {
            return Result.failure(PluginSourceBridge.parsePluginError(wrapper, plugin.key))
        }
        val pages = parsePages(wrapper.opt("value"), defaultHeaders, defaultReferer())
        return Result.success(pages)
    }

    private fun mapSummaries(value: JSONObject?): List<ComicSummary> {
        val arr = value?.optJSONArray("items") ?: JSONArray()
        val ref = defaultReferer()
        return buildList {
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val id = row.optNonNullString("id")
                if (id.isBlank()) continue
                val authors = parseStringArray(row.optJSONArray("authors"))
                val subtitle = row.optNonNullString("subtitle")
                    .ifBlank { row.optNonNullString("author") }
                    .ifBlank { authors.joinToString(", ") }
                    .ifBlank { plugin.name }
                add(
                    ComicSummary(
                        sourceId = info.id,
                        id = id,
                        title = row.optNonNullString("title", id).ifBlank { id },
                        subtitle = subtitle,
                        coverUrl = row.optNonNullString("cover").takeIf { it.isNotBlank() },
                        tags = parseStringArray(row.optJSONArray("tags")),
                        coverReferer = ref,
                    ),
                )
            }
        }
    }

    private fun defaultReferer(): String =
        PluginSourceBridge.parseImageHeaders(plugin)["Referer"]
            ?: if (plugin.homepage.startsWith("https://")) {
                if (plugin.homepage.endsWith("/")) plugin.homepage else "${plugin.homepage}/"
            } else {
                ""
            }

    companion object {
        internal fun parsePages(
            rawValue: Any?,
            defaultHeaders: Map<String, String>,
            fallbackReferer: String,
        ): List<ComicPage> {
            val arr = when (rawValue) {
                is JSONArray -> rawValue
                is JSONObject -> rawValue.optJSONArray("pages")
                    ?: rawValue.optJSONArray("images")
                    ?: JSONArray()
                else -> JSONArray()
            }
            return buildList {
                for (i in 0 until arr.length()) {
                    val entry = arr.opt(i)
                    when (entry) {
                        is String -> {
                            val clean = entry.trim()
                            if (clean.startsWith("https://") || clean.startsWith("http://")) {
                                add(
                                    ComicPage(
                                        imageUrl = clean,
                                        referer = defaultHeaders["Referer"] ?: fallbackReferer,
                                        headers = defaultHeaders,
                                    ),
                                )
                            }
                        }
                        is JSONObject -> {
                            val url = entry.optNonNullString("url")
                                .ifBlank { entry.optNonNullString("imageUrl") }
                            if (url.startsWith("https://") || url.startsWith("http://")) {
                                val mergedHeaders = linkedMapOf<String, String>()
                                mergedHeaders.putAll(defaultHeaders)
                                entry.optJSONObject("headers")?.let { hObj ->
                                    val keys = hObj.keys()
                                    while (keys.hasNext()) {
                                        val k = keys.next()
                                        val v = hObj.optNonNullString(k)
                                        if (k.isNotBlank() && v.isNotBlank()) mergedHeaders[k] = v
                                    }
                                }
                                val ref = mergedHeaders["Referer"]
                                    ?: mergedHeaders["referer"]
                                    ?: fallbackReferer
                                add(
                                    ComicPage(
                                        imageUrl = url,
                                        referer = ref,
                                        headers = mergedHeaders,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }

        private fun parseStringArray(arr: JSONArray?): List<String> {
            if (arr == null) return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val value = arr.optString(i).trim()
                    if (value.isNotEmpty() && value != "null") add(value)
                }
            }
        }
    }
}
