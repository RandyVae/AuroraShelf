@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)

package com.aurorashelf.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.ImageSearch
import androidx.compose.material.icons.filled.Leaderboard
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aurorashelf.app.core.SiteSessionWebSheet
import com.aurorashelf.app.core.UnifiedSourceDomain
import com.aurorashelf.app.core.UnifiedSourceRegistry
import com.aurorashelf.app.data.SiteSearchSectionState
import com.aurorashelf.app.model.ContentSourceCatalog
import com.aurorashelf.app.model.VideoItem
import com.aurorashelf.app.ui.theme.AuroraHaptics
import uniffi.aurora_core.FfiTagSuggestion
import uniffi.aurora_core.FfiWorkReference

@Composable
internal fun SearchScreen(
    query: String,
    videos: List<VideoItem>,
    favoriteIds: Set<String>,
    isSearching: Boolean,
    message: String?,
    filterLocally: Boolean,
    onQuery: (String) -> Unit,
    onSearch: () -> Unit,
    onClose: () -> Unit,
    onVideo: (VideoItem) -> Unit,
    onFavorite: (VideoItem) -> Unit,
    sections: List<SiteSearchSectionState> = emptyList(),
    workReferences: List<FfiWorkReference> = emptyList(),
    tagSuggestions: List<FfiTagSuggestion> = emptyList(),
    searchHistory: List<String> = emptyList(),
    revealBlocked: Boolean = false,
    excludedSourceKeys: Set<String> = emptySet(),
    onLoadMoreSection: (String) -> Unit = {},
    onRetrySection: (String) -> Unit = {},
    onToggleRevealBlocked: () -> Unit = {},
    onToggleExcludedSource: (String) -> Unit = {},
    onOpenWorkReference: (FfiWorkReference) -> Unit = {},
    onClearHistory: () -> Unit = {},
    selectedDomainFilter: UnifiedSourceDomain? = null,
    onDomainFilterChange: (UnifiedSourceDomain?) -> Unit = {},
    onOpenSectionItem: (SiteSearchSectionState, VideoItem) -> Unit = { _, v -> onVideo(v) },
) {
    val haptic = LocalHapticFeedback.current
    val matches = remember(query, videos, filterLocally) {
        if (!filterLocally || query.isBlank()) {
            videos
        } else {
            videos.filter {
                it.title.contains(query, ignoreCase = true) ||
                    it.author.contains(query, ignoreCase = true) ||
                    ContentSourceCatalog.inferSourceName(it.pageUrl).contains(query, ignoreCase = true)
            }
        }
    }
    var selectedSectionFilter by rememberSaveable { mutableStateOf("全部") }
    var showSourceExclusionDialog by remember { mutableStateOf(false) }
    var showReverseSearchDialog by remember { mutableStateOf(false) }
    var showRankingsDialog by remember { mutableStateOf(false) }
    var verifyTargetSection by remember { mutableStateOf<SiteSearchSectionState?>(null) }

    if (showReverseSearchDialog) {
        ReverseImageSearchDialog(
            onDismiss = { showReverseSearchDialog = false },
            onSearchKeyword = { kw ->
                onQuery(kw)
                onSearch()
            },
        )
    }
    if (showRankingsDialog) {
        CrossSiteRankingsDialog(
            onDismiss = { showRankingsDialog = false },
            onSearchKeyword = { kw ->
                onQuery(kw)
                onSearch()
            },
        )
    }

    val availableSectionNames = remember(sections) {
        if (sections.isEmpty()) listOf("全部")
        else listOf("全部") + sections.map { it.sourceName }.distinct()
    }
    LaunchedEffect(availableSectionNames) {
        if (selectedSectionFilter !in availableSectionNames) {
            selectedSectionFilter = "全部"
        }
    }
    val totalBlocked = remember(sections) { sections.sumOf { it.blockedCount } }
    val visibleSections = remember(sections, selectedSectionFilter) {
        if (selectedSectionFilter == "全部") sections
        else sections.filter { it.sourceName == selectedSectionFilter }
    }

    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val handleClose: () -> Unit = {
        keyboardController?.hide()
        focusManager.clearFocus()
        onClose()
    }
    val prefetchContext = LocalContext.current
    LaunchedEffect(matches) {
        if (matches.isNotEmpty()) {
            CoverPrefetcher.prefetchVideos(prefetchContext, matches, limit = SEARCH_COVER_PREFETCH_LIMIT)
        }
    }

    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
                .navigationBarsPadding()
                .imePadding(),
        ) {
            stickyHeader(key = "search-header") {
                Surface(
                    color = MaterialTheme.colorScheme.background,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 8.dp)) {
                        AuroraSearchBar(
                            query = query,
                            onQueryChange = onQuery,
                            placeholder = "聚合搜索全部站点与插件",
                            onSearch = onSearch,
                            onBack = handleClose,
                            onClear = { onQuery("") },
                            isSearching = isSearching,
                            testTag = "search-input-field",
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                        ) {
                            listOf(
                                null to "全部",
                                UnifiedSourceDomain.VIDEO to "视频",
                                UnifiedSourceDomain.COMIC to "漫画/图库",
                                UnifiedSourceDomain.FORUM to "论坛资讯",
                                UnifiedSourceDomain.PLUGIN to "扩展内容",
                            ).forEach { (domain, label) ->
                                AuroraFilterChip(
                                    selected = selectedDomainFilter == domain,
                                    onClick = { onDomainFilterChange(domain) },
                                    label = label,
                                )
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                        ) {
                            AssistChip(
                                onClick = {
                                    AuroraHaptics.tap(haptic)
                                    showSourceExclusionDialog = true
                                },
                                label = {
                                    val label = if (excludedSourceKeys.isEmpty()) "搜索源管理" else "已排除 ${excludedSourceKeys.size} 源"
                                    Text(label)
                                },
                                leadingIcon = { Icon(Icons.Default.FilterList, contentDescription = null, modifier = Modifier.size(16.dp)) },
                                modifier = Modifier.heightIn(min = 48.dp),
                            )
                            AssistChip(
                                onClick = {
                                    AuroraHaptics.tap(haptic)
                                    showReverseSearchDialog = true
                                },
                                label = { Text("以图搜图") },
                                leadingIcon = { Icon(Icons.Default.ImageSearch, contentDescription = null, modifier = Modifier.size(16.dp)) },
                                modifier = Modifier.heightIn(min = 48.dp),
                            )
                            AssistChip(
                                onClick = {
                                    AuroraHaptics.tap(haptic)
                                    showRankingsDialog = true
                                },
                                label = { Text("跨站榜单") },
                                leadingIcon = { Icon(Icons.Default.Leaderboard, contentDescription = null, modifier = Modifier.size(16.dp)) },
                                modifier = Modifier.heightIn(min = 48.dp),
                            )
                            if (totalBlocked > 0 || revealBlocked) {
                                AssistChip(
                                    onClick = {
                                        AuroraHaptics.tap(haptic)
                                        onToggleRevealBlocked()
                                    },
                                    label = {
                                        Text(if (revealBlocked) "隐藏已屏蔽项" else "显示 $totalBlocked 条已屏蔽")
                                    },
                                    leadingIcon = { Icon(Icons.Default.Block, contentDescription = null, modifier = Modifier.size(16.dp)) },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                )
                            }
                        }
                    }
                }
            }

            if (workReferences.isNotEmpty()) {
                item(key = "work-ref-direct-open") {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        shape = MaterialTheme.shapes.large,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(14.dp),
                        ) {
                            Text(
                                text = "直达作品引用",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                workReferences.forEach { ref ->
                                    SuggestionChip(
                                        onClick = {
                                            AuroraHaptics.tap(haptic)
                                            onOpenWorkReference(ref)
                                        },
                                        label = { Text("${ref.sourceKey.removePrefix("plugin:")} #${ref.workId}") },
                                        icon = { Icon(Icons.Default.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp)) },
                                        shape = CircleShape,
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (query.isNotBlank() && tagSuggestions.isNotEmpty()) {
                item(key = "tag-suggestions-row") {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        tagSuggestions.forEach { tag ->
                            SuggestionChip(
                                onClick = {
                                    AuroraHaptics.tap(haptic)
                                    val token = if (tag.namespace.isNotBlank()) "${tag.namespace}:${tag.name}" else tag.name
                                    onQuery(token)
                                    onSearch()
                                },
                                label = {
                                    val zh = tag.translation.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                                    Text("${tag.name}$zh")
                                },
                                icon = { Icon(Icons.Default.Tag, contentDescription = null, modifier = Modifier.size(16.dp)) },
                                shape = CircleShape,
                                modifier = Modifier.heightIn(min = 48.dp),
                            )
                        }
                    }
                }
            }

            message?.let { status -> item { StatusBanner(status, onSearch) } }

            if (sections.isNotEmpty()) {
                if (availableSectionNames.size > 2) {
                    item(key = "section-filter-bar") {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                        ) {
                            availableSectionNames.forEach { name ->
                                val count = if (name == "全部") {
                                    sections.sumOf { it.items.size }
                                } else {
                                    sections.filter { it.sourceName == name }.sumOf { it.items.size }
                                }
                                AuroraFilterChip(
                                    selected = selectedSectionFilter == name,
                                    onClick = { selectedSectionFilter = name },
                                    label = "$name ($count)",
                                )
                            }
                        }
                    }
                }

                visibleSections.forEach { section ->
                    item(key = "section-header-${section.sourceKey}") {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = MaterialTheme.shapes.large,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(14.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = section.sourceName,
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.semantics { heading() },
                                        )
                                        val statusText = when {
                                            section.isLoading && section.items.isEmpty() -> "正在搜索…"
                                            section.needsConfirmation -> "需要站内验证或登录"
                                            section.error != null -> section.error
                                            else -> "找到 ${section.items.size} 项" + if (section.blockedCount > 0) " · 已屏蔽 ${section.blockedCount}" else ""
                                        }
                                        Text(
                                            text = statusText,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (section.error != null || section.needsConfirmation) {
                                                MaterialTheme.colorScheme.error
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                        )
                                    }
                                    if (section.isLoading) {
                                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                                    }
                                }
                                if (section.needsConfirmation || section.error != null) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        if (section.needsConfirmation && section.declaredDomains.isNotEmpty()) {
                                            Button(
                                                onClick = {
                                                    AuroraHaptics.tap(haptic)
                                                    verifyTargetSection = section
                                                },
                                                modifier = Modifier.heightIn(min = 48.dp),
                                            ) {
                                                Icon(Icons.Default.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                                                Spacer(Modifier.width(6.dp))
                                                Text("去验证/登录")
                                            }
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                AuroraHaptics.tap(haptic)
                                                onRetrySection(section.sourceKey)
                                            },
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        ) {
                                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("重试")
                                        }
                                    }
                                }
                            }
                        }
                    }

                    items(
                        items = section.items,
                        key = { "${section.sourceKey}::${it.id}" },
                    ) { video ->
                        VideoListRow(
                            video = video,
                            isFavorite = video.id in favoriteIds,
                            onClick = { onOpenSectionItem(section, video) },
                            onFavorite = { onFavorite(video) },
                            modifier = Modifier.animateItem(),
                        )
                    }

                    if (section.hasNext && !section.isLoading) {
                        item(key = "section-more-${section.sourceKey}") {
                            FilledTonalButton(
                                onClick = {
                                    AuroraHaptics.tap(haptic)
                                    onLoadMoreSection(section.sourceKey)
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Text("加载更多 · ${section.sourceName}")
                            }
                        }
                    }
                }
            } else if (isSearching && matches.isEmpty()) {
                item(key = "search-loading") {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 56.dp),
                    ) {
                        AuroraLoadingIndicator(contained = true)
                    }
                }
            } else if (matches.isEmpty() && !isSearching && message == null) {
                if (query.isBlank()) {
                    if (searchHistory.isNotEmpty()) {
                        item(key = "search-history") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = "最近搜索",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onBackground,
                                        modifier = Modifier.semantics { heading() },
                                    )
                                    TextButton(onClick = onClearHistory, modifier = Modifier.heightIn(min = 48.dp)) {
                                        Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("清空")
                                    }
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    searchHistory.forEach { keyword ->
                                        SuggestionChip(
                                            onClick = {
                                                AuroraHaptics.tap(haptic)
                                                onQuery(keyword)
                                                onSearch()
                                            },
                                            label = { Text(keyword) },
                                            shape = CircleShape,
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    item {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                        ) {
                            Text(
                                text = "热门探索",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.semantics { heading() },
                            )
                            val trending = listOf(
                                "热门精选", "最新电影", "热门连续剧", "经典港片",
                                "热血动漫", "高分综艺", "悬疑惊悚", "科幻大片",
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                trending.forEach { keyword ->
                                    SuggestionChip(
                                        onClick = {
                                            AuroraHaptics.tap(haptic)
                                            onQuery(keyword)
                                            onSearch()
                                        },
                                        label = { Text(keyword) },
                                        shape = CircleShape,
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    )
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            EmptyState(
                                message = "输入关键词聚合搜索全部站点与已启用插件",
                                icon = Icons.Outlined.Search,
                                actionLabel = null,
                                onAction = null,
                            )
                        }
                    }
                } else {
                    item {
                        EmptyState(
                            message = "点击搜索按钮开始聚合查找",
                            icon = Icons.Outlined.Search,
                            actionLabel = if (!isSearching) "开始搜索" else null,
                            onAction = onSearch,
                        )
                    }
                }
            } else {
                items(matches, key = VideoItem::id) { video ->
                    VideoListRow(
                        video = video,
                        isFavorite = video.id in favoriteIds,
                        onClick = { onVideo(video) },
                        onFavorite = { onFavorite(video) },
                        modifier = Modifier.animateItem(),
                    )
                }
            }
        }
    }

    if (showSourceExclusionDialog) {
        val searchableSources = remember {
            UnifiedSourceRegistry.allSources().filter { it.domain == UnifiedSourceDomain.VIDEO || it.isJsPlugin }
        }
        AlertDialog(
            onDismissRequest = { showSourceExclusionDialog = false },
            title = { Text("聚合搜索源开关") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    searchableSources.forEach { src ->
                        val included = src.key !in excludedSourceKeys
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Checkbox(
                                checked = included,
                                onCheckedChange = { onToggleExcludedSource(src.key) },
                            )
                            Text(
                                text = "${src.name}（${src.domain.label}）",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSourceExclusionDialog = false }) { Text("完成") }
            },
        )
    }

    verifyTargetSection?.let { section ->
        val startUrl = section.baseUrl.ifBlank {
            section.declaredDomains.firstOrNull()?.let { "https://$it" } ?: "https://example.com"
        }
        SiteSessionWebSheet(
            sourceKey = section.sourceKey,
            sourceName = section.sourceName,
            initialUrl = startUrl,
            declaredDomains = section.declaredDomains,
            confirmationRuleJson = section.confirmationRuleJson,
            onDismiss = { verifyTargetSection = null },
            onSessionSynced = {
                onRetrySection(section.sourceKey)
            },
        )
    }
}

private const val SEARCH_COVER_PREFETCH_LIMIT = 8
