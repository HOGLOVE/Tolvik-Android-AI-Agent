package com.mobileagent.ui.chat.components

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.ROLE_USER
import com.mobileagent.ui.chat.QueuedMessage
import com.mobileagent.ui.chat.QuotedMessage
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun PrimaryComposerAction(
    action: ComposerPrimaryAction,
    onPause: () -> Unit,
    onSend: () -> Unit,
    voiceActive: Boolean,
    voiceBusy: Boolean,
    onVoicePressStart: () -> Unit,
    onVoicePressEnd: () -> Unit,
    compact: Boolean
) {
    if (action == ComposerPrimaryAction.VOICE) {
        VoicePressAction(
            active = voiceActive,
            enabled = !voiceBusy,
            onPressStart = onVoicePressStart,
            onPressEnd = onVoicePressEnd,
            compact = compact
        )
        return
    }
    val pauseAction = action == ComposerPrimaryAction.PAUSE
    val icon = if (pauseAction) Icons.Default.Pause else Icons.Default.ArrowUpward
    val description = when (action) {
        ComposerPrimaryAction.PAUSE -> stringResource(R.string.composer_cd_pause_task)
        ComposerPrimaryAction.SEND,
        ComposerPrimaryAction.DISABLED -> stringResource(R.string.composer_cd_send)
        ComposerPrimaryAction.VOICE -> stringResource(R.string.composer_cd_voice)
    }
    CircleAction(
        icon = icon,
        contentDescription = description,
        onClick = if (pauseAction) onPause else onSend,
        enabled = action != ComposerPrimaryAction.DISABLED,
        filled = true,
        compact = compact,
        animateIcon = true
    )
}

/**
 * 空闲且输入为空时的主按钮：麦克风。长按达到系统长按时长开始语音，松手（或手势被取消）立即结束。
 * 转写结果只回填输入框、不自动发送；转写期间（voiceBusy）禁用，避免并发录音/转写。
 * TalkBack 无法「按住不放」，语义 onClick 提供点击开始/再点结束的兜底（与「＋」面板一致）。
 */
@Composable
internal fun VoicePressAction(
    active: Boolean,
    enabled: Boolean,
    onPressStart: () -> Unit,
    onPressEnd: () -> Unit,
    compact: Boolean
) {
    val latestStart by rememberUpdatedState(onPressStart)
    val latestEnd by rememberUpdatedState(onPressEnd)
    val latestActive by rememberUpdatedState(active)
    val latestEnabled by rememberUpdatedState(enabled)
    val description = stringResource(R.string.composer_cd_voice_hold)
    val stopLabel = stringResource(R.string.composer_cd_stop)
    Box(
        modifier = Modifier
            .size(48.dp)
            .pointerInput(Unit) {
                awaitEachGesture {
                    // 必须先 awaitFirstDown 再判断可用性：若在无指针时直接 return，
                    // awaitEachGesture 会立刻进入下一轮且无挂起点，形成主线程空转。
                    awaitFirstDown(requireUnconsumed = false)
                    if (!latestEnabled) return@awaitEachGesture
                    if (latestActive) {
                        // 语音已由「＋」面板开启：在麦克风上按下再松手即可结束。
                        waitForUpOrCancellation()
                        latestEnd()
                        return@awaitEachGesture
                    }
                    val releasedBeforeHold = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                        waitForUpOrCancellation()
                        true
                    }
                    if (releasedBeforeHold == null) {
                        // 达到长按时长仍按住 → 开始语音；松手或手势被取消都结束（finally 保证收尾）。
                        latestStart()
                        try {
                            waitForUpOrCancellation()
                        } finally {
                            latestEnd()
                        }
                    }
                }
            }
            .semantics {
                contentDescription = description
                role = Role.Button
                onClick(label = if (active) stopLabel else description) {
                    if (enabled) {
                        if (active) onPressEnd() else onPressStart()
                    }
                    true
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(if (compact) 40.dp else 44.dp)
                .clip(CircleShape)
                .background(
                    when {
                        !enabled -> MaterialTheme.colorScheme.surfaceContainerHigh
                        active -> MaterialTheme.colorScheme.primaryContainer
                        else -> MaterialTheme.colorScheme.primary
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Mic,
                contentDescription = null,
                tint = when {
                    !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.48f)
                    active -> MaterialTheme.colorScheme.onPrimaryContainer
                    else -> MaterialTheme.colorScheme.onPrimary
                },
                modifier = Modifier.size(if (compact) 19.dp else 22.dp)
            )
        }
    }
}

