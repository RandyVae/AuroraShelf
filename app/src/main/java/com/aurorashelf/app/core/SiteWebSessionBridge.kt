@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.aurorashelf.app.core

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Done
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.net.URI
import org.json.JSONObject

/**
 * Pure-JVM policy guards for compliant declarative 18+ age-gate confirmation.
 * Never handles or bypasses CAPTCHA / Cloudflare Turnstile challenges.
 */
object AgeConfirmationPolicy {
    const val MAX_SUBMISSIONS = 4
    const val STABILITY_REQUIRED_MS = 500L

    fun allowedHttpsHost(url: String): String? = runCatching {
        val uri = URI(url)
        if (!uri.scheme.equals("https", ignoreCase = true)) return@runCatching null
        if (uri.rawUserInfo != null) return@runCatching null
        if (uri.port !in listOf(-1, 443)) return@runCatching null
        uri.host?.lowercase()?.takeIf { it.contains('.') }
    }.getOrNull()

    fun hostMatchesDomains(host: String, declaredDomains: List<String>): Boolean {
        val h = host.lowercase()
        return declaredDomains.any { d ->
            val clean = d.trim().trimStart('.').lowercase()
            clean.isNotEmpty() && (h == clean || h.endsWith(".$clean"))
        }
    }

    fun canRunDeclarativeConfirmation(
        adultConfirmed: Boolean,
        targetUrl: String,
        currentUrl: String,
        declaredDomains: List<String>,
        submissionsSoFar: Int,
        alreadySubmittedThisGeneration: Boolean,
    ): Boolean {
        if (!adultConfirmed) return false
        if (submissionsSoFar >= MAX_SUBMISSIONS || alreadySubmittedThisGeneration) return false
        val targetHost = allowedHttpsHost(targetUrl) ?: return false
        val currentHost = allowedHttpsHost(currentUrl) ?: return false
        if (targetHost != currentHost) return false
        return hostMatchesDomains(currentHost, declaredDomains)
    }

    fun requiredCookiesPresent(presentCookieHeader: String, requiredCookieNames: List<String>): Boolean {
        if (requiredCookieNames.isEmpty()) return true
        val present = presentCookieHeader.split(';')
            .mapNotNull { entry ->
                val pair = entry.trim()
                val eq = pair.indexOf('=')
                if (eq <= 0) null else pair.substring(0, eq).trim().takeIf { pair.substring(eq + 1).isNotBlank() }
            }
            .toSet()
        return requiredCookieNames.all { name -> name.isNotBlank() && name in present }
    }
}

/**
 * Runs declarative same-origin 18+ age-gate confirmation ONLY when `adultConfirmed == true`.
 * Respects strict host/port/generation/stability caps. Never attempts CAPTCHA/Turnstile actions.
 */
fun runDeclarativeAgeConfirmation(
    webView: WebView,
    targetUrl: String,
    declaredDomains: List<String>,
    ruleJson: String,
    documentGeneration: () -> Long,
    onDone: (Boolean) -> Unit,
) {
    if (!AuroraCoreManager.adultConfirmed.value) {
        onDone(false)
        return
    }
    val scriptFn = AuroraCoreManager.ageConfirmationCheckScript() ?: run {
        onDone(false)
        return
    }
    val rule = runCatching { JSONObject(ruleJson) }.getOrNull() ?: run {
        onDone(false)
        return
    }
    val requiredNames = buildList {
        val arr = rule.optJSONArray("requiredCookies")
        if (arr != null) {
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
        }
    }
    val handler = Handler(Looper.getMainLooper())
    val deadline = SystemClock.elapsedRealtime() + 15_000L
    var submittedGeneration: Long? = null
    var submissions = 0
    var stableMarker: String? = null
    var stableSince = 0L
    var finished = false

    fun finish(ok: Boolean) {
        if (finished) return
        finished = true
        onDone(ok)
    }

    fun step() {
        if (finished || SystemClock.elapsedRealtime() >= deadline) {
            finish(false)
            return
        }
        val gen = documentGeneration()
        val curUrl = webView.url.orEmpty()
        val host = AgeConfirmationPolicy.allowedHttpsHost(curUrl)
        if (host == null || !AgeConfirmationPolicy.hostMatchesDomains(host, declaredDomains)) {
            finish(false)
            return
        }
        val alreadySubmitted = submittedGeneration == gen || submissions >= AgeConfirmationPolicy.MAX_SUBMISSIONS
        val js = "($scriptFn)(${JSONObject(ruleJson)}, ${JSONObject.quote(targetUrl)}, $alreadySubmitted)"
        webView.evaluateJavascript(js) { raw ->
            if (finished) return@evaluateJavascript
            val state = raw?.trim('"').orEmpty()
            if (state == "SUBMITTED") {
                submittedGeneration = gen
                submissions++
            }
            val cookieHeader = readCookiesForUrl(webView, curUrl)
            if (state.startsWith("READY:") && AgeConfirmationPolicy.requiredCookiesPresent(cookieHeader, requiredNames)) {
                val marker = "$gen:$curUrl:$state"
                val now = SystemClock.elapsedRealtime()
                if (stableMarker != marker) {
                    stableMarker = marker
                    stableSince = now
                }
                if (now - stableSince >= AgeConfirmationPolicy.STABILITY_REQUIRED_MS) {
                    finish(true)
                    return@evaluateJavascript
                }
            } else {
                stableMarker = null
            }
            handler.postDelayed(::step, if (state == "SUBMITTED") 350L else 250L)
        }
    }
    step()
}

