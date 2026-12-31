package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.data.repo.MemoryRecallConfig
import com.mobileagent.model.MEMORY_FACT
import com.mobileagent.model.MEMORY_OTHER
import com.mobileagent.model.MEMORY_PREF
import com.mobileagent.model.MEMORY_PROJECT
import com.mobileagent.model.MemoryEntity
import com.mobileagent.model.RecallPreset
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.settings.EmbeddingProbeState
import com.mobileagent.ui.settings.V2EmptyState
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.settings.V2SwitchRow
import com.mobileagent.ui.settings.components.CollapsibleSection
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.size
import kotlinx.coroutines.delay

private val CATEGORY_KEYS = listOf(MEMORY_PREF, MEMORY_FACT, MEMORY_PROJECT, MEMORY_OTHER)

@Composable
internal fun categoryLabel(category: String): String = when (category) {
    MEMORY_PREF -> stringResource(R.string.mem_cat_pref)
    MEMORY_FACT -> stringResource(R.string.mem_cat_fact)
    MEMORY_PROJECT -> stringResource(R.string.mem_cat_project)
    else -> stringResource(R.string.mem_cat_other)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MemoryScreen(
    memories: List<MemoryEntity>,
    personaNames: Map<Long, String>,
    autoMemory: Boolean,
    onSetAutoMemory: (Boolean) -> Unit,
    onAdd: (String, String) -> Unit,
    onUpdate: (MemoryEntity) -> Unit,
    onDelete: (Long) -> Unit,
    onBack: () -> Unit,
    /** 当前激活助手 id；用于「本助手 / 全局」筛选与一键提升（1.21.20 M4）。 */
    activePersonaId: Long? = null,
    /** 一键把本助手专属的记忆提升为全局。 */
    onPromoteGlobal: (List<Long>) -> Unit = {},
    /** 记忆检索策略（1.19.3）；null = 调用方未接线，区块不显示。 */
    recallConfig: MemoryRecallConfig? = null,
    onSetRecallTopK: (Int) -> Unit = {},
    onSetRecallQuota: (Int) -> Unit = {},
    onSetRecallBudget: (Int) -> Unit = {},
    onSetRecallOrder: (List<String>) -> Unit = {},
    onSetRecallTriggers: (Map<String, List<String>>) -> Unit = {},
    /** 检索模板（1.19.3）。 */
    recallPresets: List<RecallPreset> = emptyList(),
    activeRecallPresetId: String = "",
    onSaveRecallPreset: (String) -> Unit = {},
    onActivateRecallPreset: (RecallPreset) -> Unit = {},
    onDeleteRecallPreset: (RecallPreset) -> Unit = {},
    embeddingModel: String = "",
    onSetEmbeddingModel: (String) -> Unit = {},
    /** Embedding 自动探测（1.23.108）。 */
    embeddingProbe: EmbeddingProbeState = EmbeddingProbeState(),
    onProbeEmbeddingModel: () -> Unit = {},
    onApplyProbedEmbeddingModel: () -> Unit = {}
) {
    var showAdd by rememberSaveable { mutableStateOf(false) }
    var filter by rememberSaveable { mutableStateOf(MemoryFilter.ALL) }
    var selectedCategory by rememberSaveable { mutableStateOf<String?>(null) }
    var tab by rememberSaveable { mutableStateOf(MemoryTab.CURRENT) }
    var query by rememberSaveable { mutableStateOf("") }
    var selected by remember { mutableStateOf(setOf<Long>()) }
    var batchCategory by rememberSaveable { mutableStateOf(false) }
    var copiedId by remember { mutableStateOf<Long?>(null) }
    val clipboard = LocalClipboardManager.current
    var editing by remember { mutableStateOf<MemoryEntity?>(null) }

    LaunchedEffect(copiedId) {
        if (copiedId != null) {
            delay(1500)
            copiedId = null
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_memory_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    IconButton(onClick = { showAdd = true }) {
                        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.mem_new))
                    }
                }
            )
        }
    ) { padding ->
        ResponsiveContentFrame(modifier = Modifier.fillMaxSize().padding(padding)) {
            val scope = when (filter) {
                MemoryFilter.ALL -> MemoryScope.ALL
                MemoryFilter.GLOBAL -> MemoryScope.GLOBAL
                MemoryFilter.MINE -> MemoryScope.MINE
            }
            val mine = remember(memories, activePersonaId) {
                memories.filter { activePersonaId != null && it.personaId == activePersonaId }
            }
            val baseVisible = remember(memories, tab, scope, query, activePersonaId) {
                queryMemories(memories, tab, scope, query, activePersonaId)
            }
            val categoryCounts = remember(baseVisible) {
                CATEGORY_KEYS.associateWith { key -> baseVisible.count { it.category == key } }
            }
            val visibleItem = remember(baseVisible, selectedCategory) {
                if (selectedCategory == null) baseVisible else baseVisible.filter { it.category == selectedCategory }
            }
            val governance = remember(memories) { summarizeGovernance(memories) }
            LazyColumn(
            modifier = Modifier
                .fillMaxSize()
        ) {
            item {
                V2Group(title = stringResource(R.string.settings_v2_group_assistant_memory)) {
                    V2SwitchRow(
                        title = stringResource(R.string.mem_auto),
                        subtitle = stringResource(R.string.mem_auto_desc),
                        checked = autoMemory,
                        onCheckedChange = onSetAutoMemory
                    )
                }
            }

            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = 8.dp),
                    placeholder = { Text(stringResource(R.string.mem2_search_hint)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = stringResource(R.string.mem2_search_clear)
                                )
                            }
                        }
                    }
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = tab == MemoryTab.CURRENT,
                        onClick = { tab = MemoryTab.CURRENT },
                        label = { Text(stringResource(R.string.mem2_tab_current)) }
                    )
                    FilterChip(
                        selected = tab == MemoryTab.PENDING,
                        onClick = { tab = MemoryTab.PENDING },
                        label = { Text(stringResource(R.string.mem2_tab_pending)) }
                    )
                    FilterChip(
                        selected = tab == MemoryTab.ARCHIVED,
                        onClick = { tab = MemoryTab.ARCHIVED },
                        label = { Text(stringResource(R.string.mem2_tab_archived)) }
                    )
                    FilterChip(
                        selected = tab == MemoryTab.STALE,
                        onClick = { tab = MemoryTab.STALE },
                        label = { Text(stringResource(R.string.mem2_tab_stale)) }
                    )
                }
            }

            if (memories.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.page, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = filter == MemoryFilter.ALL,
                            onClick = { filter = MemoryFilter.ALL },
                            label = { Text(stringResource(R.string.mem_filter_all)) }
                        )
                        FilterChip(
                            selected = filter == MemoryFilter.GLOBAL,
                            onClick = { filter = MemoryFilter.GLOBAL },
                            label = { Text(stringResource(R.string.mem_filter_global)) }
                        )
                        if (activePersonaId != null) {
                            FilterChip(
                                selected = filter == MemoryFilter.MINE,
                                onClick = { filter = MemoryFilter.MINE },
                                label = { Text(stringResource(R.string.mem_filter_mine)) }
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = Spacing.page, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = selectedCategory == null,
                            onClick = { selectedCategory = null },
                            label = { Text("${stringResource(R.string.mem_cat_all)} (${baseVisible.size})") }
                        )
                        CATEGORY_KEYS.forEach { cat ->
                            val count = categoryCounts[cat] ?: 0
                            FilterChip(
                                selected = selectedCategory == cat,
                                onClick = { selectedCategory = if (selectedCategory == cat) null else cat },
                                label = { Text("${categoryLabel(cat)} ($count)") }
                            )
                        }
                    }
                    if (mine.isNotEmpty()) {
                        TextButton(
                            onClick = { onPromoteGlobal(mine.map { it.id }) },
                            modifier = Modifier.padding(start = 8.dp)
                        ) {
                            Text(stringResource(R.string.mem_promote_all, mine.size))
                        }
                    }
                }
            }

            if (recallConfig != null) {
                item {
                    CollapsibleSection(
                        title = stringResource(R.string.recall_group_title),
                        expandDescription = stringResource(R.string.settings_advanced_expand),
                        collapseDescription = stringResource(R.string.settings_advanced_collapse)
                    ) {
                        RecallSettingsSection(
                            config = recallConfig,
                            memories = memories,
                            onSetTopK = onSetRecallTopK,
                            onSetQuota = onSetRecallQuota,
                            onSetBudget = onSetRecallBudget,
                            onSetOrder = onSetRecallOrder,
                            onSetTriggers = onSetRecallTriggers,
                            presets = recallPresets,
                            activePresetId = activeRecallPresetId,
                            onSavePreset = onSaveRecallPreset,
                            onActivatePreset = onActivateRecallPreset,
                            onDeletePreset = onDeleteRecallPreset,
                            embeddingModel = embeddingModel,
                            onSetEmbeddingModel = onSetEmbeddingModel,
                            embeddingProbe = embeddingProbe,
                            onProbeEmbeddingModel = onProbeEmbeddingModel,
                            onApplyProbedEmbeddingModel = onApplyProbedEmbeddingModel
                        )
                    }
                }
            }


            if (!governance.isEmpty) {
                item {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (governance.neverUsed > 0) {
                            AssistChip(
                                onClick = { tab = MemoryTab.STALE },
                                label = {
                                    Text(stringResource(R.string.mem2_governance_never_used, governance.neverUsed))
                                }
                            )
                        }
                        if (governance.expired > 0) {
                            // 「已过期」目前没有独立页签：过期的 auto 记忆通常也满足
                            // 「从未使用」，落到「待清理」里能被看到，故直接导向该页签。
                            AssistChip(
                                onClick = { tab = MemoryTab.STALE },
                                label = {
                                    Text(stringResource(R.string.mem2_governance_expired, governance.expired))
                                }
                            )
                        }
                        if (governance.conflicts > 0) {
                            AssistChip(
                                onClick = { tab = MemoryTab.PENDING },
                                label = {
                                    Text(stringResource(R.string.mem2_governance_conflict, governance.conflicts))
                                }
                            )
                        }
                    }
                }
            }

            // 「待清理」页签：解释这一档的判据，避免用户以为这些记忆是随机挑出来的。
            if (tab == MemoryTab.STALE) {
                item {
                    Text(
                        text = stringResource(R.string.mem2_stale_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = 4.dp)
                    )
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = visibleItem.size.toString(),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = { runCatching { clipboard.setText(AnnotatedString(memoriesToMarkdown(visibleItem))) } },
                        enabled = visibleItem.isNotEmpty()
                    ) {
                        Text(stringResource(R.string.mem2_copy_markdown))
                    }
                }
            }

            if (selected.isNotEmpty()) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.page, vertical = 4.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = stringResource(R.string.mem2_selected_count, selected.size),
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { selected = visibleItem.map { it.id }.toSet() }) {
                                Text(stringResource(R.string.mem2_select_all))
                            }
                            TextButton(onClick = { selected = emptySet() }) {
                                Text(stringResource(R.string.mem2_cancel))
                            }
                        }
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            TextButton(onClick = {
                                val picked = visibleItem.filter { it.id in selected }
                                if (picked.isNotEmpty()) {
                                    runCatching { clipboard.setText(AnnotatedString(memoriesToMarkdown(picked))) }
                                }
                                selected = emptySet()
                            }) { Text(stringResource(R.string.mem2_copy_markdown)) }
                            TextButton(onClick = {
                                visibleItem.filter { it.id in selected }.forEach { onUpdate(it.copy(enabled = true)) }
                                selected = emptySet()
                            }) { Text(stringResource(R.string.mem2_enable)) }
                            TextButton(onClick = {
                                visibleItem.filter { it.id in selected }.forEach { onUpdate(it.copy(enabled = false)) }
                                selected = emptySet()
                            }) { Text(stringResource(R.string.mem2_disable)) }
                            TextButton(onClick = { batchCategory = true }) {
                                Text(stringResource(R.string.mem2_change_category))
                            }
                            TextButton(onClick = {
                                visibleItem.filter { it.id in selected }.forEach { onDelete(it.id) }
                                selected = emptySet()
                            }) {
                                Text(
                                    text = stringResource(R.string.mem2_delete),
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }

            if (visibleItem.isEmpty()) {
                item {
                    V2EmptyState(
                        icon = Icons.Default.Info,
                        message = stringResource(R.string.mem_empty)
                    )
                }
            } else {
                items(visibleItem, key = { it.id }) { memory ->
                    MemoryRow(
                        memory = memory,
                        personaNames = personaNames,
                        selected = memory.id in selected,
                        selectionMode = selected.isNotEmpty(),
                        copied = copiedId == memory.id,
                        onCopy = {
                            runCatching { clipboard.setText(AnnotatedString(memory.content)) }
                            copiedId = memory.id
                        },
                        onUpdate = onUpdate,
                        onDelete = onDelete,
                        onEdit = { editing = memory },
                        onToggleSelect = {
                            selected = if (memory.id in selected) {
                                selected - memory.id
                            } else {
                                selected + memory.id
                            }
                        }
                    )
                    HorizontalDivider()
                }
            }
        }
        }
    }

    if (showAdd) {
        MemoryEditDialog(
            title = stringResource(R.string.mem_add_title),
            initialContent = "",
            initialCategory = MEMORY_OTHER,
            onConfirm = { content, category ->
                onAdd(content, category)
                showAdd = false
            },
            onDelete = null,
            onDismiss = { showAdd = false }
        )
    }

    editing?.let { memory ->
        androidx.compose.runtime.key(memory.id) {
            MemoryEditDialog(
                title = stringResource(R.string.mem_edit_title),
                initialContent = memory.content,
                initialCategory = memory.category,
                onConfirm = { content, category ->
                    onUpdate(memory.copy(content = content, category = category))
                    editing = null
                },
                onDelete = {
                    onDelete(memory.id)
                    editing = null
                },
                onDismiss = { editing = null }
            )
        }
    }

    if (batchCategory) {
        AppAlertDialog(
            onDismissRequest = { batchCategory = false },
            title = { Text(stringResource(R.string.mem2_category_title)) },
            text = {
                Column {
                    listOf(MEMORY_FACT, MEMORY_PREF, MEMORY_PROJECT, MEMORY_OTHER).forEach { cat ->
                        TextButton(onClick = {
                            memories.filter { it.id in selected }
                                .forEach { onUpdate(it.copy(category = cat)) }
                            selected = emptySet()
                            batchCategory = false
                        }) {
                            Text(categoryLabel(cat))
                        }
                    }
                }
            },
            confirmButton = {
                AppDialogConfirmButton(onClick = { batchCategory = false }) {
                    Text(stringResource(R.string.mem2_cancel))
                }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MemoryRow(
    memory: MemoryEntity,
    personaNames: Map<Long, String>,
    selected: Boolean,
    selectionMode: Boolean,
    copied: Boolean,
    onCopy: () -> Unit,
    onUpdate: (MemoryEntity) -> Unit,
    onDelete: (Long) -> Unit,
    onEdit: () -> Unit,
    onToggleSelect: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = { if (selectionMode) onToggleSelect() else onEdit() },
                onLongClick = onToggleSelect
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (selectionMode) {
            Checkbox(checked = selected, onCheckedChange = { onToggleSelect() })
        } else {
            IconButton(onClick = { onUpdate(memory.copy(pinned = !memory.pinned)) }) {
                Icon(
                    imageVector = if (memory.pinned) Icons.Default.Star else Icons.Outlined.Star,
                    contentDescription = stringResource(R.string.mem_pin),
                    tint = if (memory.pinned) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(memory.content, style = MaterialTheme.typography.bodyMedium)
            val (catBg, catFg) = when (memory.category) {
                MEMORY_PREF -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
                MEMORY_FACT -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
                MEMORY_PROJECT -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
                else -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
            }
            val scopeMeta = buildString {
                append(
                    memory.personaId?.let { personaNames[it] ?: stringResource(R.string.mem_assistant) }
                        ?: stringResource(R.string.mem_global)
                )
                if (!memory.enabled) {
                    append(" · ")
                    append(stringResource(R.string.mem2_badge_disabled))
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(Radius.sm),
                    color = catBg
                ) {
                    Text(
                        text = categoryLabel(memory.category),
                        style = MaterialTheme.typography.labelSmall,
                        color = catFg,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                    )
                }
                Text(
                    text = scopeMeta,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            // 使用情况（1.23.104）：`useCount` 是召回侧 bumpUsage 累加的真实命中次数，
            // 「从未使用」是判断一条记忆该不该留的最直接证据，必须露到界面上，
            // 否则「待清理」页签筛出来了用户也看不出凭什么。
            Text(
                text = if (memory.useCount <= 0) {
                    stringResource(R.string.mem2_badge_never_used)
                } else {
                    stringResource(R.string.mem2_used_times, memory.useCount)
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (memory.useCount <= 0) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            // 版本更替链：旧条目保留可追溯，标一句「已被新版本取代」，检索侧不再注入。
            if (memory.supersededBy != null) {
                Text(
                    text = stringResource(R.string.mem_superseded),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
        if (!selectionMode) {
            IconButton(onClick = onCopy) {
                Icon(
                    imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                    contentDescription = stringResource(
                        if (copied) R.string.mem_copied_badge else R.string.mem_copy_content
                    ),
                    tint = if (copied) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(18.dp)
                )
            }
            Switch(
                checked = memory.enabled,
                onCheckedChange = { onUpdate(memory.copy(enabled = it)) }
            )
            IconButton(onClick = { onDelete(memory.id) }) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = stringResource(R.string.common_delete),
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun MemoryEditDialog(
    title: String,
    initialContent: String,
    initialCategory: String,
    onConfirm: (String, String) -> Unit,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit
) {
    var content by rememberSaveable(initialContent) { mutableStateOf(initialContent) }
    var category by rememberSaveable(initialCategory) { mutableStateOf(initialCategory) }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text(stringResource(R.string.mem_label_content)) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp),
                    minLines = 2,
                    maxLines = 6
                )
                Text(stringResource(R.string.mem_category), style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CATEGORY_KEYS.forEach { key ->
                        val selected = key == category
                        Surface(
                            shape = RoundedCornerShape(Radius.lg),
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.clickable { category = key }
                        ) {
                            Text(
                                text = categoryLabel(key),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            AppDialogConfirmButton(
                onClick = { onConfirm(content.trim(), category) },
                enabled = content.isNotBlank()
            ) { Text(stringResource(R.string.provider_save)) }
        },
        dismissButton = {
            Row {
                if (onDelete != null) {
                    AppDialogDismissButton(onClick = onDelete) {
                        Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                        Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 4.dp))
                    }
                }
                AppDialogDismissButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
            }
        }
    )
}

/** 记忆列表的三种视图：全部 / 仅全局 / 仅当前助手（1.21.20 M4）。 */
private enum class MemoryFilter {
    ALL, GLOBAL, MINE;

    fun matches(memory: MemoryEntity, activePersonaId: Long?): Boolean = when (this) {
        ALL -> true
        GLOBAL -> memory.personaId == null
        MINE -> activePersonaId != null && memory.personaId == activePersonaId
    }
}
