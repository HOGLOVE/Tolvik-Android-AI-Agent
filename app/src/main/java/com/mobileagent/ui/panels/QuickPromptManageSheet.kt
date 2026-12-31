package com.mobileagent.ui.panels

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.QuickPrompt
import com.mobileagent.ui.settings.StatusBadge
import com.mobileagent.ui.settings.screens.QuickPromptListSaver
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

/**
 * 快捷提示词管理面板（UX Batch 2.3）。
 *
 * 与 [PromptPickerSheet] 分开：那边只做「选一条插入」，这边做增删改。
 * 编辑态用本地草稿，只有点「保存」才回调 [onSave] 整份列表，
 * 避免每敲一个字就写一次 DataStore。
 *
 * 布局约束（修「提示词一多就没法保存」）：
 * - 外层必须传 [AppBottomSheet.maxHeightFraction]，否则超屏内容被裁剪而非滚动；
 * - 可编辑区（列表 + 两个输入框）整体 `weight(1f)` + `verticalScroll`；
 * - 底部「取消 / 保存」行用 [HorizontalDivider] 与滚动区分隔并固定在最底部，
 *   任何条数、任何字号下都可见。
 */
@Composable
fun QuickPromptManageSheet(
    prompts: List<QuickPrompt>,
    onDismiss: () -> Unit,
    onSave: (List<QuickPrompt>) -> Unit
) {
    // 草稿：本地可变副本，保存时整体交回调用方；未编辑前随异步加载同步最新 prompts
    var dirty by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable(stateSaver = QuickPromptListSaver) { mutableStateOf(prompts) }
    var editingIndex by rememberSaveable { mutableStateOf<Int?>(null) }
    var titleInput by rememberSaveable { mutableStateOf("") }
    var bodyInput by rememberSaveable { mutableStateOf("") }
    val scrollState = rememberScrollState()

    LaunchedEffect(prompts) {
        if (!dirty) draft = prompts
    }

    AppBottomSheet(onDismiss = onDismiss, maxHeightFraction = 0.92f) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            val headerTitle = if (draft.isNotEmpty()) {
                "${stringResource(R.string.quick_prompt_manage)} (${draft.size})"
            } else {
                stringResource(R.string.quick_prompt_manage)
            }
            Text(
                text = headerTitle,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f)
            )
            if (dirty) {
                StatusBadge(
                    text = stringResource(R.string.quick_prompt_unsaved_badge),
                    accent = true
                )
            }
        }

        // 可编辑区：占满剩余高度并整体滚动（含列表、编辑器、新增/更新按钮）
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(scrollState)
        ) {
            Text(
                text = stringResource(R.string.quick_prompt_manage_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = Spacing.sm)
            )

            // 用 Column 而非可滚动的 LazyColumn：铺在纵向滚动容器里的 LazyColumn 会
            // 拿不到有界高度约束（抛 infinite constraints），提示词数量本就不大。
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                draft.forEachIndexed { idx, prompt ->
                    val isEditing = editingIndex == idx
                    Surface(
                        shape = RoundedCornerShape(Radius.md),
                        color = if (isEditing) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        },
                        border = BorderStroke(
                            1.dp,
                            if (isEditing) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                            } else {
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Radius.md))
                            .clickable {
                                editingIndex = idx
                                titleInput = prompt.title
                                bodyInput = prompt.body
                            }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = Spacing.md, end = Spacing.xs, top = Spacing.sm, bottom = Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                                ) {
                                    Text(
                                        text = prompt.title.ifBlank { prompt.body.take(20) },
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    if (isEditing) {
                                        StatusBadge(
                                            text = stringResource(R.string.quick_prompt_editing_badge),
                                            accent = true
                                        )
                                    }
                                }
                                Text(
                                    text = prompt.body,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 2.dp)
                                )
                            }
                            IconButton(
                                onClick = {
                                    editingIndex = idx
                                    titleInput = prompt.title
                                    bodyInput = prompt.body
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Edit,
                                    contentDescription = stringResource(R.string.quick_prompt_edit_action),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            IconButton(
                                onClick = {
                                    dirty = true
                                    draft = draft.filterIndexed { i, _ -> i != idx }
                                    val cur = editingIndex
                                    if (cur == idx) {
                                        editingIndex = null
                                        titleInput = ""
                                        bodyInput = ""
                                    } else if (cur != null && cur > idx) {
                                        editingIndex = cur - 1
                                    }
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DeleteOutline,
                                    contentDescription = stringResource(R.string.common_delete),
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            Surface(
                shape = RoundedCornerShape(Radius.md),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = Spacing.md)
            ) {
                Column(
                    modifier = Modifier.padding(Spacing.md),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    val curEdit = editingIndex
                    Text(
                        text = if (curEdit != null) {
                            stringResource(R.string.quick_prompt_editing_title, curEdit + 1)
                        } else {
                            stringResource(R.string.quick_prompt_editor_title)
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = if (curEdit != null) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                    )
                    OutlinedTextField(
                        value = titleInput,
                        onValueChange = { titleInput = it },
                        label = { Text(stringResource(R.string.quick_prompt_field_title)) },
                        singleLine = true,
                        shape = RoundedCornerShape(Radius.md),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = bodyInput,
                        onValueChange = { bodyInput = it },
                        label = { Text(stringResource(R.string.quick_prompt_field_body)) },
                        minLines = 2,
                        maxLines = 4,
                        shape = RoundedCornerShape(Radius.md),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilledTonalButton(
                            enabled = bodyInput.isNotBlank(),
                            onClick = {
                                val nextItem = QuickPrompt(title = titleInput.trim(), body = bodyInput.trim())
                                val target = editingIndex
                                dirty = true
                                draft = if (target != null && target in draft.indices) {
                                    draft.mapIndexed { i, item -> if (i == target) nextItem else item }
                                } else {
                                    draft + nextItem
                                }
                                editingIndex = null
                                titleInput = ""
                                bodyInput = ""
                            }
                        ) {
                            Icon(
                                imageVector = if (curEdit != null) Icons.Default.Check else Icons.Default.Add,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(
                                    if (curEdit != null) R.string.quick_prompt_update else R.string.quick_prompt_add
                                )
                            )
                        }
                        if (curEdit != null) {
                            TextButton(
                                onClick = {
                                    editingIndex = null
                                    titleInput = ""
                                    bodyInput = ""
                                }
                            ) {
                                Text(stringResource(R.string.quick_prompt_cancel_edit))
                            }
                        }
                    }
                }
            }
        }

        // 固定底栏：不参与滚动，任何情况下都能点到
        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            modifier = Modifier.padding(top = Spacing.sm)
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = Spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.End),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
            FilledTonalButton(onClick = { onSave(draft); onDismiss() }) {
                Text(stringResource(R.string.task_save))
            }
        }
    }
}
