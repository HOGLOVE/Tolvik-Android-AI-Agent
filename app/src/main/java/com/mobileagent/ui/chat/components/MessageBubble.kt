package com.mobileagent.ui.chat.components

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_INTERRUPTED
import com.mobileagent.model.ThemeSettings
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.model.decodeAttachments
import com.mobileagent.net.NativeToolProgress
import com.mobileagent.net.parseUrlCitations
import com.mobileagent.ui.chat.MessageGrouping
import com.mobileagent.ui.chat.SubAgentCardRef
import com.mobileagent.ui.common.MarkdownText
import com.mobileagent.ui.common.MessageAttachments
import com.mobileagent.ui.common.messageMetaLine
import com.mobileagent.ui.panels.MessageActionsSheet
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing


/**
 * 单条消息的渲染入口集合（1.23.45 从 1561 行单文件拆出）。
 *
 * 这里只留「一条消息自己怎么画」：气泡本体、底部动作行、头像、快捷按钮；
 * 工具卡见 [MessageToolCards.kt]、引用与思考块见 [MessageCitation.kt]、
 * 合并气泡见 [AssistantRunBubble.kt]。拆分纯移动，函数体一字未改。
 */

/**
 * 气泡底部动作行是否显示（1.21.14 修复 #2）。
 *
 * 口径与合并气泡里的判定一致：正在流式产出的那条、以及有工具在跑时都不显示——动作行会顶掉
 * 正在增长的内容，历史上还曾因重组时机导致整行永久不渲染。`runningMessageId` 由调用方按
 * `if (state.running) message.id else null` 计算，流式结束后自然回落到 null，动作行必定恢复。
 */
