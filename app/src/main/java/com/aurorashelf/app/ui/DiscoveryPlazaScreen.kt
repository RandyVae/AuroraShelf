@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)

package com.aurorashelf.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import com.aurorashelf.app.core.AuroraCoreManager
import com.aurorashelf.app.core.InstalledPluginInfo
import com.aurorashelf.app.core.SiteSessionWebSheet
import com.aurorashelf.app.core.optNonNullString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private val PLAZA_TYPES = listOf(
    "all" to "全部",
    "video" to "视频",
    "comic" to "漫画/图库",
    "article" to "资讯",
    "voice" to "音声",
    "novel" to "小说",
    "game" to "游戏",
    "tavern" to "AI 酒馆",
)

private val CONFIG_OR_AUTH_PLUGINS = setOf(
    "alist_voice",
    "fanbox_creator",
    "x_creator",
    "myfans_creator",
    "kungal_res",
)

internal fun pluginImageHeaders(plugin: InstalledPluginInfo): Map<String, String> {
    val out = mutableMapOf<String, String>()
    runCatching {
        val obj = JSONObject(plugin.imageHeadersJson)
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k)
            if (k.isNotBlank() && v.isNotBlank() && v != "null") out[k] = v
        }
    }
    if (out.isEmpty() && plugin.homepage.startsWith("https://")) {
        out["Referer"] = if (plugin.homepage.endsWith("/")) plugin.homepage else "${plugin.homepage}/"
    }
    return out
}

internal fun parseFeedDefs(plugin: InstalledPluginInfo): List<Pair<String, String>> {
    val arr = runCatching { JSONArray(plugin.feedsJson) }.getOrDefault(JSONArray())
    return buildList {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val k = o.optNonNullString("key")
            val label = o.optNonNullString("label").ifBlank { k }
            if (k.isNotBlank()) add(k to label)
        }
    }
}

