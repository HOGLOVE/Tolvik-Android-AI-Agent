package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.data.repo.MemoryInjection
import com.mobileagent.data.repo.MemoryRecallConfig
import com.mobileagent.data.repo.MemorySelector
import com.mobileagent.data.repo.RecallSettings
import com.mobileagent.data.repo.TriggerErrorKind
import com.mobileagent.data.repo.TriggerParseError
import com.mobileagent.model.MemoryEntity
import com.mobileagent.model.RecallPreset
import com.mobileagent.ui.settings.EmbeddingProbeState
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

/**
 * 记忆检索设置区块（1.19.3）。
 *
 * 只负责「把纯函数算出来的值画出来 + 把用户动作回调出去」，解析/排序都在
 * [RecallSettings] 里（已单测）。放在记忆页顶部而不是单独一屏：这些参数
 * 只有配合下面的记忆列表才有意义。
 */
@Composable
internal fun RecallSettingsSection(
    config: MemoryRecallConfig,
    memories: List<MemoryEntity>,
    onSetTopK: (Int) -> Unit,
    onSetQuota: (Int) -> Unit,
    onSetBudget: (Int) -> Unit = {},
    onSetOrder: (List<String>) -> Unit,
    onSetTriggers: (Map<String, List<String>>) -> Unit,
    /** 检索模板（1.19.3）：保存当前配置 / 切换 / 删除。 */
    presets: List<RecallPreset> = emptyList(),
    activePresetId: String = "",
    onSavePreset: (String) -> Unit = {},
    onActivatePreset: (RecallPreset) -> Unit = {},
    onDeletePreset: (RecallPreset) -> Unit = {},
    embeddingModel: String = "",
    onSetEmbeddingModel: (String) -> Unit = {},
    /** Embedding 自动探测状态（1.23.108）：空 = 还没探测过。 */
    embeddingProbe: EmbeddingProbeState = EmbeddingProbeState(),
    onProbeEmbeddingModel: () -> Unit = {},
    onApplyProbedEmbeddingModel: () -> Unit = {}
) {
    val order = remember(config.categoryOrder) { RecallSettings.normalizeOrder(config.categoryOrder) }
    var triggersText by remember {
        mutableStateOf(RecallSettings.formatTriggers(config.triggers))
    }
    androidx.compose.runtime.LaunchedEffect(config.triggers) {
        // 仅当外部（如切换预设/重置）改变了 config.triggers 且与当前输入解析结果不一致时才同步，
        // 避免边打字边格式化吞掉末尾空格/换行或导致光标跳动。
        val currentParsed = RecallSettings.parseTriggers(triggersText).getOrNull()
        if (currentParsed != config.triggers) {
            triggersText = RecallSettings.formatTriggers(config.triggers)
        }
    }
    var error by remember { mutableStateOf<TriggerParseError?>(null) }
    var previewQuery by remember { mutableStateOf("") }
    var embeddingDraft by remember(embeddingModel) { mutableStateOf(embeddingModel) }

    V2Group(title = stringResource(R.string.recall_group_title)) {
        Text(
            text = stringResource(R.string.recall_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 2.dp)
        )

        HorizontalDivider()
        Text(
            text = stringResource(R.string.recall_embedding_title),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(start = Spacing.page, end = Spacing.page, top = Spacing.md, bottom = 2.dp)
        )
        Text(
            text = stringResource(R.string.recall_embedding_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 2.dp)
        )
        OutlinedTextField(
            value = embeddingDraft,
            onValueChange = { embeddingDraft = it },
            label = { Text(stringResource(R.string.recall_embedding_model_label)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = Spacing.xs)
        )
        TextButton(
            onClick = { onSetEmbeddingModel(embeddingDraft.trim()) },
            enabled = embeddingDraft.trim() != embeddingModel.trim(),
            modifier = Modifier.padding(start = Spacing.md)
        ) { Text(stringResource(R.string.recall_embedding_save)) }
        // 自动探测（1.23.108）：手填模型名容易拼错，而填错的后果是「界面说已开启、
        // 实际静默退回词面检索」。这里先按词族挑候选，再用一次真实 /embeddings 定案。
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = Spacing.md)
        ) {
            TextButton(
                onClick = onProbeEmbeddingModel,
                enabled = !embeddingProbe.probing
            ) { Text(stringResource(R.string.recall_embedding_autodetect)) }
            if (embeddingProbe.hasVerified) {
                TextButton(onClick = onApplyProbedEmbeddingModel) {
                    Text(stringResource(R.string.recall_embedding_probe_use))
                }
            }
        }
        if (embeddingProbe.probing) {
            Text(
                text = stringResource(R.string.recall_embedding_probing),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.page, vertical = 2.dp)
            )
        }
        embeddingProbe.verifiedModel?.takeIf { it.isNotBlank() }?.let { verified ->
            Text(
                text = stringResource(
                    R.string.recall_embedding_probe_verified,
                    verified,
                    embeddingProbe.verifiedDim ?: 0
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = Spacing.page, vertical = 2.dp)
            )
        }
        embeddingProbe.message?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = Spacing.page, vertical = 2.dp)
            )
        }
        Text(
            text = stringResource(
                if (embeddingModel.isBlank()) R.string.recall_embedding_disabled
                else R.string.recall_embedding_enabled
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 2.dp)
        )

        StepperRow(
            label = stringResource(R.string.recall_topk),
            valueText = stringResource(R.string.recall_topk_value, config.topK),
            value = config.topK,
            // 值域与 setMemoryTopK 同源（MemoryRecallConfig.TOP_K_RANGE）：
            // 界面限得比存储窄，一旦从别的通道写进更大的值，加号就会永久变灰。
            range = MemoryRecallConfig.TOP_K_RANGE,
            onChange = onSetTopK
        )
        StepperRow(
            label = stringResource(R.string.recall_quota),
            valueText = stringResource(R.string.recall_quota_value, config.perCategoryQuota),
            value = config.perCategoryQuota,
            range = MemoryRecallConfig.PER_CATEGORY_QUOTA_RANGE,
            onChange = onSetQuota
        )
        // 注入字符预算（1.23.99）：条数与每类配额只管「几条」，管不住「多长」——
        // 一条几千字的记忆就能吃光整个上下文。步长按 200 字符算。
        StepperRow(
            label = stringResource(R.string.recall_budget),
            valueText = stringResource(R.string.recall_budget_value, config.budgetChars),
            value = config.budgetChars,
            range = MemoryRecallConfig.BUDGET_RANGE,
            step = BUDGET_STEP,
            onChange = onSetBudget
        )
        Text(
            text = stringResource(R.string.recall_budget_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = Spacing.page, end = Spacing.page, bottom = Spacing.sm)
        )
        Text(
            text = stringResource(R.string.recall_quota_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = Spacing.page, end = Spacing.page, bottom = Spacing.sm)
        )

        HorizontalDivider()
        Text(
            text = stringResource(R.string.recall_order_title),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(start = Spacing.page, end = Spacing.page, top = Spacing.md, bottom = 2.dp)
        )
        Text(
            text = stringResource(R.string.recall_order_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 2.dp)
        )
        order.forEachIndexed { index, category ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(categoryLabel(category), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                IconButton(
                    enabled = index > 0,
                    onClick = { onSetOrder(RecallSettings.move(order, category, -1)) }
                ) {
                    Icon(
                        Icons.Default.KeyboardArrowUp,
                        contentDescription = stringResource(R.string.recall_order_up),
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(
                    enabled = index < order.lastIndex,
                    onClick = { onSetOrder(RecallSettings.move(order, category, 1)) }
                ) {
                    Icon(
                        Icons.Default.KeyboardArrowDown,
                        contentDescription = stringResource(R.string.recall_order_down),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
        TextButton(
            onClick = { onSetOrder(RecallSettings.DEFAULT_ORDER) },
            modifier = Modifier.padding(start = Spacing.md)
        ) { Text(stringResource(R.string.recall_order_reset)) }

        HorizontalDivider()
        Column(modifier = Modifier.fillMaxWidth()) {
            RecallPresetGroup(
                presets = presets,
                activePresetId = activePresetId,
                onSavePreset = onSavePreset,
                onActivatePreset = onActivatePreset,
                onDeletePreset = onDeletePreset
            )
        }
        HorizontalDivider()
        Text(
            text = stringResource(R.string.recall_triggers_title),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(start = Spacing.page, end = Spacing.page, top = Spacing.md, bottom = 2.dp)
        )
        Text(
            text = stringResource(R.string.recall_triggers_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.page, vertical = 2.dp)
        )
        OutlinedTextField(
            value = triggersText,
            onValueChange = { text ->
                triggersText = text
                // 边输边解析：合法即刻落 prefs，非法保留上一次的有效值并只提示错误行。
                // 不在这里拦输入，否则用户删到一半的行会被反复弹回。
                RecallSettings.parseTriggers(text).fold(
                    onSuccess = { error = null; onSetTriggers(it) },
                    onFailure = { error = it as? TriggerParseError }
                )
            },
            minLines = 3,
            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = Spacing.xs)
        )
        error?.let { err ->
            Text(
                text = when (err.kind) {
                    TriggerErrorKind.UNKNOWN_CATEGORY -> stringResource(
                        R.string.recall_triggers_cat_unknown,
                        err.category,
                        RecallSettings.DEFAULT_ORDER.joinToString("、")
                    )
                    TriggerErrorKind.FORMAT -> stringResource(R.string.recall_triggers_invalid, err.lineNo)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = Spacing.page, vertical = 2.dp)
            )
        }

        // 预览：把当前输入按真实检索逻辑跑一遍，用户能立刻看出改得对不对。
        // 这是这几个参数唯一的「可验证」出口，否则只能靠真机跑一轮对话去猜。
        OutlinedTextField(
            value = previewQuery,
            onValueChange = { previewQuery = it },
            label = { Text(stringResource(R.string.recall_preview_title)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = Spacing.xs)
        )
        // lint 误报：value 已在 producer lambda 内赋值（被 withContext/if-else 包裹时检测器漏判）。
        @Suppress("ProduceStateDoesNotAssignValue")
        val previewed by androidx.compose.runtime.produceState(
            initialValue = emptyList(),
            key1 = previewQuery,
            key2 = memories,
            key3 = config
        ) {
            // 直接复用真实检索逻辑（selectDetailed 多给分数与命中原因）：放到 Default 线程防大记忆库输入卡顿。
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                MemorySelector.selectDetailed(memories, previewQuery, config)
            }
        }
        // 折叠状态必须与 if/else 同层：放在分支内会随 previewed 空/非空切换而丢 slot
        var showInjected by remember(previewQuery) { mutableStateOf(false) }
        if (previewed.isEmpty()) {
            Text(
                text = stringResource(R.string.recall_preview_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.page, vertical = 2.dp)
            )
        } else {
            // 行首编号与注入文本里的编号同源（都是 index+1）：用户在预览里数第 3 条，
            // 模型回答里写 [3]，指的必须是同一条记忆。
            previewed.forEachIndexed { index, item ->
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = 3.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "${index + 1}.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = categoryLabel(item.memory.category),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 6.dp)
                        )
                        Text(
                            text = item.memory.content,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            modifier = Modifier.padding(start = Spacing.sm).weight(1f)
                        )
                        Text(
                            text = stringResource(R.string.recall_preview_score, item.score),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (item.reasons.isNotEmpty()) {
                        // 命中原因直接给内部标签（term:xxx / trigger / pinned），比翻译成
                        // 中文更难撒谎——用户要查的就是「凭什么选它」。
                        Text(
                            text = item.reasons.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            modifier = Modifier.padding(start = 18.dp)
                        )
                    }
                }
            }
            TextButton(onClick = { showInjected = !showInjected }) {
                Text(stringResource(R.string.recall_preview_inject_toggle))
            }
            if (showInjected) {
                Text(
                    text = stringResource(R.string.recall_preview_inject_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.page, vertical = 2.dp)
                )
                Text(
                    // 片段格式与 ChatViewModel → AgentRunner 一致：只取 content、不带类别前缀，
                    // 否则「原文预览」和真实请求对不上。
                    text = MemoryInjection.render(previewed.map { it.memory.content }),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.page, vertical = Spacing.xs)
                        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(Radius.sm))
                        .padding(10.dp)
                )
            }
        }
        HorizontalDivider(modifier = Modifier.padding(top = Spacing.sm))
    }
}