@Composable
internal fun CircleAction(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    enabled: Boolean = true,
    active: Boolean = false,
    indicator: Boolean = false,
    filled: Boolean = false,
    compact: Boolean = false,
    animateIcon: Boolean = false
) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .clickable(
                enabled = enabled,
                onClickLabel = contentDescription,
                role = Role.Button,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(if (compact) 40.dp else 44.dp)
                .clip(CircleShape)
                .background(
                    when {
                        filled && enabled -> MaterialTheme.colorScheme.primary
                        filled -> MaterialTheme.colorScheme.surfaceContainerHigh
                        active -> MaterialTheme.colorScheme.primaryContainer
                        else -> Color.Transparent
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            val iconTint = when {
                !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.48f)
                filled -> MaterialTheme.colorScheme.onPrimary
                active -> MaterialTheme.colorScheme.onPrimaryContainer
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            if (animateIcon) {
                Crossfade(
                    targetState = icon,
                    animationSpec = tween(durationMillis = 100),
                    label = "composerPrimaryActionIcon"
                ) { currentIcon ->
                    Icon(
                        imageVector = currentIcon,
                        contentDescription = contentDescription,
                        tint = iconTint,
                        modifier = Modifier.size(if (compact) 19.dp else 22.dp)
                    )
                }
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    tint = iconTint,
                    modifier = Modifier.size(if (compact) 19.dp else 22.dp)
                )
            }
            if (indicator && enabled) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 6.dp, end = 6.dp)
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
            }
        }
    }
}


/** 输入面板中的附件入口；动作名称只通过无障碍语义暴露，不显示文字。 */
@Composable
internal fun PlusButton(
    enabled: Boolean,
    active: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    compact: Boolean = false
) {
    CircleAction(
        icon = Icons.Default.Add,
        contentDescription = contentDescription,
        onClick = onClick,
        enabled = enabled,
        active = active,
        indicator = active,
        compact = compact
    )
}

/** 引用内容保留摘要，不再显示“引用你/引用 AI”等装饰性标签。 */
@Composable
internal fun QuoteStrip(quote: QuotedMessage, onClear: () -> Unit) {
    val fromMe = quote.role == ROLE_USER
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(Radius.md)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Spacing.sm, top = Spacing.xs, bottom = Spacing.xs, end = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Icon(
                imageVector = Icons.Default.FormatQuote,
                contentDescription = null,
                tint = if (fromMe) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary
            )
            Text(
                text = quote.summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onClear, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.chat_quote_remove),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * 待发送队列：隐藏冗余标题文字，只保留队列图标、消息摘要与可访问的清空/移除动作。
 * 队列仍只展示当前会话的内存队列，不承诺进程被杀后保留。
 */
@Composable
internal fun QueuedStrip(
    items: List<QueuedMessage>,
    onRemove: (Int) -> Unit,
    onClearAll: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(Radius.md)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = Spacing.sm, top = Spacing.xs, bottom = 0.dp, end = Spacing.xs),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Schedule,
                    contentDescription = stringResource(R.string.chat_queue_title, items.size),
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(Spacing.xs))
                Spacer(modifier = Modifier.weight(1f))
                IconButton(onClick = onClearAll, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = stringResource(R.string.chat_queue_clear),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            items.forEachIndexed { index, item ->
                key(item.sessionId, item.text, item.attachments.size, index) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = Spacing.sm, top = 0.dp, bottom = Spacing.xs, end = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .width(3.dp)
                            .height(18.dp)
                            .clip(RoundedCornerShape(Radius.sm))
                            .background(MaterialTheme.colorScheme.primary)
                    )
                    Spacer(modifier = Modifier.size(Spacing.sm))
                    Text(
                        text = item.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { onRemove(index) }, modifier = Modifier.size(48.dp)) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.chat_queue_remove),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                }
            }
        }
    }
}
