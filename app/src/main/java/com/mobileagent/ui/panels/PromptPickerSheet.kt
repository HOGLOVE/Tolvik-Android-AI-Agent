package com.mobileagent.ui.panels

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SearchOff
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.QuickPrompt
import com.mobileagent.ui.settings.V2EmptyState
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import java.util.Locale

/**
 * 会话快捷提示词选择面板（UX Batch 2.3）。
 *
 * 选中后由调用方把 [QuickPrompt.body] 插入输入框光标处——**只插入，不发送**：
 * 用户经常需要基于模板再改几句才发出去，直接发会让模板失去意义。
 *
 * 列表为空时给一句「去设置里添加」的引导与直达按钮，而不是显示一个空面板。
 */
@Composable
fun PromptPickerSheet(
    prompts: List<QuickPrompt>,
    onDismiss: () -> Unit,
    onPick: (QuickPrompt) -> Unit,
    onManage: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    val trimmedQuery = query.trim().lowercase(Locale.ROOT)
    val filteredPrompts = remember(prompts, trimmedQuery) {
        if (trimmedQuery.isEmpty()) prompts
        else prompts.filter {
            it.title.lowercase(Locale.ROOT).contains(trimmedQuery) ||
                it.body.lowercase(Locale.ROOT).contains(trimmedQuery)
        }
    }

    AppBottomSheet(onDismiss = onDismiss, maxHeightFraction = 0.68f) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val headerTitle = if (prompts.isNotEmpty()) {
                "${stringResource(R.string.quick_prompt_title)} (${prompts.size})"
            } else {
                stringResource(R.string.quick_prompt_title)
            }
            Text(
                text = headerTitle,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { onDismiss(); onManage() }) {
                Text(stringResource(R.string.quick_prompt_manage_short))
            }
        }

        if (prompts.size >= 5) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.quick_prompt_search_hint)) },
                leadingIcon = {
                    Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(20.dp))
                },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = stringResource(R.string.mp_search_clear),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(Radius.md),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = Spacing.sm)
            )
        }

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            modifier = Modifier.padding(bottom = Spacing.xs)
        )

        if (prompts.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = Spacing.md),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                V2EmptyState(
                    icon = Icons.Default.Lightbulb,
                    message = stringResource(R.string.quick_prompt_empty)
                )
                FilledTonalButton(onClick = { onDismiss(); onManage() }) {
                    Text(stringResource(R.string.quick_prompt_empty_cta))
                }
            }
        } else if (filteredPrompts.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = Spacing.lg),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Icon(
                    imageVector = Icons.Default.SearchOff,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(28.dp)
                )
                Text(
                    text = stringResource(R.string.quick_prompt_search_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                FilledTonalButton(onClick = { query = "" }) {
                    Text(stringResource(R.string.mp_clear_search))
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                itemsIndexed(filteredPrompts, key = { index, prompt -> "$index:${prompt.body.hashCode()}" }) { _, prompt ->
                    PromptRow(prompt = prompt, onClick = { onPick(prompt) })
                }
            }
        }
    }
}

@Composable
private fun PromptRow(prompt: QuickPrompt, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.md))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.md, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                modifier = Modifier.size(32.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.Lightbulb,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                // 标题可空：用户只填正文时，用正文前 20 字兜底当标题
                val title = prompt.title.ifBlank { prompt.body.take(20) }
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = prompt.body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
    }
}
