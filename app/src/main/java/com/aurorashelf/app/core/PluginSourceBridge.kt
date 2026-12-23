package com.aurorashelf.app.core

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

class PluginActionRequiredException(
    val pluginKey: String,
    val code: String,
    override val message: String,
) : Exception(message)

/**
 * Shared routing, deduplication, header matching, and URL-fragment encoding helpers that fuse
 * AuroraCore JS plugins into Netgrey's native Video, Comics, Live, Forum, and Extensions modules.
 */
object PluginSourceBridge {
    const val FRAGMENT_PREFIX = "aurora_plugin="

    val DEDUPLICATED_COMIC_PLUGIN_KEYS: Set<String> = setOf("ehentai_org")
    val SUBSCRIPTION_GUIDED_PLUGIN_KEYS: Set<String> = setOf("fanbox_creator")
    val EXTENSION_PLUGIN_TYPES: Set<String> = setOf("novel", "voice", "tavern", "game")

    fun pluginDomainFor(plugin: InstalledPluginInfo): UnifiedSourceDomain = when {
        plugin.type == "video" && plugin.category == "live" -> UnifiedSourceDomain.LIVE
        plugin.type == "video" -> UnifiedSourceDomain.VIDEO
        plugin.type == "comic" -> UnifiedSourceDomain.COMIC
        plugin.type == "article" -> UnifiedSourceDomain.FORUM
        else -> UnifiedSourceDomain.PLUGIN
    }

    fun moduleBadgeLabel(plugin: InstalledPluginInfo): String {
        if (plugin.metadataOnly) return "元数据"
        if (plugin.reverseSearchOnly) return "以图搜图"
        if (plugin.key in DEDUPLICATED_COMIC_PLUGIN_KEYS) return "漫画源（已去重）"
        return when (pluginDomainFor(plugin)) {
            UnifiedSourceDomain.VIDEO -> "视频源"
            UnifiedSourceDomain.COMIC -> "漫画源"
            UnifiedSourceDomain.LIVE -> "直播源"
            UnifiedSourceDomain.FORUM -> "论坛资讯"
            UnifiedSourceDomain.PLUGIN -> "扩展内容"
        }
    }

    fun contentPlugins(all: List<InstalledPluginInfo> = AuroraCoreManager.plugins.value): List<InstalledPluginInfo> =
        all.filter { it.enabled && !it.metadataOnly && !it.reverseSearchOnly }

    fun enabledVideoPlugins(all: List<InstalledPluginInfo> = AuroraCoreManager.plugins.value): List<InstalledPluginInfo> =
        contentPlugins(all).filter { it.type == "video" && it.category != "live" }

    fun enabledComicPlugins(all: List<InstalledPluginInfo> = AuroraCoreManager.plugins.value): List<InstalledPluginInfo> =
        contentPlugins(all).filter { it.type == "comic" && it.key !in DEDUPLICATED_COMIC_PLUGIN_KEYS }

    fun enabledLivePlugins(all: List<InstalledPluginInfo> = AuroraCoreManager.plugins.value): List<InstalledPluginInfo> =
        contentPlugins(all).filter { it.type == "video" && it.category == "live" }

    fun enabledForumPlugins(all: List<InstalledPluginInfo> = AuroraCoreManager.plugins.value): List<InstalledPluginInfo> =
        contentPlugins(all).filter { it.type == "article" }

    fun enabledExtensionPlugins(all: List<InstalledPluginInfo> = AuroraCoreManager.plugins.value): List<InstalledPluginInfo> =
        contentPlugins(all).filter { it.type in EXTENSION_PLUGIN_TYPES }

    fun isSubscriptionGuidedPlugin(key: String): Boolean =
        key.removePrefix("plugin:") in SUBSCRIPTION_GUIDED_PLUGIN_KEYS

    fun isConfirmationOrAuthError(codeOrMessage: String): Boolean {
        val upper = codeOrMessage.uppercase(Locale.US)
        return upper.contains("CONFIRM_REQUIRED") ||
            upper.contains("AUTH_REQUIRED") ||
            upper.contains("LOGIN_REQUIRED") ||
            upper.contains("CLOUDFLARE") ||
            codeOrMessage.contains("去验证") ||
            codeOrMessage.contains("站点验证") ||
            codeOrMessage.contains("同步会话") ||
            codeOrMessage.contains("匿名访问") ||
            codeOrMessage.contains("登录")
    }

