@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.aurorashelf.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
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
import com.aurorashelf.app.core.optNonNullString
import com.aurorashelf.app.core.AuroraCoreManager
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
    val lastError: String,
)

private data class SubscriptionEventItem(
    val eventKey: String,
    val sourceKey: String,
    val title: String,
    val isRead: Boolean,
)

private data class LibraryTrackItem(
    val trackKey: String,
    val sourceKey: String,
    val title: String,
    val mediaKind: String,
    val knownCount: Long,
    val latestChapterTitle: String,
    val autoCache: Boolean,
    val unreadDelta: Long,
)

@Composable
internal fun SubscriptionCenterPage(
    onBack: () -> Unit,
    showBackButton: Boolean = true,
) {
    val plugins by AuroraCoreManager.plugins.collectAsStateWithLifecycle()
    val subSources = remember(plugins) { plugins.filter { it.hasSubscriptionUpdates && it.enabled } }
    val scope = rememberCoroutineScope()

    var subs by remember { mutableStateOf<List<SubscriptionItem>>(emptyList()) }
    var events by remember { mutableStateOf<List<SubscriptionEventItem>>(emptyList()) }
    var tracks by remember { mutableStateOf<List<LibraryTrackItem>>(emptyList()) }
    var isSyncing by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }

    var newSource by remember { mutableStateOf(subSources.firstOrNull()?.key ?: "jable") }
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
                        identity = o.optString("identity"),
                        source = o.optString("source"),
                        dimension = o.optString("dimension"),
                        target = o.optString("target"),
                        label = o.optNonNullString("label").ifBlank { o.optNonNullString("target") },
                        enabled = o.optBoolean("enabled", true),
                        notify = o.optBoolean("notify", true),
                        lastError = o.optNonNullString("last_error"),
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
                        eventKey = o.optString("event_key"),
                        sourceKey = o.optString("source_key"),
                        title = o.optString("title"),
                        isRead = o.optBoolean("is_read", false),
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
                        trackKey = o.optString("track_key"),
                        sourceKey = o.optString("source_key"),
                        title = o.optString("title"),
                        mediaKind = o.optString("media_kind"),
                        knownCount = o.optLong("known_chapter_count"),
                        latestChapterTitle = o.optNonNullString("latest_chapter_title"),
                        autoCache = o.optBoolean("auto_cache", false),
                        unreadDelta = o.optLong("unread_delta"),
                    ),
                )
            }
        }
    }

    LaunchedEffect(Unit) { reload() }

    if (showAddDialog) {
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("添加订阅") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = newSource,
                        onValueChange = { newSource = it },
                        label = { Text("插件标识（如 jable / pixiv_illust / ao3_novel）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = newDim,
                        onValueChange = { newDim = it },
                        label = { Text("维度（search / code / posts / work）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = newTarget,
                        onValueChange = { newTarget = it },
                        label = { Text("订阅目标（关键词 / 番号 / 作者 ID / 作品 ID）") },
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
                    onClick = {
                        if (newSource.isNotBlank() && newTarget.isNotBlank()) {
                            AuroraCoreManager.upsertSubscription(
                                newSource.trim(),
                                newDim.trim().ifBlank { "search" },
                                newTarget.trim(),
                                newLabel.trim().ifBlank { newTarget.trim() },
                                notify = true,
                            )
                            newTarget = ""
                            newLabel = ""
                            showAddDialog = false
                            reload()
                        }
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
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text("新增订阅", modifier = Modifier.padding(start = 6.dp))
                        }
                        FilledTonalButton(
                            enabled = !isSyncing,
                            onClick = {
                                isSyncing = true
                                statusText = "正在检查订阅更新…"
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        AuroraCoreManager.runDueSubscriptions(forceAll = true, intervalMinutes = 60)
                                    }
                                    isSyncing = false
                                    statusText = res.fold(
                                        onSuccess = { obj ->
                                            "已完成：检查 ${obj.optInt("checked")} 项，新增 ${obj.optInt("new_events")} 条更新"
                                        },
                                        onFailure = { "检查失败：${it.message}" },
                                    )
                                    reload()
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
                        "尚未添加订阅。点击上方「新增订阅」可关注画师、标签、番号或连载小说。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            items(subs, key = { it.identity }) { item ->
                SettingsCard {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(item.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${item.source} · ${item.dimension} · ${item.target}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (item.lastError.isNotBlank()) {
                                Text("上次错误：${item.lastError}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                            }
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
                }
            }
        }

        item { SettingsSectionLabel("追更书架（${tracks.size}）") }
        items(tracks, key = { it.trackKey }) { tr ->
            SettingsCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(tr.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(
                            "${tr.sourceKey} · ${tr.mediaKind} · ${tr.knownCount} 章" +
                                if (tr.unreadDelta > 0) " · 未读 +${tr.unreadDelta}" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = tr.autoCache,
                        onCheckedChange = { on ->
                            AuroraCoreManager.setLibraryTrackAutoCache(tr.trackKey, on)
                            reload()
                        },
                    )
                    if (tr.unreadDelta > 0) {
                        TextButton(onClick = {
                            AuroraCoreManager.markLibraryTrackRead(tr.trackKey)
                            reload()
                        }) { Text("已读") }
                    }
                }
            }
        }

        item { SettingsSectionLabel("更新动态（${events.size}）") }
        items(events, key = { it.eventKey }) { ev ->
            SettingsCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                ) {
                    Icon(
                        Icons.Default.Notifications,
                        contentDescription = null,
                        tint = if (ev.isRead) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(ev.title, style = MaterialTheme.typography.bodyMedium, fontWeight = if (ev.isRead) FontWeight.Normal else FontWeight.SemiBold)
                        Text(ev.sourceKey, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
