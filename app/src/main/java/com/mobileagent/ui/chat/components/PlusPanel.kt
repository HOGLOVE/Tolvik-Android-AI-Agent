package com.mobileagent.ui.chat.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.ui.panels.AppBottomSheet
import com.mobileagent.ui.panels.SheetTitle
import com.mobileagent.ui.theme.Spacing

/**
 * 输入栏「＋」收纳面板（UX Batch 1.6）。
 *
 * 只收「会话页顶栏没有对应入口」的低频能力：附件、提示词、引用、语音。
 * 切换工作区与打开终端在顶栏已有常驻图标，不再放进这个二级面板（重复入口）。
 * 输入栏保留图标式入口；搜索/思考/执行节奏集中在执行设置面板，附件/提示词/引用/语音收纳在「＋」面板。
 *
 * [onPickImages]/[onPickFiles] 关面板后自行触发（由调用方在 lambda 里先 dismiss）。
 */
@Composable
fun PlusPanel(
    onDismiss: () -> Unit,
    onPickImages: () -> Unit,
    onPickFiles: () -> Unit,
    onOpenPromptLibrary: () -> Unit,
    onQuoteLastReply: () -> Unit,
    onToggleVoice: () -> Unit
) {
    AppBottomSheet(onDismiss = onDismiss) {
        SheetTitle(stringResource(R.string.composer_plus_title))
        PlusItem(
            icon = Icons.Default.Image,
            title = stringResource(R.string.composer_attach_image),
            onClick = { onDismiss(); onPickImages() }
        )
        PlusItem(
            icon = Icons.AutoMirrored.Filled.InsertDriveFile,
            title = stringResource(R.string.composer_attach_file),
            onClick = { onDismiss(); onPickFiles() }
        )
        PlusItem(
            icon = Icons.Default.Lightbulb,
            title = stringResource(R.string.composer_plus_prompts),
            onClick = { onDismiss(); onOpenPromptLibrary() }
        )
        PlusItem(
            icon = Icons.Default.FormatQuote,
            title = stringResource(R.string.composer_plus_quote),
            onClick = { onDismiss(); onQuoteLastReply() }
        )
        PlusItem(
            icon = Icons.Default.Mic,
            title = stringResource(R.string.composer_cd_voice),
            onClick = { onDismiss(); onToggleVoice() }
        )
    }
}

@Composable
private fun PlusItem(icon: ImageVector, title: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = Spacing.sm, horizontal = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        Box(modifier = Modifier.size(24.dp)) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp)
            )
        }
        Text(text = title, style = MaterialTheme.typography.bodyLarge)
    }
}