@Composable
internal fun DiscoveryPlazaPage(
    onBack: () -> Unit,
    showBackButton: Boolean = true,
) {
    val context = LocalContext.current
    val plugins by AuroraCoreManager.plugins.collectAsStateWithLifecycle()
    val isReady by AuroraCoreManager.isReady.collectAsStateWithLifecycle()
    val contentPlugins = remember(plugins) {
        plugins
            .filter { !it.metadataOnly && !it.reverseSearchOnly && it.enabled }
            .sortedWith(
                compareBy<InstalledPluginInfo>(
                    { if (it.key in CONFIG_OR_AUTH_PLUGINS) 1 else 0 },
                    { it.type },
                    { it.name },
                ),
            )
    }
    val scope = rememberCoroutineScope()

    var selectedType by remember { mutableStateOf("all") }
    var selectedPlugin by remember { mutableStateOf<InstalledPluginInfo?>(null) }
    var selectedFeedKey by remember { mutableStateOf("") }
    var searchKeyword by remember { mutableStateOf("") }
    var isSearchMode by remember { mutableStateOf(false) }
    var currentPage by remember { mutableIntStateOf(1) }
    var hasNextPage by remember { mutableStateOf(false) }
    var items by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var isLoading by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var errorCode by remember { mutableStateOf("") }
    var reloadNonce by remember { mutableIntStateOf(0) }
    var activeItem by remember { mutableStateOf<Pair<InstalledPluginInfo, JSONObject>?>(null) }
    var webSessionTarget by remember { mutableStateOf<InstalledPluginInfo?>(null) }
    var settingsTarget by remember { mutableStateOf<InstalledPluginInfo?>(null) }

    val filteredPlugins = remember(contentPlugins, selectedType) {
        if (selectedType == "all") contentPlugins else contentPlugins.filter { it.type == selectedType }
    }

    fun fetchList(plugin: InstalledPluginInfo, feedKey: String, page: Int, append: Boolean, keyword: String?) {
        scope.launch {
            isLoading = true
            errorCode = ""
            if (!append) statusMsg = null
            val method = if (!keyword.isNullOrBlank()) "search" else "feed"
            val argsJson = if (!keyword.isNullOrBlank()) {
                JSONArray().put(JSONObject().put("keyword", keyword).put("page", page)).toString()
            } else {
                JSONArray().put(feedKey).put(JSONObject().put("page", page)).toString()
            }
            val res = withContext(Dispatchers.IO) {
                AuroraCoreManager.browsePlugin(plugin.key, method, argsJson)
            }
            isLoading = false
            res.fold(
                onSuccess = { obj ->
                    if (obj.optBoolean("ok", false)) {
                        val value = obj.optJSONObject("value")
                        val arr = value?.optJSONArray("items") ?: JSONArray()
                        val rows = List(arr.length()) { idx -> arr.optJSONObject(idx) ?: JSONObject() }
                        items = if (append) items + rows else rows
                        currentPage = page
                        hasNextPage = value?.optBoolean("hasNext", false) ?: false
                        statusMsg = if (items.isEmpty()) "暂无内容，可尝试搜索或切换分类" else "已载入 ${items.size} 条"
                    } else {
                        val errObj = obj.optJSONObject("error")
                        errorCode = errObj?.optNonNullString("code").orEmpty()
                        val msg = errObj?.optNonNullString("message")?.ifBlank { null }
                        statusMsg = msg ?: "站点暂不可达或需完成验证/登录"
                        if (!append) {
                            items = emptyList()
                            hasNextPage = false
                        }
                    }
                },
                onFailure = { err ->
                    errorCode = "NETWORK"
                    statusMsg = err.message ?: "请求失败"
                    if (!append) {
                        items = emptyList()
                        hasNextPage = false
                    }
                },
            )
        }
    }

    BackHandler(enabled = activeItem != null) {
        activeItem = null
    }
    BackHandler(enabled = activeItem == null && selectedPlugin != null) {
        selectedPlugin = null
        items = emptyList()
        statusMsg = null
        errorCode = ""
        isSearchMode = false
        searchKeyword = ""
    }

    activeItem?.let { (plugin, row) ->
        Phase3And4ViewerScreen(
            plugin = plugin,
            item = row,
            onBack = { activeItem = null },
        )
        return
    }

    webSessionTarget?.let { plugin ->
        val url = plugin.homepage.ifBlank { plugin.domains.firstOrNull()?.let { "https://$it" } ?: "https://example.com" }
        SiteSessionWebSheet(
            sourceKey = plugin.key,
            sourceName = plugin.name,
            initialUrl = url,
            declaredDomains = plugin.domains,
            confirmationRuleJson = plugin.confirmationRuleJson,
            onSessionSynced = { count ->
                statusMsg = "已同步 $count 条会话 Cookie，正在重新加载…"
                webSessionTarget = null
                reloadNonce++
            },
            onDismiss = { webSessionTarget = null },
        )
    }

    settingsTarget?.let { plugin ->
        PluginSiteSettingsDialog(
            plugin = plugin,
            onDismiss = { settingsTarget = null },
            onOpenWebSession = {
                settingsTarget = null
                webSessionTarget = plugin
            },
            onStatus = { msg ->
                statusMsg = msg
                reloadNonce++
            },
        )
    }

    LaunchedEffect(selectedPlugin?.key, selectedFeedKey, reloadNonce, isReady) {
        val plugin = selectedPlugin ?: return@LaunchedEffect
        if (!isReady || isSearchMode) return@LaunchedEffect
        fetchList(plugin, selectedFeedKey, page = 1, append = false, keyword = null)
    }

    SettingsSubpageScaffold(
        title = "全品类发现广场",
        subtitle = "覆盖视频 / 图库 / 资讯 / 音声 / 小说 / 游戏 / AI 酒馆",
        onBack = onBack,
        listTag = "discovery-plaza-list",
        showBackButton = showBackButton,
    ) {
        item(key = "plaza-type-chips") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                PLAZA_TYPES.forEach { (key, label) ->
                    FilterChip(
                        selected = selectedType == key,
                        onClick = {
                            selectedType = key
                            selectedPlugin = null
                            items = emptyList()
                            statusMsg = null
                            errorCode = ""
                            isSearchMode = false
                            searchKeyword = ""
                        },
                        label = { Text(label) },
                    )
                }
            }
        }

        if (!isReady) {
            item(key = "plaza-loading-core") {
                SettingsCard {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(16.dp),
                    ) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                        Text("正在初始化插件内核…", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        } else if (selectedPlugin == null) {
            items(filteredPlugins, key = { it.key }) { p ->
                val needsSetup = p.key in CONFIG_OR_AUTH_PLUGINS
                SettingsCard {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val firstFeed = parseFeedDefs(p).firstOrNull()?.first.orEmpty()
                                selectedFeedKey = firstFeed
                                isSearchMode = false
                                searchKeyword = ""
                                selectedPlugin = p
                            }
                            .padding(14.dp),
                    ) {
                        Icon(
                            Icons.Default.Explore,
                            contentDescription = null,
                            tint = if (needsSetup) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary,
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(p.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            val badge = if (needsSetup) "需配置或登录" else "${p.type} · ${p.category} · v${p.version}"
                            Text(
                                badge,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (needsSetup) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                            )
                            if (p.description.isNotBlank()) {
                                Text(
                                    p.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Button(
                            onClick = {
                                val firstFeed = parseFeedDefs(p).firstOrNull()?.first.orEmpty()
                                selectedFeedKey = firstFeed
                                isSearchMode = false
                                searchKeyword = ""
                                selectedPlugin = p
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("进入")
                        }
                    }
                }
            }
        } else {
            val active = selectedPlugin!!
            val feedDefs = parseFeedDefs(active)
            val imgHeaders = pluginImageHeaders(active)

            item(key = "plaza-active-bar") {
                SettingsCard {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(active.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                statusMsg?.let {
                                    Text(
                                        it,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (errorCode.isNotBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    selectedPlugin = null
                                    items = emptyList()
                                    statusMsg = null
                                    errorCode = ""
                                    isSearchMode = false
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text("切换源") }
                        }

                        if (feedDefs.size > 1 && !isSearchMode) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                                feedDefs.forEach { (fk, flabel) ->
                                    FilterChip(
                                        selected = selectedFeedKey == fk,
                                        onClick = {
                                            selectedFeedKey = fk
                                            isSearchMode = false
                                        },
                                        label = { Text(flabel) },
                                    )
                                }
                            }
                        }

                        if (active.hasSearch) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = searchKeyword,
                                    onValueChange = { searchKeyword = it },
                                    label = { Text("站内搜索") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                Button(
                                    enabled = searchKeyword.isNotBlank() && !isLoading,
                                    onClick = {
                                        isSearchMode = true
                                        fetchList(active, selectedFeedKey, page = 1, append = false, keyword = searchKeyword.trim())
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Icon(Icons.Default.Search, contentDescription = "搜索") }
                            }
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (active.domains.isNotEmpty()) {
                                OutlinedButton(
                                    onClick = { webSessionTarget = active },
                                    modifier = Modifier.heightIn(min = 44.dp),
                                ) {
                                    Icon(Icons.Default.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Text("去验证/登录", modifier = Modifier.padding(start = 4.dp))
                                }
                            }
                            OutlinedButton(
                                onClick = { settingsTarget = active },
                                modifier = Modifier.heightIn(min = 44.dp),
                            ) {
                                Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                                Text("站点设置", modifier = Modifier.padding(start = 4.dp))
                            }
                            if (active.hasSearch || active.hasSubscriptionUpdates) {
                                OutlinedButton(
                                    onClick = {
                                        val target = searchKeyword.trim().ifBlank { active.name }
                                        val dim = if (searchKeyword.isNotBlank()) "search" else {
                                            runCatching {
                                                JSONArray(active.subscriptionDimensionsJson).optJSONObject(0)?.optString("key")
                                            }.getOrNull().orEmpty().ifBlank { "search" }
                                        }
                                        val res = AuroraCoreManager.upsertSubscription(active.key, dim, target, "${active.name}: $target", notify = true)
                                        statusMsg = res.fold(
                                            onSuccess = { "已加入订阅「${active.name}: $target」" },
                                            onFailure = { "订阅失败：${it.message}" },
                                        )
                                    },
                                    modifier = Modifier.heightIn(min = 44.dp),
                                ) {
                                    Icon(Icons.Default.BookmarkAdd, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Text("订阅此源", modifier = Modifier.padding(start = 4.dp))
                                }
                            }
                            TextButton(
                                onClick = {
                                    if (isSearchMode && searchKeyword.isNotBlank()) {
                                        fetchList(active, selectedFeedKey, page = 1, append = false, keyword = searchKeyword.trim())
                                    } else {
                                        isSearchMode = false
                                        reloadNonce++
                                    }
                                },
                                modifier = Modifier.heightIn(min = 44.dp),
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Text("重试", modifier = Modifier.padding(start = 4.dp))
                            }
                        }
                    }
                }
            }

            if (isLoading && items.isEmpty()) {
                item(key = "plaza-items-loading") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(16.dp)) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                        Text("正在加载 ${active.name}…")
                    }
                }
            }

            items(items) { row ->
                val coverUrl = row.optNonNullString("cover")
                val title = row.optNonNullString("title").ifBlank { row.optNonNullString("id") }
                SettingsCard {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { activeItem = active to row }
                            .padding(12.dp),
                    ) {
                        if (coverUrl.startsWith("https://")) {
                            val req = remember(coverUrl, imgHeaders) {
                                val builder = ImageRequest.Builder(context).data(coverUrl)
                                if (imgHeaders.isNotEmpty()) {
                                    val nh = NetworkHeaders.Builder().apply {
                                        imgHeaders.forEach { (k, v) -> add(k, v) }
                                    }.build()
                                    builder.httpHeaders(nh)
                                }
                                builder.build()
                            }
                            AsyncImage(
                                model = req,
                                contentDescription = title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .width(72.dp)
                                    .aspectRatio(0.75f)
                                    .clip(RoundedCornerShape(10.dp)),
                            )
                        } else {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.size(56.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(Icons.Default.Explore, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                title,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val meta = listOfNotNull(
                                row.optNonNullString("author").takeIf { it.isNotBlank() },
                                row.optNonNullString("duration").takeIf { it.isNotBlank() },
                                row.optNonNullString("workCode").takeIf { it.isNotBlank() },
                                row.optNonNullString("subtitle").takeIf { it.isNotBlank() },
                            ).joinToString(" · ")
                            if (meta.isNotBlank()) {
                                Text(
                                    meta,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            val desc = row.optNonNullString("description")
                            if (desc.isNotBlank()) {
                                Text(
                                    desc,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Button(onClick = { activeItem = active to row }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("打开")
                        }
                    }
                }
            }

            if (hasNextPage && !isLoading) {
                item(key = "plaza-load-more") {
                    OutlinedButton(
                        onClick = {
                            fetchList(
                                active,
                                selectedFeedKey,
                                page = currentPage + 1,
                                append = true,
                                keyword = if (isSearchMode) searchKeyword.trim() else null,
                            )
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text("加载更多（第 ${currentPage + 1} 页）")
                    }
                }
            }
        }
    }
}
