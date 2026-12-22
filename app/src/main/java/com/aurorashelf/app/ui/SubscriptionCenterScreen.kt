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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurorashelf.app.core.AuroraCoreManager
import com.aurorashelf.app.core.InstalledPluginInfo
import com.aurorashelf.app.core.SiteSessionWebSheet
import com.aurorashelf.app.core.optNonNullString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private data class SubscriptionItem(
    val identity: String,
    val source: String,
    val dimension: String,
    val target: String,
    val label: String,
    val enabled: Boolean,
    val notify: Boolean,
    val baseline: Boolean,
    val seenCount: Long,
    val errorCode: String,
)

private data class SubscriptionEventItem(
    val eventKey: String,
    val source: String,
    val contentId: String,
    val title: String,
    val isRead: Boolean,
)

private data class LibraryTrackItem(
    val trackKey: String,
    val sourceKey: String,
    val workId: String,
    val title: String,
    val coverUrl: String,
    val mediaKind: String,
    val knownCount: Long,
    val latestChapterTitle: String,
    val autoCache: Boolean,
    val unreadChapters: Long,
)

internal data class SubDimensionOption(val key: String, val label: String, val hint: String)

internal fun parseSubDimensions(plugin: InstalledPluginInfo?): List<SubDimensionOption> {
    if (plugin == null) return listOf(SubDimensionOption("search", "关键词搜索", "输入搜索关键词"))
    val arr = runCatching { JSONArray(plugin.subscriptionDimensionsJson) }.getOrDefault(JSONArray())
    val out = buildList {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val k = o.optNonNullString("key")
            if (k.isNotBlank()) {
                add(
                    SubDimensionOption(
                        key = k,
                        label = o.optNonNullString("label").ifBlank { k },
                        hint = o.optNonNullString("hint").ifBlank { "输入订阅目标" },
                    ),
                )
            }
        }
    }
    return out.ifEmpty { listOf(SubDimensionOption("search", "关键词搜索", "输入搜索关键词")) }
}

