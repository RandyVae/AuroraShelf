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
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aurorashelf.app.core.AuroraCoreManager
import com.aurorashelf.app.ui.theme.AuroraHaptics
import org.json.JSONArray
import org.json.JSONObject

private data class BlockPresetUi(
    val id: String,
    val label: String,
    val entries: List<String>,
    val strongEntries: List<String>,
    val enabled: Boolean,
    val strongEnabled: Boolean,
    val titleEnabled: Boolean,
)

private data class BlockConfigUi(
    val blockedTags: List<String> = emptyList(),
    val blockedAuthors: List<String> = emptyList(),
    val matchTitlesForPlain: Boolean = true,
    val presets: List<BlockPresetUi> = emptyList(),
)

@Composable
internal fun ContentFilterPage(
    onBack: () -> Unit,
    showBackButton: Boolean = true,
) {
    val haptic = LocalHapticFeedback.current
    var config by remember { mutableStateOf(parseBlockConfig(AuroraCoreManager.getBlockRulesJson())) }
    var newRuleInput by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    fun persist(next: BlockConfigUi, hint: String) {
        config = next
        val res = AuroraCoreManager.saveBlockRulesJson(serializeBlockConfig(next))
        statusMessage = if (res.isSuccess) hint else "保存失败：${res.exceptionOrNull()?.message.orEmpty()}"
    }

    SettingsSubpageScaffold(
        title = "内容屏蔽",
        subtitle = "实时过滤聚合搜索与插件结果（支持预设、通配符与正则）",
        onBack = onBack,
        listTag = "content-filter-list",
        showBackButton = showBackButton,
    ) {
        item(key = "filter-syntax-card") {
            SettingsCard {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(18.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(Icons.Outlined.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text(
                            text = "规则语法说明",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Text(
                        text = "支持精确词条、namespace:name、tag:词条、title:词条、通配符（* / ?）以及 regex:表达式（无效正则自动跳过，不会影响其余结果）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    statusMessage?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }

        item(key = "filter-title-match") {
            SettingsSwitchRow(
                icon = { Icon(Icons.Default.Block, contentDescription = null) },
                title = "普通词条同步匹配标题",
                supporting = "关闭后普通词条仅匹配标签；title: 前缀始终匹配标题",
                checked = config.matchTitlesForPlain,
                onCheckedChange = { next ->
                    persist(config.copy(matchTitlesForPlain = next), "已更新匹配策略")
                },
                testTag = "filter-match-titles-switch",
            )
        }

        item(key = "filter-presets-label") {
            SettingsSectionLabel("内置预设 (${config.presets.count { it.enabled }}/${config.presets.size} 已启用)")
        }

        items(config.presets, key = BlockPresetUi::id) { preset ->
            SettingsCard {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(18.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                preset.label,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                "基础 ${preset.entries.size} 项 · 强化 ${preset.strongEntries.size} 项",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = preset.enabled,
                            onCheckedChange = { enabled ->
                                AuroraHaptics.toggle(haptic, enabled)
                                val updated = config.presets.map {
                                    if (it.id == preset.id) it.copy(enabled = enabled) else it
                                }
                                persist(config.copy(presets = updated), "已更新预设「${preset.label}」")
                            },
                            modifier = Modifier.minimumInteractiveComponentSize(),
                        )
                    }
                    if (preset.enabled && preset.strongEntries.isNotEmpty()) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("启用强化词库", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "扩大匹配范围以屏蔽变体写法",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = preset.strongEnabled,
                                onCheckedChange = { strong ->
                                    AuroraHaptics.toggle(haptic, strong)
                                    val updated = config.presets.map {
                                        if (it.id == preset.id) it.copy(strongEnabled = strong) else it
                                    }
                                    persist(config.copy(presets = updated), "已更新「${preset.label}」强化模式")
                                },
                                modifier = Modifier.minimumInteractiveComponentSize(),
                            )
                        }
                    }
                }
            }
        }

        item(key = "filter-custom-label") {
            SettingsSectionLabel("自定义屏蔽规则 (${config.blockedTags.size})")
        }

        item(key = "filter-add-rule") {
            SettingsCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                ) {
                    OutlinedTextField(
                        value = newRuleInput,
                        onValueChange = { newRuleInput = it },
                        label = { Text("添加规则") },
                        placeholder = { Text("如 title:合集 或 regex:^test") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = {
                            val rule = newRuleInput.trim()
                            if (rule.isEmpty() || rule in config.blockedTags) return@Button
                            AuroraHaptics.tap(haptic)
                            newRuleInput = ""
                            persist(
                                config.copy(blockedTags = config.blockedTags + rule),
                                "已添加规则：$rule",
                            )
                        },
                        enabled = newRuleInput.isNotBlank(),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Text("添加")
                    }
                }
            }
        }

        if (config.blockedTags.isEmpty()) {
            item(key = "filter-custom-empty") {
                SettingsCard {
                    Text(
                        text = "暂无自定义规则。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(18.dp),
                    )
                }
            }
        } else {
            items(config.blockedTags, key = { "rule:$it" }) { rule ->
                SettingsCard {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    ) {
                        Text(
                            text = rule,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = {
                                AuroraHaptics.tap(haptic)
                                persist(
                                    config.copy(blockedTags = config.blockedTags.filterNot { it == rule }),
                                    "已删除规则：$rule",
                                )
                            },
                            modifier = Modifier.minimumInteractiveComponentSize(),
                        ) {
                            Icon(Icons.Default.Delete, contentDescription = "删除规则")
                        }
                    }
                }
            }
        }
    }
}

