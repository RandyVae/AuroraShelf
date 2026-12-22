@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import com.aurorashelf.app.core.AuroraCoreManager
import com.aurorashelf.app.core.InstalledPluginInfo
import com.aurorashelf.app.core.SiteSessionWebSheet
import com.aurorashelf.app.core.optNonNullString
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private data class GalleryPage(val url: String, val headers: Map<String, String>)

private fun jsonHeadersToMap(obj: JSONObject?): Map<String, String> {
    if (obj == null) return emptyMap()
    val out = mutableMapOf<String, String>()
    val keys = obj.keys()
    while (keys.hasNext()) {
        val k = keys.next()
        val v = obj.optString(k)
        if (k.isNotBlank() && v.isNotBlank() && v != "null") out[k] = v
    }
    return out
}

@androidx.annotation.OptIn(UnstableApi::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun Phase3And4ViewerScreen(
    plugin: InstalledPluginInfo,
    item: JSONObject,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val itemId = item.optNonNullString("id")
    val itemTitle = item.optNonNullString("title").ifBlank { itemId }

    var detail by remember { mutableStateOf<JSONObject?>(null) }
    var textBody by remember { mutableStateOf("") }
    var textImages by remember { mutableStateOf<List<String>>(emptyList()) }
    var chapters by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var activeChapterId by remember { mutableStateOf("") }
    var galleryPages by remember { mutableStateOf<List<GalleryPage>>(emptyList()) }
    var statusMsg by remember { mutableStateOf("正在加载详情…") }
    var isLoading by remember { mutableStateOf(true) }
    var isChapterLoading by remember { mutableStateOf(false) }
    var errorCode by remember { mutableStateOf("") }
    var showVerifySheet by remember { mutableStateOf(false) }
    var reloadNonce by remember { mutableIntStateOf(0) }

    var novelTheme by remember { mutableStateOf("light") }
    var novelFontSize by remember { mutableFloatStateOf(17f) }
    var sandboxUrl by remember { mutableStateOf<String?>(null) }
    var sandboxHeaders by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var mediaStreamUrl by remember { mutableStateOf<String?>(null) }
    var mediaStreamHeaders by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var gameResources by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var rawLyrics by remember { mutableStateOf("") }
    var parsedCues by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var sleepTimerMinutes by remember { mutableStateOf(0) }
    var tts by remember { mutableStateOf<TextToSpeech?>(null) }

    val defaultImgHeaders = remember(plugin.imageHeadersJson, plugin.homepage) { pluginImageHeaders(plugin) }

    val inlinePlayer = remember(mediaStreamUrl, mediaStreamHeaders) {
        val url = mediaStreamUrl?.takeIf { it.startsWith("https://") } ?: return@remember null
        val dsFactory = DefaultHttpDataSource.Factory().apply {
            setAllowCrossProtocolRedirects(true)
            if (mediaStreamHeaders.isNotEmpty()) {
                setDefaultRequestProperties(mediaStreamHeaders)
            }
        }
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dsFactory))
            .build()
            .apply {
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

    fun loadComicChapter(chId: String) {
        if (chId.isBlank()) return
        scope.launch {
            isChapterLoading = true
            val cr = withContext(Dispatchers.IO) {
                AuroraCoreManager.browsePlugin(plugin.key, "chapter", JSONArray().put(chId).toString())
            }
            isChapterLoading = false
            cr.onSuccess { cobj ->
                if (!cobj.optBoolean("ok", true)) {
                    statusMsg = cobj.optJSONObject("error")?.optNonNullString("message") ?: "章节加载失败"
                    return@onSuccess
                }
                val rawArr = cobj.optJSONArray("value")
                    ?: cobj.optJSONObject("value")?.optJSONArray("pages")
                    ?: JSONArray()
                val parsed = buildList {
                    for (i in 0 until rawArr.length()) {
                        val entry = rawArr.opt(i)
                        when (entry) {
                            is JSONObject -> {
                                val u = entry.optNonNullString("url")
                                if (u.startsWith("https://")) {
                                    val merged = defaultImgHeaders + jsonHeadersToMap(entry.optJSONObject("headers"))
                                    add(GalleryPage(u, merged))
                                }
                            }
                            is String -> if (entry.startsWith("https://")) add(GalleryPage(entry, defaultImgHeaders))
                        }
                    }
                }
                galleryPages = parsed
                activeChapterId = chId
                statusMsg = if (parsed.isEmpty()) "该章节暂无直连图片，可在浏览器打开原站查看" else "已载入 ${parsed.size} 页图片"
            }.onFailure {
                statusMsg = it.message ?: "章节加载失败"
            }
        }
    }

    fun loadTextChapter(chId: String) {
        if (chId.isBlank()) return
        scope.launch {
            isChapterLoading = true
            val tr = withContext(Dispatchers.IO) {
                AuroraCoreManager.browsePlugin(plugin.key, "textChapter", JSONArray().put(chId).toString())
            }
            isChapterLoading = false
            tr.onSuccess { tobj ->
                if (!tobj.optBoolean("ok", true)) {
                    statusMsg = tobj.optJSONObject("error")?.optNonNullString("message") ?: "正文提取失败"
                    return@onSuccess
                }
                val value = tobj.optJSONObject("value")
                textBody = value?.optNonNullString("text").orEmpty()
                val imgsArr = value?.optJSONArray("images") ?: JSONArray()
                textImages = List(imgsArr.length()) { idx -> imgsArr.optString(idx) }.filter { it.startsWith("https://") }
                activeChapterId = chId
                statusMsg = if (textBody.isBlank()) "未提取到正文内容" else "已加载正文（${textBody.length} 字）"
            }.onFailure {
                statusMsg = it.message ?: "正文提取失败"
            }
        }
    }

    if (showVerifySheet) {
        val url = plugin.homepage.ifBlank { plugin.domains.firstOrNull()?.let { "https://$it" } ?: "https://example.com" }
        SiteSessionWebSheet(
            sourceKey = plugin.key,
            sourceName = plugin.name,
            initialUrl = url,
            declaredDomains = plugin.domains,
            confirmationRuleJson = plugin.confirmationRuleJson,
            onSessionSynced = {
                showVerifySheet = false
                reloadNonce++
            },
            onDismiss = { showVerifySheet = false },
        )
    }

    LaunchedEffect(plugin.key, itemId, reloadNonce) {
        isLoading = true
        errorCode = ""
        val res = withContext(Dispatchers.IO) {
            AuroraCoreManager.browsePlugin(plugin.key, "detail", JSONArray().put(itemId).toString())
        }
        isLoading = false
        res.onSuccess { obj ->
            val d = obj.optJSONObject("value")
            detail = d
            if (d == null) {
                val errObj = obj.optJSONObject("error")
                errorCode = errObj?.optNonNullString("code").orEmpty()
                statusMsg = errObj?.optNonNullString("message")?.ifBlank { null } ?: "暂无详情"
                return@onSuccess
            }
            val chArr = d.optJSONArray("chapters") ?: JSONArray()
            val chList = List(chArr.length()) { idx -> chArr.optJSONObject(idx) ?: JSONObject() }
            chapters = chList
            statusMsg = "已加载"

            val firstChId = d.optNonNullString("singleChapterId").ifBlank {
                chList.firstOrNull()?.optNonNullString("id").orEmpty()
            }.ifBlank { itemId }

            if (plugin.hasTextChapter) {
                loadTextChapter(firstChId)
            }
            if ((plugin.type == "comic" || plugin.hasChapter) && !plugin.hasTextChapter && firstChId.isNotBlank()) {
                val targetCh = if (d.optNonNullString("singleChapterId") == "1" || d.optNonNullString("singleChapterId") == "_") itemId else firstChId
                loadComicChapter(targetCh)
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
                    val first = arr?.optJSONObject(0)
                    val firstUrl = first?.optNonNullString("url").orEmpty()
                    if (firstUrl.startsWith("https://")) {
                        mediaStreamHeaders = defaultImgHeaders + jsonHeadersToMap(first?.optJSONObject("headers"))
                        mediaStreamUrl = firstUrl
                    }
                }
            }
            if (mediaStreamUrl == null && plugin.hasWebVideo) {
                val wv = withContext(Dispatchers.IO) {
                    AuroraCoreManager.browsePlugin(plugin.key, "webVideo", JSONArray().put(itemId).toString())
                }
                wv.onSuccess { wobj ->
                    val v = wobj.optJSONObject("value")
                    val wUrl = v?.optNonNullString("url").orEmpty()
                    if (wUrl.startsWith("https://")) {
                        sandboxHeaders = jsonHeadersToMap(v?.optJSONObject("headers"))
                        sandboxUrl = wUrl
                    }
                }
            }
            if (plugin.hasOnlineGame) {
                val og = withContext(Dispatchers.IO) {
                    AuroraCoreManager.browsePlugin(plugin.key, "onlineGame", JSONArray().put(itemId).toString())
                }
                og.onSuccess { oobj ->
                    sandboxUrl = oobj.optJSONObject("value")?.optNonNullString("url")?.takeIf { it.startsWith("https://") }
                }
            }
        }.onFailure {
            errorCode = "NETWORK"
            statusMsg = it.message ?: "加载失败"
        }
    }

    val (bgColor, fgColor) = when (novelTheme) {
        "sepia" -> Color(0xFFF4ECD8) to Color(0xFF3E3022)
        "green" -> Color(0xFFE3EFE2) to Color(0xFF1E3220)
        "dark" -> Color(0xFF15171A) to Color(0xFFE6E8EC)
        else -> MaterialTheme.colorScheme.background to MaterialTheme.colorScheme.onBackground
    }

    if (plugin.type == "novel" || plugin.type == "article") {
        val currentIdx = chapters.indexOfFirst { it.optNonNullString("id") == activeChapterId }
        Surface(color = bgColor, contentColor = fgColor, modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("返回") }
                    Text(
                        itemTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (plugin.domains.isNotEmpty() && (textBody.isBlank() || errorCode.isNotBlank())) {
                        OutlinedButton(onClick = { showVerifySheet = true }, modifier = Modifier.heightIn(min = 44.dp)) { Text("验证") }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    listOf("light" to "日间", "sepia" to "羊皮纸", "green" to "护眼", "dark" to "夜间").forEach { (k, label) ->
                        FilterChip(selected = novelTheme == k, onClick = { novelTheme = k }, label = { Text(label) })
                    }
                }
                if (chapters.size > 1) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(
                            enabled = currentIdx > 0 && !isChapterLoading,
                            onClick = { loadTextChapter(chapters[currentIdx - 1].optNonNullString("id")) },
                        ) { Text("上一章") }
                        Text("${(currentIdx.coerceAtLeast(0)) + 1}/${chapters.size}", style = MaterialTheme.typography.labelMedium)
                        OutlinedButton(
                            enabled = currentIdx >= 0 && currentIdx < chapters.lastIndex && !isChapterLoading,
                            onClick = { loadTextChapter(chapters[currentIdx + 1].optNonNullString("id")) },
                        ) { Text("下一章") }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("字号 ${novelFontSize.toInt()}", style = MaterialTheme.typography.labelMedium)
                    Slider(value = novelFontSize, onValueChange = { novelFontSize = it }, valueRange = 13f..26f, modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = {
                        AuroraCoreManager.addNovelBookmark(
                            "${plugin.key}:$itemId", activeChapterId.ifBlank { itemId }, itemTitle, 0, textBody.take(60), "快速书签",
                        )
                        statusMsg = "已添加书签"
                    }) { Icon(Icons.Default.BookmarkAdd, contentDescription = "加书签") }
                    OutlinedButton(onClick = {
                        tts?.speak(textBody.take(2000), TextToSpeech.QUEUE_FLUSH, null, "novel_tts")
                    }) { Icon(Icons.Default.VolumeUp, contentDescription = "朗读") }
                }
                Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (isLoading || isChapterLoading) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                            Text(statusMsg, color = fgColor)
                        }
                    } else if (textBody.isBlank()) {
                        Text(statusMsg, fontSize = novelFontSize.sp, color = fgColor)
                        detail?.optNonNullString("url")?.takeIf { it.startsWith("https://") }?.let { u ->
                            Button(onClick = {
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) }
                            }) { Text("在浏览器打开原站") }
                        }
                    } else {
                        Text(
                            textBody,
                            fontSize = novelFontSize.sp,
                            lineHeight = (novelFontSize * 1.65f).sp,
                            color = fgColor,
                        )
                    }
                    textImages.forEach { imgUrl ->
                        val req = remember(imgUrl, defaultImgHeaders) {
                            val b = ImageRequest.Builder(context).data(imgUrl)
                            if (defaultImgHeaders.isNotEmpty()) {
                                b.httpHeaders(NetworkHeaders.Builder().apply { defaultImgHeaders.forEach { (k, v) -> add(k, v) } }.build())
                            }
                            b.build()
                        }
                        AsyncImage(
                            model = req,
                            contentDescription = itemTitle,
                            contentScale = ContentScale.FillWidth,
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)),
                        )
                    }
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
                    Text(
                        "状态：$statusMsg",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (errorCode.isNotBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                    val desc = detail?.optNonNullString("description").orEmpty()
                    if (desc.isNotBlank()) Text(desc, style = MaterialTheme.typography.bodyMedium)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val url = detail?.optNonNullString("url").orEmpty()
                        if (url.startsWith("https://")) {
                            Button(onClick = {
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                            }, modifier = Modifier.heightIn(min = 48.dp)) {
                                Icon(Icons.Default.OpenInBrowser, contentDescription = null)
                                Text("打开原站", modifier = Modifier.padding(start = 6.dp))
                            }
                        }
                        OutlinedButton(onClick = {
                            AuroraCoreManager.upsertLibraryTrack(
                                plugin.key, itemId, itemTitle,
                                detail?.optNonNullString("cover").orEmpty().ifBlank { item.optNonNullString("cover") },
                                plugin.type, chapters.size.coerceAtLeast(1).toLong(),
                                chapters.lastOrNull()?.optNonNullString("id").orEmpty(),
                                chapters.lastOrNull()?.optNonNullString("title").orEmpty(),
                                autoCache = false,
                            )
                            statusMsg = "已加入追更书架"
                        }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("加入追更书架")
                        }
                        if (plugin.type == "tavern") {
                            Button(onClick = {
                                val cardObj = JSONObject()
                                    .put("spec", "chara_card_v2")
                                    .put("spec_version", "2.0")
                                    .put(
                                        "data",
                                        JSONObject()
                                            .put("name", detail?.optNonNullString("title").orEmpty().ifBlank { itemTitle })
                                            .put("creator", detail?.optNonNullString("author").orEmpty().ifBlank { item.optNonNullString("author") })
                                            .put("description", desc.ifBlank { item.optNonNullString("description") })
                                            .put("first_mes", "你好，我是 ${detail?.optNonNullString("title").orEmpty().ifBlank { itemTitle }}。")
                                            .put("tags", detail?.optJSONArray("tags") ?: JSONArray()),
                                    )
                                val res = AuroraCoreManager.importTavernCardBytes("${plugin.key}_$itemId", cardObj.toString().toByteArray(Charsets.UTF_8))
                                statusMsg = res.fold(
                                    onSuccess = { "已导入「${itemTitle}」到本地 AI 酒馆" },
                                    onFailure = { "导入失败：${it.message}" },
                                )
                            }, modifier = Modifier.heightIn(min = 48.dp)) {
                                Icon(Icons.Default.Download, contentDescription = null)
                                Text("导入 AI 酒馆", modifier = Modifier.padding(start = 6.dp))
                            }
                        }
                        if (plugin.domains.isNotEmpty() && errorCode.isNotBlank()) {
                            OutlinedButton(onClick = { showVerifySheet = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text("去验证/登录")
                            }
                        }
                        TextButton(onClick = { reloadNonce++ }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Text("重试", modifier = Modifier.padding(start = 4.dp))
                        }
                    }
                }
            }
        }

        if (chapters.size > 1 && (plugin.type == "comic" || plugin.hasChapter)) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    chapters.take(40).forEach { ch ->
                        val cid = ch.optNonNullString("id")
                        val ctitle = ch.optNonNullString("title").ifBlank { cid }
                        FilterChip(
                            selected = activeChapterId == cid,
                            onClick = { loadComicChapter(cid) },
                            label = { Text(ctitle) },
                        )
                    }
                }
            }
        }

        if (isChapterLoading) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(12.dp)) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                    Text("正在加载正片图片…")
                }
            }
        }

        if (galleryPages.isNotEmpty()) {
            itemsIndexed(galleryPages, key = { idx, p -> "pg-$idx-${p.url}" }) { _, pg ->
                val req = remember(pg.url, pg.headers) {
                    val b = ImageRequest.Builder(context).data(pg.url)
                    if (pg.headers.isNotEmpty()) {
                        b.httpHeaders(NetworkHeaders.Builder().apply { pg.headers.forEach { (k, v) -> add(k, v) } }.build())
                    }
                    b.build()
                }
                AsyncImage(
                    model = req,
                    contentDescription = itemTitle,
                    contentScale = ContentScale.FillWidth,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)),
                )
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
                                "[${cue.optLong("startMs") / 1000}s] ${cue.optString("text")}",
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
                            val u = ch.optNonNullString("url")
                            if (u.startsWith("https://")) {
                                mediaStreamHeaders = defaultImgHeaders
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
                                settings.domStorageEnabled = plugin.hasWebVideo
                                settings.mediaPlaybackRequiresUserGesture = false
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                if (!plugin.hasWebVideo) {
                                    CookieManager.getInstance().setAcceptCookie(false)
                                }
                                webViewClient = WebViewClient()
                                if (sandboxHeaders.isNotEmpty()) loadUrl(url, sandboxHeaders) else loadUrl(url)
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
    val isReady by AuroraCoreManager.isReady.collectAsStateWithLifecycle()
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

    LaunchedEffect(isReady) {
        if (isReady) reloadCards()
    }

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
            items(cards, key = { it.optNonNullString("cardId").ifBlank { "card-${it.hashCode()}" } }) { c ->
                SettingsCard {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(c.optString("name", "未命名"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(c.optNonNullString("creator"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Button(onClick = {
                            activeCard = c
                            val cardObj = runCatching { JSONObject(c.optNonNullString("cardJson", "{}")) }.getOrDefault(JSONObject())
                            val greet = cardObj.optNonNullString("first_mes").ifBlank { cardObj.optNonNullString("firstMes") }
                            history = if (greet.isNotBlank()) listOf("assistant" to greet) else emptyList()
                        }) { Text("对话") }
                    }
                }
            }
        } else {
            val card = activeCard!!
            val cardId = card.optNonNullString("cardId").ifBlank { "default" }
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
                                                card.optNonNullString("cardJson", "{}"), histArr.toString(), "User", 16000,
                                            ).getOrElse { return@withContext Result.failure<String>(it) }
                                            AuroraCoreManager.callOpenAiCompatibleChat(endpoint, apiKey, model, promptJson)
                                        }
                                        res.fold(
                                            onSuccess = { reply ->
                                                history = nextHistory + ("assistant" to reply)
                                                val histArr = JSONArray()
                                                history.forEach { (r, t) -> histArr.put(JSONObject().put("role", r).put("content", t)) }
                                                AuroraCoreManager.saveTavernSession("sess_$cardId", cardId, card.optString("name"), "User", histArr.toString())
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
