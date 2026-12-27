package com.mobileagent.ui.panels

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.QuickPrompt
import com.mobileagent.ui.settings.V2EmptyState
import com.mobileagent.ui.theme.Spacing

/**
 * 会话快捷提示词选择面板（UX Batch 2.3）。
 *
 * 选中后由调用方把 [QuickPrompt.body] 插入输入框光标处——**只插入，不发送**：
 * 用户经常需要基于模板再改几句才发出去，直接发会让模板失去意义。
 *
 * 列表为空时给一句「去设置里添加」的引导，而不是显示一个空面板。
 */
@Composable
fun PromptPickerSheet(
    prompts: List<QuickPrompt>,
    onDismiss: () -> Unit,
    onPick: (QuickPrompt) -> Unit,
    onManage: () -> Unit
) {
    AppBottomSheet(onDismiss = onDismiss) {
        SheetTitle(stringResource(R.string.quick_prompt_title))
        if (prompts.isEmpty()) {
            V2EmptyState(
                icon = Icons.Default.Lightbulb,
                message = stringResource(R.string.quick_prompt_empty)
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                itemsIndexed(prompts, key = { index, prompt -> "$index:${prompt.body.hashCode()}" }) { _, prompt ->
                    PromptRow(prompt = prompt, onClick = { onPick(prompt) })
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onDismiss(); onManage() }
                .padding(vertical = Spacing.sm, horizontal = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Box(modifier = Modifier.size(24.dp)) {
                Icon(
                    imageVector = Icons.Default.Lightbulb,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )
            }
            Text(
                text = stringResource(R.string.quick_prompt_manage),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun PromptRow(prompt: QuickPrompt, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = Spacing.sm, horizontal = Spacing.xs)
    ) {
        // 标题可空：用户只填正文时，用正文前 20 字兜底当标题
        val title = prompt.title.ifBlank { prompt.body.take(20) }
        Text(text = title, style = MaterialTheme.typography.bodyLarge)
        Text(
            text = prompt.body,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}
