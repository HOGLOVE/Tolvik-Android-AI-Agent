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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

@Composable
fun MessageActionsSheet(
    showRegenerate: Boolean,
    onCopy: () -> Unit,
    onRegenerate: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    onSpeak: (() -> Unit)? = null,
    onEdit: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    onBranch: (() -> Unit)? = null,
    onFavorite: (() -> Unit)? = null,
    onWebView: (() -> Unit)? = null,
    onQuote: (() -> Unit)? = null,
    /**
     * 长按菜单第一行「选择复制」：进入气泡内文本选择模式（选区由用户长按/拖动划定）。
     * 传 null 时退回 [onCopy] 的整条复制行为，保持老调用方兼容。
     * 注意与 [onCopy] 分离——底部快捷行的整条复制按钮仍然只走 [onCopy]。
     */
    onSelectCopy: (() -> Unit)? = null
) {
    AppBottomSheet(onDismiss = onDismiss) {
        SheetTitle(stringResource(R.string.msg_actions_title))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            ActionRow(
                Icons.Default.ContentCopy,
                stringResource(R.string.msg_actions_copy),
                onSelectCopy ?: onCopy
            )
            onQuote?.let { ActionRow(Icons.Default.FormatQuote, stringResource(R.string.msg_actions_quote), it) }
            onEdit?.let { ActionRow(Icons.Default.Edit, stringResource(R.string.msg_actions_edit), it) }
            onWebView?.let { ActionRow(Icons.Default.Language, stringResource(R.string.msg_actions_web), it) }
            if (onSpeak != null) {
                ActionRow(Icons.AutoMirrored.Filled.VolumeUp, stringResource(R.string.msg_actions_speak), onSpeak)
            }
            onShare?.let { ActionRow(Icons.Default.Share, stringResource(R.string.msg_actions_share), it) }
            onBranch?.let { ActionRow(Icons.AutoMirrored.Filled.CallSplit, stringResource(R.string.msg_actions_branch), it) }
            onFavorite?.let { ActionRow(Icons.Default.FavoriteBorder, stringResource(R.string.msg_actions_favorite), it) }
            if (showRegenerate) {
                ActionRow(Icons.Default.Refresh, stringResource(R.string.msg_actions_regenerate), onRegenerate)
            }

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                modifier = Modifier.padding(vertical = Spacing.xs)
            )

            ActionRow(
                icon = Icons.Default.Delete,
                label = stringResource(R.string.common_delete),
                onClick = onDelete,
                danger = true
            )
        }
    }
}

@Composable
private fun ActionRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    danger: Boolean = false
) {
    val containerColor = if (danger) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
    } else {
        MaterialTheme.colorScheme.surface.copy(alpha = 0f)
    }
    val border = if (danger) {
        BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.25f))
    } else {
        null
    }
    val iconContainer = if (danger) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val tint = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant

    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = containerColor,
        border = border,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.md))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.sm, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = iconContainer,
                modifier = Modifier.size(32.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
                }
            }
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (danger) FontWeight.Medium else FontWeight.Normal,
                color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(start = Spacing.md)
            )
        }
    }
}
