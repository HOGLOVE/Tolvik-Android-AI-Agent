package com.mobileagent.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

/**
 * 一组「标签 + 单选胶囊」的选项行，供定时任务页与扩展页共用。
 *
 * 原先 [com.mobileagent.ui.settings.screens.ScheduledTasksScreen] 与
 * [com.mobileagent.ui.settings.screens.ExtensionsScreen] 各有一份逐字相同的 private 实现，
 * 此处收敛为唯一来源（纯 UI，无状态，无可单测逻辑）。
 *
 * @param options 值到显示文案的映射（文案由调用方本地化后传入）
 * @param selected 当前选中的值，比较采用字符串完全相等
 */
@Composable
internal fun ChoiceRow(
    label: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit
) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(
            modifier = Modifier.padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            options.forEach { (value, text) ->
                val active = value == selected
                Surface(
                    shape = RoundedCornerShape(Radius.lg),
                    color = if (active) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    modifier = Modifier.clickable { onSelect(value) }
                ) {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (active) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp)
                    )
                }
            }
        }
    }
}
