package com.mobileagent.ui.settings.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.agent.PromptCacheLint
import com.mobileagent.agent.ToolInfo
import com.mobileagent.model.AppSettings
import com.mobileagent.model.LocalWorkspace
import com.mobileagent.model.PERSONA_MEMORY_ALL
import com.mobileagent.model.PERSONA_MEMORY_GLOBAL_ONLY
import com.mobileagent.model.PERSONA_MEMORY_OFF
import com.mobileagent.model.PersonaEntity
import com.mobileagent.model.StoredWorkspace
import com.mobileagent.model.ThinkingLevel
import com.mobileagent.model.decodeToolSet
import com.mobileagent.model.displayModelRef
import com.mobileagent.model.encodeToolSet
import com.mobileagent.net.supportsTemperature
import com.mobileagent.ui.settings.components.ToolPickerBottomSheet
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.theme.Spacing

private val PROMPT_VARIABLES = listOf("{{date}}", "{{time}}", "{{model}}", "{{assistant_name}}")

// 助手详情页各设置卡片：基础、生成参数、提示词、工具与扩展、子代理、记忆策略与新增行。
@Composable
internal fun BasicSettingsCard(
    name: String,
    onNameChange: (String) -> Unit,
    persona: PersonaEntity,
    globalSettings: AppSettings,
    workspaces: List<StoredWorkspace>,
    localWorkspaces: List<LocalWorkspace>,
    onShowWorkspace: () -> Unit,
    onShowModelPicker: () -> Unit,
    onShowThinking: () -> Unit
) {
    V2Group(title = stringResource(R.string.asst_group_basic)) {
        Column(
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = name,
                onValueChange = onNameChange,
                label = { Text(stringResource(R.string.provider_add_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            DetailValueRow(
                title = stringResource(R.string.asst_bind_workspace),
                value = workspaceLabel(persona.workspaceUri, workspaces, localWorkspaces),
                onClick = onShowWorkspace
            )
            DetailValueRow(
                title = stringResource(R.string.settings_default_model_title),
                value = persona.model?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.asst_follow_global_model, globalSettings.model),
                onClick = onShowModelPicker
            )
            val selectedThinking = persona.thinkingLevel
                ?.let { levelName -> ThinkingLevel.entries.firstOrNull { it.name == levelName } }
            val thinkingValue = if (selectedThinking != null) {
                stringResource(selectedThinking.labelRes)
            } else {
                stringResource(
                    R.string.asst_follow_global_model,
                    stringResource(globalSettings.thinkingLevel.labelRes)
                )
            }
            DetailValueRow(
                title = stringResource(R.string.thinking_picker_title),
                value = thinkingValue,
                onClick = onShowThinking
            )
        }
    }
}

@Composable
internal fun GenerationCard(
    persona: PersonaEntity,
    globalSettings: AppSettings,
    temperatureDraft: Float,
    onTemperatureDraftChange: (Float) -> Unit,
    roundsDraft: Float,
    onRoundsDraftChange: (Float) -> Unit,
    onUpdate: (PersonaEntity) -> Unit
) {
    val effectiveModel = persona.model?.takeIf { it.isNotBlank() } ?: globalSettings.model
    val temperatureOmitted = !supportsTemperature(effectiveModel)
    val followLabel = stringResource(R.string.asst_follow_global_short)
    val overriddenLabel = stringResource(R.string.asst_overridden)

    V2Group(title = stringResource(R.string.asst_group_generation)) {
        Column(
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OverrideSwitchRow(
                title = stringResource(R.string.asst_stream),
                subtitle = if (persona.streamEnabled == null) followLabel else overriddenLabel,
                checked = persona.streamEnabled ?: globalSettings.streamEnabled,
                onCheckedChange = { onUpdate(persona.copy(streamEnabled = it)) },
                onReset = if (persona.streamEnabled != null) {
                    { onUpdate(persona.copy(streamEnabled = null)) }
                } else null
            )

            val temperatureFieldLabel = stringResource(R.string.asst_temperature, "").substringBefore("：").substringBefore(":").trim()
            LabeledSlider(
                label = temperatureFieldLabel,
                valueText = String.format(java.util.Locale.US, "%.2f", temperatureDraft),
                value = temperatureDraft,
                valueRange = 0f..2f,
                steps = 19,
                badgeText = if (persona.temperature == null) followLabel else overriddenLabel,
                badgeAccent = persona.temperature != null,
                onReset = if (persona.temperature != null) {
                    { onUpdate(persona.copy(temperature = null)) }
                } else null,
                onValueChange = onTemperatureDraftChange,
                onValueChangeFinished = { onUpdate(persona.copy(temperature = temperatureDraft.toDouble())) }
            )
            if (temperatureOmitted) {
                Text(
                    text = stringResource(R.string.asst_temperature_ignored),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            val roundsLabel = if (roundsDraft.toInt() <= 0) {
                stringResource(R.string.rounds_unlimited)
            } else {
                roundsDraft.toInt().toString()
            }
            val roundsFieldLabel = stringResource(R.string.asst_max_rounds, "").substringBefore("：").substringBefore(":").trim()
            LabeledSlider(
                label = roundsFieldLabel,
                valueText = roundsLabel,
                value = roundsDraft,
                valueRange = 0f..16f,
                steps = 15,
                badgeText = if (persona.maxToolRounds == null) followLabel else overriddenLabel,
                badgeAccent = persona.maxToolRounds != null,
                onReset = if (persona.maxToolRounds != null) {
                    { onUpdate(persona.copy(maxToolRounds = null)) }
                } else null,
                onValueChange = onRoundsDraftChange,
                onValueChangeFinished = { onUpdate(persona.copy(maxToolRounds = roundsDraft.toInt())) }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun PromptCard(
    prompt: String,
    onPromptChange: (String) -> Unit
) {
    var showPromptSheet by remember { mutableStateOf(false) }
    val cacheLintIssues = remember(prompt) { PromptCacheLint.detect(prompt) }
    val appendVar: (String) -> Unit = { variable ->
        val sep = if (prompt.isEmpty() || prompt.last().isWhitespace()) "" else " "
        onPromptChange(prompt + sep + variable)
    }

    V2Group(title = stringResource(R.string.asst_group_prompt)) {
        Column(
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.asst_prompt_char_count, prompt.length),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = { showPromptSheet = true }) {
                    Icon(
                        imageVector = Icons.Default.OpenInFull,
                        contentDescription = null,
                        modifier = Modifier
                            .size(16.dp)
                            .padding(end = 4.dp)
                    )
                    Text(stringResource(R.string.asst_fullscreen_edit_prompt))
                }
            }

            OutlinedTextField(
                value = prompt,
                onValueChange = onPromptChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp),
                minLines = 4,
                maxLines = 5
            )

            PromptVariableChips(onInsert = appendVar)

            PromptCacheStatusText(prompt = prompt, issueNames = cacheLintIssues.map { it.kind.name })
        }
    }

    if (showPromptSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showPromptSheet = false },
            sheetState = sheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxHeight(0.9f)
                    .imePadding()
                    .padding(horizontal = Spacing.page),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.asst_prompt_sheet_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(R.string.asst_prompt_char_count, prompt.length),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Button(onClick = { showPromptSheet = false }) {
                        Text(stringResource(R.string.asst_done))
                    }
                }
                PromptVariableChips(singleLine = true, onInsert = appendVar)
                PromptCacheStatusText(prompt = prompt, issueNames = cacheLintIssues.map { it.kind.name })
                OutlinedTextField(
                    value = prompt,
                    onValueChange = onPromptChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = true)
                        .padding(bottom = 12.dp),
                    minLines = 12,
                    maxLines = Int.MAX_VALUE
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PromptVariableChips(
    onInsert: (String) -> Unit,
    singleLine: Boolean = false
) {
    if (singleLine) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            PROMPT_VARIABLES.forEach { variable ->
                AssistChip(
                    onClick = { onInsert(variable) },
                    label = {
                        Text(
                            text = variable,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                )
            }
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(R.string.asst_prompt_vars_tap),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                PROMPT_VARIABLES.forEach { variable ->
                    AssistChip(
                        onClick = { onInsert(variable) },
                        label = {
                            Text(
                                text = variable,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun PromptCacheStatusText(prompt: String, issueNames: List<String>) {
    if (issueNames.isNotEmpty()) {
        Text(
            text = stringResource(R.string.prompt_cache_lint_hint, issueNames.joinToString("、")),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    } else if (prompt.isNotEmpty()) {
        Text(
            text = stringResource(R.string.prompt_cache_lint_ok),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
internal fun ToolsExtCard(
    persona: PersonaEntity,
    globalSettings: AppSettings,
    tools: List<ToolInfo>,
    showTools: Boolean,
    onToggleShowTools: () -> Unit,
    onUpdate: (PersonaEntity) -> Unit
) {
    val customSet = remember(persona.enabledToolsJson) { decodeToolSet(persona.enabledToolsJson) }
    val summary = if (customSet == null) {
        stringResource(R.string.asst_tools_summary_follow, globalSettings.enabledTools.size)
    } else {
        stringResource(R.string.asst_tools_summary_custom, customSet.size, tools.size)
    }

    V2Group(title = stringResource(R.string.asst_group_tools_ext)) {
        Column(
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            DetailValueRow(
                title = stringResource(R.string.asst_tools_row_label),
                value = summary,
                onClick = onToggleShowTools
            )
            if (customSet != null) {
                TextButton(onClick = { onUpdate(persona.copy(enabledToolsJson = null)) }) {
                    Text(stringResource(R.string.asst_restore_follow_global))
                }
            }
        }
    }

    if (showTools) {
        val activeSet = customSet ?: globalSettings.enabledTools
        ToolPickerBottomSheet(
            title = stringResource(R.string.asst_tools_sheet_title),
            tools = tools,
            selectedNames = activeSet,
            isCustom = customSet != null,
            onChangeSelection = { next ->
                onUpdate(persona.copy(enabledToolsJson = encodeToolSet(next)))
            },
            onResetFollowGlobal = {
                onUpdate(persona.copy(enabledToolsJson = null))
                onToggleShowTools()
            },
            onDismiss = onToggleShowTools
        )
    }
}

@Composable
internal fun SubAgentCard(
    persona: PersonaEntity,
    globalSettings: AppSettings,
    tools: List<ToolInfo>,
    showSubAgentTools: Boolean,
    onToggleSubAgentTools: () -> Unit,
    onShowSubAgentModel: () -> Unit,
    onUpdate: (PersonaEntity) -> Unit
) {
    val subAgentEnabled = "spawn_agent" in
        (decodeToolSet(persona.enabledToolsJson) ?: globalSettings.enabledTools)
    val subAgentTools = remember(tools) { tools.filterNot { it.name == "spawn_agent" } }
    val customSubSet = remember(persona.subAgentToolsJson) { decodeToolSet(persona.subAgentToolsJson) }
    val followLabel = stringResource(R.string.asst_follow_global_short)
    val overriddenLabel = stringResource(R.string.asst_overridden)

    // 修复原每帧写库问题：改为本地草稿 + 松手落库，并将 steps 修正为 15 以对齐 0..16 共 17 个整数档。
    var subRoundsDraft by remember(persona.id, persona.subAgentMaxRounds) {
        androidx.compose.runtime.mutableFloatStateOf((persona.subAgentMaxRounds ?: 0).toFloat())
    }

    V2Group(title = stringResource(R.string.settings_subagent_title)) {
        Column(
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = if (subAgentEnabled) {
                    stringResource(R.string.provider_enabled)
                } else {
                    stringResource(R.string.asst_subagent_disabled)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Column(
                modifier = if (subAgentEnabled) Modifier else Modifier.alpha(0.4f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                DetailValueRow(
                    title = stringResource(R.string.sub_subagent_model),
                    value = persona.subAgentModel?.takeIf { it.isNotBlank() }
                        ?.let { displayModelRef(it, globalSettings) }
                        ?: stringResource(
                            R.string.asst_follow_global_model,
                            globalSettings.subAgentModel.ifBlank { stringResource(R.string.asst_current_chat_model) }
                        ),
                    onClick = { if (subAgentEnabled) onShowSubAgentModel() }
                )

                val subToolsSummary = if (customSubSet == null) {
                    stringResource(
                        R.string.asst_tools_summary_follow,
                        (globalSettings.enabledTools - "spawn_agent").size
                    )
                } else {
                    stringResource(R.string.asst_tools_summary_custom, customSubSet.size, subAgentTools.size)
                }
                DetailValueRow(
                    title = stringResource(R.string.asst_subagent_tools_row_label),
                    value = subToolsSummary,
                    onClick = { if (subAgentEnabled) onToggleSubAgentTools() }
                )
                if (customSubSet != null) {
                    TextButton(
                        enabled = subAgentEnabled,
                        onClick = { onUpdate(persona.copy(subAgentToolsJson = null)) }
                    ) {
                        Text(stringResource(R.string.asst_restore_follow_global))
                    }
                }

                val subRoundsValue = if (subRoundsDraft.toInt() <= 0) {
                    stringResource(R.string.sub_follow_global)
                } else {
                    subRoundsDraft.toInt().toString()
                }
                LabeledSlider(
                    label = stringResource(R.string.asst_subagent_rounds, "").substringBefore("：").substringBefore(":").trim(),
                    valueText = subRoundsValue,
                    value = subRoundsDraft,
                    valueRange = 0f..16f,
                    steps = 15,
                    enabled = subAgentEnabled,
                    badgeText = if (persona.subAgentMaxRounds == null) followLabel else overriddenLabel,
                    badgeAccent = persona.subAgentMaxRounds != null,
                    onReset = if (persona.subAgentMaxRounds != null) {
                        { onUpdate(persona.copy(subAgentMaxRounds = null)) }
                    } else null,
                    onValueChange = { subRoundsDraft = it },
                    onValueChangeFinished = {
                        onUpdate(persona.copy(subAgentMaxRounds = subRoundsDraft.toInt().takeIf { it > 0 }))
                    }
                )
            }
        }
    }

    if (showSubAgentTools && subAgentEnabled) {
        val activeSubSet = customSubSet ?: (globalSettings.enabledTools - "spawn_agent")
        ToolPickerBottomSheet(
            title = stringResource(R.string.asst_subagent_tools_sheet_title),
            tools = subAgentTools,
            selectedNames = activeSubSet,
            isCustom = customSubSet != null,
            onChangeSelection = { next ->
                onUpdate(persona.copy(subAgentToolsJson = encodeToolSet(next)))
            },
            onResetFollowGlobal = {
                onUpdate(persona.copy(subAgentToolsJson = null))
                onToggleSubAgentTools()
            },
            onDismiss = onToggleSubAgentTools
        )
    }
}

/** 助手级记忆策略卡片：三档作用范围（全部启用 / 仅全局 / 完全关闭）+ 对话后自动提炼开关。 */
@Composable
internal fun MemoryPolicyCard(
    persona: PersonaEntity,
    onUpdate: (PersonaEntity) -> Unit
) {
    val mode = persona.normalizedMemoryMode()
    val statusText = when (mode) {
        PERSONA_MEMORY_OFF -> stringResource(R.string.asst_memory_status_off)
        PERSONA_MEMORY_GLOBAL_ONLY -> stringResource(R.string.asst_memory_status_global)
        else -> stringResource(R.string.asst_memory_status_all)
    }
    val descText = when (mode) {
        PERSONA_MEMORY_OFF -> stringResource(R.string.asst_memory_desc_off)
        PERSONA_MEMORY_GLOBAL_ONLY -> stringResource(R.string.asst_memory_desc_global)
        else -> stringResource(R.string.asst_memory_desc_all)
    }
    val statusColor = when (mode) {
        PERSONA_MEMORY_OFF -> MaterialTheme.colorScheme.error
        PERSONA_MEMORY_GLOBAL_ONLY -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    val autoEnabled = mode == PERSONA_MEMORY_ALL

    SettingsCard(title = null) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(R.string.asst_memory_policy_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelMedium,
                color = statusColor
            )
        }

        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val options = listOf(
                    PERSONA_MEMORY_ALL to stringResource(R.string.asst_memory_mode_all),
                    PERSONA_MEMORY_GLOBAL_ONLY to stringResource(R.string.asst_memory_mode_global),
                    PERSONA_MEMORY_OFF to stringResource(R.string.asst_memory_mode_off)
                )
                options.forEach { (value, label) ->
                    val selected = mode == value
                    val container = when {
                        !selected -> MaterialTheme.colorScheme.surfaceContainerHighest
                        value == PERSONA_MEMORY_OFF -> MaterialTheme.colorScheme.errorContainer
                        else -> MaterialTheme.colorScheme.primaryContainer
                    }
                    val content = when {
                        !selected -> MaterialTheme.colorScheme.onSurfaceVariant
                        value == PERSONA_MEMORY_OFF -> MaterialTheme.colorScheme.onErrorContainer
                        else -> MaterialTheme.colorScheme.onPrimaryContainer
                    }
                    Surface(
                        color = container,
                        shape = RoundedCornerShape(8.dp),
                        border = if (selected) BorderStroke(1.dp, content.copy(alpha = 0.3f)) else null,
                        modifier = Modifier
                            .weight(1f)
                            .clickable {
                                if (mode != value) onUpdate(persona.copy(memoryMode = value))
                            }
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = content,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp, horizontal = 6.dp)
                        )
                    }
                }
            }
        }

        Surface(
            color = if (mode == PERSONA_MEMORY_OFF) {
                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = descText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
            )
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(if (autoEnabled) 1f else 0.5f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.asst_memory_auto_extract),
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = when {
                        !autoEnabled -> stringResource(R.string.asst_memory_auto_extract_sub_blocked)
                        persona.autoMemoryEnabled -> stringResource(R.string.asst_memory_auto_extract_sub_on)
                        else -> stringResource(R.string.asst_memory_auto_extract_sub_off)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = autoEnabled && persona.autoMemoryEnabled,
                enabled = autoEnabled,
                onCheckedChange = { checked ->
                    onUpdate(persona.copy(autoMemoryEnabled = checked))
                }
            )
        }
    }
}

// 记忆卡片的「新增输入行」：置顶在记忆 Tab 内，支持随时新增专属记忆。
@Composable
internal fun PersonaMemoryInputRow(
    onAddMemory: (String) -> Unit
) {
    var newMemory by remember { mutableStateOf("") }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = newMemory,
            onValueChange = { newMemory = it },
            label = { Text(stringResource(R.string.asst_new_memory_hint)) },
            singleLine = true,
            modifier = Modifier.weight(1f)
        )
        TextButton(
            onClick = { onAddMemory(newMemory.trim()); newMemory = "" },
            enabled = newMemory.isNotBlank()
        ) { Text(stringResource(R.string.provider_add_confirm)) }
    }
}
