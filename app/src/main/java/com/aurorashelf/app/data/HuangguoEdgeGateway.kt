package com.aurorashelf.app.data

import android.util.Log
import com.aurorashelf.app.data.resilience.AuroraHttpClient
import com.aurorashelf.app.model.FeedCategory
import com.aurorashelf.app.model.VideoDetailMetadata
import com.aurorashelf.app.model.VideoItem
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

data class HuangguoPlaybackStream(
    val url: String,
    val extraHeaders: Map<String, String> = emptyMap(),
)

/**
 * 黄果短剧直连 REST API 网关客户端（已跳过停用的 /api/edge/request）。
 *
 * 复用全局 [AuroraHttpClient] 连接池与 [ResilientDns]（IPv4 优先 + Fake-IP 透传 + DoH），
 * 并强制施加 12s 硬性 `callTimeout` 与 AWS WAF `202` / `x-amzn-waf-action` 拦截，
 * 避免双栈 IPv6 黑洞或挑战响应导致页面长时间卡在加载中。
 */
object HuangguoEdgeGateway {
    private const val TAG = "HuangguoEdgeGateway"
    const val DEFAULT_ORIGIN = "https://huangguoai.com"
    const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val detailMetadataCache = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, VideoDetailMetadata>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VideoDetailMetadata>?): Boolean =
                size > 128
        },
    )

    fun cachedDetailMetadata(dramaId: String): VideoDetailMetadata? = detailMetadataCache[dramaId]

    fun fetchDetails(
        origin: String = DEFAULT_ORIGIN,
        dramaId: String,
    ): VideoDetailMetadata? {
        detailMetadataCache[dramaId]?.let { return it }
        val normalizedOrigin = origin.trimEnd('/')
        val jsonStr = executeEdgeRequest(
            origin = normalizedOrigin,
            method = "GET",
            path = "/api/videos/$dramaId",
        ) ?: return null
        return runCatching {
            val data = JSONObject(jsonStr).optJSONObject("data") ?: return@runCatching null
            parseDetailMetadata(data, dramaId)
        }.getOrNull()
    }

    private fun parseDetailMetadata(data: JSONObject, dramaId: String): VideoDetailMetadata? {
        val actors = mutableListOf<String>()
        val actorsArr = data.optJSONArray("actors")
        if (actorsArr != null) {
            for (i in 0 until actorsArr.length()) {
                val item = actorsArr.opt(i)
                val name = when (item) {
                    is JSONObject -> item.optString("name").trim()
                    is String -> item.trim()
                    else -> ""
                }
                if (name.isNotBlank() && name.length <= 32 && name !in actors) actors += name
            }
        } else {
            val actorsStr = data.optString("actors").trim()
            if (actorsStr.isNotBlank()) {
                actorsStr.split(Regex("[/,，、|;]"))
                    .map { it.trim() }
                    .filter { it.isNotBlank() && it !in listOf("未知", "暂无") && it.length <= 32 }
                    .forEach { if (it !in actors) actors += it }
            }
        }

        val directors = mutableListOf<String>()
        data.optJSONObject("author")?.optString("name")?.trim()?.takeIf { it.isNotBlank() }?.let {
            directors += it
        }
        data.optString("director").trim().takeIf { it.isNotBlank() }?.let { dirStr ->
            dirStr.split(Regex("[/,，、|;]"))
                .map { it.trim() }
                .filter { it.isNotBlank() && it !in directors }
                .forEach { directors += it }
        }

        val tags = mutableListOf<String>()
        data.optJSONArray("tags")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.opt(i)
                val tag = when (item) {
                    is JSONObject -> item.optString("name").trim()
                    is String -> item.trim()
                    else -> ""
                }
                if (tag.isNotBlank() && tag !in tags) tags += tag
            }
        }

        val year = data.optString("year").trim().takeIf { it.matches(Regex("\\d{4}")) }
            ?: data.optString("created_at").trim().takeIf { it.length >= 4 && it.take(4).all(Char::isDigit) }?.take(4)
            ?: ""
        val area = data.optString("area").ifBlank { data.optString("region") }.trim()
        val synopsis = data.optString("description")
            .ifBlank { data.optString("intro") }
            .ifBlank { data.optString("synopsis") }
            .replace(Regex("\\s+"), " ")
            .trim()
            .takeIf { it.isNotBlank() && it != "暂无" }
            ?: ""

        val meta = VideoDetailMetadata(
            actors = actors.take(24),
            directors = directors.take(8),
            year = year,
            area = area,
            tags = tags.take(10),
            synopsis = synopsis,
        )
        return if (meta.hasContent) {
            detailMetadataCache[dramaId] = meta
            meta
        } else {
            null
        }
    }

    private val defaultClient: OkHttpClient by lazy {
        AuroraHttpClient.standardClient.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    internal var client: OkHttpClient = defaultClient

    private fun isWafChallenge(response: Response): Boolean =
        response.code == 202 || !response.header("x-amzn-waf-action").isNullOrBlank()

    private fun executeCall(request: Request): Response {
        val activeClient = client
        return try {
            activeClient.newCall(request).execute()
        } catch (err: IOException) {
            if (activeClient !== defaultClient) throw err
            when {
                err is SSLException || err.cause is SSLException -> AuroraHttpClient.permissiveTlsClient.newBuilder()
                    .connectTimeout(6, TimeUnit.SECONDS)
                    .readTimeout(8, TimeUnit.SECONDS)
                    .callTimeout(12, TimeUnit.SECONDS)
                    .build()
                    .newCall(request)
                    .execute()
                AuroraHttpClient.isHttp2StreamError(err) || err.isTransientTransportFailure() -> AuroraHttpClient.http1Client.newBuilder()
                    .connectTimeout(6, TimeUnit.SECONDS)
                    .readTimeout(8, TimeUnit.SECONDS)
                    .callTimeout(12, TimeUnit.SECONDS)
                    .build()
                    .newCall(request)
                    .execute()
                else -> throw err
            }
        }
    }

    /**
     * 执行黄果短剧直连 REST API 请求并返回响应 body 字符串（跳过已停用的 /api/edge/request）。
     */
    fun executeEdgeRequest(
        origin: String = DEFAULT_ORIGIN,
        method: String,
        path: String,
        body: String = "",
        contentType: String = "",
    ): String? {
        val normalizedOrigin = origin.trimEnd('/')
        val normalizedPath = if (path.startsWith("/")) path else "/$path"
        val requestUrl = "$normalizedOrigin$normalizedPath"
        val builder = Request.Builder()
            .url(requestUrl)
            .header("Accept", "application/json")
            .header("Referer", "$normalizedOrigin/")
            .header("Origin", normalizedOrigin)
            .header("User-Agent", USER_AGENT)

        if (method.equals("GET", ignoreCase = true)) {
            builder.get()
        } else {
            val mediaType = contentType.ifBlank { "application/json; charset=utf-8" }.toMediaType()
            builder.method(method.uppercase(), body.toRequestBody(mediaType))
        }
        val request = builder.build()

        return runCatching {
            executeCall(request).use { response ->
                if (!response.isSuccessful || isWafChallenge(response)) {
                    Log.w(TAG, "direct request blocked/failed status=${response.code} waf=${response.header("x-amzn-waf-action")} path=$normalizedPath")
                    null
                } else {
                    val responseBody = response.body?.string()?.takeIf { it.isNotBlank() } ?: return@use null
                    val parsed = runCatching { JSONObject(responseBody) }.getOrNull()
                    if (parsed != null && parsed.optInt("status", 1) == 0 && parsed.optJSONObject("data") == null) {
                        Log.w(TAG, "direct request error status=0 path=$normalizedPath msg=${parsed.optString("msg")}")
                        null
                    } else {
                        responseBody
                    }
                }
            }
        }.onFailure {
            Log.w(TAG, "direct request exception path=$normalizedPath message=${it.message}")
        }.getOrNull()
    }

    /**
     * 单次请求短剧全集目录，并一并提取第一集播放流（如果上游已直接下发）。
     */
    fun fetchEpisodesAndFirstPlay(
        origin: String = DEFAULT_ORIGIN,
        dramaId: String,
    ): Pair<List<PlaybackEpisode>, String?>? {
        val normalizedOrigin = origin.trimEnd('/')
        val jsonStr = executeEdgeRequest(
            origin = normalizedOrigin,
            method = "GET",
            path = "/api/videos/$dramaId",
        ) ?: return null

        return runCatching {
            val root = JSONObject(jsonStr)
            val data = root.optJSONObject("data") ?: return null
            parseDetailMetadata(data, dramaId)
            val episodesArray = data.optJSONArray("episodes")
            val episodesList = mutableListOf<PlaybackEpisode>()

            if (episodesArray != null) {
                for (i in 0 until episodesArray.length()) {
                    val epObj = episodesArray.getJSONObject(i)
                    val epNum = epObj.optInt("ep_num", i + 1)
                    val epUrl = if (epNum == 1) {
                        "$normalizedOrigin/video/$dramaId/"
                    } else {
                        "$normalizedOrigin/video/$dramaId/ep-$epNum/"
                    }
                    episodesList.add(PlaybackEpisode(epNum, "第 $epNum 集", epUrl))
                }
            }

            if (episodesList.isEmpty()) {
                val totalEp = data.optInt("episode_count", 0)
                if (totalEp > 0) {
                    for (epNum in 1..totalEp) {
                        val epUrl = if (epNum == 1) {
                            "$normalizedOrigin/video/$dramaId/"
                        } else {
                            "$normalizedOrigin/video/$dramaId/ep-$epNum/"
                        }
                        episodesList.add(PlaybackEpisode(epNum, "第 $epNum 集", epUrl))
                    }
                }
            }

            var firstVideoUrl: String? = data.optString("video_url").takeIf { it.isNotBlank() }
            if (firstVideoUrl.isNullOrBlank()) {
                firstVideoUrl = data.optString("video_url_hevc").takeIf { it.isNotBlank() }
            }

            Pair(episodesList, firstVideoUrl)
        }.onFailure {
            Log.w(TAG, "failed parsing episodes for dramaId=$dramaId", it)
        }.getOrNull()
    }

    /**
     * 获取指定分集的真实 M3U8 播放直链及 CDN 鉴权请求头（x-cdn-auth / x-cdn-app）。
     */
    fun fetchEpisodePlayback(
        origin: String = DEFAULT_ORIGIN,
        dramaId: String,
        episodeNum: Int,
    ): HuangguoPlaybackStream? {
        val normalizedOrigin = origin.trimEnd('/')
        val ep = episodeNum.coerceAtLeast(1)
        // 1. 核心优先：直接请求 POST /api/videos/{id}/episodes/{ep}/playback（150ms 极速直签直出）
        val apiPath = "$normalizedOrigin/api/videos/$dramaId/episodes/$ep/playback"
        val directStream = runCatching {
            val req = Request.Builder()
                .url(apiPath)
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .header("Content-Type", "application/json")
                .header("Referer", "$normalizedOrigin/video/$dramaId/")
                .header("Origin", normalizedOrigin)
                .header("User-Agent", USER_AGENT)
                .build()
            executeCall(req).use { resp ->
                if (resp.isSuccessful && !isWafChallenge(resp)) {
                    val body = resp.body?.string()
                    if (!body.isNullOrBlank()) {
                        val root = JSONObject(body)
                        val data = root.optJSONObject("data")
                        val streams = data?.optJSONObject("streams")
                        val streamUrl = streams?.optString("main")?.takeIf { it.isNotBlank() }
                            ?: streams?.optString("hevc")?.takeIf { it.isNotBlank() }
                            ?: streams?.optString("preview")?.takeIf { it.isNotBlank() }
                        if (!streamUrl.isNullOrBlank()) {
                            val headers = LinkedHashMap<String, String>()
                            data?.optJSONObject("cdn")?.let { cdn ->
                                val authKey = cdn.optString("authKey").trim()
                                val authValue = cdn.optString("authValue").trim()
                                if (authKey.isNotEmpty() && authValue.isNotEmpty()) {
                                    headers[authKey] = authValue
                                }
                                val app = cdn.optString("app").trim()
                                if (app.isNotEmpty()) {
                                    headers["x-cdn-app"] = app
                                }
                            }
                            HuangguoPlaybackStream(url = streamUrl, extraHeaders = headers)
                        } else null
                    } else null
                } else null
            }
        }.getOrNull()

        if (directStream != null) {
            return directStream
        }

        // 2. 备用降级：直连 /play 接口
        val jsonStr = executeEdgeRequest(
            origin = normalizedOrigin,
            method = "GET",
            path = "/api/videos/$dramaId/play?ep=$episodeNum&page_texts=0",
        ) ?: return null

        return runCatching {
            val root = JSONObject(jsonStr)
            val data = root.optJSONObject("data") ?: return null
            var url = data.optString("video_url").takeIf { it.isNotBlank() }
            if (url.isNullOrBlank()) {
                url = data.optString("video_url_hevc").takeIf { it.isNotBlank() }
            }
            url?.let { HuangguoPlaybackStream(url = it) }
        }.onFailure {
            Log.w(TAG, "failed parsing play url dramaId=$dramaId ep=$episodeNum", it)
        }.getOrNull()
    }

    /**
     * 获取指定分集的真实 M3U8 播放直链（向下兼容封装）。
     */
    fun fetchEpisodePlayUrl(
        origin: String = DEFAULT_ORIGIN,
        dramaId: String,
        episodeNum: Int,
    ): String? = fetchEpisodePlayback(origin, dramaId, episodeNum)?.url

    /**
     * 获取黄果短剧分类流或推荐流。
     */
    fun fetchFeed(
        origin: String = DEFAULT_ORIGIN,
        category: FeedCategory,
        page: Int,
        size: Int = 24,
    ): List<VideoItem>? {
        val catId = when (category) {
            FeedCategory.CURRENT_HOT -> "recommend"
            FeedCategory.MONTHLY_HOT -> "manju"
            FeedCategory.FAVORITES -> "original"
            FeedCategory.ALL -> "duanju"
            FeedCategory.RECENT -> "newest"
            else -> "newest"
        }
        return fetchFeedById(origin = origin, categoryId = catId, page = page, size = size)
    }

    fun fetchFeedById(
        origin: String = DEFAULT_ORIGIN,
        categoryId: String,
        page: Int,
        size: Int = 24,
    ): List<VideoItem>? {
        val normalizedOrigin = origin.trimEnd('/')
        val p = page.coerceAtLeast(1)

        val path = when (categoryId) {
            // /api/ranks/hot is a single-page leaderboard; page >= 2 falls back to HTML /recommend/{p}/
            "recommend" -> if (p == 1) "/api/ranks/hot" else return null
            // /original/ is served via HTML (/original/{p}/) with 39+ items/page
            "original" -> return null
            "manju" -> "/api/videos/category/ai-manju?page=$p&size=$size&sort=hot"
            "duanju" -> "/api/videos/category/ai-duanju?page=$p&size=$size&sort=hot"
            "newest", "all" -> "/api/videos?page=$p&size=$size&sort=new"
            else -> "/api/videos?page=$p&size=$size&sort=new"
        }

        val jsonStr = executeEdgeRequest(
            origin = normalizedOrigin,
            method = "GET",
            path = path,
        ) ?: return null

        return parseItemsJson(jsonStr, normalizedOrigin, FeedCategory.RECENT)
    }

    private fun fetchDirectFeed(
        url: String,
        normalizedOrigin: String,
        category: FeedCategory,
    ): List<VideoItem>? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "$normalizedOrigin/")
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string()
                    if (!body.isNullOrBlank()) {
                        parseItemsJson(body, normalizedOrigin, category)
                    } else null
                } else null
            }
        }.getOrNull()
    }

    private fun parseItemsJson(
        jsonStr: String,
        normalizedOrigin: String,
        category: FeedCategory,
    ): List<VideoItem>? {
        return runCatching {
            val root = JSONObject(jsonStr)
            val data = root.optJSONObject("data") ?: return null
            val itemsArray = data.optJSONArray("items") ?: return null
            val result = mutableListOf<VideoItem>()
            val seenIds = HashSet<String>(itemsArray.length())

            for (i in 0 until itemsArray.length()) {
                val item = itemsArray.getJSONObject(i)
                val idNum = item.optLong("video_id", item.optLong("id", 0L))
                if (idNum <= 0L) continue
                val dramaId = idNum.toString()
                val itemId = "hg-$dramaId"
                if (!seenIds.add(itemId)) continue
                val title = item.optString("title", "黄果短剧")
                val cover = item.optString("cover")
                val desc = item.optString("description")
                val duration = item.optString("duration")
                val totalEp = item.optInt("episode_count", 0)
                val epText = if (totalEp > 0) "全 $totalEp 集" else "短剧"

                result.add(
                    VideoItem(
                        id = itemId,
                        title = title,
                        author = desc.ifBlank { "黄果短剧 · $epText" },
                        duration = duration,
                        views = epText,
                        pageUrl = "$normalizedOrigin/video/$dramaId/",
                        thumbnailUrl = cover,
                    )
                )
            }
            result
        }.onFailure {
            Log.w(TAG, "failed parsing feed category=$category", it)
        }.getOrNull()
    }

    /**
     * 搜索短剧。
     */
    fun search(
        origin: String = DEFAULT_ORIGIN,
        query: String,
        page: Int = 1,
        size: Int = 20,
    ): List<VideoItem>? {
        val normalizedOrigin = origin.trimEnd('/')
        val encodedQuery = URLEncoder.encode(query.trim(), "UTF-8")
        val path = "/api/search?q=$encodedQuery&page=${page.coerceAtLeast(1)}&size=$size"
        val jsonStr = executeEdgeRequest(
            origin = normalizedOrigin,
            method = "GET",
            path = path,
        ) ?: return null

        return runCatching {
            val root = JSONObject(jsonStr)
            val data = root.optJSONObject("data") ?: return null
            val itemsArray = data.optJSONArray("items") ?: return null
            val result = mutableListOf<VideoItem>()
            val seenIds = HashSet<String>(itemsArray.length())

            for (i in 0 until itemsArray.length()) {
                val item = itemsArray.getJSONObject(i)
                val idNum = item.optLong("id", item.optLong("video_id", 0L))
                if (idNum <= 0L) continue
                val dramaId = idNum.toString()
                val itemId = "hg-$dramaId"
                if (!seenIds.add(itemId)) continue
                val title = item.optString("title", "黄果短剧")
                val cover = item.optString("cover")
                val desc = item.optString("description")
                val totalEp = item.optInt("episode_count", 0)
                val epText = if (totalEp > 0) "全 $totalEp 集" else "短剧"

                result.add(
                    VideoItem(
                        id = itemId,
                        title = title,
                        author = desc.ifBlank { "黄果短剧 · $epText" },
                        duration = item.optString("duration"),
                        views = epText,
                        pageUrl = "$normalizedOrigin/video/$dramaId/",
                        thumbnailUrl = cover,
                    )
                )
            }
            result
        }.onFailure {
            Log.w(TAG, "failed parsing search query=$query", it)
        }.getOrNull()
    }
}
