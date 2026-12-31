package com.mobileagent.ui.settings.screens
import androidx.compose.ui.unit.dp

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.mobileagent.R
import com.mobileagent.model.QuickPrompt
import com.mobileagent.model.decodeQuickPrompts
import com.mobileagent.model.encodeQuickPrompts
import com.mobileagent.ui.common.ResponsiveContentFrame
import com.mobileagent.ui.common.ResponsiveLayout
import com.mobileagent.ui.settings.V2EmptyState
import com.mobileagent.ui.settings.V2Group
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import androidx.compose.runtime.remember

/**
 * 快捷提示词管理页（v2：由 QuickPromptManageSheet 底部弹层平移为独立页）。
 *
 * 数据读写完全不变：编辑态用本地草稿，点「保存」才回调 [onSave] 整份列表，
 * 由 ViewModel.setQuickPrompts → SettingsStore 持久化。聊天侧插入面板不受影响。
 */
/**
 * 快捷提示词列表的自定义 Saver：避免 [QuickPrompt] 未实现 Parcelable 在切后台/旋屏时触发
 * rememberSaveable 崩溃。
 */
internal const val MAX_SAVEABLE_QUICK_PROMPTS_CHARS = 256 * 1024

internal val QuickPromptListSaver: Saver<List<QuickPrompt>, String> = Saver(
    save = { list ->
        val encoded = encodeQuickPrompts(list)
        if (encoded.length <= MAX_SAVEABLE_QUICK_PROMPTS_CHARS) encoded else null
    },
    restore = { decodeQuickPrompts(it) }
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickPromptsScreen(
    prompts: List<QuickPrompt>,
    onSave: (List<QuickPrompt>) -> Unit,
    onBack: () -> Unit
) {
    var dirty by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable(stateSaver = QuickPromptListSaver) { mutableStateOf(prompts) }
    var editingIndex by rememberSaveable { mutableStateOf<Int?>(null) }
    var titleInput by rememberSaveable { mutableStateOf("") }
    var bodyInput by rememberSaveable { mutableStateOf("") }

    // SettingsViewModel 首帧初始值为空列表、DataStore 异步回填：
    // 用户尚未开始编辑前必须同步最新 prompts，避免管理页永久锁死在空态。
    LaunchedEffect(prompts) {
        if (!dirty) draft = prompts
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        Text(stringResource(R.string.quick_prompt_manage))
                        if (dirty) {
                            Surface(
                                shape = RoundedCornerShape(Radius.lg),
                                color = MaterialTheme.colorScheme.tertiaryContainer
                            ) {
                                Text(
                                    text = stringResource(R.string.quick_prompt_unsaved_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    if (dirty) {
                        FilledTonalButton(
                            onClick = { onSave(draft); onBack() },
                            modifier = Modifier.padding(end = Spacing.sm)
                        ) {
                            Text(stringResource(R.string.task_save))
                        }
                    } else {
                        TextButton(onClick = { onSave(draft); onBack() }) {
                            Text(stringResource(R.string.task_save))
                        }
                    }
                }
            )
        }
    ) { padding ->
        ResponsiveContentFrame(
            modifier = Modifier.fillMaxSize().padding(padding),
            maxWidth = ResponsiveLayout.SETTINGS_CONTENT_MAX_WIDTH_DP.dp
        ) {
            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                val listGroupTitle = if (draft.isNotEmpty()) {
                    "${stringResource(R.string.quick_prompt_manage)} · ${draft.size}"
                } else {
                    stringResource(R.string.quick_prompt_manage)
                }
                V2Group(title = listGroupTitle) {
                    Text(
                        text = stringResource(R.string.quick_prompt_manage_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md)
                    )
                    if (draft.isEmpty()) {
                        V2EmptyState(
                            icon = Icons.Default.Info,
                            message = stringResource(R.string.quick_prompt_manage_empty)
                        )
                    }
                    draft.forEachIndexed { idx, prompt ->
                        val isEditing = editingIndex == idx
                        val startEdit = {
                            editingIndex = idx
                            titleInput = prompt.title
                            bodyInput = prompt.body
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .let { m ->
                                    if (isEditing) m.background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)) else m
                                }
                                .clickable(onClick = startEdit)
                                .padding(start = Spacing.lg, end = Spacing.xs, top = Spacing.sm, bottom = Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        prompt.title.ifBlank { prompt.body.take(20) },
                                        style = MaterialTheme.typography.bodyLarge,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    if (isEditing) {
                                        Surface(
                                            shape = RoundedCornerShape(Radius.sm),
                                            color = MaterialTheme.colorScheme.primaryContainer
                                        ) {
                                            Text(
                                                text = stringResource(R.string.quick_prompt_editing_badge),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                            )
                                        }
                                    }
                                }
                                Text(
                                    prompt.body,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 3
                                )
                            }
                            IconButton(
                                enabled = idx > 0,
                                onClick = {
                                    if (idx > 0) {
                                        val mutable = draft.toMutableList()
                                        val item = mutable.removeAt(idx)
                                        mutable.add(idx - 1, item)
                                        draft = mutable
                                        editingIndex = when (editingIndex) {
                                            idx -> idx - 1
                                            idx - 1 -> idx
                                            else -> editingIndex
                                        }
                                        dirty = true
                                    }
                                },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    Icons.Default.ArrowUpward,
                                    contentDescription = stringResource(R.string.quick_prompt_move_up),
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            IconButton(
                                enabled = idx < draft.lastIndex,
                                onClick = {
                                    if (idx < draft.lastIndex) {
                                        val mutable = draft.toMutableList()
                                        val item = mutable.removeAt(idx)
                                        mutable.add(idx + 1, item)
                                        draft = mutable
                                        editingIndex = when (editingIndex) {
                                            idx -> idx + 1
                                            idx + 1 -> idx
                                            else -> editingIndex
                                        }
                                        dirty = true
                                    }
                                },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    Icons.Default.ArrowDownward,
                                    contentDescription = stringResource(R.string.quick_prompt_move_down),
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            IconButton(
                                onClick = startEdit,
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    Icons.Default.Edit,
                                    contentDescription = stringResource(R.string.quick_prompt_edit_action),
                                    tint = if (isEditing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            IconButton(
                                onClick = {
                                    dirty = true
                                    draft = draft.filterIndexed { i, _ -> i != idx }
                                    when {
                                        editingIndex == idx -> {
                                            editingIndex = null
                                            titleInput = ""
                                            bodyInput = ""
                                        }
                                        editingIndex != null && editingIndex!! > idx -> {
                                            editingIndex = editingIndex!! - 1
                                        }
                                    }
                                },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    Icons.Default.DeleteOutline,
                                    contentDescription = stringResource(R.string.common_delete),
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        HorizontalDivider(modifier = Modifier.padding(horizontal = Spacing.lg))
                    }
                }

                val editorGroupTitle = editingIndex?.let { idx ->
                    stringResource(R.string.quick_prompt_editing_title, idx + 1)
                } ?: stringResource(R.string.quick_prompt_editor_title)
                V2Group(title = editorGroupTitle) {
                    Column(modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md)) {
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
                            minLines = 2,
                            modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm)
                        )
                        Row(
                            modifier = Modifier.padding(top = Spacing.sm),
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val currentIdx = editingIndex
                            FilledTonalButton(
                                enabled = bodyInput.isNotBlank(),
                                onClick = {
                                    dirty = true
                                    val updated = QuickPrompt(title = titleInput.trim(), body = bodyInput.trim())
                                    if (currentIdx != null && currentIdx in draft.indices) {
                                        val mutable = draft.toMutableList()
                                        mutable[currentIdx] = updated
                                        draft = mutable
                                        editingIndex = null
                                    } else {
                                        draft = draft + updated
                                    }
                                    titleInput = ""
                                    bodyInput = ""
                                }
                            ) {
                                Icon(
                                    imageVector = if (currentIdx != null) Icons.Default.Check else Icons.Default.Add,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = stringResource(
                                        if (currentIdx != null) R.string.quick_prompt_update else R.string.quick_prompt_add
                                    ),
                                    modifier = Modifier.padding(start = Spacing.xs)
                                )
                            }
                            if (currentIdx != null) {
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
        }
    }
}