/** 数值步进行：一个标签 + 当前值 + 减/加。范围外自动置灰，不用额外校验。 */
@Composable
private fun StepperRow(
    label: String,
    valueText: String,
    value: Int,
    range: IntRange,
    step: Int = 1,
    onChange: (Int) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        IconButton(
            enabled = value > range.first,
            onClick = { onChange((value - step).coerceIn(range)) }
        ) {
            Icon(
                Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
        }
        Text(valueText, style = MaterialTheme.typography.bodyMedium)
        IconButton(
            enabled = value < range.last,
            onClick = { onChange((value + step).coerceIn(range)) }
        ) {
            Icon(
                Icons.Default.KeyboardArrowUp,
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

/** 注入字符预算的步长（1.23.99）：值域已收敛到 MemoryRecallConfig.BUDGET_RANGE。 */
private const val BUDGET_STEP = 200

/**
 * 检索模板条（1.19.3）。
 *
 * 「保存为模板」把当前四项配置整份存下；点某个模板即整体覆盖当前配置。
 * 不提供「只改模板不生效」这类半吊子操作——面板上的值永远是当前真实生效的值，
 * 否则用户改完不知道自己在看模板还是实际配置。
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun RecallPresetGroup(
    presets: List<RecallPreset>,
    activePresetId: String,
    onSavePreset: (String) -> Unit,
    onActivatePreset: (RecallPreset) -> Unit,
    onDeletePreset: (RecallPreset) -> Unit
) {
    var naming by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    // 删除是破坏性动作，而「×」与胶囊本体同处一个点击区（14dp 图标），
    // 想套用模板却点到「×」会直接删掉它。加一道确认拦掉误触。
    var pendingDelete by remember { mutableStateOf<RecallPreset?>(null) }

    Text(
        text = stringResource(R.string.recall_presets_title),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(start = Spacing.page, end = Spacing.page, top = Spacing.md, bottom = 2.dp)
    )
    Text(
        text = stringResource(R.string.recall_presets_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = Spacing.page, vertical = 2.dp)
    )

    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = Spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        presets.forEach { preset ->
            val active = preset.id == activePresetId
            Surface(
                shape = RoundedCornerShape(Radius.lg),
                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.clickable { onActivatePreset(preset) }
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = preset.name,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = Spacing.md, end = Spacing.xs, top = 6.dp, bottom = 6.dp)
                    )
                    IconButton(onClick = { pendingDelete = preset }, modifier = Modifier.size(24.dp)) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = stringResource(R.string.common_delete),
                            modifier = Modifier.size(14.dp),
                            tint = if (active) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }
            }
        }
        Surface(
            shape = RoundedCornerShape(Radius.lg),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.clickable { naming = true }
        ) {
            Text(
                text = stringResource(R.string.recall_presets_save),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(horizontal = Spacing.md, vertical = 6.dp)
            )
        }
    }

    if (naming) {
        AppAlertDialog(
            onDismissRequest = { naming = false },
            title = { Text(stringResource(R.string.recall_presets_save)) },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text(stringResource(R.string.recall_presets_name)) },
                    singleLine = true
                )
            },
            confirmButton = {
                AppDialogConfirmButton(
                    enabled = newName.isNotBlank(),
                    onClick = {
                        onSavePreset(newName.trim())
                        newName = ""
                        naming = false
                    }
                ) { Text(stringResource(R.string.provider_save)) }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { naming = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    pendingDelete?.let { target ->
        AppAlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.recall_presets_delete_title)) },
            text = { Text(stringResource(R.string.recall_presets_delete_msg, target.name)) },
            confirmButton = {
                AppDialogConfirmButton(
                    onClick = {
                        onDeletePreset(target)
                        pendingDelete = null
                    }, danger = true) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                AppDialogDismissButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}