internal fun shouldShowMessageActions(
    isIntermediate: Boolean,
    runningTool: String?,
    messageId: Long,
    runningMessageId: Long?
): Boolean = !isIntermediate &&
    runningTool == null &&
    (runningMessageId == null || messageId != runningMessageId)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MessageBubble(
    message: MessageEntity,
    toolCalls: List<ToolCallEntity>,
    toolImages: List<List<Attachment>>,
    appearance: ThemeSettings,
    runningTool: String?,
    nativeToolProgress: NativeToolProgress? = null,
    runningMessageId: Long? = null,
    highlighted: Boolean = false,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
    onRegenerate: () -> Unit,
    onSpeak: (() -> Unit)? = null,
    onEdit: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    onBranch: (() -> Unit)? = null,
    onFavorite: (() -> Unit)? = null,
    onWebView: (() -> Unit)? = null,
    onQuote: (() -> Unit)? = null,
    /** 这条回复本轮注入了几条长期记忆（0 = 不显示「记忆 n」）。 */
    injectedMemories: Int = 0,
    /** 这条消息派出的子代理卡片，显示在工具行下方（见 [cardsFor]）。 */
    cards: List<SubAgentCardRef> = emptyList(),
    /** 终止某路子代理；null = 不显示终止入口。 */
    onKillSubAgent: ((Long) -> Unit)? = null,
    /** 本消息是否处于选择模式（由 ChatScreen 单一持有，同一时刻只允许一条消息选中）。 */
    selecting: Boolean = false,
    /** 上报进入/退出选择模式：true=进入，false=退出。退出后由 ChatScreen 统一清除选中状态。 */
    onSelectingChange: (Boolean) -> Unit = {},
    /** 中断态「继续」回调；null = 不显示按钮。 */
    onContinue: (() -> Unit)? = null
) {
    val isUser = message.role == ROLE_USER
    var showMenu by remember(message.id) { mutableStateOf(false) }
    // 选择模式：菜单「选择复制」进入，正文挂 SelectionContainer 供长按划选；
    // 状态提升到 ChatScreen（selecting / onSelectingChange），由系统返回键、点击空白、
    // 复制完成统一退出（底部「完成」条已删除）。
    // 进入后去掉气泡的 combinedClickable，长按才能落到文字上（否则被外层手势吃掉）。
    val isIntermediate = MessageGrouping.isIntermediate(message)

    val localeConfig = androidx.compose.ui.platform.LocalConfiguration.current
    val timeFormat = remember(localeConfig) { java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()) }
    val timestamp = remember(message.createdAt, timeFormat) { timeFormat.format(java.util.Date(message.createdAt)) }
    val attachments = remember(message.attachmentsJson) { decodeAttachments(message.attachmentsJson) }
    val citations = remember(message.annotationsJson, message.status, if (message.annotationsJson.isNullOrBlank()) null else message.content) {
        if (message.annotationsJson.isNullOrBlank()) emptyList()
        else parseUrlCitations(message.annotationsJson, message.content)
    }
    val hasTools = toolCalls.isNotEmpty() || runningTool != null || nativeToolProgress != null
    // 元信息（↑输入 ↓输出 ⚡速度 ⏱耗时）默认收起，ℹ 点开才显示
    val metaText = if (!isUser && appearance.showMessageMeta) {
        messageMetaLine(
            promptTokens = message.promptTokens,
            completionTokens = message.completionTokens,
            durationMs = message.durationMs,
            firstTokenMs = message.firstTokenMs,
            cachedTokens = message.cachedTokens,
            cachedLabel = stringResource(R.string.msg_meta_cached),
            // M5′（1.21.22）：这条回复参考了几条长期记忆。只在本进程内可见，
            // 且整行仍受「显示消息元信息」开关门控。
            memoryLabel = if (injectedMemories > 0) {
                stringResource(R.string.msg_meta_memories, injectedMemories)
            } else {
                null
            }
        )
    } else {
        null
    }
    // 中间轮只发工具调用时 AgentRunner 写死的是占位符 "(调用工具中)"，不能显示；
    // 既没正文又没工具可展示的助手消息（异常终止）退回 "…"，避免出现空气泡。
    val narration = when {
        isUser -> message.content.ifBlank { "…" }
        hasTools -> MessageGrouping.narrationText(message.content)
        else -> MessageGrouping.narrationText(message.content) ?: "…"
    }

    @Composable
    fun bubble(modifier: Modifier) {
        val spec = BubbleStyle.spec(if (isUser) BubbleSide.USER else BubbleSide.ASSISTANT, highlighted)
        if (isUser) {
            // 用户气泡保留聊天式容器：primaryContainer + 不对称圆角（方向 B 只动助手侧）
            val userBubbleColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = appearance.bubbleOpacity)
            Surface(
                color = userBubbleColor,
                shape = RoundedCornerShape(
                    topStart = Radius.lg,
                    topEnd = Radius.md,
                    bottomStart = Radius.lg,
                    bottomEnd = Radius.lg
                ),
                shadowElevation = 1.dp,
                modifier = if (selecting) {
                    modifier.background(
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                        RoundedCornerShape(Radius.md)
                    )
                } else {
                    modifier.combinedClickable(
                        onClick = { },
                        onLongClick = { showMenu = true }
                    )
                }
            ) {
                Column(modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md)) {
                    if (narration != null) {
                        val body: @Composable () -> Unit = {
                            CollapsibleUserText(
                                messageId = message.id,
                                text = narration,
                                bubbleColor = userBubbleColor,
                                forceExpanded = selecting || highlighted
                            )
                        }
                        if (selecting) {
                            // 复制完成即自动退出选择模式（经 ChatScreen 统一清除）
                            CopyExitsSelection(onCopied = { onSelectingChange(false) }) {
                                SelectionContainer { body() }
                            }
                        } else body()
                    }
                    if (attachments.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(Spacing.sm))
                        MessageAttachments(attachments)
                    }
                }
            }
        } else {
            // 方向 B（无底派）：助手消息去掉容器直接坐在背景上，层次交给排版与
            // 思考块/工具块的局部容器；搜索定位高亮改为 primary 10% 圆角底色。
            Column(
                modifier = modifier
                    .then(
                        if (spec.highlightTint || selecting) {
                            Modifier.background(
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                                RoundedCornerShape(Radius.md)
                            )
                        } else {
                            Modifier
                        }
                    )
                    .then(
                        if (selecting) {
                            Modifier
                        } else {
                            Modifier.combinedClickable(onClick = { }, onLongClick = { showMenu = true })
                        }
                    )
                    .padding(horizontal = Spacing.xs, vertical = Spacing.xs)
            ) {
                if (!message.reasoningContent.isNullOrBlank()) {
                    ReasoningBlock(
                        text = message.reasoningContent,
                        reasoningMs = message.reasoningMs,
                        stateKey = message.id
                    )
                    Spacer(modifier = Modifier.height(Spacing.sm))
                }
                // 正文：最终回答走 Markdown；中间轮叙述通常是短句，用行数上限兜住
                // （模型偶尔整段贴代码/表格，不限行会把回答撑到无限高）。
                if (narration != null) {
                    val body: @Composable () -> Unit = {
                        if (isIntermediate) {
                            Text(
                                text = narration,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = BubbleStyle.NARRATION_MAX_LINES,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            MarkdownText(markdown = narration)
                        }
                    }
                    if (selecting) {
                        // 复制完成即自动退出选择模式（经 ChatScreen 统一清除）
                        CopyExitsSelection(onCopied = { onSelectingChange(false) }) {
                            SelectionContainer { body() }
                        }
                    } else body()
                }
                if (citations.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(Spacing.sm))
                    CitationSources(citations)
                }
                if (nativeToolProgress != null) {
                    Spacer(modifier = Modifier.height(Spacing.md))
                    NativeToolProgressContent(nativeToolProgress)
                }
                if (attachments.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(Spacing.sm))
                    MessageAttachments(attachments)
                }
                // 工具调用并入同一条消息内（无分隔线，靠局部容器与间距分层）
                if (toolCalls.isNotEmpty() || runningTool != null) {
                    Spacer(modifier = Modifier.height(Spacing.md))
                    ToolActivityContent(calls = toolCalls, images = toolImages, runningTool = runningTool)
                }
                // 子代理卡片：紧跟工具行（1.21.45 从列表尾部搬进来）
                RenderSubAgentCards(cards, onKillSubAgent)
                // 中断态提示条（1.24.9）：上下文耗尽 / 熔断命中，任务未完成，给「继续」入口
                if (message.status == STATUS_INTERRUPTED) {
                    Spacer(modifier = Modifier.height(Spacing.sm))
                    InterruptedNotice(onContinue = onContinue)
                }
                AssistantFooter(
                    metaKey = message.id,
                    metaText = metaText,
                    showActions = shouldShowMessageActions(
                        isIntermediate = isIntermediate,
                        runningTool = runningTool,
                        messageId = message.id,
                        runningMessageId = runningMessageId
                    ),
                    onCopy = onCopy,
                    onRegenerate = onRegenerate,
                    onSpeak = onSpeak,
                    onMore = { showMenu = true }
                )
            }
        }
    }

    val headerMeta: @Composable (Boolean, Boolean) -> Unit = { showModel, avatarFirst ->
        val meta: @Composable () -> Unit = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs + 2.dp)
            ) {
                Text(
                    text = if (isUser) stringResource(R.string.msg_sender_me) else "AI",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (showModel && !message.model.isNullOrBlank()) {
                    Text(
                        text = message.model,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
                if (appearance.showTimestamp) {
                    Text(
                        text = timestamp,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            val showAvatar = if (isUser) appearance.showUserAvatar else true
            if (avatarFirst) {
                if (showAvatar) RoleAvatar(role = message.role)
                meta()
            } else {
                meta()
                if (showAvatar) RoleAvatar(role = message.role)
            }
        }
    }

    // 两侧一致：头像（+名字/时间）在上，气泡在下方。
    // 助手气泡右侧留出留白，不再铺满整行（比例见 BubbleStyle.ASSISTANT_WIDTH_FRACTION）。
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        headerMeta(!isUser && appearance.showModelName, !isUser)
        Spacer(modifier = Modifier.height(Spacing.xs))
        val spec = BubbleStyle.spec(if (isUser) BubbleSide.USER else BubbleSide.ASSISTANT, highlighted)
        val bubbleWidth = if (isUser) {
            Modifier
        } else {
            Modifier.widthIn(max = BubbleStyle.ASSISTANT_MAX_WIDTH_DP.dp).fillMaxWidth()
        }
        bubble(bubbleWidth.then(spec.widthFraction?.let { Modifier.fillMaxWidth(it) } ?: Modifier))
    }

    if (showMenu) {
        MessageActionsSheet(
            showRegenerate = !isUser,
            onCopy = { showMenu = false; onCopy() },
            onSelectCopy = { showMenu = false; onSelectingChange(true) },
            onRegenerate = { showMenu = false; onRegenerate() },
            onDelete = { showMenu = false; onDelete() },
            onDismiss = { showMenu = false },
            onSpeak = onSpeak?.let { speak -> { showMenu = false; speak() } },
            onEdit = onEdit?.let { edit -> { showMenu = false; edit() } },
            onShare = onShare?.let { share -> { showMenu = false; share() } },
            onBranch = onBranch?.let { branch -> { showMenu = false; branch() } },
            onFavorite = onFavorite?.let { favorite -> { showMenu = false; favorite() } },
            onWebView = onWebView?.let { web -> { showMenu = false; web() } },
            onQuote = onQuote?.let { quote -> { showMenu = false; quote() } }
        )
    }
}

/**
 * 助手消息底部：快捷操作行（复制/重做/朗读/更多，免长按）+ meta 收起开关（ℹ）。
 * meta 文本只在展开后显示；流式中的消息 showActions=false 且 metaText 为 null，整行不渲染。
 */
@Composable
internal fun AssistantFooter(
    metaKey: Long,
    metaText: String?,
    showActions: Boolean,
    onCopy: () -> Unit,
    onRegenerate: () -> Unit,
    onSpeak: (() -> Unit)?,
    onMore: () -> Unit
) {
    var metaExpanded by remember(metaKey) { mutableStateOf(false) }
    if (showActions.not() && metaText == null) return

    if (metaText != null && metaExpanded) {
        Spacer(modifier = Modifier.height(Spacing.xs))
        Text(
            text = metaText,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.outline,
            modifier = Modifier.fillMaxWidth()
        )
    }
    if (showActions || metaText != null) {
        Spacer(modifier = Modifier.height(Spacing.xs))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (showActions) {
                QuickAction(
                    icon = Icons.Outlined.ContentCopy,
                    cd = stringResource(R.string.msg_actions_copy),
                    onClick = onCopy
                )
                QuickAction(
                    icon = Icons.Outlined.Refresh,
                    cd = stringResource(R.string.msg_actions_regenerate),
                    onClick = onRegenerate
                )
                if (onSpeak != null) {
                    QuickAction(
                        icon = Icons.AutoMirrored.Outlined.VolumeUp,
                        cd = stringResource(R.string.msg_actions_speak),
                        onClick = onSpeak
                    )
                }
                QuickAction(
                    icon = Icons.Outlined.MoreHoriz,
                    cd = stringResource(R.string.msg_actions_title),
                    onClick = onMore
                )
            } else {
                Spacer(modifier = Modifier.weight(1f))
            }
            if (metaText != null) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clickable { metaExpanded = !metaExpanded },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = stringResource(R.string.msg_meta_toggle_cd),
                        tint = MaterialTheme.colorScheme.outline.copy(alpha = 0.6f),
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

/**
 * 选择模式下把系统文本工具栏的「复制」回调包一层：先执行真正的复制（写入剪贴板），
 * 再回调 [onCopied] 让调用方退出选择模式（`selecting = false`）。
 *
 * 依据：`SelectionContainer` 内部的 `SelectionManager` 从 `LocalTextToolbar` 取工具栏，
 * 系统工具栏「复制」按钮最终调的就是 `showMenu` 的第 2 个参数 `onCopyRequested`。
 * 这里只改这一个回调，`onPasteRequested` / `onCutRequested` / `onSelectAllRequested`、
 * `hide()` 与 `status` 一律透传给宿主实现；`onCopyRequested` 为 null（无选区）时保持 null。
 *
 * 必须包在 `SelectionContainer` 外层：`SelectionManager` 是在组合 `SelectionContainer` 时
 * 读取 `LocalTextToolbar.current` 的。
 */
@Composable
internal fun CopyExitsSelection(
    onCopied: () -> Unit,
    content: @Composable () -> Unit
) {
    val origin = LocalTextToolbar.current
    // 用 State 持有回调：wrapper 只随 origin 重建，onCopied 变化不重建（避免记住旧 lambda）
    val currentOnCopied = rememberUpdatedState(onCopied)
    val wrapper = remember(origin) {
        object : TextToolbar {
            override fun showMenu(
                rect: Rect,
                onCopyRequested: (() -> Unit)?,
                onPasteRequested: (() -> Unit)?,
                onCutRequested: (() -> Unit)?,
                onSelectAllRequested: (() -> Unit)?
            ) {
                origin.showMenu(
                    rect,
                    onCopyRequested?.let { copy ->
                        {
                            copy()
                            origin.hide()
                            currentOnCopied.value()
                        }
                    },
                    onPasteRequested,
                    onCutRequested,
                    onSelectAllRequested
                )
            }

            override fun hide() = origin.hide()

            override val status: TextToolbarStatus
                get() = origin.status
        }
    }
    CompositionLocalProvider(LocalTextToolbar provides wrapper, content = content)
}

/**
 * 中断态提示条（1.24.9）：助手消息被落成 [STATUS_INTERRUPTED] 时显示。
 *
 * 文案说明「上下文耗尽，任务未完成」，避免用户把半截计划当成结论；
 * [onContinue] 非空时给「继续」按钮（经 ChatScreen 转给 ChatViewModel 的续推入口）。
 */
@Composable
internal fun InterruptedNotice(
    onContinue: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
        shape = RoundedCornerShape(Radius.md),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Icon(
                imageVector = Icons.Outlined.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = stringResource(R.string.msg_interrupted_notice),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f)
            )
            if (onContinue != null) {
                TextButton(onClick = onContinue) {
                    Text(stringResource(R.string.msg_interrupted_continue))
                }
            }
        }
    }
}

/** 快捷操作小图标：18dp 图标 + 40dp 最小点击区。 */
@Composable
private fun QuickAction(icon: ImageVector, cd: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = cd,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
internal fun RoleAvatar(role: String) {
    val isUser = role == ROLE_USER
    Box(
        modifier = Modifier
            .size(30.dp)
            .clip(CircleShape)
            .background(
                if (isUser) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.primaryContainer
            ),
        contentAlignment = Alignment.Center
    ) {
        if (isUser) {
            Text(
                text = stringResource(R.string.msg_sender_me),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                fontWeight = FontWeight.Bold
            )
        } else {
            Icon(
                imageVector = Icons.Default.Lightbulb,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(17.dp)
            )
        }
    }
}



private const val USER_COLLAPSE_MAX_LINES = 4

/**
 * 超长用户消息自动折叠为 4 行，底部带渐变淡出与圆形展开/收起按钮；
 * 进入选择复制或搜索高亮时自动展开全文。
 */
@Composable
private fun CollapsibleUserText(
    messageId: Long,
    text: String,
    bubbleColor: Color,
    forceExpanded: Boolean
) {
    var expanded by rememberSaveable(messageId) { mutableStateOf(false) }
    var overflowed by remember(text) { mutableStateOf(false) }
    val isExpanded = expanded || forceExpanded

    Box(
        modifier = Modifier
            .widthIn(max = BubbleStyle.USER_MAX_WIDTH_DP.dp)
            .animateContentSize()
    ) {
        if (!isExpanded) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = USER_COLLAPSE_MAX_LINES,
                overflow = TextOverflow.Clip,
                onTextLayout = { layout ->
                    overflowed = layout.hasVisualOverflow || layout.lineCount > USER_COLLAPSE_MAX_LINES
                }
            )
            if (overflowed) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                ) {
                    val fadeEnd = MaterialTheme.colorScheme.primaryContainer.copy(
                        alpha = (bubbleColor.alpha * 0.92f).coerceIn(0.65f, 0.96f)
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(38.dp)
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(Color.Transparent, fadeEnd)
                                )
                            )
                            .clickable { expanded = true }
                    )
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .size(36.dp)
                            .clip(CircleShape)
                            .clickable { expanded = true }
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.80f),
                            shadowElevation = 1.dp,
                            modifier = Modifier.size(26.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowDown,
                                    contentDescription = stringResource(R.string.chat_expand_message),
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        } else {
            Column {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    onTextLayout = { layout ->
                        if (layout.lineCount > USER_COLLAPSE_MAX_LINES) {
                            overflowed = true
                        }
                    }
                )
                if (overflowed && !forceExpanded) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .align(Alignment.End)
                            .size(36.dp)
                            .clip(CircleShape)
                            .clickable { expanded = false }
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.80f),
                            shadowElevation = 1.dp,
                            modifier = Modifier.size(26.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowUp,
                                    contentDescription = stringResource(R.string.chat_collapse_message),
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
