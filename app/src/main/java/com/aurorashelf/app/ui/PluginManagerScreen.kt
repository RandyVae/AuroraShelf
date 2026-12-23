@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)

package com.aurorashelf.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cookie
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurorashelf.app.core.AuroraCoreManager
import com.aurorashelf.app.core.InstalledPluginInfo
import com.aurorashelf.app.core.PluginUpdateCandidateInfo
import com.aurorashelf.app.core.SiteSessionWebSheet
import com.aurorashelf.app.core.ThirdPartyRepoEntry
import com.aurorashelf.app.ui.theme.AuroraHaptics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
internal fun PluginManagerPage(
    onBack: () -> Unit,
    showBackButton: Boolean = true,
) {
    val plugins by AuroraCoreManager.plugins.collectAsStateWithLifecycle()
    val isReady by AuroraCoreManager.isReady.collectAsStateWithLifecycle()
    val adultConfirmed by AuroraCoreManager.adultConfirmed.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current

    var isCheckingUpdates by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var updateCandidates by remember { mutableStateOf<List<PluginUpdateCandidateInfo>>(emptyList()) }
    var updatesIncomplete by remember { mutableStateOf(false) }
    var showUpdatesDialog by remember { mutableStateOf(false) }

    var showAddRepoDialog by remember { mutableStateOf(false) }
    var repoUrlInput by remember { mutableStateOf("") }
    var repoEntries by remember { mutableStateOf<List<ThirdPartyRepoEntry>>(emptyList()) }
    var isFetchingRepo by remember { mutableStateOf(false) }
    var repoError by remember { mutableStateOf<String?>(null) }

    var showProxyDialog by remember { mutableStateOf(false) }
    var proxyInput by remember { mutableStateOf(AuroraCoreManager.getManualProxy()) }
    var detectedProxy by remember { mutableStateOf(AuroraCoreManager.detectSystemProxyUrl().orEmpty()) }

    var settingsTarget by remember { mutableStateOf<InstalledPluginInfo?>(null) }
    var webSessionTarget by remember { mutableStateOf<InstalledPluginInfo?>(null) }
    var uninstallTarget by remember { mutableStateOf<InstalledPluginInfo?>(null) }
    var isInstalling by remember { mutableStateOf(false) }

    SettingsSubpageScaffold(
        title = "插件中心",
        subtitle = "双活 4 通道扩展 · SHA-256 校验与沙盒隔离",
        onBack = onBack,
        listTag = "plugin-manager-list",
        showBackButton = showBackButton,
    ) {
        item(key = "plugin-summary-actions") {
            SettingsCard {
                Column(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(18.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(Icons.Default.Extension, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isReady) "已安装 ${plugins.size} 个插件" else "内核初始化中",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "GitHub 双分支 + bananarey.us 镜像双活通道",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Button(
                            onClick = {
                                AuroraHaptics.tap(haptic)
                                isCheckingUpdates = true
                                statusMessage = null
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        AuroraCoreManager.checkOfficialUpdates()
                                    }
                                    isCheckingUpdates = false
                                    res.onSuccess { (list, incomplete) ->
                                        updateCandidates = list
                                        updatesIncomplete = incomplete
                                        showUpdatesDialog = true
                                        statusMessage = if (list.isEmpty()) {
                                            if (incomplete) "部分镜像通道暂不可达，已检查内容均为最新" else "全部官方插件已是最新"
                                        } else {
                                            "发现 ${list.size} 项更新或变更"
                                        }
                                    }.onFailure { err ->
                                        statusMessage = "检查更新失败：${err.message.orEmpty()}"
                                    }
                                }
                            },
                            enabled = isReady && !isCheckingUpdates && !isInstalling,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            if (isCheckingUpdates) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                            } else {
                                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                            }
                            Text("检查更新")
                        }
                        FilledTonalButton(
                            onClick = {
                                AuroraHaptics.tap(haptic)
                                repoError = null
                                showAddRepoDialog = true
                            },
                            enabled = isReady && !isInstalling,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("添加第三方仓库")
                        }
                    }
                    statusMessage?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }

        item(key = "plugin-adult-consent") {
            SettingsSwitchRow(
                icon = { Icon(Icons.Default.VerifiedUser, contentDescription = null) },
                title = "允许声明式 18+ 确认",
                supporting = "仅在您显式开启后，于声明域名内自动提交站点年龄确认；绝不绕过验证码或 Turnstile，需人机验证时将弹出可视窗口由您本人完成",
                checked = adultConfirmed,
                onCheckedChange = { AuroraCoreManager.setAdultConfirmed(it) },
                testTag = "plugin-adult-confirmation-switch",
            )
        }

        item(key = "plugin-proxy-setting") {
            SettingsCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("内核网络代理", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        val manual = AuroraCoreManager.getManualProxy()
                        val proxyDesc = when {
                            manual.isNotBlank() -> "手动覆盖：$manual"
                            detectedProxy.isNotBlank() -> "自动同步系统代理：$detectedProxy"
                            else -> "直连（未检测到系统 HTTP 代理）"
                        }
                        Text(proxyDesc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    OutlinedButton(
                        onClick = {
                            detectedProxy = AuroraCoreManager.detectSystemProxyUrl().orEmpty()
                            proxyInput = AuroraCoreManager.getManualProxy()
                            showProxyDialog = true
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("设置") }
                }
            }
        }

        item(key = "plugins-section-label") {
            SettingsSectionLabel("已安装插件 (${plugins.size})")
        }

        if (plugins.isEmpty()) {
            item(key = "plugins-empty") {
                SettingsCard {
                    Text(
                        text = if (isReady) "暂无已安装插件，可点击「检查更新」拉取官方通道。" else "正在加载内置插件与标签词典…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(18.dp),
                    )
                }
            }
        } else {
            items(plugins, key = InstalledPluginInfo::key) { plugin ->
                InstalledPluginCard(
                    plugin = plugin,
                    onToggleEnabled = { next ->
                        AuroraHaptics.toggle(haptic, next)
                        AuroraCoreManager.setPluginEnabled(plugin.key, next)
                    },
                    onOpenSettings = {
                        AuroraHaptics.tap(haptic)
                        settingsTarget = plugin
                    },
                    onOpenWebSession = {
                        AuroraHaptics.tap(haptic)
                        webSessionTarget = plugin
                    },
                    onRequestUninstall = {
                        AuroraHaptics.tap(haptic)
                        uninstallTarget = plugin
                    },
                )
            }
        }
    }

    if (showProxyDialog) {
        AlertDialog(
            onDismissRequest = { showProxyDialog = false },
            title = { Text("插件内核网络代理") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (detectedProxy.isNotBlank()) {
                            "当前已自动检测到系统代理：$detectedProxy。留空即自动跟随系统代理。"
                        } else {
                            "留空即直连；若使用非 TUN 模式本地代理（如 127.0.0.1:7890），可在此手动指定。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = proxyInput,
                        onValueChange = { proxyInput = it },
                        label = { Text("HTTP/HTTPS 代理（可选）") },
                        placeholder = { Text("http://127.0.0.1:7890") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val res = AuroraCoreManager.setManualProxy(proxyInput.trim().ifBlank { null })
                    statusMessage = res.fold(
                        onSuccess = {
                            if (proxyInput.isBlank()) "已恢复自动跟随系统代理" else "已保存手动代理：${proxyInput.trim()}"
                        },
                        onFailure = { "代理地址无效：${it.message.orEmpty()}" },
                    )
                    showProxyDialog = false
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showProxyDialog = false }) { Text("取消") }
            },
        )
    }

    if (showUpdatesDialog) {
        AlertDialog(
            onDismissRequest = { if (!isInstalling) showUpdatesDialog = false },
            title = { Text("插件通道更新") },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                ) {
                    if (updatesIncomplete) {
                        Text(
                            text = "部分通道拉取失败，为防止误删已暂缓下架同步。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (updateCandidates.isEmpty()) {
                        Text("当前没有可用更新。", style = MaterialTheme.typography.bodyMedium)
                    } else {
                        updateCandidates.forEach { item ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.padding(12.dp),
                                ) {
                                    Text(
                                        text = "${item.name} · ${item.channel}",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    val versionSummary = when {
                                        item.withdrawn -> "官方已下架（保留本地副本直到您手动卸载）"
                                        item.currentVersion.isBlank() -> "新增 v${item.newVersion}"
                                        else -> "v${item.currentVersion} → v${item.newVersion}"
                                    }
                                    Text(
                                        text = versionSummary,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (!item.withdrawn) {
                                        Text(
                                            text = "SHA-256: ${item.sha256.take(16)}…",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (!item.withdrawn && item.compatible) {
                                            Button(
                                                onClick = {
                                                    isInstalling = true
                                                    scope.launch {
                                                        val installRes = withContext(Dispatchers.IO) {
                                                            AuroraCoreManager.previewAndInstall(
                                                                urls = item.downloadUrls,
                                                                expectedSha256 = item.sha256.ifBlank { null },
                                                                repositoryUrl = null,
                                                                origin = "official",
                                                            )
                                                        }
                                                        isInstalling = false
                                                        installRes.onSuccess { label ->
                                                            statusMessage = "已校验并安装：$label"
                                                            updateCandidates = updateCandidates.filterNot { it.key == item.key }
                                                        }.onFailure { err ->
                                                            statusMessage = "安装失败：${err.message.orEmpty()}"
                                                        }
                                                    }
                                                },
                                                enabled = !isInstalling,
                                                modifier = Modifier.heightIn(min = 48.dp),
                                            ) {
                                                Text("校验并安装")
                                            }
                                        } else if (!item.compatible && !item.withdrawn) {
                                            Text(
                                                text = "不兼容当前版本",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.error,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showUpdatesDialog = false }, enabled = !isInstalling) {
                    Text("关闭")
                }
            },
        )
    }

    if (showAddRepoDialog) {
        AlertDialog(
            onDismissRequest = { if (!isFetchingRepo && !isInstalling) showAddRepoDialog = false },
            title = { Text("添加第三方插件仓库") },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = "仅支持 HTTPS 公共仓库索引（JSON），安装前会执行 SHA-256 与版本兼容性校验。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = repoUrlInput,
                        onValueChange = { repoUrlInput = it },
                        label = { Text("仓库索引 HTTPS 地址") },
                        placeholder = { Text("https://example.com/plugins/index.json") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val target = repoUrlInput.trim()
                                if (target.isBlank()) return@Button
                                isFetchingRepo = true
                                repoError = null
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        AuroraCoreManager.fetchThirdPartyRepo(target)
                                    }
                                    isFetchingRepo = false
                                    res.onSuccess { entries ->
                                        repoEntries = entries
                                        if (entries.isEmpty()) repoError = "索引为空或无可用插件"
                                    }.onFailure { err ->
                                        repoError = err.message ?: "读取失败"
                                    }
                                }
                            },
                            enabled = !isFetchingRepo && repoUrlInput.trim().startsWith("https://"),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(if (isFetchingRepo) "拉取中…" else "拉取清单")
                        }
                    }
                    repoError?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    repoEntries.forEach { entry ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.padding(12.dp),
                            ) {
                                Text(
                                    "${entry.name} v${entry.version}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                )
                                if (entry.description.isNotBlank()) {
                                    Text(
                                        entry.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    "SHA-256: ${entry.sha256.take(16)}…",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Button(
                                    onClick = {
                                        isInstalling = true
                                        scope.launch {
                                            val installRes = withContext(Dispatchers.IO) {
                                                AuroraCoreManager.previewAndInstall(
                                                    urls = listOf(entry.url),
                                                    expectedSha256 = entry.sha256.ifBlank { null },
                                                    repositoryUrl = repoUrlInput.trim(),
                                                    origin = "third_party",
                                                )
                                            }
                                            isInstalling = false
                                            installRes.onSuccess { label ->
                                                statusMessage = "已安装第三方插件：$label"
                                                showAddRepoDialog = false
                                            }.onFailure { err ->
                                                repoError = "安装失败：${err.message.orEmpty()}"
                                            }
                                        }
                                    },
                                    enabled = !isInstalling,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text("校验并安装")
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAddRepoDialog = false }, enabled = !isInstalling) {
                    Text("关闭")
                }
            },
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
            onStatus = { msg -> statusMessage = msg },
        )
    }

    webSessionTarget?.let { plugin ->
        val startUrl = plugin.homepage.ifBlank {
            plugin.domains.firstOrNull()?.let { "https://$it" } ?: "https://example.com"
        }
        SiteSessionWebSheet(
            sourceKey = plugin.key,
            sourceName = plugin.name,
            initialUrl = startUrl,
            declaredDomains = plugin.domains,
            confirmationRuleJson = plugin.confirmationRuleJson,
            onDismiss = { webSessionTarget = null },
            onSessionSynced = { count ->
                statusMessage = "已为 ${plugin.name} 同步 $count 条域名隔离 Cookie"
            },
        )
    }

    uninstallTarget?.let { plugin ->
        val isBundled = plugin.origin == "builtin" || plugin.origin == "bundled"
        AlertDialog(
            onDismissRequest = { uninstallTarget = null },
            title = { Text("卸载 ${plugin.name}？") },
            text = {
                Text(
                    if (isBundled) {
                        "该插件为内置初始源，卸载后将记录撤回状态，不会在启动时被自动恢复；您也可随时从官方通道重新安装。"
                    } else {
                        "卸载后将移除脚本并保留独立记录，您可随时从仓库重新安装。"
                    },
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                AuroraCoreManager.uninstallPlugin(plugin.key, markWithdrawn = isBundled || plugin.origin == "official")
                            }
                            uninstallTarget = null
                            res.onSuccess {
                                statusMessage = "已卸载 ${plugin.name}"
                            }.onFailure { err ->
                                statusMessage = "卸载失败：${err.message.orEmpty()}"
                            }
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("确认卸载")
                }
            },
            dismissButton = {
                TextButton(onClick = { uninstallTarget = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun InstalledPluginCard(
    plugin: InstalledPluginInfo,
    onToggleEnabled: (Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenWebSession: () -> Unit,
    onRequestUninstall: () -> Unit,
) {
    SettingsCard {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(18.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = plugin.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "${plugin.key} · v${plugin.version}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = plugin.enabled,
                    onCheckedChange = onToggleEnabled,
                    modifier = Modifier.minimumInteractiveComponentSize(),
                )
            }
            if (plugin.description.isNotBlank()) {
                Text(
                    text = plugin.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val originLabel = when (plugin.origin) {
                    "builtin", "bundled" -> "内置"
                    "official" -> "官方"
                    else -> "第三方"
                }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = CircleShape,
                ) {
                    Text(
                        text = "$originLabel · ${com.aurorashelf.app.core.PluginSourceBridge.moduleBadgeLabel(plugin)}",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
                if (plugin.hasSearch) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        shape = CircleShape,
                    ) {
                        Text(
                            text = "聚合搜索",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
                if (plugin.hasSubscriptionUpdates) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        shape = CircleShape,
                    ) {
                        Text(
                            text = "支持订阅",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AssistChip(
                    onClick = onOpenSettings,
                    label = { Text("站点设置") },
                    leadingIcon = { Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
                if (plugin.domains.isNotEmpty()) {
                    AssistChip(
                        onClick = onOpenWebSession,
                        label = { Text("站内验证/登录") },
                        leadingIcon = { Icon(Icons.Default.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                }
                AssistChip(
                    onClick = onRequestUninstall,
                    label = { Text("卸载") },
                    leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
    }
}

@Composable
internal fun PluginSiteSettingsDialog(
    plugin: InstalledPluginInfo,
    onDismiss: () -> Unit,
    onOpenWebSession: () -> Unit,
    onStatus: (String) -> Unit,
) {
    val initialObj = remember(plugin.key) {
        runCatching { JSONObject(AuroraCoreManager.getPluginSettings(plugin.key)) }.getOrDefault(JSONObject())
    }
    val schemaItems = remember(plugin.settingsSchemaJson) {
        val arr = runCatching { org.json.JSONArray(plugin.settingsSchemaJson) }.getOrDefault(org.json.JSONArray())
        List(arr.length()) { idx -> arr.optJSONObject(idx) }.filterNotNull()
    }
    val customFields = remember(plugin.key) {
        val map = androidx.compose.runtime.mutableStateMapOf<String, String>()
        schemaItems.forEach { field ->
            val fk = field.optString("key")
            if (fk.isNotBlank()) {
                val existing = if (initialObj.has(fk) && !initialObj.isNull(fk)) initialObj.optString(fk) else field.optString("default")
                map[fk] = existing
            }
        }
        map
    }
    var userAgent by remember(plugin.key) { mutableStateOf(initialObj.optString("siteUserAgent")) }
    var headersJson by remember(plugin.key) { mutableStateOf(initialObj.optString("siteRequestHeaders")) }
    var cookieHeader by remember(plugin.key) { mutableStateOf("") }
    var errorText by remember(plugin.key) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                "${plugin.name} 站点设置",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                schemaItems.forEach { field ->
                    val fk = field.optString("key")
                    val label = field.optString("label", fk)
                    val type = field.optString("type", "text")
                    if (fk.isNotBlank()) {
                        if (type == "boolean" || type == "switch") {
                            val checked = customFields[fk] == "true"
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                Switch(
                                    checked = checked,
                                    onCheckedChange = { customFields[fk] = if (it) "true" else "false" },
                                )
                            }
                        } else {
                            OutlinedTextField(
                                value = customFields[fk].orEmpty(),
                                onValueChange = { customFields[fk] = it },
                                label = { Text(label) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = userAgent,
                    onValueChange = { userAgent = it },
                    label = { Text("自定义 User-Agent（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = headersJson,
                    onValueChange = { headersJson = it },
                    label = { Text("自定义请求头 JSON（可选）") },
                    placeholder = { Text("{\"Accept-Language\":\"zh-CN\"}") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = cookieHeader,
                    onValueChange = { cookieHeader = it },
                    label = { Text("手动导入 Cookie Header（仅限声明域名）") },
                    placeholder = { Text("key1=val1; key2=val2") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            val res = AuroraCoreManager.clearSiteCookies(plugin.key)
                            res.onSuccess {
                                onStatus("已清除 ${plugin.name} 的隔离 Cookie")
                            }.onFailure { err ->
                                errorText = err.message
                            }
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Default.Cookie, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("清除 Cookie")
                    }
                    if (plugin.domains.isNotEmpty()) {
                        OutlinedButton(
                            onClick = onOpenWebSession,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("打开登录页")
                        }
                    }
                }
                errorText?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val payload = JSONObject().apply {
                        schemaItems.forEach { field ->
                            val fk = field.optString("key")
                            val type = field.optString("type", "text")
                            val raw = customFields[fk].orEmpty().trim()
                            if (fk.isNotBlank()) {
                                if (type == "boolean" || type == "switch") {
                                    put(fk, raw == "true")
                                } else if (raw.isNotEmpty()) {
                                    put(fk, raw)
                                }
                            }
                        }
                        if (userAgent.isNotBlank()) put("siteUserAgent", userAgent.trim())
                        if (headersJson.isNotBlank()) put("siteRequestHeaders", headersJson.trim())
                    }.toString()
                    val saveRes = AuroraCoreManager.savePluginSettings(plugin.key, payload)
                    if (saveRes.isFailure) {
                        errorText = saveRes.exceptionOrNull()?.message ?: "请求头校验失败"
                        return@Button
                    }
                    if (cookieHeader.isNotBlank()) {
                        val url = plugin.homepage.ifBlank {
                            plugin.domains.firstOrNull()?.let { "https://$it" } ?: ""
                        }
                        if (url.isNotBlank()) {
                            val ckRes = AuroraCoreManager.importSiteCookies(plugin.key, url, cookieHeader.trim())
                            if (ckRes.isFailure) {
                                errorText = ckRes.exceptionOrNull()?.message ?: "Cookie 导入失败"
                                return@Button
                            }
                        }
                    }
                    onStatus("已保存 ${plugin.name} 设置")
                    onDismiss()
                },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
