package com.mobileagent.ui.settings.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.settings.V2Card
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.agent.SubAgentRole
import com.mobileagent.agent.TeamPolicy
import com.mobileagent.agent.ToolInfo
import com.mobileagent.model.ModelOption
import com.mobileagent.model.decodeToolSet
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.panels.ModelPickerSheet
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.settings.components.SettingsEntry
import com.mobileagent.ui.settings.components.ToolPickerBottomSheet
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubAgentScreen(
    enabled: Boolean,
    model: String,
    toolsJson: String,
    tools: List<ToolInfo>,
    globalTools: Set<String>,
    maxRounds: Int,
    concurrency: Int,
    modelOptions: List<ModelOption>,
    currentProviderId: String,
    onToggleEnabled: (Boolean) -> Unit,
    onSetModel: (String) -> Unit,
    onSetTools: (Set<String>) -> Unit,
    onFollowGlobal: () -> Unit,
    onSetMaxRounds: (Int) -> Unit,
    onSetConcurrency: (Int) -> Unit,
    /** 团队总 token 软预算（1.21.23）；0 = 不限（默认）。 */
    teamBudget: Int = TeamPolicy.DEFAULT_BUDGET_TOKENS,
    onSetTeamBudget: (Int) -> Unit = {},
    /** 生效角色列表（用户层 + 分发层合并后）；空时不展示角色模板区块。 */
    roles: List<SubAgentRole> = emptyList(),
    onSaveRoles: (List<SubAgentRole>) -> Unit = {},
    onOpenProviderConfig: () -> Unit,
    onBack: () -> Unit
) {
    var pickingModel by remember { mutableStateOf(false) }
    var pickingTools by remember { mutableStateOf(false) }

    val inheritTools = toolsJson.isBlank()
    val selectableTools = remember(tools) { tools.filterNot { it.name == "spawn_agent" } }
    val selectableNames = remember(selectableTools) { selectableTools.map { it.name }.toSet() }
    val selectedTools = remember(toolsJson, globalTools, selectableNames) {
        (decodeToolSet(toolsJson) ?: globalTools).intersect(selectableNames)
    }
    val globalEffectiveCount = remember(globalTools, selectableNames) {
        globalTools.intersect(selectableNames).size
    }
    // 关闭时其余选项置灰不可改
    val bodyModifier = if (enabled) Modifier else Modifier.alpha(0.4f)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_subagent_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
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
                    .padding(horizontal = Spacing.lg, vertical = Spacing.sm)
            ) {
                val roundsSummary = if (maxRounds == 0) {
                    stringResource(R.string.sub_follow_global)
                } else {
                    stringResource(R.string.sub_rounds, maxRounds)
                }
                val concurrencySummary = if (concurrency == 0) {
                    stringResource(R.string.sub_unlimited)
                } else {
                    concurrency.toString()
                }
                val budgetSummary = if (teamBudget <= 0) {
                    stringResource(R.string.sub_unlimited)
                } else {
                    "${teamBudget / 1000}k"
                }
                val isNonDefaultLimits = maxRounds != 0 ||
                    concurrency != 4 ||
                    teamBudget != TeamPolicy.DEFAULT_BUDGET_TOKENS

                V2Card(modifier = Modifier.padding(bottom = Spacing.md)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(Spacing.lg),
                        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.sub_overview_title),
                                style = MaterialTheme.typography.titleSmall
                            )
                            StatusBadge(
                                text = stringResource(
                                    if (enabled) R.string.sub_overview_enabled else R.string.sub_overview_disabled
                                ),
                                accent = enabled
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(Radius.sm),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.weight(1f)
                            ) {
                                Column(modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs)) {
                                    Text(
                                        text = stringResource(R.string.sub_overview_model_label),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = model.ifBlank { stringResource(R.string.model_picker_use_chat) },
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(Radius.sm),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.weight(1f)
                            ) {
                                Column(modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs)) {
                                    Text(
                                        text = stringResource(R.string.sub_overview_limits_label),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = "$roundsSummary · $concurrencySummary · $budgetSummary",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        if (enabled && isNonDefaultLimits) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(
                                    onClick = {
                                        onSetMaxRounds(0)
                                        onSetConcurrency(4)
                                        onSetTeamBudget(TeamPolicy.DEFAULT_BUDGET_TOKENS)
                                    }
                                ) {
                                    Text(stringResource(R.string.sub_reset_limits))
                                }
                            }
                        }
                    }
                }

                // 分区一：基础开关与默认配置（启用 + 模型 + 工具入口）
                SubAgentBasicGroup(
                    enabled = enabled,
                    model = model,
                    inheritTools = inheritTools,
                    globalEffectiveCount = globalEffectiveCount,
                    selectedCount = selectedTools.size,
                    totalSelectableCount = selectableTools.size,
                    bodyModifier = bodyModifier,
                    onToggleEnabled = onToggleEnabled,
                    onPickModel = { pickingModel = true },
                    onToggleFollowGlobal = { follow ->
                        if (follow) {
                            onFollowGlobal()
                        } else {
                            onSetTools(globalTools - "spawn_agent")
                        }
                    },
                    onOpenToolPicker = { pickingTools = true }
                )

                // 分区二 / 分区三：运行限额与团队预算 + 按需显露的角色模板
                Column(modifier = bodyModifier) {
                    SubAgentLimitsGroup(
                        enabled = enabled,
                        maxRounds = maxRounds,
                        concurrency = concurrency,
                        teamBudget = teamBudget,
                        onSetMaxRounds = onSetMaxRounds,
                        onSetConcurrency = onSetConcurrency,
                        onSetTeamBudget = onSetTeamBudget
                    )

                    if (roles.isNotEmpty()) {
                        SubAgentRolesSection(
                            enabled = enabled,
                            roles = roles,
                            onSave = onSaveRoles
                        )
                    }
                }
            }
        }
    }

    if (enabled && pickingModel) {
        ModelPickerSheet(
            currentModel = model,
            options = modelOptions,
            title = stringResource(R.string.sub_subagent_model),
            allowDefault = true,
            currentProviderId = currentProviderId,
            onSelect = { option ->
                onSetModel(option.model)
                pickingModel = false
            },
            onManage = {
                pickingModel = false
                onOpenProviderConfig()
            },
            onDismiss = { pickingModel = false }
        )
    }

    if (enabled && pickingTools) {
        ToolPickerBottomSheet(
            title = stringResource(R.string.asst_subagent_tools_sheet_title),
            tools = selectableTools,
            selectedNames = selectedTools,
            isCustom = !inheritTools,
            onChangeSelection = onSetTools,
            onResetFollowGlobal = {
                onFollowGlobal()
                pickingTools = false
            },
            onDismiss = { pickingTools = false }
        )
    }
}

