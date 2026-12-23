package com.aurorashelf.app.core

import com.aurorashelf.app.data.comic.ComicRepository
import com.aurorashelf.app.model.ContentSourceCatalog
import com.aurorashelf.app.model.LiveSourceCatalog
import org.json.JSONArray
import org.json.JSONObject

enum class UnifiedSourceDomain(val label: String) {
    VIDEO("视频"),
    COMIC("漫画"),
    LIVE("直播"),
    FORUM("社区"),
    PLUGIN("插件"),
}

data class UnifiedSourceDescriptor(
    val key: String,
    val name: String,
    val domain: UnifiedSourceDomain,
    val category: String,
    val isJsPlugin: Boolean,
    val baseUrl: String,
    val domains: List<String>,
    val linkPatterns: List<String>,
    val idPattern: String,
    val enabled: Boolean,
    val confirmationRuleJson: String? = null,
)

/**
 * Unifies all existing native Netgrey sources (19 video + 11 comic + 2 live + 3 forum boards)
 * with dynamically installed AuroraCore JS plugins into a single registry for Aggregate Search 2.0.
 */
object UnifiedSourceRegistry {
    private val defaultForumSources = listOf(
        Triple("t66y", "草榴社区", "https://t66y.com"),
        Triple("t66y_16", "达盖尔的旗帜", "https://t66y.com"),
        Triple("t906", "906社区", ""),
    )

    fun allSources(): List<UnifiedSourceDescriptor> {
        val list = mutableListOf<UnifiedSourceDescriptor>()
        ContentSourceCatalog.sources.forEach { src ->
            list += UnifiedSourceDescriptor(
                key = "native-video:${src.id}",
                name = src.name,
                domain = UnifiedSourceDomain.VIDEO,
                category = "adult",
                isJsPlugin = false,
                baseUrl = src.baseUrl,
                domains = emptyList(),
                linkPatterns = emptyList(),
                idPattern = "",
                enabled = true,
            )
        }
        ComicRepository().availableSources.forEach { comic ->
            list += UnifiedSourceDescriptor(
                key = "native-comic:${comic.id}",
                name = comic.name,
                domain = UnifiedSourceDomain.COMIC,
                category = "doujin",
                isJsPlugin = false,
                baseUrl = "",
                domains = emptyList(),
                linkPatterns = emptyList(),
                idPattern = "",
                enabled = true,
            )
        }
        LiveSourceCatalog.sources.forEach { live ->
            list += UnifiedSourceDescriptor(
                key = "native-live:${live.id}",
                name = live.name,
                domain = UnifiedSourceDomain.LIVE,
                category = "live",
                isJsPlugin = false,
                baseUrl = live.baseUrl,
                domains = emptyList(),
                linkPatterns = emptyList(),
                idPattern = "",
                enabled = true,
            )
        }
        defaultForumSources.forEach { (id, name, baseUrl) ->
            list += UnifiedSourceDescriptor(
                key = "native-forum:$id",
                name = name,
                domain = UnifiedSourceDomain.FORUM,
                category = "forum",
                isJsPlugin = false,
                baseUrl = baseUrl,
                domains = emptyList(),
                linkPatterns = emptyList(),
                idPattern = "",
                enabled = true,
            )
        }
        AuroraCoreManager.plugins.value
            .filter {
                it.enabled && it.hasSearch && !it.metadataOnly && !it.reverseSearchOnly &&
                    it.key !in PluginSourceBridge.DEDUPLICATED_COMIC_PLUGIN_KEYS
            }
            .forEach { plugin ->
                val domain = PluginSourceBridge.pluginDomainFor(plugin)
                list += UnifiedSourceDescriptor(
                    key = "plugin:${plugin.key}",
                    name = plugin.name,
                    domain = domain,
                    category = plugin.category,
                    isJsPlugin = true,
                    baseUrl = plugin.homepage,
                    domains = plugin.domains,
                    linkPatterns = plugin.linkPatterns,
                    idPattern = plugin.idPattern,
                    enabled = plugin.enabled,
                    confirmationRuleJson = plugin.confirmationRuleJson,
                )
            }
        return list
    }

    fun catalogJsonForWorkRefs(): String {
        val arr = JSONArray()
        allSources().filter { it.linkPatterns.isNotEmpty() || it.idPattern.isNotBlank() }.forEach { src ->
            arr.put(
                JSONObject().apply {
                    put("key", src.key)
                    put("enabled", src.enabled)
                    put("detail", true)
                    put("category", src.category)
                    put("linkPatterns", JSONArray(src.linkPatterns))
                    put("idPattern", src.idPattern)
                },
            )
        }
        return arr.toString()
    }
}
