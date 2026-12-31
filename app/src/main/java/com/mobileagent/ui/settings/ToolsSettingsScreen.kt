package com.mobileagent.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.agent.ToolInfo
import com.mobileagent.agent.web.WebAdapterOption
import com.mobileagent.model.ToolPermission
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.settings.components.EntryGroup
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

private enum class ToolSwitchFilter { ALL, WRITE, READONLY, DISABLED }

/** 工具与权限页（从 SettingsScreen.kt 拆出） */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ToolsScreen(
    current: ToolPermission,
    tools: List<ToolInfo>,
    enabledTools: Set<String>,
    onSelect: (ToolPermission) -> Unit,
    onToggleTool: (String, Boolean) -> Unit,
    onShellAllowlistChange: (String) -> Unit,
    shellAllowlist: String,
    confirmHighRisk: Boolean,
    onConfirmHighRiskChange: (Boolean) -> Unit,
    lazyPluginSchemas: Boolean = false,
    onLazyPluginSchemasChange: (Boolean) -> Unit = {},
    mountSdcard: Boolean = true,
    onMountSdcardChange: (Boolean) -> Unit = {},
    /** 可选网页读取器（含内置兜底与已信任插件）；空=当前没有可选项，整段不展示。 */
    readUrlAdapters: List<WebAdapterOption> = emptyList(),
    /** 用户显式选择的首选读取器 id；空串=自动。 */
    preferredReadAdapterId: String = "",
    onPreferredReadAdapterChange: (String) -> Unit = {},
    onBack: () -> Unit
) {
    // 白名单草稿提到函数级：返回按钮也要先提交，不把落库只押在 onDispose 与 VM 清理的时序上
    var allowlistDraft by remember(shellAllowlist) { mutableStateOf(shellAllowlist) }
    val commitAllowlist by rememberUpdatedState {
        if (allowlistDraft != shellAllowlist) onShellAllowlistChange(allowlistDraft)
    }

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(ToolSwitchFilter.ALL) }

    val invalidRegexLines = remember(allowlistDraft) {
        allowlistDraft.lines().mapIndexedNotNull { idx, raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) null
            else if (runCatching { Regex(trimmed) }.isFailure) idx + 1 else null
        }
    }

    val enabledCount = remember(tools, enabledTools) {
        tools.count { it.name in enabledTools }
    }
    val filteredTools = remember(tools, enabledTools, searchQuery, filter) {
        val q = searchQuery.trim().lowercase()
        tools.filter { tool ->
            val matchesFilter = when (filter) {
                ToolSwitchFilter.ALL -> true
                ToolSwitchFilter.WRITE -> !tool.isReadOnly
                ToolSwitchFilter.READONLY -> tool.isReadOnly
                ToolSwitchFilter.DISABLED -> tool.name !in enabledTools
            }
            val matchesQuery = q.isEmpty() ||
                tool.name.lowercase().contains(q) ||
                tool.description.lowercase().contains(q)
            matchesFilter && matchesQuery
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_tools_title)) },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            commitAllowlist()
                            onBack()
                        }
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    if (tools.isNotEmpty()) {
                        Box(modifier = Modifier.padding(end = Spacing.md)) {
                            StatusBadge(
                                text = stringResource(R.string.tools_enabled_count, enabledCount, tools.size),
                                accent = true
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        ResponsiveContentFrame(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
            ) {
                // v2：行为三档由单选列表改为带描述的选项卡片（.opt-card），回调 onSelect 不变。
                EntryGroup(title = stringResource(R.string.tools_group_behavior)) {
                    Column(
                        modifier = Modifier.padding(horizontal = Spacing.page),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ToolPermission.entries.forEach { option ->
                            V2OptionCard(
                                title = stringResource(option.labelRes),
                                description = stringResource(option.descriptionRes),
                                selected = current == option,
                                onClick = { onSelect(option) }
                            )
                        }
                    }
                }

                Text(
                    text = stringResource(R.string.tools_permission_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.page)
                )

                Box(
                    modifier = Modifier.padding(horizontal = Spacing.page, vertical = Spacing.sm)
                ) {
                    V2Group(title = stringResource(R.string.tools_group_security)) {
                        V2SwitchRow(
                            title = stringResource(R.string.tools_confirm_high_risk),
                            subtitle = stringResource(R.string.tools_confirm_high_risk_desc),
                            checked = confirmHighRisk,
                            onCheckedChange = onConfirmHighRiskChange
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = Spacing.lg),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        V2SwitchRow(
                            title = stringResource(R.string.tools_lazy_plugin_schemas),
                            subtitle = stringResource(R.string.tools_lazy_plugin_schemas_desc),
                            checked = lazyPluginSchemas,
                            onCheckedChange = onLazyPluginSchemasChange
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = Spacing.lg),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        V2SwitchRow(
                            title = stringResource(R.string.tools_mount_sdcard),
                            subtitle = stringResource(R.string.tools_mount_sdcard_desc),
                            checked = mountSdcard,
                            onCheckedChange = onMountSdcardChange
                        )
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                EntryGroup(title = stringResource(R.string.tools_group_allowlist)) {
                    // 草稿状态：逐键写 DataStore 会回灌并打断输入法（项目已踩过），改为失焦/离开时提交
                    DisposableEffect(Unit) { onDispose { commitAllowlist() } }

                    if (allowlistDraft.isNotBlank()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.page)
                                .padding(bottom = Spacing.xs),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (invalidRegexLines.isEmpty()) {
                                StatusBadge(
                                    text = stringResource(R.string.tools_allowlist_valid),
                                    accent = true
                                )
                            } else {
                                Surface(
                                    shape = RoundedCornerShape(Radius.sm),
                                    color = MaterialTheme.colorScheme.errorContainer
                                ) {
                                    Text(
                                        text = stringResource(
                                            R.string.tools_allowlist_invalid_count,
                                            invalidRegexLines.size
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                    }

                    OutlinedTextField(
                        value = allowlistDraft,
                        onValueChange = { allowlistDraft = it },
                        label = { Text(stringResource(R.string.tools_allowlist_label)) },
                        placeholder = { Text("^ls\\b\n^cat\\s") },
                        isError = invalidRegexLines.isNotEmpty(),
                        supportingText = if (invalidRegexLines.isNotEmpty()) {
                            {
                                Text(
                                    text = stringResource(
                                        R.string.tools_allowlist_invalid_lines,
                                        invalidRegexLines.joinToString(", ")
                                    ),
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        } else null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.page)
                            .heightIn(min = 100.dp)
                            .onFocusChanged { state -> if (!state.isFocused) commitAllowlist() },
                        minLines = 3,
                        maxLines = 8
                    )
                }
                Text(
                    text = stringResource(R.string.tools_allowlist_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.page, vertical = 4.dp)
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                if (readUrlAdapters.isNotEmpty()) {
                    EntryGroup(title = stringResource(R.string.tools_group_readers)) {
                        V2Card(modifier = Modifier.padding(horizontal = Spacing.page)) {
                            ReaderOptionRow(
                                label = stringResource(R.string.tools_reader_auto),
                                detail = "",
                                selected = preferredReadAdapterId.isBlank(),
                                onClick = { onPreferredReadAdapterChange("") }
                            )
                            readUrlAdapters.forEach { option ->
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = Spacing.lg),
                                    color = MaterialTheme.colorScheme.outlineVariant
                                )
                                ReaderOptionRow(
                                    label = option.displayName,
                                    detail = option.id,
                                    selected = preferredReadAdapterId.equals(option.id, ignoreCase = true),
                                    onClick = { onPreferredReadAdapterChange(option.id) }
                                )
                            }
                        }
                    }
                    // 首选适配器被卸载/改名后，id 会落空：必须说清“实际按自动执行”，
                    // 否则用户会看到一个既非自动也不属于任何插件的空选中态。
                    if (preferredReadAdapterId.isNotBlank() &&
                        readUrlAdapters.none { it.id.equals(preferredReadAdapterId, ignoreCase = true) }
                    ) {
                        Text(
                            text = stringResource(
                                R.string.tools_reader_missing,
                                preferredReadAdapterId
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = Spacing.page)
                        )
                    }
                    Text(
                        text = stringResource(R.string.tools_reader_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = Spacing.page, vertical = 4.dp)
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                }

                EntryGroup(title = stringResource(R.string.tools_group_switches)) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text(stringResource(R.string.tools_search_hint)) },
                        singleLine = true,
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        trailingIcon = if (searchQuery.isNotEmpty()) {
                            {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = stringResource(R.string.tools_search_clear),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        } else null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.page)
                            .padding(bottom = Spacing.xs)
                    )

                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.page)
                            .padding(bottom = Spacing.sm),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                    ) {
                        val filterItems = listOf(
                            ToolSwitchFilter.ALL to R.string.tools_filter_all,
                            ToolSwitchFilter.WRITE to R.string.tools_filter_write,
                            ToolSwitchFilter.READONLY to R.string.tools_filter_readonly,
                            ToolSwitchFilter.DISABLED to R.string.tools_filter_disabled
                        )
                        filterItems.forEach { (item, labelRes) ->
                            FilterChip(
                                selected = filter == item,
                                onClick = { filter = item },
                                label = { Text(stringResource(labelRes)) }
                            )
                        }
                    }

                    V2Card(modifier = Modifier.padding(horizontal = Spacing.page)) {
                        if (filteredTools.isEmpty()) {
                            Text(
                                text = stringResource(R.string.tools_filter_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(Spacing.lg)
                            )
                        } else {
                            filteredTools.forEachIndexed { index, tool ->
                                if (index > 0) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(horizontal = Spacing.lg),
                                        color = MaterialTheme.colorScheme.outlineVariant
                                    )
                                }
                                val checked = tool.name in enabledTools
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onToggleTool(tool.name, !checked) }
                                        .padding(horizontal = Spacing.page, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                                        ) {
                                            Text(
                                                text = tool.name,
                                                style = MaterialTheme.typography.bodyLarge,
                                                fontFamily = FontFamily.Monospace,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            StatusBadge(
                                                text = stringResource(
                                                    if (tool.isReadOnly) R.string.tools_badge_readonly else R.string.tools_badge_write
                                                ),
                                                accent = tool.isReadOnly
                                            )
                                        }
                                        Text(
                                            text = tool.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2
                                        )
                                    }
                                    Switch(
                                        checked = checked,
                                        onCheckedChange = { onToggleTool(tool.name, it) }
                                    )
                                }
                            }
                        }
                    }
                }

                Text(
                    text = stringResource(R.string.tools_switches_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(20.dp)
                )
                Spacer(Modifier.height(Spacing.md))
            }
        }
    }
}

/**
 * 读取器单选行。
 *
 * 与工具开关分开呈现：开关是「允不允许用」，这里是「用哪个」，
 * 混在一起会让用户以为关掉某个插件读取器就等于禁用联网。
 */
@Composable
private fun ReaderOptionRow(
    label: String,
    detail: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.page, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(modifier = Modifier.padding(start = 12.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                color = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            )
            if (detail.isNotBlank()) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}
