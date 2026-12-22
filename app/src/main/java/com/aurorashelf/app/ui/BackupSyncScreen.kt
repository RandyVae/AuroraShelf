@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.aurorashelf.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurorashelf.app.core.AuroraCoreManager
import com.aurorashelf.app.data.AccountRepository
import com.aurorashelf.app.data.AccountState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BackupSyncPage(
    onBack: () -> Unit,
    showBackButton: Boolean = true,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accountRepo = remember(context) { AccountRepository.get(context) }
    val accountState by accountRepo.state.collectAsStateWithLifecycle()

    var passphrase by remember { mutableStateOf("") }
    var includeCookies by remember { mutableStateOf(false) }
    var mergeRestore by remember { mutableStateOf(true) }
    var statusText by remember { mutableStateOf<String?>(null) }

    var sites by remember { mutableFloatStateOf(3f) }
    var tasksPerSite by remember { mutableFloatStateOf(2f) }
    var pagesPerComic by remember { mutableFloatStateOf(4f) }

    LaunchedEffect(Unit) {
        val (s, t, p) = AuroraCoreManager.getDownloadConcurrency()
        sites = s.toFloat()
        tasksPerSite = t.toFloat()
        pagesPerComic = p.toFloat()
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                val blob = AuroraCoreManager.exportNgbakBytes(passphrase, includeCookies, "{}").getOrElse {
                    return@withContext Result.failure<Long>(it)
                }
                context.contentResolver.openOutputStream(uri)?.use { it.write(blob) }
                Result.success(blob.size.toLong())
            }
            statusText = res.fold(
                onSuccess = { "本地加密备份已导出（${it / 1024} KB）" },
                onFailure = { "导出失败：${it.message}" },
            )
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return@withContext Result.failure(IllegalStateException("无法读取备份文件"))
                AuroraCoreManager.importNgbakBytes(bytes, passphrase, mergeRestore)
            }
            statusText = res.fold(
                onSuccess = { obj ->
                    "恢复完成：插件 ${obj.optInt("restoredPlugins")} / 订阅 ${obj.optInt("restoredSubscriptions")} / 追更 ${obj.optInt("restoredTracks")} / 小说 ${obj.optInt("restoredNovels")} / 角色卡 ${obj.optInt("restoredTavernCards")}"
                },
                onFailure = { "恢复失败：${it.message}" },
            )
        }
    }

    SettingsSubpageScaffold(
        title = "加密备份与下载并发",
        subtitle = "PBKDF2 60万次 + AES-256-GCM 零知识 .ngbak",
        onBack = onBack,
        listTag = "backup-sync-list",
        showBackButton = showBackButton,
    ) {
        item(key = "ngbak-card") {
            SettingsCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Default.Security, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text("端到端加密备份（.ngbak）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    }
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = { passphrase = it },
                        label = { Text("备份口令（至少 8 位，服务器永不获取明文）") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("包含站点 Cookie（谨慎启用）", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = includeCookies, onCheckedChange = { includeCookies = it })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("恢复时合并现有数据（关闭则覆盖）", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = mergeRestore, onCheckedChange = { mergeRestore = it })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            enabled = passphrase.length >= 8,
                            onClick = { exportLauncher.launch("netgrey-backup.ngbak") },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) { Text("导出本地文件") }
                        FilledTonalButton(
                            enabled = passphrase.length >= 8,
                            onClick = { importLauncher.launch(arrayOf("*/*")) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) { Text("从文件恢复") }
                    }
                    if (accountState is AccountState.SignedIn) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                enabled = passphrase.length >= 8,
                                onClick = {
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            val token = accountRepo.currentBearerToken() ?: return@withContext Result.failure(IllegalStateException("请重新登录账号"))
                                            val blob = AuroraCoreManager.exportNgbakBytes(passphrase, includeCookies, "{}").getOrElse {
                                                return@withContext Result.failure(it)
                                            }
                                            AuroraCoreManager.uploadCloudBackup(token, blob)
                                        }
                                        statusText = res.fold(
                                            onSuccess = { "已推送零知识加密备份至云端（${it.optInt("bytes") / 1024} KB）" },
                                            onFailure = { "云端推送失败：${it.message}" },
                                        )
                                    }
                                },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            ) {
                                Icon(Icons.Default.CloudUpload, contentDescription = null)
                                Text("上传", modifier = Modifier.padding(start = 4.dp))
                            }
                            FilledTonalButton(
                                enabled = passphrase.length >= 8,
                                onClick = {
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            val token = accountRepo.currentBearerToken() ?: return@withContext Result.failure(IllegalStateException("请重新登录账号"))
                                            val blob = AuroraCoreManager.downloadCloudBackup(token).getOrElse {
                                                return@withContext Result.failure(it)
                                            }
                                            AuroraCoreManager.importNgbakBytes(blob, passphrase, mergeRestore)
                                        }
                                        statusText = res.fold(
                                            onSuccess = { obj -> "云端恢复完成：插件 ${obj.optInt("restoredPlugins")} / 订阅 ${obj.optInt("restoredSubscriptions")} / 角色卡 ${obj.optInt("restoredTavernCards")}" },
                                            onFailure = { "云端恢复失败：${it.message}" },
                                        )
                                    }
                                },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            ) {
                                Icon(Icons.Default.CloudDownload, contentDescription = null)
                                Text("拉取", modifier = Modifier.padding(start = 4.dp))
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            val token = accountRepo.currentBearerToken() ?: return@withContext Result.failure(IllegalStateException("请重新登录账号"))
                                            AuroraCoreManager.deleteCloudBackup(token)
                                        }
                                        statusText = res.fold(
                                            onSuccess = { "已删除云端密文备份" },
                                            onFailure = { "删除失败：${it.message}" },
                                        )
                                    }
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Icon(Icons.Default.Delete, contentDescription = "删除云端备份") }
                        }
                    } else {
                        Text("登录 Netgrey 账号后可同步零知识密文至云端", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    statusText?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }

        item(key = "concurrency-card") {
            SettingsCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(16.dp)) {
                    Text("三级下载并发限流", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("同时活跃站点：${sites.toInt()}", style = MaterialTheme.typography.bodyMedium)
                    Slider(value = sites, onValueChange = { sites = it }, valueRange = 1f..8f, steps = 6)
                    Text("单站并发任务：${tasksPerSite.toInt()}", style = MaterialTheme.typography.bodyMedium)
                    Slider(value = tasksPerSite, onValueChange = { tasksPerSite = it }, valueRange = 1f..8f, steps = 6)
                    Text("单本漫画并发页数：${pagesPerComic.toInt()}", style = MaterialTheme.typography.bodyMedium)
                    Slider(value = pagesPerComic, onValueChange = { pagesPerComic = it }, valueRange = 1f..8f, steps = 6)
                    Button(
                        onClick = {
                            AuroraCoreManager.setDownloadConcurrency(sites.toInt(), tasksPerSite.toInt(), pagesPerComic.toInt())
                            statusText = "已保存并发配置：${sites.toInt()} / ${tasksPerSite.toInt()} / ${pagesPerComic.toInt()}"
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("保存并发策略") }
                }
            }
        }
    }
}