@Composable
internal fun SubscriptionCenterPage(
    onBack: () -> Unit,
    showBackButton: Boolean = true,
) {
    val plugins by AuroraCoreManager.plugins.collectAsStateWithLifecycle()
    val isReady by AuroraCoreManager.isReady.collectAsStateWithLifecycle()
    val subSources = remember(plugins) {
        plugins
            .filter { !it.metadataOnly && !it.reverseSearchOnly && it.enabled && (it.hasSubscriptionUpdates || it.hasSearch) }
            .sortedWith(compareByDescending<InstalledPluginInfo> { it.hasSubscriptionUpdates }.thenBy { it.name })
    }
    val scope = rememberCoroutineScope()

    var subs by remember { mutableStateOf<List<SubscriptionItem>>(emptyList()) }
    var events by remember { mutableStateOf<List<SubscriptionEventItem>>(emptyList()) }
    var tracks by remember { mutableStateOf<List<LibraryTrackItem>>(emptyList()) }
    var isSyncing by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var activeViewer by remember { mutableStateOf<Pair<InstalledPluginInfo, JSONObject>?>(null) }
    var verifyPlugin by remember { mutableStateOf<InstalledPluginInfo?>(null) }

    var newSourceKey by remember(subSources) { mutableStateOf(subSources.firstOrNull { it.key == "danbooru_donmai" }?.key ?: subSources.firstOrNull()?.key ?: "mangadex_org") }
    var newDim by remember { mutableStateOf("search") }
    var newTarget by remember { mutableStateOf("") }
    var newLabel by remember { mutableStateOf("") }

    fun reload() {
        val subArr = runCatching { JSONArray(AuroraCoreManager.listSubscriptionsJson()) }.getOrDefault(JSONArray())
        subs = buildList {
            for (i in 0 until subArr.length()) {
                val o = subArr.optJSONObject(i) ?: continue
                add(
                    SubscriptionItem(
                        identity = o.optNonNullString("identity"),
                        source = o.optNonNullString("source"),
                        dimension = o.optNonNullString("dimension"),
                        target = o.optNonNullString("target"),
                        label = o.optNonNullString("label").ifBlank { o.optNonNullString("target") },
                        enabled = o.optBoolean("enabled", true),
                        notify = o.optBoolean("notify", true),
                        baseline = o.optBoolean("baseline", false),
                        seenCount = o.optLong("seenCount", 0L),
                        errorCode = o.optNonNullString("errorCode"),
                    ),
                )
            }
        }
        val evArr = runCatching { JSONArray(AuroraCoreManager.listSubscriptionEventsJson(limit = 50)) }.getOrDefault(JSONArray())
        events = buildList {
            for (i in 0 until evArr.length()) {
                val o = evArr.optJSONObject(i) ?: continue
                add(
                    SubscriptionEventItem(
                        eventKey = o.optNonNullString("eventKey"),
                        source = o.optNonNullString("source"),
                        contentId = o.optNonNullString("contentId"),
                        title = o.optNonNullString("title").ifBlank { o.optNonNullString("contentId") },
                        isRead = !o.optBoolean("unread", true),
                    ),
                )
            }
        }
        val trArr = runCatching { JSONArray(AuroraCoreManager.listLibraryTracksJson()) }.getOrDefault(JSONArray())
        tracks = buildList {
            for (i in 0 until trArr.length()) {
                val o = trArr.optJSONObject(i) ?: continue
                add(
                    LibraryTrackItem(
                        trackKey = o.optNonNullString("trackKey"),
                        sourceKey = o.optNonNullString("sourceKey"),
                        workId = o.optNonNullString("workId"),
                        title = o.optNonNullString("title").ifBlank { o.optNonNullString("workId") },
                        coverUrl = o.optNonNullString("coverUrl"),
                        mediaKind = o.optNonNullString("mediaKind"),
                        knownCount = o.optLong("knownChapterCount", 0L),
                        latestChapterTitle = o.optNonNullString("latestChapterTitle"),
                        autoCache = o.optBoolean("autoCache", false),
                        unreadChapters = o.optLong("unreadChapters", 0L),
                    ),
                )
            }
        }
    }

    LaunchedEffect(isReady) {
        if (isReady) reload()
    }

    BackHandler(enabled = activeViewer != null) {
        activeViewer = null
    }

    activeViewer?.let { (plugin, row) ->
        Phase3And4ViewerScreen(
            plugin = plugin,
            item = row,
            onBack = { activeViewer = null },
        )
        return
    }

    verifyPlugin?.let { plugin ->
        val url = plugin.homepage.ifBlank { plugin.domains.firstOrNull()?.let { "https://$it" } ?: "https://example.com" }
        SiteSessionWebSheet(
            sourceKey = plugin.key,
            sourceName = plugin.name,
            initialUrl = url,
            declaredDomains = plugin.domains,
            confirmationRuleJson = plugin.confirmationRuleJson,
            onSessionSynced = {
                verifyPlugin = null
                statusText = "已同步 ${plugin.name} 会话，可重新点击「立即检查」"
            },
            onDismiss = { verifyPlugin = null },
        )
    }

    if (showAddDialog) {
        val pickedPlugin = subSources.firstOrNull { it.key == newSourceKey }
        val dims = parseSubDimensions(pickedPlugin)
        val activeDim = dims.firstOrNull { it.key == newDim } ?: dims.first()
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("添加订阅") },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                ) {
                    Text("选择插件源", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                        subSources.take(18).forEach { p ->
                            FilterChip(
                                selected = newSourceKey == p.key,
                                onClick = {
                                    newSourceKey = p.key
                                    newDim = parseSubDimensions(p).first().key
                                },
                                label = { Text(p.name) },
                            )
                        }
                    }
                    Text("订阅维度", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        dims.forEach { d ->
                            FilterChip(
                                selected = activeDim.key == d.key,
                                onClick = { newDim = d.key },
                                label = { Text(d.label) },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = newTarget,
                        onValueChange = { newTarget = it },
                        label = { Text(activeDim.hint) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = newLabel,
                        onValueChange = { newLabel = it },
                        label = { Text("显示名称（可选）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = newSourceKey.isNotBlank() && newTarget.isNotBlank(),
                    onClick = {
                        AuroraCoreManager.upsertSubscription(
                            newSourceKey.trim(),
                            activeDim.key,
                            newTarget.trim(),
                            newLabel.trim().ifBlank { "${pickedPlugin?.name ?: newSourceKey}: ${newTarget.trim()}" },
                            notify = true,
                        )
                        newTarget = ""
                        newLabel = ""
                        showAddDialog = false
                        reload()
                    },
                ) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showAddDialog = false }) { Text("取消") } },
        )
    }

    SettingsSubpageScaffold(
        title = "订阅与追更",
        subtitle = "后台 60 分钟轮询 · 退避去重与自动缓存",
        onBack = onBack,
        listTag = "subscription-center-list",
        showBackButton = showBackButton,
    ) {
        item(key = "sub-actions") {
            SettingsCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(16.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = { showAddDialog = true },
                            enabled = isReady,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text("新增订阅", modifier = Modifier.padding(start = 6.dp))
                        }
                        FilledTonalButton(
                            enabled = isReady && !isSyncing,
                            onClick = {
                                isSyncing = true
                                statusText = "正在检查订阅更新…"
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        AuroraCoreManager.runDueSubscriptions(forceAll = true, intervalMinutes = 60)
                                    }
                                    isSyncing = false
                                    reload()
                                    statusText = res.fold(
                                        onSuccess = { obj ->
                                            val checked = obj.optInt("checkedSubscriptions", 0)
                                            val added = obj.optInt("newEvents", 0)
                                            val failed = obj.optInt("failedSubscriptions", 0)
                                            val trChecked = obj.optInt("checkedTracks", 0)
                                            val trUpdated = obj.optInt("updatedTracks", 0)
                                            val baseMsg = "检查订阅 $checked 项（失败 $failed），新增 $added 条更新；追更检查 $trChecked 项（更新 $trUpdated）"
                                            if (checked > 0 && added == 0 && failed == 0) {
                                                "$baseMsg。首次检查会自动建立基线，后续新内容将弹出提醒。"
                                            } else {
                                                baseMsg
                                            }
                                        },
                                        onFailure = { "检查失败：${it.message}" },
                                    )
                                }
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            if (isSyncing) {
                                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                            } else {
                                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                            Text("立即检查", modifier = Modifier.padding(start = 6.dp))
                        }
                    }
                    statusText?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    if (events.any { !it.isRead }) {
                        OutlinedButton(
                            onClick = {
                                AuroraCoreManager.markAllSubscriptionEventsRead()
                                reload()
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                            Text("全部标记已读", modifier = Modifier.padding(start = 6.dp))
                        }
                    }
                }
            }
        }

        item { SettingsSectionLabel("订阅列表（${subs.size}）") }
        if (subs.isEmpty()) {
            item {
                SettingsCard {
                    Text(
                        "尚未添加订阅。点击上方「新增订阅」，从已安装插件中选择画师、标签、番号或连载小说。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            items(subs, key = { it.identity.ifBlank { "sub-${it.source}-${it.target}" } }) { item ->
                val matchedPlugin = plugins.firstOrNull { it.key == item.source }
                SettingsCard {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(item.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "${matchedPlugin?.name ?: item.source} · ${item.dimension} · ${item.target}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                val syncHint = when {
                                    item.errorCode.isNotBlank() -> "上次错误：${item.errorCode}"
                                    item.baseline -> "已建立基线（已收录 ${item.seenCount} 条现有内容）"
                                    else -> "尚未执行首次检查，点击上方「立即检查」"
                                }
                                Text(
                                    syncHint,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (item.errorCode.isNotBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                )
                            }
                            Switch(
                                checked = item.enabled,
                                onCheckedChange = { on ->
                                    AuroraCoreManager.setSubscriptionFlags(item.identity, enabled = on, notify = item.notify)
                                    reload()
                                },
                            )
                            IconButton(onClick = {
                                AuroraCoreManager.deleteSubscription(item.identity)
                                reload()
                            }) {
                                Icon(Icons.Default.Delete, contentDescription = "删除订阅")
                            }
                        }
                        if (item.errorCode.isNotBlank() && matchedPlugin != null && matchedPlugin.domains.isNotEmpty()) {
                            OutlinedButton(
                                onClick = { verifyPlugin = matchedPlugin },
                                modifier = Modifier.heightIn(min = 44.dp),
                            ) { Text("去验证/登录 ${matchedPlugin.name}") }
                        }
                    }
                }
            }
        }

        item { SettingsSectionLabel("追更书架（${tracks.size}）") }
        items(tracks, key = { it.trackKey.ifBlank { "tr-${it.hashCode()}" } }) { tr ->
            val matchedPlugin = plugins.firstOrNull { it.key == tr.sourceKey }
            SettingsCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = matchedPlugin != null) {
                            matchedPlugin?.let { p ->
                                activeViewer = p to JSONObject()
                                    .put("id", tr.workId)
                                    .put("title", tr.title)
                                    .put("cover", tr.coverUrl)
                            }
                        }
                        .padding(14.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(tr.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        val meta = buildString {
                            append("${matchedPlugin?.name ?: tr.sourceKey} · ${tr.mediaKind} · ${tr.knownCount} 章")
                            if (tr.latestChapterTitle.isNotBlank()) append(" · ${tr.latestChapterTitle}")
                            if (tr.unreadChapters > 0) append(" · 未读 +${tr.unreadChapters}")
                        }
                        Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(
                        checked = tr.autoCache,
                        onCheckedChange = { on ->
                            AuroraCoreManager.setLibraryTrackAutoCache(tr.trackKey, on)
                            reload()
                        },
                    )
                    if (tr.unreadChapters > 0) {
                        TextButton(onClick = {
                            AuroraCoreManager.markLibraryTrackRead(tr.trackKey)
                            reload()
                        }) { Text("已读") }
                    }
                    IconButton(onClick = {
                        AuroraCoreManager.removeLibraryTrack(tr.trackKey)
                        reload()
                    }) {
                        Icon(Icons.Default.Delete, contentDescription = "移除追更")
                    }
                }
            }
        }

        item { SettingsSectionLabel("更新动态（${events.size}）") }
        items(events, key = { it.eventKey.ifBlank { "ev-${it.hashCode()}" } }) { ev ->
            val matchedPlugin = plugins.firstOrNull { it.key == ev.source }
            SettingsCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = matchedPlugin != null) {
                            matchedPlugin?.let { p ->
                                activeViewer = p to JSONObject()
                                    .put("id", ev.contentId)
                                    .put("title", ev.title)
                            }
                        }
                        .padding(14.dp),
                ) {
                    Icon(
                        Icons.Default.Notifications,
                        contentDescription = null,
                        tint = if (ev.isRead) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(ev.title, style = MaterialTheme.typography.bodyMedium, fontWeight = if (ev.isRead) FontWeight.Normal else FontWeight.SemiBold)
                        Text(matchedPlugin?.name ?: ev.source, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (!ev.isRead) {
                        TextButton(onClick = {
                            AuroraCoreManager.markSubscriptionEventRead(ev.eventKey)
                            reload()
                        }) { Text("标已读") }
                    }
                }
            }
        }
    }
}
