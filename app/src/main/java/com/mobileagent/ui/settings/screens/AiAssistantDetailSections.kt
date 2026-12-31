package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Surface
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.mobileagent.model.PERSONA_MEMORY_ALL
import com.mobileagent.model.PERSONA_MEMORY_GLOBAL_ONLY
import com.mobileagent.model.PERSONA_MEMORY_OFF
import com.mobileagent.R
import com.mobileagent.agent.PromptCacheLint
import com.mobileagent.agent.ToolInfo
import com.mobileagent.model.AppSettings
import com.mobileagent.model.AssistantDraftSnapshot
import com.mobileagent.model.AssistantTextDraft
import com.mobileagent.model.LocalWorkspace
import com.mobileagent.model.MemoryEntity
import com.mobileagent.model.ModelOption
import com.mobileagent.model.PersonaEntity
import com.mobileagent.model.StoredWorkspace
import com.mobileagent.model.formatModelRef
import com.mobileagent.model.knownProviderIds
import com.mobileagent.model.parseModelRef
import com.mobileagent.net.supportsTemperature
import com.mobileagent.ui.common.LocalImage
import com.mobileagent.ui.panels.ModelPickerSheet
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.theme.Spacing

// 助手详情页：单个助手详情与全局（默认）助手详情。
// UI 重构阶段 2：根节点由 Column+verticalScroll 改为 LazyColumn，卡片逐 item 装配；
// TopAppBar 的独立删除按钮收进 MoreVert 菜单。所有 ViewModel 状态变量/回调签名/数据流保持不变。
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AssistantDetail(
    persona: PersonaEntity,
    globalSettings: AppSettings,
    tools: List<ToolInfo>,
    modelOptions: List<ModelOption>,
    workspaces: List<StoredWorkspace>,
    localWorkspaces: List<LocalWorkspace>,
    memories: List<MemoryEntity>,
    onAddMemory: (String) -> Unit,
    onDeleteMemory: (Long) -> Unit,
    onUpdate: (PersonaEntity) -> Unit,
    onDelete: (Long) -> Unit,
    onPickAvatar: () -> Unit,
    onBack: () -> Unit
) {
    var name by rememberSaveable(persona.id) { mutableStateOf(persona.name) }
    var prompt by remember(persona.id) { mutableStateOf(persona.systemPrompt) }
    var deleted by remember(persona.id) { mutableStateOf(false) }
    var showModelPicker by rememberSaveable { mutableStateOf(false) }
    var showThinking by rememberSaveable { mutableStateOf(false) }
    var showWorkspace by rememberSaveable { mutableStateOf(false) }
    var showTools by rememberSaveable { mutableStateOf(false) }
    var showSubAgentModel by rememberSaveable { mutableStateOf(false) }
    var showSubAgentTools by rememberSaveable { mutableStateOf(false) }
    // TopAppBar 删除菜单的显示开关：纯 UI 局部状态，onDelete 回调与删除逻辑完全不变。
    var showDeleteMenu by rememberSaveable { mutableStateOf(false) }
    // 删除二次确认弹窗开关：菜单点击后只开确认框，真正删除仍走原 onDelete 回调。
    var showDeleteConfirm by rememberSaveable { mutableStateOf(false) }

    // 名称/提示词只在本地草稿里编辑，离开页面时才落库：逐键写 Room 会回灌并触发整页重组。
    // 快照必须与 persona.id 同属一份对象：remember(persona.id) 让快照随助手重建，旧
    // DisposableEffect 闭包持有旧快照，不会再读到新助手的草稿而丢掉旧助手的编辑。
    val draftSnapshot = remember(persona.id) {
        AssistantDraftSnapshot(
            personaId = persona.id,
            persona = persona,
            initial = AssistantTextDraft(name = persona.name, systemPrompt = persona.systemPrompt)
        )
    }
    draftSnapshot.persona = persona
    draftSnapshot.draft = AssistantTextDraft(name = name, systemPrompt = prompt)
    val latestOnUpdate by rememberUpdatedState(onUpdate)
    val commitTextDrafts: () -> Unit = { draftSnapshot.consumeUpdatedPersona()?.let(latestOnUpdate) }
    DisposableEffect(persona.id) {
        val snapshot = draftSnapshot
        onDispose {
            if (!deleted) snapshot.consumeUpdatedPersona()?.let(latestOnUpdate)
        }
    }

    // 滑杆拖动只改本地草稿、松手才落库：在拖动回调里逐帧写 Room 会触发整页重组 + 写盘
    // （子代理轮次例外：原代码在 onValueChange 里落库，保持原样，见 SubAgentCard）
    var temperatureDraft by remember(persona.id, persona.temperature, globalSettings.temperature) {
        mutableFloatStateOf((persona.temperature ?: globalSettings.temperature).toFloat())
    }
    var roundsDraft by remember(persona.id, persona.maxToolRounds, globalSettings.maxToolRounds) {
        mutableFloatStateOf((persona.maxToolRounds ?: globalSettings.maxToolRounds).toFloat())
    }
    // 3 分段 Tab（0 = 常规，1 = 能力，2 = 记忆）与记忆搜索关键词均为纯 UI 局部状态
    var selectedTab by rememberSaveable(persona.id) { mutableIntStateOf(0) }
    var memoryQuery by rememberSaveable(persona.id) { mutableStateOf("") }
    val hasUnsavedText = draftSnapshot.updatedPersona() != null
    val scopedMemories = remember(memories, persona.id) {
        memories.filter { it.personaId == persona.id }
    }
    val filteredMemories = remember(scopedMemories, memoryQuery) {
        val q = memoryQuery.trim()
        if (q.isEmpty()) scopedMemories
        else scopedMemories.filter { it.content.contains(q, ignoreCase = true) }
    }
    val memoryMode = persona.normalizedMemoryMode()

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = name.ifBlank { stringResource(R.string.assistant_picker_title) },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            commitTextDrafts()
                            onBack()
                        }
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    if (hasUnsavedText) {
                        TextButton(onClick = commitTextDrafts) {
                            Text(
                                text = stringResource(R.string.asst_save),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    Box {
                        IconButton(onClick = { showDeleteMenu = true }) {
                            Icon(
                                imageVector = Icons.Outlined.MoreVert,
                                contentDescription = stringResource(R.string.ws_more),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        DropdownMenu(
                            expanded = showDeleteMenu,
                            onDismissRequest = { showDeleteMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = stringResource(R.string.asst_delete_assistant),
                                        color = MaterialTheme.colorScheme.error
                                    )
                                },
                                onClick = {
                                    showDeleteMenu = false
                                    showDeleteConfirm = true
                                }
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 紧凑头部：头像（点击更换）+ 名称与生效工作区/模型摘要
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onPickAvatar),
                        contentAlignment = Alignment.Center
                    ) {
                        if (persona.avatarPath != null) {
                            LocalImage(path = persona.avatarPath, modifier = Modifier.size(52.dp).clip(CircleShape))
                        } else {
                            Icon(
                                Icons.Default.Psychology,
                                contentDescription = stringResource(R.string.asst_pick_avatar),
                                modifier = Modifier.size(38.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = name.ifBlank { stringResource(R.string.assistant_picker_title) },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val wsSummary = workspaceLabel(persona.workspaceUri, workspaces, localWorkspaces)
                        val modelSummary = persona.model?.takeIf { it.isNotBlank() } ?: globalSettings.model
                        Text(
                            text = "$wsSummary · $modelSummary",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    TextButton(onClick = onPickAvatar) {
                        Text(stringResource(R.string.asst_pick_avatar))
                    }
                }
            }

            // 3 分段 Tab 栏：常规 / 能力 / 记忆
            item {
                val memTabLabel = when (memoryMode) {
                    PERSONA_MEMORY_OFF -> stringResource(R.string.asst_tab_memory_off)
                    PERSONA_MEMORY_GLOBAL_ONLY -> stringResource(R.string.asst_tab_memory_global)
                    else -> stringResource(R.string.asst_tab_memory_count, scopedMemories.size)
                }
                val tabs = listOf(
                    stringResource(R.string.asst_tab_general),
                    stringResource(R.string.asst_tab_capability),
                    memTabLabel
                )
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        tabs.forEachIndexed { idx, label ->
                            val selected = selectedTab == idx
                            val container = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerLow
                            }
                            val contentColor = if (selected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                            Surface(
                                color = container,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { selectedTab = idx }
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = contentColor,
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
            }

            when (selectedTab) {
                0 -> {
                    item {
                        BasicSettingsCard(
                            name = name,
                            onNameChange = { name = it },
                            persona = persona,
                            globalSettings = globalSettings,
                            workspaces = workspaces,
                            localWorkspaces = localWorkspaces,
                            onShowWorkspace = { showWorkspace = true },
                            onShowModelPicker = { showModelPicker = true },
                            onShowThinking = { showThinking = true }
                        )
                    }
                    item {
                        PromptCard(
                            prompt = prompt,
                            onPromptChange = { prompt = it }
                        )
                    }
                }
                1 -> {
                    item {
                        GenerationCard(
                            persona = persona,
                            globalSettings = globalSettings,
                            temperatureDraft = temperatureDraft,
                            onTemperatureDraftChange = { temperatureDraft = it },
                            roundsDraft = roundsDraft,
                            onRoundsDraftChange = { roundsDraft = it },
                            onUpdate = onUpdate
                        )
                    }
                    item {
                        ToolsExtCard(
                            persona = persona,
                            globalSettings = globalSettings,
                            tools = tools,
                            showTools = showTools,
                            onToggleShowTools = { showTools = !showTools },
                            onUpdate = onUpdate
                        )
                    }
                    item {
                        SubAgentCard(
                            persona = persona,
                            globalSettings = globalSettings,
                            tools = tools,
                            showSubAgentTools = showSubAgentTools,
                            onToggleSubAgentTools = { showSubAgentTools = !showSubAgentTools },
                            onShowSubAgentModel = { showSubAgentModel = true },
                            onUpdate = onUpdate
                        )
                    }
                }
                else -> {
                    item {
                        MemoryPolicyCard(
                            persona = persona,
                            onUpdate = onUpdate
                        )
                    }
                    item {
                        SettingsCard(title = null) {
                            PersonaMemoryInputRow(onAddMemory = onAddMemory)
                            OutlinedTextField(
                                value = memoryQuery,
                                onValueChange = { memoryQuery = it },
                                placeholder = { Text(stringResource(R.string.asst_memory_search_hint)) },
                                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = if (memoryMode == PERSONA_MEMORY_ALL) {
                                    stringResource(R.string.asst_memory_count_active, scopedMemories.size)
                                } else {
                                    stringResource(R.string.asst_memory_count_inactive, scopedMemories.size)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (memoryQuery.isNotBlank() && filteredMemories.isEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.asst_memory_search_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 16.dp)
                            )
                        }
                    }
                    items(filteredMemories, key = { it.id }) { memory ->
                        ExpandableMemoryCard(
                            text = memory.content,
                            onDelete = { onDeleteMemory(memory.id) },
                            dimmed = memoryMode != PERSONA_MEMORY_ALL
                        )
                    }
                }
            }
        }
    }

    if (showModelPicker) {
        ModelPickerSheet(
            currentModel = persona.model.orEmpty(),
            options = modelOptions,
            title = stringResource(R.string.settings_default_model_title),
            allowDefault = true,
            defaultLabel = stringResource(R.string.asst_use_global_model),
            currentProviderId = globalSettings.providerId,
            onSelect = { option ->
                onUpdate(persona.copy(model = option.model.takeIf { it.isNotBlank() }))
                showModelPicker = false
            },
            onManage = { showModelPicker = false },
            onDismiss = { showModelPicker = false }
        )
    }

    if (showSubAgentModel) {
        // 存盘格式 "provider@model"：显示时拆开，否则选中态与列表里的纯模型名对不上。
        val subAgentRaw = persona.subAgentModel.orEmpty()
        val subAgentRef = parseModelRef(subAgentRaw, knownProviderIds(globalSettings))
        ModelPickerSheet(
            currentModel = subAgentRef?.model ?: subAgentRaw,
            options = modelOptions,
            title = stringResource(R.string.sub_subagent_model),
            allowDefault = true,
            defaultLabel = stringResource(R.string.sub_follow_global),
            currentProviderId = subAgentRef?.providerId ?: globalSettings.providerId,
            onSelect = { option ->
                onUpdate(
                    persona.copy(
                        subAgentModel = option.model.takeIf { it.isNotBlank() }
                            ?.let { formatModelRef(option.providerId, it) }
                    )
                )
                showSubAgentModel = false
            },
            onManage = { showSubAgentModel = false },
            onDismiss = { showSubAgentModel = false }
        )
    }

    if (showThinking) {
        ThinkingDialog(
            current = persona.thinkingLevel,
            globalLabel = stringResource(globalSettings.thinkingLevel.labelRes),
            onSelect = { value ->
                onUpdate(persona.copy(thinkingLevel = value))
                showThinking = false
            },
            onDismiss = { showThinking = false }
        )
    }

    if (showWorkspace) {
        WorkspaceDialog(
            current = persona.workspaceUri,
            workspaces = workspaces,
            localWorkspaces = localWorkspaces,
            onSelect = { uri ->
                onUpdate(persona.copy(workspaceUri = uri))
                showWorkspace = false
            },
            onDismiss = { showWorkspace = false }
        )
    }

    // 删除二次确认：与 Scaffold/TopAppBar 同级，放在 AssistantDetail 根作用域、
    // LazyColumn 之外；只有确认按钮才调用原 onDelete(persona.id)，行为不变。
    if (showDeleteConfirm) {
        AppAlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            confirmButton = {
                AppDialogConfirmButton(onClick = {
                    deleted = true
                    showDeleteConfirm = false
                    onDelete(persona.id)
                }, danger = true) {
                    Text(stringResource(R.string.common_delete))
                }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
            text = { Text(stringResource(R.string.asst_delete_confirm)) }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GlobalAssistantDetail(
    settings: AppSettings,
    tools: List<ToolInfo>,
    modelOptions: List<ModelOption>,
    onApply: (AppSettings) -> Unit,
    onToggleTool: (String, Boolean) -> Unit,
    onBack: () -> Unit
) {
    var prompt by remember { mutableStateOf(settings.systemPrompt) }
    var dirty by remember { mutableStateOf(false) }
    var committed by remember { mutableStateOf(false) }
    var showModelPicker by rememberSaveable { mutableStateOf(false) }
    var showThinking by rememberSaveable { mutableStateOf(false) }
    var showTools by rememberSaveable { mutableStateOf(false) }

    androidx.compose.runtime.LaunchedEffect(settings.systemPrompt) {
        if (!dirty) prompt = settings.systemPrompt
    }

    // 同助手详情：提示词离开页面时才落库，逐键写 DataStore 会回灌并触发整页重组
    val commitPrompt by rememberUpdatedState {
        if (!committed && dirty && prompt != settings.systemPrompt) {
            committed = true
            dirty = false
            onApply(settings.copy(systemPrompt = prompt))
        }
    }
    DisposableEffect(Unit) { onDispose { commitPrompt() } }

    // 滑杆同样只改草稿、松手落库
    var temperatureDraft by rememberSaveable(settings.temperature) { mutableFloatStateOf(settings.temperature.toFloat()) }
    var roundsDraft by rememberSaveable(settings.maxToolRounds) { mutableFloatStateOf(settings.maxToolRounds.toFloat()) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.assistant_picker_default)) },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            commitPrompt()
                            onBack()
                        }
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                V2Group(title = stringResource(R.string.asst_group_basic)) {
                    Column(
                        modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = {
                            prompt = it
                            dirty = true
                            committed = false
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                        minLines = 4,
                        maxLines = 12
                    )
                    Text(
                        text = stringResource(R.string.asst_prompt_vars),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val cacheLintIssues = remember(prompt) { PromptCacheLint.detect(prompt) }
                    if (cacheLintIssues.isNotEmpty()) {
                        Text(
                            text = stringResource(
                                R.string.prompt_cache_lint_hint,
                                cacheLintIssues.joinToString("、") { it.kind.name }
                            ),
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
                    DetailValueRow(stringResource(R.string.settings_default_model_title), settings.model) { showModelPicker = true }
                    DetailValueRow(stringResource(R.string.thinking_picker_title), stringResource(settings.thinkingLevel.labelRes)) { showThinking = true }
                    }
                }
            }

            item {
                V2Group(title = stringResource(R.string.asst_group_generation)) {
                    Column(
                        modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.asst_stream), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        Switch(checked = settings.streamEnabled, onCheckedChange = { onApply(settings.copy(streamEnabled = it)) })
                    }
                    // 锁参模型会在请求时省略 temperature：只提示、不禁用滑杆，换回普通模型立即恢复生效。
                    if (!supportsTemperature(settings.model)) {
                        Text(
                            text = stringResource(R.string.asst_temperature_ignored),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    // 全局生成参数：统一 LabeledSlider，草稿/落库语义保持原样。
                    // label 只放字段名，数值交给 valueText，避免重复显示（从现有资源派生，不新增 string）。
                    LabeledSlider(
                        label = stringResource(R.string.asst_temperature, "").substringBefore("：").substringBefore(":").trim(),
                        valueText = String.format(java.util.Locale.US, "%.2f", temperatureDraft),
                        value = temperatureDraft,
                        valueRange = 0f..2f,
                        steps = 19,
                        onValueChange = { temperatureDraft = it },
                        onValueChangeFinished = { onApply(settings.copy(temperature = temperatureDraft.toDouble())) }
                    )
                    val roundsLabel = if (roundsDraft.toInt() <= 0) {
                        stringResource(R.string.rounds_unlimited)
                    } else {
                        roundsDraft.toInt().toString()
                    }
                    LabeledSlider(
                        label = stringResource(R.string.asst_max_rounds, "").substringBefore("：").substringBefore(":").trim(),
                        valueText = roundsLabel,
                        value = roundsDraft,
                        valueRange = 0f..16f,
                        steps = 15,
                        onValueChange = { roundsDraft = it },
                        onValueChangeFinished = { onApply(settings.copy(maxToolRounds = roundsDraft.toInt())) }
                    )
                    }
                }
            }

            item {
                V2Group(title = stringResource(R.string.asst_group_tools)) {
                    Column(
                        modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                    TextButton(onClick = { showTools = !showTools }) {
                        Text(if (showTools) stringResource(R.string.md_collapse) else stringResource(R.string.asst_expand_select_count, settings.enabledTools.size))
                    }
                    if (showTools) {
                        tools.forEach { tool ->
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = tool.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.weight(1f)
                                )
                                Switch(
                                    checked = tool.name in settings.enabledTools,
                                    onCheckedChange = { on ->
                                        // 单开关走原子增删：整份集合写回会在快速连拨时丢更新
                                        onToggleTool(tool.name, on)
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

    if (showModelPicker) {
        ModelPickerSheet(
            currentModel = settings.model,
            options = modelOptions,
            title = stringResource(R.string.settings_default_model_title),
            currentProviderId = settings.providerId,
            onSelect = { option ->
                onApply(settings.copy(model = option.model))
                showModelPicker = false
            },
            onManage = { showModelPicker = false },
            onDismiss = { showModelPicker = false }
        )
    }

    if (showThinking) {
        GlobalThinkingDialog(
            current = settings.thinkingLevel,
            onSelect = { level ->
                onApply(settings.copy(thinkingLevel = level))
                showThinking = false
            },
            onDismiss = { showThinking = false }
        )
    }
}
