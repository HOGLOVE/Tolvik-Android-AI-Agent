package com.mobileagent.ui.panels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.res.stringResource
import com.mobileagent.R
import com.mobileagent.model.QuickPrompt
import com.mobileagent.ui.settings.screens.QuickPromptListSaver
import com.mobileagent.ui.theme.Spacing
import androidx.compose.runtime.remember

/**
 * 快捷提示词管理面板（UX Batch 2.3）。
 *
 * 与 [PromptPickerSheet] 分开：那边只做「选一条插入」，这边做增删。
 * 编辑态用本地草稿，只有点「保存」才回调 [onSave] 整份列表，
 * 避免每敲一个字就写一次 DataStore。
 *
 * 布局约束（修「提示词一多就没法保存」）：
 * - 外层必须传 [AppBottomSheet.maxHeightFraction]，否则超屏内容被裁剪而非滚动；
 * - 可编辑区（列表 + 两个输入框）整体 `weight(1f)` + `verticalScroll`，列表用
 *   [LazyColumn] 但**不再固定 280dp**，避免「列表占满 + 输入框把底栏顶出屏幕」；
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
    var titleInput by rememberSaveable { mutableStateOf("") }
    var bodyInput by rememberSaveable { mutableStateOf("") }
    val scrollState = rememberScrollState()

    LaunchedEffect(prompts) {
        if (!dirty) draft = prompts
    }

    AppBottomSheet(onDismiss = onDismiss, maxHeightFraction = 0.92f) {
        SheetTitle(stringResource(R.string.quick_prompt_manage))

        // 可编辑区：占满剩余高度并整体滚动（含列表、编辑器、新增按钮）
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = prompt.title.ifBlank { prompt.body.take(20) },
                                style = MaterialTheme.typography.bodyLarge
                            )
                            Text(
                                text = prompt.body,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = { dirty = true; draft = draft.filterIndexed { i, _ -> i != idx } }) {
                            Icon(
                                imageVector = Icons.Default.DeleteOutline,
                                contentDescription = stringResource(R.string.common_delete),
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }

            Text(
                text = stringResource(R.string.quick_prompt_editor_title),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(top = Spacing.md, bottom = Spacing.xs)
            )
            OutlinedTextField(
                value = titleInput,
                onValueChange = { titleInput = it },
                label = { Text(stringResource(R.string.quick_prompt_field_title)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = bodyInput,
                onValueChange = { bodyInput = it },
                label = { Text(stringResource(R.string.quick_prompt_field_body)) },
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = Spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    enabled = bodyInput.isNotBlank(),
                    onClick = {
                        dirty = true
                        draft = draft + QuickPrompt(title = titleInput.trim(), body = bodyInput.trim())
                        titleInput = ""
                        bodyInput = ""
                    }
                ) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Text(text = stringResource(R.string.quick_prompt_add))
                }
            }
        }

        // 固定底栏：不参与滚动，任何情况下都能点到
        HorizontalDivider(modifier = Modifier.padding(top = Spacing.sm))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = Spacing.xs),
            horizontalArrangement = Arrangement.End
        ) {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
            TextButton(onClick = { onSave(draft); onDismiss() }) {
                Text(stringResource(R.string.task_save))
            }
        }
    }
}