private fun parseBlockConfig(rawJson: String): BlockConfigUi = runCatching {
    val obj = JSONObject(rawJson)
    val tagsArr = obj.optJSONArray("blockedTags") ?: JSONArray()
    val authorsArr = obj.optJSONArray("blockedAuthors") ?: JSONArray()
    val presetsArr = obj.optJSONArray("presets") ?: JSONArray()
    BlockConfigUi(
        blockedTags = List(tagsArr.length()) { tagsArr.optString(it) }.filter { it.isNotBlank() },
        blockedAuthors = List(authorsArr.length()) { authorsArr.optString(it) }.filter { it.isNotBlank() },
        matchTitlesForPlain = obj.optBoolean("matchTitlesForPlain", true),
        presets = buildList {
            for (i in 0 until presetsArr.length()) {
                val p = presetsArr.optJSONObject(i) ?: continue
                val entriesArr = p.optJSONArray("entries") ?: JSONArray()
                val strongArr = p.optJSONArray("strongEntries") ?: JSONArray()
                add(
                    BlockPresetUi(
                        id = p.optString("id"),
                        label = p.optString("label"),
                        entries = List(entriesArr.length()) { entriesArr.optString(it) }.filter { it.isNotBlank() },
                        strongEntries = List(strongArr.length()) { strongArr.optString(it) }.filter { it.isNotBlank() },
                        enabled = p.optBoolean("enabled", false),
                        strongEnabled = p.optBoolean("strongEnabled", false),
                        titleEnabled = p.optBoolean("titleEnabled", false),
                    ),
                )
            }
        },
    )
}.getOrDefault(BlockConfigUi())

private fun serializeBlockConfig(cfg: BlockConfigUi): String = JSONObject().apply {
    put("blockedTags", JSONArray(cfg.blockedTags))
    put("blockedAuthors", JSONArray(cfg.blockedAuthors))
    put("matchTitlesForPlain", cfg.matchTitlesForPlain)
    put("aliases", JSONObject())
    put(
        "presets",
        JSONArray().apply {
            cfg.presets.forEach { p ->
                put(
                    JSONObject().apply {
                        put("id", p.id)
                        put("label", p.label)
                        put("entries", JSONArray(p.entries))
                        put("strongEntries", JSONArray(p.strongEntries))
                        put("enabled", p.enabled)
                        put("strongEnabled", p.strongEnabled)
                        put("titleEnabled", p.titleEnabled)
                    },
                )
            }
        },
    )
}.toString()
