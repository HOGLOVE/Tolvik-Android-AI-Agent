package com.mobileagent.ui.settings.screens
import androidx.compose.ui.unit.dp

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
                title = { Text(stringResource(R.string.quick_prompt_manage)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    TextButton(onClick = { onSave(draft); onBack() }) {
                        Text(stringResource(R.string.task_save))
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
                V2Group(title = stringResource(R.string.quick_prompt_manage)) {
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
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    prompt.title.ifBlank { prompt.body.take(20) },
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                Text(
                                    prompt.body,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(onClick = { dirty = true; draft = draft.filterIndexed { i, _ -> i != idx } }) {
                                Icon(
                                    Icons.Default.DeleteOutline,
                                    contentDescription = stringResource(R.string.common_delete),
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                        HorizontalDivider(modifier = Modifier.padding(horizontal = Spacing.lg))
                    }
                }

                V2Group(title = stringResource(R.string.quick_prompt_editor_title)) {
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
                            modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm)
                        )
                        TextButton(
                            enabled = bodyInput.isNotBlank(),
                            onClick = {
                                dirty = true
                                draft = draft + QuickPrompt(title = titleInput.trim(), body = bodyInput.trim())
                                titleInput = ""
                                bodyInput = ""
                            },
                            modifier = Modifier.padding(top = Spacing.sm)
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null)
                            Text(stringResource(R.string.quick_prompt_add), modifier = Modifier.padding(start = Spacing.xs))
                        }
                    }
                }
            }
        }
    }
}
