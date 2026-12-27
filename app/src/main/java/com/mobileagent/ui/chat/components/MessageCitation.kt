package com.mobileagent.ui.chat.components

import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.mobileagent.net.AnthropicStreamAccumulator
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.ui.common.reasoningSecondsText
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import com.mobileagent.net.UrlCitation


/**
 * 引用来源与思考过程块（1.23.45 从 MessageBubble.kt 拆出）。
 */

@Composable
internal fun CitationSources(citations: List<UrlCitation>) {
    val uriHandler = LocalUriHandler.current
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(Radius.md),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(Spacing.sm)) {
            Text(
                text = stringResource(R.string.msg_native_tool_citations),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(Spacing.xs))
            citations.forEachIndexed { index, citation ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Radius.sm))
                        .clickable(role = Role.Button) {
                            val scheme = runCatching { android.net.Uri.parse(citation.url).scheme?.lowercase() }.getOrNull()
                            if (scheme == "http" || scheme == "https") {
                                runCatching { uriHandler.openUri(citation.url) }
                            }
                        }
                        .padding(vertical = Spacing.xs, horizontal = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    Text(
                        text = "${index + 1}.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = citation.title,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        citation.excerpt?.let { excerpt ->
                            Text(
                                text = excerpt,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Icon(
                        imageVector = Icons.Default.Language,
                        contentDescription = stringResource(R.string.msg_native_tool_open_citation),
                        tint = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
internal fun ReasoningBlock(
    text: String,
    reasoningMs: Long?,
    streaming: Boolean = false,
    /**
     * 这条思考块的身份标识（消息 id / 固定 key）。点击状态按它重建：
     * LazyColumn 按位置复用组合时，remember 挂在槽位上，会把上一块「我点开过」的状态
     * 带到一个新出现的思考块上，于是它的 userChoice 恒为 true、永不自动收起。
     */
    stateKey: Any? = null,
    /** 外部受控的展开状态；非 null 时优先于内部 remember（草稿块↔落库块共享同一份）。 */
    expandedOverride: Boolean? = null,
    /** 点击切换回调；非 null 时由调用方维护 expandedOverride，不用内部 remember。 */
    onToggle: (() -> Unit)? = null
) {
    // 展开状态只由用户点击控制：默认收起，不再随流式开始/结束自动铺开或收起。
    // streaming 只影响标题文案（「思考中…」/耗时），不参与展开判定。
    // 草稿块（stateKey="thinking-draft"）与落库块（stateKey=消息 id）的组合位置不同、
    // remember 槽位也不同，所以两者要共享状态必须由调用方通过 expandedOverride 受控传入。
    // remember(stateKey)：换了块就换成全新的「没点过」，避免点到上一块的展开状态串过来
    var userChoice by remember(stateKey) { mutableStateOf<Boolean?>(null) }
    val expanded = expandedOverride ?: userChoice ?: false

    // 方向 B：正文无容器后，思考块自己带 surfaceContainerHigh 面板（头部与展开内容同底）
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.md))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) {
                    if (onToggle != null) onToggle() else userChoice = !expanded
                }
                .padding(horizontal = Spacing.sm, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Lightbulb,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = if (streaming) {
                    stringResource(R.string.msg_reasoning_streaming)
                } else {
                    reasoningSecondsText(reasoningMs)
                        ?.let { stringResource(R.string.msg_reasoning, it) }
                        ?: stringResource(R.string.msg_reasoning_brief)
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = Spacing.xs).weight(1f)
            )
            Icon(
                imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
        }
        if (expanded) {
            val displayText = if (text.contains(AnthropicStreamAccumulator.REDACTED_THINKING_PLACEHOLDER)) {
                text.replace(
                    AnthropicStreamAccumulator.REDACTED_THINKING_PLACEHOLDER,
                    stringResource(R.string.msg_reasoning_redacted)
                )
            } else {
                text
            }
            Text(
                text = displayText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = Spacing.md, end = Spacing.md, bottom = Spacing.sm)
            )
        }
    }
}