    fun parseFeeds(plugin: InstalledPluginInfo): List<Pair<String, String>> {
        val arr = runCatching { JSONArray(plugin.feedsJson) }.getOrDefault(JSONArray())
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val key = obj.optNonNullString("key")
                val label = obj.optNonNullString("label").ifBlank { key }
                if (key.isNotBlank()) add(key to label)
            }
        }
    }

    fun parseImageHeaders(plugin: InstalledPluginInfo): Map<String, String> {
        val out = linkedMapOf<String, String>()
        runCatching {
            val obj = JSONObject(plugin.imageHeadersJson)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optNonNullString(k)
                if (k.isNotBlank() && v.isNotBlank()) out[k] = v
            }
        }
        if (out.isEmpty() && plugin.homepage.startsWith("https://")) {
            out["Referer"] = if (plugin.homepage.endsWith("/")) plugin.homepage else "${plugin.homepage}/"
        }
        return out
    }

    fun imageHeadersForUrl(
        url: String,
        plugins: List<InstalledPluginInfo> = AuroraCoreManager.plugins.value,
    ): Map<String, String> {
        val host = runCatching { URI(url.trim()).host?.lowercase(Locale.US) }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return emptyMap()
        val matched = plugins.firstOrNull { plugin ->
            !plugin.metadataOnly && !plugin.reverseSearchOnly &&
                plugin.domains.any { domain ->
                    val d = domain.trim().lowercase(Locale.US)
                    d.isNotEmpty() && (host == d || host.endsWith(".$d"))
                }
        } ?: return emptyMap()
        return parseImageHeaders(matched)
    }

    fun encodePluginUrl(
        pluginKey: String,
        workId: String,
        rawUrl: String?,
        homepage: String,
    ): String {
        val rawKey = pluginKey.removePrefix("plugin:").trim()
        val baseCandidate = rawUrl?.trim().orEmpty()
        val chosen = when {
            baseCandidate.startsWith("https://") || baseCandidate.startsWith("http://") -> baseCandidate
            homepage.startsWith("https://") || homepage.startsWith("http://") -> homepage.trim()
            else -> "https://$rawKey.plugin.invalid/"
        }
        val withoutFragment = chosen.substringBefore('#')
        val encodedId = URLEncoder.encode(workId, StandardCharsets.UTF_8.name()).replace("+", "%20")
        return "$withoutFragment#$FRAGMENT_PREFIX$rawKey/$encodedId"
    }

    fun decodePluginUrl(url: String?): Pair<String, String>? {
        val raw = url?.trim().orEmpty()
        val hashIdx = raw.indexOf("#$FRAGMENT_PREFIX")
        if (hashIdx < 0) return null
        val payload = raw.substring(hashIdx + FRAGMENT_PREFIX.length + 1)
        val slashIdx = payload.indexOf('/')
        if (slashIdx <= 0 || slashIdx >= payload.length - 1) return null
        val pluginKey = payload.substring(0, slashIdx)
        val rawId = payload.substring(slashIdx + 1)
        val decodedId = runCatching { URLDecoder.decode(rawId, StandardCharsets.UTF_8.name()) }.getOrDefault(rawId)
        if (pluginKey.isBlank() || decodedId.isBlank()) return null
        return pluginKey to decodedId
    }

    fun sessionLoginUrl(plugin: InstalledPluginInfo): String = when (plugin.key.removePrefix("plugin:")) {
        "reddit_media" -> "https://www.reddit.com/login/"
        "x_creator" -> "https://x.com/i/flow/login"
        else -> plugin.homepage.ifBlank {
            plugin.domains.firstOrNull()?.let { "https://$it" } ?: "https://example.com"
        }
    }

    fun sessionAllowedDomains(plugin: InstalledPluginInfo): List<String> {
        val extras = when (plugin.key.removePrefix("plugin:")) {
            "reddit_media" -> listOf(
                "reddit.com", "www.reddit.com", "old.reddit.com",
                "accounts.reddit.com", "oauth.reddit.com",
                "accounts.google.com", "appleid.apple.com", "account.apple.com",
            )
            "x_creator" -> listOf("x.com", "twitter.com")
            else -> emptyList()
        }
        return (plugin.domains + extras).map(String::trim).filter(String::isNotBlank).distinct()
    }

    fun findPlugin(key: String, plugins: List<InstalledPluginInfo> = AuroraCoreManager.plugins.value): InstalledPluginInfo? {
        val rawKey = key.removePrefix("plugin:")
        return plugins.firstOrNull { it.key == rawKey }
    }

    /**
     * Resolves a plugin's single-chapter/gallery ID safely: if `chapters` is empty, prefer a real
     * non-placeholder `singleChapterId`, otherwise fall back to `workId`.
     */
    fun resolveSingleChapterId(singleChapterId: String?, workId: String): String {
        val candidate = singleChapterId?.trim().orEmpty()
        return if (candidate.isNotEmpty() && candidate != "_" && candidate != "1") candidate else workId
    }

    fun parsePluginError(wrapper: JSONObject, pluginKey: String): Throwable {
        val errObj = wrapper.optJSONObject("error")
        val code = errObj?.optNonNullString("code").orEmpty().ifBlank { "PLUGIN_ERROR" }
        val message = errObj?.optNonNullString("message").orEmpty().ifBlank { code }
        return if (isConfirmationOrAuthError(code) || isConfirmationOrAuthError(message)) {
            PluginActionRequiredException(pluginKey = pluginKey, code = code, message = message)
        } else {
            IllegalStateException("$code: $message")
        }
    }
}
