@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.aurorashelf.app.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ImageSearch
import androidx.compose.material.icons.filled.Leaderboard
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import com.aurorashelf.app.core.optNonNullString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurorashelf.app.core.AuroraCoreManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun ReverseImageSearchDialog(
    onDismiss: () -> Unit,
    onSearchKeyword: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var isRunning by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var engineResults by remember { mutableStateOf<List<JSONObject>>(emptyList()) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        isRunning = true
        errorMsg = null
        scope.launch {
            val out = withContext(Dispatchers.IO) {
                val b64 = AuroraCoreManager.stripExifAndEncodeJpegBase64(context, uri, 1280).getOrElse {
                    return@withContext Result.failure<JSONArray>(it)
                }
                AuroraCoreManager.runReverseSearchAllJson(b64, "image/jpeg")
            }
            isRunning = false
            out.fold(
                onSuccess = { arr ->
                    engineResults = List(arr.length()) { idx -> arr.optJSONObject(idx) ?: JSONObject() }
                },
                onFailure = { err ->
                    errorMsg = err.message ?: "反查失败"
                },
            )
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.ImageSearch, contentDescription = null) },
        title = { Text("多引擎以图搜图") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Text(
                    "选择本地图片后会自动清除 EXIF 隐私并缩放至 1280px，再并发查询所有已启用反查引擎（trace.moe / AnimeTrace / IQDB / E-Hentai SHA1 / Yandex / Google Lens）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    enabled = !isRunning,
                    onClick = { picker.launch("image/*") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    if (isRunning) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                    } else {
                        Text("选择图片开始识图")
                    }
                }
                errorMsg?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.heightIn(max = 320.dp)) {
                    items(engineResults) { er ->
                        val name = er.optNonNullString("sourceName").ifBlank { er.optNonNullString("sourceKey") }
                        val err = er.optNonNullString("error")
                        val itemsArr = er.optJSONArray("items")
                            ?: er.optJSONObject("items")?.optJSONArray("items")
                            ?: JSONArray()
                        SettingsCard {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(12.dp)) {
                                Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                if (err.isNotBlank()) {
                                    Text(err, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                } else if (itemsArr.length() == 0) {
                                    Text("暂无匹配结果", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                } else {
                                    for (i in 0 until minOf(itemsArr.length(), 4)) {
                                        val row = itemsArr.optJSONObject(i) ?: continue
                                        val title = row.optString("title", "未知结果")
                                        val sim = if (row.has("similarity")) " · ${row.optDouble("similarity")}%" else ""
                                        val kw = row.optNonNullString("keyword")
                                        val url = row.optNonNullString("url")
                                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                            Text("$title$sim", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                            if (kw.isNotBlank()) {
                                                TextButton(onClick = { onSearchKeyword(kw); onDismiss() }) { Text("搜") }
                                            } else if (url.startsWith("https://")) {
                                                TextButton(onClick = {
                                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                                }) {
                                                    Icon(Icons.Default.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
internal fun CrossSiteRankingsDialog(
    onDismiss: () -> Unit,
    onSearchKeyword: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val plugins by AuroraCoreManager.plugins.collectAsStateWithLifecycle()
    val rankPlugins = remember(plugins) { plugins.filter { it.hasRankings && it.enabled } }
    var selectedPluginKey by remember(rankPlugins) { mutableStateOf(rankPlugins.firstOrNull()?.key.orEmpty()) }
    var selectedRankKey by remember { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var rows by remember { mutableStateOf<List<JSONObject>>(emptyList()) }

    val activePlugin = rankPlugins.firstOrNull { it.key == selectedPluginKey }
    val rankDefs = remember(activePlugin) {
        val arr = runCatching { JSONArray(activePlugin?.rankingsJson ?: "[]") }.getOrDefault(JSONArray())
        List(arr.length()) { idx -> arr.optJSONObject(idx) ?: JSONObject() }
    }

    LaunchedEffect(activePlugin?.key, rankDefs) {
        if (selectedRankKey.isBlank() || rankDefs.none { it.optString("key") == selectedRankKey }) {
            selectedRankKey = rankDefs.firstOrNull()?.optString("key").orEmpty()
        }
    }

    LaunchedEffect(selectedPluginKey, selectedRankKey) {
        if (selectedPluginKey.isBlank() || selectedRankKey.isBlank()) return@LaunchedEffect
        isLoading = true
        errorMsg = null
        val res = withContext(Dispatchers.IO) {
            AuroraCoreManager.browsePlugin(selectedPluginKey, "ranking", JSONArray().put(selectedRankKey).put(JSONObject().put("page", 1)).toString())
        }
        isLoading = false
        res.fold(
            onSuccess = { obj ->
                if (!obj.optBoolean("ok", false)) {
                    errorMsg = obj.optJSONObject("error")?.optString("message") ?: "加载失败"
                    rows = emptyList()
                } else {
                    val arr = obj.optJSONObject("value")?.optJSONArray("items") ?: JSONArray()
                    rows = List(arr.length()) { idx -> arr.optJSONObject(idx) ?: JSONObject() }
                }
            },
            onFailure = { errorMsg = it.message ?: "请求失败"; rows = emptyList() },
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.Leaderboard, contentDescription = null) },
        title = { Text("跨站排行榜") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    rankPlugins.forEach { p ->
                        FilterChip(
                            selected = p.key == selectedPluginKey,
                            onClick = { selectedPluginKey = p.key; selectedRankKey = "" },
                            label = { Text(p.name.replace(" 资料", "").replace(" 榜单", "")) },
                        )
                    }
                }
                if (rankDefs.size > 1) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                        rankDefs.forEach { rd ->
                            val k = rd.optString("key")
                            FilterChip(
                                selected = k == selectedRankKey,
                                onClick = { selectedRankKey = k },
                                label = { Text(rd.optString("label", k)) },
                            )
                        }
                    }
                }
                if (isLoading) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                        Text("正在加载榜单…", style = MaterialTheme.typography.bodySmall)
                    }
                }
                errorMsg?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.heightIn(max = 320.dp)) {
                    items(rows) { item ->
                        val title = item.optString("title")
                        val code = item.optNonNullString("workCode")
                        val rating = item.optNonNullString("rating")
                        val url = item.optNonNullString("url")
                        SettingsCard {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    val meta = listOfNotNull(code.takeIf { it.isNotBlank() }, rating.takeIf { it.isNotBlank() }?.let { "评分 $it" }).joinToString(" · ")
                                    if (meta.isNotBlank()) Text(meta, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                TextButton(onClick = { onSearchKeyword(code.ifBlank { title }); onDismiss() }) { Text("聚合搜") }
                                if (url.startsWith("https://")) {
                                    TextButton(onClick = {
                                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                    }) { Text("原站") }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
