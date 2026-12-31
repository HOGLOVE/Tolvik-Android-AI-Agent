package com.mobileagent.ui.settings.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.agent.ToolInfo
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

private enum class ToolPickerFilter { ALL, SELECTED, READONLY }

/**
 * 公共可搜索工具选择器 BottomSheet。
 *
 * 供助手详情页（助手工具 / 子代理工具）与子代理设置页（自定义可用工具）复用：
 * 支持名称与描述检索、一键清空、全部/已选/只读筛选芯片、按当前筛选视图批量全选/全不选与恢复跟随全局。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ToolPickerBottomSheet(
    title: String,
    tools: List<ToolInfo>,
    selectedNames: Set<String>,
    isCustom: Boolean,
    onChangeSelection: (Set<String>) -> Unit,
    onResetFollowGlobal: () -> Unit,
    onDismiss: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(ToolPickerFilter.ALL) }
    val readOnlyCount = remember(tools) { tools.count { it.isReadOnly } }
    val selectedInPoolCount = remember(tools, selectedNames) { tools.count { it.name in selectedNames } }

    val filtered = remember(tools, query, filter, selectedNames) {
        val q = query.trim()
        tools.filter { tool ->
            val matchFilter = when (filter) {
                ToolPickerFilter.ALL -> true
                ToolPickerFilter.SELECTED -> tool.name in selectedNames
                ToolPickerFilter.READONLY -> tool.isReadOnly
            }
            val matchQuery = q.isEmpty() ||
                tool.name.contains(q, ignoreCase = true) ||
                tool.description.contains(q, ignoreCase = true)
            matchFilter && matchQuery
        }
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight(0.85f)
                .imePadding()
                .padding(horizontal = Spacing.page),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "$title ($selectedInPoolCount/${tools.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.asst_done))
                }
            }

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.asst_tools_search_hint)) },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        IconButton(onClick = { query = "" }) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = stringResource(R.string.mp_search_clear)
                            )
                        }
                    }
                } else {
                    null
                },
                singleLine = true,
                shape = RoundedCornerShape(Radius.md),
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = filter == ToolPickerFilter.ALL,
                    onClick = { filter = ToolPickerFilter.ALL },
                    label = { Text(stringResource(R.string.tool_picker_filter_all, tools.size)) }
                )
                FilterChip(
                    selected = filter == ToolPickerFilter.SELECTED,
                    onClick = { filter = ToolPickerFilter.SELECTED },
                    label = { Text(stringResource(R.string.tool_picker_filter_selected, selectedInPoolCount)) }
                )
                if (readOnlyCount > 0) {
                    FilterChip(
                        selected = filter == ToolPickerFilter.READONLY,
                        onClick = { filter = ToolPickerFilter.READONLY },
                        label = { Text(stringResource(R.string.tool_picker_filter_readonly, readOnlyCount)) }
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val filteredNames = remember(filtered) { filtered.map { it.name }.toSet() }
                TextButton(
                    enabled = filteredNames.isNotEmpty(),
                    onClick = { onChangeSelection(selectedNames + filteredNames) }
                ) {
                    Text(stringResource(R.string.asst_tools_enable_all))
                }
                TextButton(
                    enabled = filteredNames.any { it in selectedNames },
                    onClick = { onChangeSelection(selectedNames - filteredNames) }
                ) {
                    Text(stringResource(R.string.asst_tools_disable_all))
                }
                if (isCustom) {
                    TextButton(onClick = onResetFollowGlobal) {
                        Text(stringResource(R.string.asst_restore_follow_global))
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            if (filtered.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(vertical = Spacing.xl),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    Icon(
                        imageVector = Icons.Default.SearchOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(32.dp)
                    )
                    Text(
                        text = stringResource(R.string.tool_picker_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    if (query.isNotEmpty() || filter != ToolPickerFilter.ALL) {
                        FilledTonalButton(
                            onClick = {
                                query = ""
                                filter = ToolPickerFilter.ALL
                            }
                        ) {
                            Text(stringResource(R.string.tool_picker_clear_filter))
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(top = 4.dp, bottom = Spacing.xl),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    items(filtered, key = { it.name }) { tool ->
                        val checked = tool.name in selectedNames
                        Surface(
                            shape = RoundedCornerShape(Radius.md),
                            color = if (checked) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerLow
                            },
                            border = BorderStroke(
                                1.dp,
                                if (checked) {
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                                }
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radius.md))
                                .clickable {
                                    val next = if (checked) selectedNames - tool.name else selectedNames + tool.name
                                    onChangeSelection(next)
                                }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = tool.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = if (checked) FontWeight.Medium else FontWeight.Normal,
                                            color = if (checked) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (tool.isReadOnly) {
                                            Surface(
                                                shape = RoundedCornerShape(Radius.sm),
                                                color = MaterialTheme.colorScheme.surfaceVariant
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.tool_picker_badge_readonly),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                                )
                                            }
                                        }
                                    }
                                    if (tool.description.isNotBlank()) {
                                        Text(
                                            text = tool.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(top = 2.dp)
                                        )
                                    }
                                }
                                Switch(
                                    checked = checked,
                                    onCheckedChange = { on ->
                                        val next = if (on) selectedNames + tool.name else selectedNames - tool.name
                                        onChangeSelection(next)
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