@Composable
private fun SubAgentBasicGroup(
    enabled: Boolean,
    model: String,
    inheritTools: Boolean,
    globalEffectiveCount: Int,
    selectedCount: Int,
    totalSelectableCount: Int,
    bodyModifier: Modifier,
    onToggleEnabled: (Boolean) -> Unit,
    onPickModel: () -> Unit,
    onToggleFollowGlobal: (Boolean) -> Unit,
    onOpenToolPicker: () -> Unit
) {
    V2Group(
        title = stringResource(R.string.sub_group_basic),
        note = stringResource(R.string.sub_basic_hint)
    ) {
        SettingsEntry(
            icon = Icons.Default.Psychology,
            title = stringResource(R.string.sub_enable),
            subtitle = if (enabled) {
                stringResource(R.string.sub_on_desc)
            } else {
                stringResource(R.string.settings_subagent_off)
            },
            trailing = { Switch(checked = enabled, onCheckedChange = onToggleEnabled) },
            onClick = { onToggleEnabled(!enabled) }
        )

        Column(modifier = bodyModifier) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            SettingsEntry(
                icon = Icons.Default.Memory,
                title = stringResource(R.string.sub_subagent_model),
                subtitle = model.ifBlank { stringResource(R.string.sub_follow_chat_model) },
                onClick = { if (enabled) onPickModel() }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            SettingsEntry(
                icon = Icons.Default.Build,
                title = stringResource(R.string.sub_follow_global_tools),
                subtitle = if (inheritTools) {
                    stringResource(R.string.sub_use_global_tools_count, globalEffectiveCount)
                } else {
                    stringResource(R.string.sub_configured_separately)
                },
                trailing = {
                    Switch(
                        checked = inheritTools,
                        enabled = enabled,
                        onCheckedChange = if (enabled) onToggleFollowGlobal else null
                    )
                },
                onClick = { if (enabled) onToggleFollowGlobal(!inheritTools) }
            )

            if (!inheritTools) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = enabled, onClick = onOpenToolPicker)
                        .padding(horizontal = Spacing.xl, vertical = Spacing.md),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.sub_custom_tools_title),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = stringResource(
                                R.string.sub_custom_tools_summary,
                                selectedCount,
                                totalSelectableCount
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

@Composable
private fun SubAgentLimitsGroup(
    enabled: Boolean,
    maxRounds: Int,
    concurrency: Int,
    teamBudget: Int,
    onSetMaxRounds: (Int) -> Unit,
    onSetConcurrency: (Int) -> Unit,
    onSetTeamBudget: (Int) -> Unit
) {
    V2Group(title = stringResource(R.string.sub_group_limits)) {
        // 1. 最大工具轮次
        LimitChipBlock(
            title = stringResource(R.string.sub_group_max_rounds),
            currentBadge = if (maxRounds == 0) {
                stringResource(R.string.sub_follow_global)
            } else {
                stringResource(R.string.sub_rounds, maxRounds)
            },
            hint = stringResource(R.string.sub_max_rounds_hint)
        ) {
            SubAgentOptionChips(
                options = ROUNDS_OPTIONS,
                selected = maxRounds,
                enabled = enabled,
                labelOf = { opt ->
                    if (opt == 0) stringResource(R.string.sub_follow_global)
                    else stringResource(R.string.sub_rounds, opt)
                },
                onSelect = onSetMaxRounds
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

        // 2. 并发上限
        LimitChipBlock(
            title = stringResource(R.string.sub_group_concurrency),
            currentBadge = if (concurrency == 0) {
                stringResource(R.string.sub_unlimited)
            } else {
                stringResource(R.string.sub_concurrency_count, concurrency)
            },
            hint = stringResource(R.string.sub_concurrency_hint),
            warning = if (concurrency == 0) stringResource(R.string.sub_unlimited_warn) else null
        ) {
            SubAgentOptionChips(
                options = CONCURRENCY_OPTIONS,
                selected = concurrency,
                enabled = enabled,
                isWarningOption = { it == 0 },
                labelOf = { opt ->
                    if (opt == 0) stringResource(R.string.sub_unlimited) else "$opt"
                },
                onSelect = onSetConcurrency
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

        // 3. 团队 token 预算（与上方芯片样式完全统一）
        LimitChipBlock(
            title = stringResource(R.string.sub_group_team_budget),
            currentBadge = if (teamBudget == 0) {
                stringResource(R.string.sub_unlimited)
            } else {
                "${teamBudget / 1000}k"
            },
            hint = stringResource(R.string.sub_team_budget_hint_v2),
            warning = if (enabled && teamBudget in 1 until TeamPolicy.MIN_BUDGET_TOKENS) {
                stringResource(R.string.sub_team_budget_too_small, TeamPolicy.MIN_BUDGET_TOKENS / 1000)
            } else {
                null
            }
        ) {
            SubAgentOptionChips(
                options = TEAM_BUDGET_OPTIONS,
                selected = teamBudget,
                enabled = enabled,
                labelOf = { opt ->
                    if (opt == 0) stringResource(R.string.sub_unlimited) else "${opt / 1000}k"
                },
                onSelect = onSetTeamBudget
            )
        }
    }
}

@Composable
private fun LimitChipBlock(
    title: String,
    currentBadge: String,
    hint: String,
    warning: String? = null,
    chips: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = currentBadge,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        chips()
        if (!warning.isNullOrBlank()) {
            Text(
                text = warning,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        Text(
            text = hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubAgentOptionChips(
    options: List<Int>,
    selected: Int,
    enabled: Boolean,
    isWarningOption: (Int) -> Boolean = { false },
    labelOf: @Composable (Int) -> String,
    onSelect: (Int) -> Unit
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { option ->
            val isSelected = selected == option
            val isWarning = isWarningOption(option)
            Surface(
                shape = RoundedCornerShape(Radius.lg),
                color = when {
                    isSelected && isWarning -> MaterialTheme.colorScheme.error
                    isSelected -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.surfaceVariant
                },
                modifier = Modifier.clickable(enabled = enabled) { onSelect(option) }
            ) {
                Text(
                    text = labelOf(option),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    softWrap = false,
                    color = when {
                        isSelected && isWarning -> MaterialTheme.colorScheme.onError
                        isSelected -> MaterialTheme.colorScheme.onPrimary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }
        }
    }
}

private val ROUNDS_OPTIONS = listOf(0, 4, 8, 12)
private val CONCURRENCY_OPTIONS = listOf(1, 2, 4, 8, 0)

/** 档位：不限（默认）/ 30k / 60k / 120k / 240k。 */
private val TEAM_BUDGET_OPTIONS = listOf(0, 30_000, 60_000, 120_000, 240_000)