private fun readCookiesForUrl(webView: WebView, url: String): String {
    if (
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
        WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)
    ) {
        val profileCookies = runCatching {
            val cm = WebViewCompat.getProfile(webView).cookieManager
            if (WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) {
                val list = CookieManagerCompat.getCookieInfo(cm, url)
                if (list.isNotEmpty()) {
                    list.joinToString("; ") { it.substringBefore(';').trim() }
                } else {
                    ""
                }
            } else {
                ""
            }
        }.getOrDefault("")
        if (profileCookies.isNotBlank()) return profileCookies
    }
    return CookieManager.getInstance().getCookie(url).orEmpty()
}

/**
 * Visible user-controlled WebView sheet for manual login, Cloudflare verification,
 * or 18+ site confirmation. Strictly locked to declared plugin domains (+ loginDomains).
 * Syncs ONLY declared-domain cookies into the plugin's isolated AuroraCore CookieJar.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SiteSessionWebSheet(
    sourceKey: String,
    sourceName: String,
    initialUrl: String,
    declaredDomains: List<String>,
    confirmationRuleJson: String? = null,
    onDismiss: () -> Unit,
    onSessionSynced: (Int) -> Unit,
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var isLoading by remember { mutableStateOf(true) }
    var currentUrl by remember { mutableStateOf(initialUrl) }
    var statusText by remember { mutableStateOf("请在下方完成确认或登录，完成后点击「同步会话」") }
    var docGeneration by remember { mutableStateOf(0L) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = "关闭")
                        }
                    },
                    title = {
                        Column {
                            Text(sourceName, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                currentUrl,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    actions = {
                        Button(
                            onClick = {
                                val wv = webViewRef ?: return@Button
                                val cookieHeader = readCookiesForUrl(wv, currentUrl)
                                val rawKey = sourceKey.removePrefix("plugin:")
                                val result = AuroraCoreManager.importSiteCookies(rawKey, currentUrl, cookieHeader)
                                if (result.isSuccess) {
                                    val count = cookieHeader.split(';').count { it.contains('=') }
                                    onSessionSynced(count)
                                    onDismiss()
                                } else {
                                    statusText = "同步失败：${result.exceptionOrNull()?.message.orEmpty()}"
                                }
                            },
                            modifier = Modifier.padding(end = 8.dp),
                        ) {
                            Icon(Icons.Default.Done, contentDescription = null, modifier = Modifier.padding(end = 4.dp))
                            Text("同步会话")
                        }
                    },
                )
                if (isLoading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                    )
                }
                AndroidView(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                    val host = AgeConfirmationPolicy.allowedHttpsHost(request.url.toString()) ?: return true
                                    // Keep main-frame navigation strictly inside declared domains.
                                    return !AgeConfirmationPolicy.hostMatchesDomains(host, declaredDomains)
                                }

                                override fun onRenderProcessGone(
                                    view: WebView,
                                    detail: android.webkit.RenderProcessGoneDetail,
                                ): Boolean {
                                    isLoading = false
                                    statusText = "页面渲染进程已中断，请重新打开验证窗口"
                                    return true
                                }

                                override fun onPageFinished(view: WebView, url: String) {
                                    isLoading = false
                                    currentUrl = url
                                    docGeneration++
                                    if (!confirmationRuleJson.isNullOrBlank() && AuroraCoreManager.adultConfirmed.value) {
                                        runDeclarativeAgeConfirmation(
                                            webView = view,
                                            targetUrl = initialUrl,
                                            declaredDomains = declaredDomains,
                                            ruleJson = confirmationRuleJson,
                                            documentGeneration = { docGeneration },
                                        ) { ok ->
                                            if (ok) {
                                                statusText = "18+ 确认已就绪，点击「同步会话」返回"
                                            }
                                        }
                                    }
                                }
                            }
                            loadUrl(initialUrl)
                            webViewRef = this
                        }
                    },
                )
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.destroy()
            webViewRef = null
        }
    }
}
