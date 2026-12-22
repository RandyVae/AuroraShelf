@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.aurorashelf.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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

@Composable
internal fun DiscoveryPlazaPage(
    onBack: () -> Unit,
    showBackButton: Boolean = true,
) {
    val plugins by AuroraCoreManager.plugins.collectAsStateWithLifecycle()
    val contentPlugins = remember(plugins) { plugins.filter { !it.metadataOnly && !it.reverseSearchOnly && it.enabled } }
    val scope = rememberCoroutineScope()

    var selectedType by remember { mutableStateOf("all") }
    var selectedPlugin by remember { mutableStateOf<InstalledPluginInfo?>(null) }
    var searchKeyword by remember { mutableStateOf("") }
    var items by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var isLoading by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var activeItem by remember { mutableStateOf<Pair<InstalledPluginInfo, JSONObject>?>(null) }

    val filteredPlugins = remember(contentPlugins, selectedType) {
        if (selectedType == "all") contentPlugins else contentPlugins.filter { it.type == selectedType }
    }

    BackHandler(enabled = activeItem != null) {
        activeItem = null
    }
    BackHandler(enabled = activeItem == null && selectedPlugin != null) {
        selectedPlugin = null
        items = emptyList()
        statusMsg = null
    }

    activeItem?.let { (plugin, row) ->
        Phase3And4ViewerScreen(
            plugin = plugin,
            item = row,
            onBack = { activeItem = null },
        )
        return
    }

    LaunchedEffect(selectedPlugin?.key) {
        val plugin = selectedPlugin ?: return@LaunchedEffect
        isLoading = true
        statusMsg = null
        val res = withContext(Dispatchers.IO) {
            AuroraCoreManager.browsePlugin(plugin.key, "feed", JSONArray().put("").put(JSONObject().put("page", 1)).toString())
        }
        isLoading = false
        res.fold(
            onSuccess = { obj ->
                if (obj.optBoolean("ok", false)) {
                    val arr = obj.optJSONObject("value")?.optJSONArray("items") ?: JSONArray()
                    items = List(arr.length()) { idx -> arr.optJSONObject(idx) ?: JSONObject() }
                    statusMsg = "已载入 ${items.size} 条"
                } else {
                    items = emptyList()
                    statusMsg = obj.optJSONObject("error")?.optNonNullString("message")?.ifBlank { null } ?: "站点暂不可达或需完成确认"
                }
            },
            onFailure = { items = emptyList(); statusMsg = it.message ?: "请求失败" },
        )
    }

    SettingsSubpageScaffold(
        title = "全品类发现广场",
        subtitle = "覆盖视频 / 短视频 / 图库 / 资讯 / 音声 / 小说 / 游戏 / AI 酒馆",
        onBack = onBack,
        listTag = "discovery-plaza-list",
        showBackButton = showBackButton,
    ) {
        item(key = "plaza-type-chips") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                PLAZA_TYPES.forEach { (key, label) ->
                    FilterChip(
                        selected = selectedType == key,
                        onClick = { selectedType = key; selectedPlugin = null; items = emptyList(); statusMsg = null },
                        label = { Text(label) },
                    )
                }
            }
        }

        if (selectedPlugin == null) {
            items(filteredPlugins, key = { it.key }) { p ->
                SettingsCard {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                    ) {
                        Icon(Icons.Default.Explore, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(p.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text("${p.type} · ${p.category} · v${p.version}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            if (p.description.isNotBlank()) {
                                Text(p.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Button(onClick = { selectedPlugin = p }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("进入")
                        }
                    }
                }
            }
        } else {
            val active = selectedPlugin!!
            item(key = "plaza-active-bar") {
                SettingsCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(active.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                statusMsg?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            }
                            Button(onClick = { selectedPlugin = null; items = emptyList() }) { Text("切换源") }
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
                                    onClick = {
                                        isLoading = true
                                        scope.launch {
                                            val res = withContext(Dispatchers.IO) {
                                                AuroraCoreManager.browsePlugin(
                                                    active.key,
                                                    "search",
                                                    JSONArray().put(JSONObject().put("keyword", searchKeyword).put("page", 1)).toString(),
                                                )
                                            }
                                            isLoading = false
                                            res.onSuccess { obj ->
                                                val arr = obj.optJSONObject("value")?.optJSONArray("items") ?: JSONArray()
                                                items = List(arr.length()) { idx -> arr.optJSONObject(idx) ?: JSONObject() }
                                                statusMsg = "搜索返回 ${items.size} 条"
                                            }
                                        }
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Icon(Icons.Default.Search, contentDescription = "搜索") }
                            }
                        }
                    }
                }
            }
            if (isLoading) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(16.dp)) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                        Text("加载中…")
                    }
                }
            }
            items(items) { row ->
                SettingsCard {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(row.optNonNullString("title", row.optNonNullString("id")), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            val meta = listOfNotNull(
                                row.optNonNullString("author").takeIf { it.isNotBlank() },
                                row.optNonNullString("duration").takeIf { it.isNotBlank() },
                                row.optNonNullString("workCode").takeIf { it.isNotBlank() },
                            ).joinToString(" · ")
                            if (meta.isNotBlank()) Text(meta, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Button(onClick = { activeItem = active to row }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("打开")
                        }
                    }
                }
            }
        }
    }
}
