@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.aurorashelf.app.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.speech.tts.TextToSpeech
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.aurorashelf.app.core.optNonNullString
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.aurorashelf.app.core.AuroraCoreManager
import com.aurorashelf.app.core.InstalledPluginInfo
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun Phase3And4ViewerScreen(
    plugin: InstalledPluginInfo,
    item: JSONObject,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val itemId = item.optString("id")
    val itemTitle = item.optString("title", itemId)

    var detail by remember { mutableStateOf<JSONObject?>(null) }
    var textBody by remember { mutableStateOf("") }
    var statusMsg by remember { mutableStateOf("正在加载详情…") }
    var novelTheme by remember { mutableStateOf("light") }
    var novelFontSize by remember { mutableFloatStateOf(17f) }
    var sandboxUrl by remember { mutableStateOf<String?>(null) }
    var mediaStreamUrl by remember { mutableStateOf<String?>(null) }
    var gameResources by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var rawLyrics by remember { mutableStateOf("") }
    var parsedCues by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var sleepTimerMinutes by remember { mutableStateOf(0) }
    var tts by remember { mutableStateOf<TextToSpeech?>(null) }

    val inlinePlayer = remember(mediaStreamUrl) {
        val url = mediaStreamUrl?.takeIf { it.startsWith("https://") } ?: return@remember null
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(url))
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(inlinePlayer) {
        onDispose { inlinePlayer?.release() }
    }
    LaunchedEffect(sleepTimerMinutes, inlinePlayer) {
        if (sleepTimerMinutes > 0 && inlinePlayer != null) {
            delay(sleepTimerMinutes * 60_000L)
            inlinePlayer.pause()
            sleepTimerMinutes = 0
        }
    }

    DisposableEffect(Unit) {
        val engine = TextToSpeech(context) { st ->
            if (st == TextToSpeech.SUCCESS) {
                tts?.language = Locale.SIMPLIFIED_CHINESE
            }
        }
        tts = engine
        onDispose {
            engine.stop()
            engine.shutdown()
        }
    }

    LaunchedEffect(plugin.key, itemId) {
        val res = withContext(Dispatchers.IO) {
            AuroraCoreManager.browsePlugin(plugin.key, "detail", JSONArray().put(itemId).toString())
        }
        res.onSuccess { obj ->
            val d = obj.optJSONObject("value")
            detail = d
            statusMsg = if (d != null) "已加载" else (obj.optJSONObject("error")?.optString("message") ?: "暂无详情")
            if (d != null && plugin.hasTextChapter) {
                val chId = d.optNonNullString("singleChapterId").ifBlank {
                    d.optJSONArray("chapters")?.optJSONObject(0)?.optNonNullString("id").orEmpty()
                }
                if (chId.isNotBlank()) {
                    val tr = withContext(Dispatchers.IO) {
                        AuroraCoreManager.browsePlugin(plugin.key, "textChapter", JSONArray().put(chId).toString())
                    }
                    tr.onSuccess { tobj ->
                        textBody = tobj.optJSONObject("value")?.optString("text").orEmpty()
                    }
                }
            }
            if (plugin.hasGameResources) {
                val gr = withContext(Dispatchers.IO) {
                    AuroraCoreManager.browsePlugin(plugin.key, "gameResources", JSONArray().put(itemId).toString())
                }
                gr.onSuccess { gobj ->
                    val arr = gobj.optJSONArray("value") ?: JSONArray()
                    gameResources = List(arr.length()) { idx -> arr.optJSONObject(idx) ?: JSONObject() }
                }
            }
            if (plugin.hasVideos && (plugin.category == "shortvideo" || plugin.type == "video" || plugin.type == "voice")) {
                val vr = withContext(Dispatchers.IO) {
                    AuroraCoreManager.browsePlugin(plugin.key, "videos", JSONArray().put(itemId).toString())
                }
                vr.onSuccess { vobj ->
                    val arr = vobj.optJSONArray("value")
                    val firstUrl = arr?.optJSONObject(0)?.optString("url").orEmpty()
                    if (firstUrl.startsWith("https://")) mediaStreamUrl = firstUrl
                }
            }
            if (plugin.hasOnlineGame) {
                val og = withContext(Dispatchers.IO) {
                    AuroraCoreManager.browsePlugin(plugin.key, "onlineGame", JSONArray().put(itemId).toString())
                }
                og.onSuccess { oobj ->
                    sandboxUrl = oobj.optJSONObject("value")?.optString("url")
                }
            }
        }.onFailure { statusMsg = it.message ?: "加载失败" }
    }

    val (bgColor, fgColor) = when (novelTheme) {
        "sepia" -> Color(0xFFF4ECD8) to Color(0xFF3E3022)
        "green" -> Color(0xFFE3EFE2) to Color(0xFF1E3220)
        "dark" -> Color(0xFF15171A) to Color(0xFFE6E8EC)
        else -> MaterialTheme.colorScheme.background to MaterialTheme.colorScheme.onBackground
    }

    if (plugin.type == "novel" || plugin.type == "article") {
        Surface(color = bgColor, contentColor = fgColor, modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("返回") }
                    Text(itemTitle, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("light" to "日间", "sepia" to "羊皮纸", "green" to "护眼", "dark" to "夜间").forEach { (k, label) ->
                        FilterChip(selected = novelTheme == k, onClick = { novelTheme = k }, label = { Text(label) })
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("字号 ${novelFontSize.toInt()}", style = MaterialTheme.typography.labelMedium)
                    Slider(value = novelFontSize, onValueChange = { novelFontSize = it }, valueRange = 13f..26f, modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = {
                        AuroraCoreManager.addNovelBookmark(
                            "${plugin.key}:$itemId", itemId, itemTitle, 0, textBody.take(60), "快速书签",
                        )
                    }) { Icon(Icons.Default.BookmarkAdd, contentDescription = "加书签") }
                    OutlinedButton(onClick = {
                        tts?.speak(textBody.take(2000), TextToSpeech.QUEUE_FLUSH, null, "novel_tts")
                    }) { Icon(Icons.Default.VolumeUp, contentDescription = "朗读") }
                }
                Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    Text(
                        textBody.ifBlank { statusMsg },
                        fontSize = novelFontSize.sp,
                        lineHeight = (novelFontSize * 1.65f).sp,
                        color = fgColor,
                    )
                }
            }
        }
        return
    }

    SettingsSubpageScaffold(
        title = itemTitle,
        subtitle = "${plugin.name} · ${plugin.type}",
        onBack = onBack,
        listTag = "phase34-viewer-list",
    ) {
        item {
            SettingsCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(16.dp)) {
                    Text("状态：$statusMsg", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    val desc = detail?.optNonNullString("description").orEmpty()
                    if (desc.isNotBlank()) Text(desc, style = MaterialTheme.typography.bodyMedium)
                    val url = detail?.optNonNullString("url").orEmpty()
                    if (url.startsWith("https://")) {
                        Button(onClick = {
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                        }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Icon(Icons.Default.OpenInBrowser, contentDescription = null)
                            Text("在浏览器打开原站", modifier = Modifier.padding(start = 6.dp))
                        }
                    }
                    OutlinedButton(onClick = {
                        AuroraCoreManager.upsertLibraryTrack(
                            plugin.key, itemId, itemTitle, item.optNonNullString("cover"),
                            plugin.type, (detail?.optJSONArray("chapters")?.length() ?: 1).toLong(),
                            "", "", autoCache = false,
                        )
                        statusMsg = "已加入追更书架"
                    }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("加入追更书架")
                    }
                }
            }
        }

        if (inlinePlayer != null) {
            item {
                SettingsCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(12.dp)) {
                        AndroidView(
                            factory = { ctx -> PlayerView(ctx).apply { player = inlinePlayer } },
                            update = { pv -> pv.player = inlinePlayer },
                            modifier = Modifier.fillMaxWidth().height(if (plugin.type == "voice") 140.dp else 320.dp),
                        )
                        if (plugin.type == "voice") {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(0 to "定时关", 15 to "15m", 30 to "30m", 60 to "60m").forEach { (m, label) ->
                                    FilterChip(
                                        selected = sleepTimerMinutes == m,
                                        onClick = { sleepTimerMinutes = m },
                                        label = { Text(label) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (plugin.type == "voice") {
            item {
                SettingsCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(12.dp)) {
                        Text("同步字幕（LRC / VTT / SRT）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        OutlinedTextField(
                            value = rawLyrics,
                            onValueChange = { rawLyrics = it },
                            label = { Text("粘贴 LRC/VTT/SRT 文本预览时间轴") },
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = {
                                val arr = runCatching { JSONArray(AuroraCoreManager.parseTimedLyricsJson(rawLyrics)) }.getOrDefault(JSONArray())
                                parsedCues = List(arr.length()) { idx -> arr.optJSONObject(idx) ?: JSONObject() }
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) { Text("解析时间轴") }
                        parsedCues.take(8).forEach { cue ->
                            Text(
                                "[${cue.optLong("start_ms") / 1000}s] ${cue.optString("text")}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            val chs = detail?.optJSONArray("chapters") ?: JSONArray()
            items((0 until chs.length()).toList()) { idx ->
                val ch = chs.optJSONObject(idx) ?: return@items
                SettingsCard {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                        Text(ch.optString("title", "音轨 ${idx + 1}"), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Button(onClick = {
                            val u = ch.optString("url")
                            if (u.startsWith("https://")) {
                                mediaStreamUrl = u
                            }
                        }) { Icon(Icons.Default.PlayArrow, contentDescription = "播放") }
                    }
                }
            }
        }

        if (gameResources.isNotEmpty()) {
            items(gameResources) { res ->
                SettingsCard {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(res.optString("label", "资源"), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            val meta = listOfNotNull(
                                res.optNonNullString("platform").takeIf { it.isNotBlank() },
                                res.optNonNullString("password").takeIf { it.isNotBlank() }?.let { "提取码：$it" },
                            ).joinToString(" · ")
                            if (meta.isNotBlank()) Text(meta, style = MaterialTheme.typography.labelSmall)
                        }
                        Button(onClick = {
                            val u = res.optString("url")
                            if (u.startsWith("https://")) {
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) }
                            }
                        }) { Text("打开") }
                    }
                }
            }
        }

        sandboxUrl?.takeIf { it.startsWith("https://") }?.let { url ->
            item {
                SettingsCard {
                    AndroidView(
                        factory = { ctx ->
                            WebView(ctx).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = false
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                CookieManager.getInstance().setAcceptCookie(false)
                                webViewClient = WebViewClient()
                                loadUrl(url)
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(420.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun AiTavernPage(
    onBack: () -> Unit,
    showBackButton: Boolean = true,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cards by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var activeCard by remember { mutableStateOf<JSONObject?>(null) }
    var endpoint by remember { mutableStateOf("https://api.openai.com/v1/chat/completions") }
    var model by remember { mutableStateOf("gpt-4o-mini") }
    var apiKey by remember { mutableStateOf("") }
    var userInput by remember { mutableStateOf("") }
    var history by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var statusMsg by remember { mutableStateOf<String?>(null) }

    fun reloadCards() {
        val arr = runCatching { JSONArray(AuroraCoreManager.listTavernCardsJson()) }.getOrDefault(JSONArray())
        cards = List(arr.length()) { idx -> arr.optJSONObject(idx) ?: JSONObject() }
    }

    BackHandler(enabled = activeCard != null) {
        activeCard = null
    }

    LaunchedEffect(Unit) { reloadCards() }

    val cardPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return@withContext Result.failure(IllegalStateException("无法读取文件"))
                AuroraCoreManager.importTavernCardBytes("", bytes)
            }
            res.fold(
                onSuccess = { obj ->
                    statusMsg = "已导入角色卡：${obj.optJSONObject("card")?.optString("name")}"
                    reloadCards()
                },
                onFailure = { statusMsg = "导入失败：${it.message}" },
            )
        }
    }

    SettingsSubpageScaffold(
        title = "AI 酒馆",
        subtitle = "V1/V2/PNG 角色卡 + 世界书 + OpenAI 兼容接口",
        onBack = onBack,
        listTag = "ai-tavern-list",
        showBackButton = showBackButton,
    ) {
        item {
            SettingsCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(16.dp)) {
                    Button(
                        onClick = { cardPicker.launch(arrayOf("application/json", "image/png", "*/*")) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("导入 V2 JSON / PNG 角色卡") }
                    OutlinedTextField(value = endpoint, onValueChange = { endpoint = it }, label = { Text("HTTPS 模型接口") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = model, onValueChange = { model = it }, label = { Text("模型名") }, singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedTextField(value = apiKey, onValueChange = { apiKey = it }, label = { Text("API Key（仅内存）") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.weight(1f))
                    }
                    statusMsg?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
                }
            }
        }

        if (activeCard == null) {
            item { SettingsSectionLabel("本地角色卡（${cards.size}）") }
            items(cards) { c ->
                SettingsCard {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(c.optString("name", "未命名"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(c.optNonNullString("creator"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Button(onClick = {
                            activeCard = c
                            val cardObj = runCatching { JSONObject(c.optString("card_json", "{}")) }.getOrDefault(JSONObject())
                            val greet = cardObj.optNonNullString("first_mes")
                            history = if (greet.isNotBlank()) listOf("assistant" to greet) else emptyList()
                        }) { Text("对话") }
                    }
                }
            }
        } else {
            val card = activeCard!!
            item {
                SettingsCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Text(card.optString("name"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            OutlinedButton(onClick = { activeCard = null }) { Text("换卡") }
                        }
                        history.forEach { (role, content) ->
                            Surface(
                                color = if (role == "user") MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(content, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(10.dp))
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = userInput,
                                onValueChange = { userInput = it },
                                label = { Text("发送消息…") },
                                modifier = Modifier.weight(1f),
                            )
                            Button(
                                enabled = userInput.isNotBlank(),
                                onClick = {
                                    val msgText = userInput.trim()
                                    userInput = ""
                                    val nextHistory = history + ("user" to msgText)
                                    history = nextHistory
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            val histArr = JSONArray()
                                            nextHistory.forEach { (r, t) -> histArr.put(JSONObject().put("role", r).put("content", t)) }
                                            val promptJson = AuroraCoreManager.buildTavernPromptJson(
                                                card.optString("card_json", "{}"), histArr.toString(), "User", 16000,
                                            ).getOrElse { return@withContext Result.failure<String>(it) }
                                            AuroraCoreManager.callOpenAiCompatibleChat(endpoint, apiKey, model, promptJson)
                                        }
                                        res.fold(
                                            onSuccess = { reply ->
                                                history = nextHistory + ("assistant" to reply)
                                                val histArr = JSONArray()
                                                history.forEach { (r, t) -> histArr.put(JSONObject().put("role", r).put("content", t)) }
                                                AuroraCoreManager.saveTavernSession("sess_${card.optString("card_id")}", card.optString("card_id"), card.optString("name"), "User", histArr.toString())
                                            },
                                            onFailure = { statusMsg = it.message },
                                        )
                                    }
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Icon(Icons.Default.Send, contentDescription = "发送") }
                        }
                    }
                }
            }
        }
    }
}
