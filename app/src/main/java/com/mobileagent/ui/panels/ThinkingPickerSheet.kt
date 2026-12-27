package com.mobileagent.ui.panels

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.ThinkingLevel
import com.mobileagent.ui.theme.Spacing

@Composable
fun ThinkingPickerSheet(
    current: ThinkingLevel,
    onSelect: (ThinkingLevel) -> Unit,
    onDismiss: () -> Unit,
    /** 本会话是否覆盖过思考档；true 才显示「跟随全局」入口（1.23.42）。 */
    overrideActive: Boolean = false,
    globalLabel: String? = null,
    onUseGlobal: (() -> Unit)? = null
) {
    AppBottomSheet(onDismiss = onDismiss) {
        SheetTitle(stringResource(R.string.thinking_picker_title))
        if (overrideActive && onUseGlobal != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        onUseGlobal()
                        onDismiss()
                    }
                    .padding(vertical = Spacing.md),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = globalLabel ?: stringResource(R.string.composer_follow_global, ""),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
            }
            HorizontalDivider()
        }
        ThinkingLevel.entries.forEach { level ->
            val selected = level == current
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSelect(level) }
                    .padding(vertical = Spacing.md),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(level.labelRes),
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (selected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                    )
                    Text(
                        text = stringResource(level.descriptionRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (selected) {
                    Icon(
                        Icons.Default.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
        Text(
            text = stringResource(R.string.thinking_picker_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = Spacing.sm)
        )
    }
}
