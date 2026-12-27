package com.mobileagent.ui.chat.components

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.data.task.STEP_BLOCKED
import com.mobileagent.data.task.STEP_DONE
import com.mobileagent.data.task.STEP_FAILED
import com.mobileagent.data.task.STEP_IN_PROGRESS
import com.mobileagent.data.task.TaskStep
import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.STATUS_INTERRUPTED
import com.mobileagent.model.ThemeSettings
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.model.decodeAttachments
import com.mobileagent.ui.chat.AssistantRun
import com.mobileagent.ui.chat.MessageGrouping
import com.mobileagent.ui.chat.OutputFile
import com.mobileagent.ui.chat.RunBlocks
import com.mobileagent.ui.chat.RunOutputs
import com.mobileagent.ui.chat.StreamPacer
import com.mobileagent.ui.chat.SubAgentCardRef
import com.mobileagent.ui.chat.partitionSubAgentCardsByBlock
import com.mobileagent.ui.chat.TaskProgress
import com.mobileagent.ui.chat.rememberPacedText
import com.mobileagent.ui.common.MarkdownText
import com.mobileagent.ui.common.MessageAttachments
import com.mobileagent.ui.common.messageMetaLine
import com.mobileagent.ui.panels.MessageActionsSheet
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing


/**
 * 合并气泡（1.23.45 从 MessageBubble.kt 拆出）：一次提问的多个助手轮次
 * 共用一套头像/模型/时间外壳，以及最终回答下方的产出文件卡。
 */

/**
 * 实时思考草稿只喂尾部这么多字符：流式 Markdown 每帧都要重解析全文，
 * 长思考整段喂进去会把主线程拖住，尾部才是用户正在看的内容。
 */
private const val THINKING_DRAFT_TAIL_CHARS = 1500

/** 合并组里某一条助手消息的渲染数据（正文 + 该轮工具行）。 */
internal data class AssistantRound(
    val message: MessageEntity,
    val calls: List<ToolCallEntity>,
    val images: List<List<Attachment>>
)

/**
 * 一次提问产生的助手消息合并成一个气泡。
 *
 * AgentRunner 每个中间轮都单独落一条 assistant 消息，逐条渲染会让一次提问冒出
 * N 个带头像/模型/耗时的大气泡。这里把外壳（头像、模型、时间、聚合 meta）只画一次，
 * 中间轮逐段平铺在气泡内——内容全部可见，不要求用户多点一次。
 * 单条消息的组请继续走 [MessageBubble]，视觉与合并前一致。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AssistantRunBubble(
    run: AssistantRun,
    rounds: List<AssistantRound>,
    appearance: ThemeSettings,
    runningMessageId: Long?,
    runningTool: String?,
    currentRound: Int = 0,
    maxRounds: Int = 0,
    /**
     * 当前会话活跃任务的计划步骤（实时任务进度条）。
     *
     * 渲染门控不再看 `running`：任务收尾那一瞬 running 已转 false，但「已完成 6/6」
     * 才是用户要看的收尾态；只要本组拿到非空步骤就画。跨组串号由调用方保证——
     * 只有本会话最后一条助手消息所在的那组才传非空 steps（见 ChatScreen）。
     */
    taskSteps: List<TaskStep> = emptyList(),
    /** 任务进度条是否显示（设置 → 外观 → 显示任务进度）。关掉只隐藏这一块，不影响折叠的执行过程块。 */
    showTaskProgress: Boolean = true,
    /** 运行中这一轮的思考草稿（后端只在轮末把 reasoning 落库，流式内容挂在 state 上）。 */
    thinkingDraft: String = "",
    /** 已结束思考段的耗时（毫秒）；null = 未结束或没有思考段。 */
    thinkingMs: Long? = null,
    /** 思考段是否仍在流式输出：false 时草稿卡片收成一行，点开才看内容。 */
    thinkingStreaming: Boolean = false,
    highlighted: Boolean = false,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
    onRegenerate: () -> Unit,
    onSpeak: (() -> Unit)? = null,
    onBranch: (() -> Unit)? = null,
    onFavorite: (() -> Unit)? = null,
    onWebView: (() -> Unit)? = null,
    onQuote: (() -> Unit)? = null,
    /** 整组回复本轮注入了几条长期记忆（0 = 不显示「记忆 n」）。 */
    injectedMemories: Int = 0,
    /** 本组派出的子代理卡片，显示在执行过程块下方、最终回答上方（见 [cardsFor]）。 */
    cards: List<SubAgentCardRef> = emptyList(),
    /** 终止某路子代理；null = 不显示终止入口。 */
    onKillSubAgent: ((Long) -> Unit)? = null,
    /** 本组是否处于选择模式（由 ChatScreen 单一持有，同一时刻只允许一条消息/一组选中）。 */
    selecting: Boolean = false,
    /** 上报进入/退出选择模式：true=进入，false=退出。退出后由 ChatScreen 统一清除选中状态。 */
    onSelectingChange: (Boolean) -> Unit = {},
    /** 中断态「继续」回调；null = 不显示按钮。 */
    onContinue: (() -> Unit)? = null
) {
    var showMenu by remember(run.anchorId) { mutableStateOf(false) }
    // 选择模式：菜单「选择复制」进入，正文挂 SelectionContainer 供长按划选；
    // 状态提升到 ChatScreen（selecting / onSelectingChange），由系统返回键、点击空白、
    // 复制完成统一退出（底部「完成」条已删除）。
    // 进入后去掉气泡的 combinedClickable，长按才能落到文字上（否则被外层手势吃掉）。
    // 按消息 id 各自维护思考块展开状态：点开/关闭一个思考过程不再联动其余思考块。
    // 仅在「实时思考草稿 → 新一轮落库」时，把草稿的展开态平滑交给该新增轮次。
    var openReasoningIds by remember(run.anchorId) { mutableStateOf<Set<Long>>(emptySet()) }
    var draftReasoningOpen by remember(run.anchorId) { mutableStateOf(false) }
    var knownReasoningIds by remember(run.anchorId) {
        mutableStateOf(
            rounds.mapNotNull { r ->
                r.message.id.takeIf { !r.message.reasoningContent.isNullOrBlank() }
            }.toSet()
        )
    }
    // 执行过程折叠：中间轮按阶段收成一行摘要，点开才铺开逐条工具行（见 RunBlocks），
    // 运行中不合并早期阶段（长任务要看得见过程）；runningMessageId 是会话末条 assistant id，
    // 历史组也会拿到它，故须确认本组确实含这条消息，否则历史气泡会冒出思考草稿且阶段块不再合并
    val running = runningMessageId != null && rounds.any { it.message.id == runningMessageId }
    val currentReasoningIds = remember(rounds) {
        rounds.mapNotNull { r ->
            r.message.id.takeIf { !r.message.reasoningContent.isNullOrBlank() }
        }.toSet()
    }
    LaunchedEffect(currentReasoningIds, running, thinkingDraft.isNotBlank()) {
        val added = currentReasoningIds - knownReasoningIds
        if (added.isNotEmpty() && draftReasoningOpen) {
            openReasoningIds = openReasoningIds + added.last()
            draftReasoningOpen = false
        } else if ((!running || thinkingDraft.isBlank()) && draftReasoningOpen && added.isEmpty()) {
            draftReasoningOpen = false
        }
        knownReasoningIds = currentReasoningIds
    }
    val target = run.actionTarget
    val localeConfig = androidx.compose.ui.platform.LocalConfiguration.current
    val timeFormat = remember(localeConfig) { java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()) }
    val timestamp = remember(run.anchorId, timeFormat) {
        run.messages.firstOrNull()?.createdAt?.let { timeFormat.format(java.util.Date(it)) }.orEmpty()
    }
    val meta = remember(rounds) { MessageGrouping.runMeta(run.messages) }
    val layout = remember(rounds, running) { RunBlocks.split(rounds, running = running) }
    // 本次任务写过/改过的文件：跑完后在最终回答下方列成卡片（按工具调用列表做 key，避免流式文本增量每 token 重算）
    val roundCalls = remember(rounds) { rounds.map { it.calls } }
    val outputs = remember(roundCalls) { RunOutputs.extract(roundCalls.flatten()) }
    val finalId = layout.finalRound?.message?.id
    // 聚合 meta（token/耗时按轮求和）默认收起，ℹ 点开才显示
    val metaText = if (appearance.showMessageMeta) {
        messageMetaLine(
            promptTokens = meta.promptTokens,
            completionTokens = meta.completionTokens,
            durationMs = meta.durationMs,
            firstTokenMs = meta.firstTokenMs,
            cachedTokens = meta.cachedTokens,
            cachedLabel = stringResource(R.string.msg_meta_cached),
            // M5′（1.21.22）：整组按最终轮注入条数标注。
            memoryLabel = if (injectedMemories > 0) {
                stringResource(R.string.msg_meta_memories, injectedMemories)
            } else {
                null
            }
        )
    } else null

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.Start
    ) {
        RunHeader(model = run.model, timestamp = timestamp, appearance = appearance)
        Spacer(modifier = Modifier.height(Spacing.xs))
        val spec = BubbleStyle.spec(BubbleSide.ASSISTANT, highlighted)
        // 方向 B（无底派）：整组去掉容器直接坐在背景上；高亮改 primary 10% 圆角底
        Column(
            modifier = Modifier
                .widthIn(max = BubbleStyle.ASSISTANT_MAX_WIDTH_DP.dp)
                .fillMaxWidth(spec.widthFraction ?: 1f)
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
            Column(modifier = Modifier.fillMaxWidth()) {
                // 单轮渲染：折叠块展开后与最终回答共用（占位符/叙述/工具行/附件）
                @Composable
                fun renderRound(
                    round: AssistantRound,
                    isFinal: Boolean,
                    skipNarration: Boolean = false,
                    skipCalls: Boolean = false
                ) {
                    if (!round.message.reasoningContent.isNullOrBlank()) {
                        val roundId = round.message.id
                        val isOpen = roundId in openReasoningIds
                        ReasoningBlock(
                            text = round.message.reasoningContent,
                            reasoningMs = round.message.reasoningMs,
                            stateKey = roundId,
                            expandedOverride = isOpen,
                            onToggle = {
                                openReasoningIds = if (isOpen) openReasoningIds - roundId else openReasoningIds + roundId
                            }
                        )
                        Spacer(modifier = Modifier.height(Spacing.sm))
                    }
                    // 中间轮叙述只作过程说明：行数上限兜住，防止整段贴代码把气泡撑到无限高
                    val narration = if (skipNarration) null else MessageGrouping.narrationText(round.message.content)
                    if (narration != null) {
                        val body: @Composable () -> Unit = {
                            if (isFinal) {
                                // 平滑输出开启时按平稳节奏显现 + 末尾渐显；关闭时 paced.text 就是原文
                                val paced = rememberPacedText(
                                    full = narration,
                                    streaming = round.message.id == runningMessageId
                                )
                                MarkdownText(
                                    markdown = paced.text,
                                    // 选择模式下关掉尾部渐隐，否则选中的文字会被淡化
                                    fadeTail = if (paced.revealing && !selecting) StreamPacer.FADE_CHARS else 0
                                )
                            } else {
                                Text(
                                    text = narration,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = BubbleStyle.NARRATION_MAX_LINES,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        if (selecting) {
                            // 复制完成即自动退出选择模式（经 ChatScreen 统一清除）
                            CopyExitsSelection(onCopied = { onSelectingChange(false) }) {
                                SelectionContainer { body() }
                            }
                        } else body()
                    }
                    val attachments = remember(round.message.attachmentsJson) {
                        decodeAttachments(round.message.attachmentsJson)
                    }
                    if (attachments.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(Spacing.sm))
                        MessageAttachments(attachments)
                    }
                    if (round.calls.isNotEmpty() && !skipCalls) {
                        Spacer(modifier = Modifier.height(Spacing.md))
                        ToolActivityContent(
                            calls = round.calls,
                            images = round.images,
                            runningTool = if (round.message.id == runningMessageId) runningTool else null
                        )
                    }
                }

                // 实时思考：后端只在轮末把 reasoningContent 落库，流式中的思考草稿挂在
                // state 上。位置放在已完成的过程块之后、最终回答之前——阅读顺序才是
                // 「先想、后答」，压在气泡顶部会让人以为思考发生在下一轮之前。
                // 该轮收尾后草稿清空，落库的思考块由 renderRound 接管。
                @Composable
                fun renderThinkingDraft() {
                    if (running && thinkingDraft.isNotBlank()) {
                        // 草稿逐 token 增长且不落库，只需展示尾部，故按长度截断后再交渲染
                        val draft = remember(thinkingDraft) {
                            if (thinkingDraft.length <= THINKING_DRAFT_TAIL_CHARS) {
                                thinkingDraft
                            } else {
                                val tail = thinkingDraft.takeLast(THINKING_DRAFT_TAIL_CHARS)
                                val newlineIdx = tail.indexOf('\n')
                                if (newlineIdx in 0..80 && newlineIdx + 1 < tail.length) {
                                    "…\n" + tail.substring(newlineIdx + 1)
                                } else {
                                    "…" + tail
                                }
                            }
                        }
                        ReasoningBlock(
                            text = draft,
                            reasoningMs = thinkingMs,
                            streaming = thinkingStreaming,
                            stateKey = "thinking-draft",
                            expandedOverride = draftReasoningOpen,
                            onToggle = { draftReasoningOpen = !draftReasoningOpen }
                        )
                        Spacer(modifier = Modifier.height(Spacing.sm))
                    }
                }

                // 任务进度条：常驻在执行过程块上方，且与折叠状态无关——
                // 一次 plan 的进展是「本任务做到哪了」，比逐条工具行更该先被看见。
                // 门控不看 running：跑完那一瞬 running 已转 false，但「已完成 6/6」的收尾态
                // 恰恰是用户要看的（R1/R2 修复）；步骤为空才整块退场。
                if (showTaskProgress && taskSteps.isNotEmpty()) {
                    TaskProgressRow(taskSteps)
                }

                if (layout.isPlain) {
                    // 没有中间轮（异常终止/单条回答）：沿用逐轮平铺
                    rounds.forEachIndexed { index, round ->
                        androidx.compose.runtime.key(round.message.id) {
                            if (index > 0) Spacer(modifier = Modifier.height(Spacing.md))
                            renderRound(round, isFinal = round.message.id == finalId)
                        }
                    }
                    // 实时思考就挂在这里：过程块读完后先看「还在想什么」，再看最终回答
                    renderThinkingDraft()
                    // 单轮 spawn_agent 也走这条分支，卡片不能漏
                    RenderSubAgentCards(cards, onKillSubAgent)
                } else {
                    val partitionedCards = remember(layout.blocks, cards) {
                        partitionSubAgentCardsByBlock(layout.blocks, cards)
                    }
                    layout.blocks.forEachIndexed { index, block ->
                        androidx.compose.runtime.key(block.index) {
                            if (index > 0) Spacer(modifier = Modifier.height(Spacing.sm))
                            ToolBlockSection(
                                block = block,
                                runningMessageId = runningMessageId,
                                runningTool = runningTool,
                                currentRound = currentRound,
                                maxRounds = maxRounds,
                                renderRound = { round, skipN, skipC ->
                                    renderRound(round, isFinal = false, skipNarration = skipN, skipCalls = skipC)
                                },
                                subAgentCards = partitionedCards.byBlockIndex[block.index].orEmpty(),
                                onKillSubAgent = onKillSubAgent
                            )
                        }
                    }
                    // 草稿落在过程块之后、最终回答之前
                    renderThinkingDraft()
                    // 已归属命令块的子代理卡片收在各自块内；此处仅兜底未命中任何块的卡片
                    RenderSubAgentCards(partitionedCards.unmatched, onKillSubAgent)
                    layout.finalRound?.let { finalRound ->
                        if (layout.blocks.isNotEmpty() || partitionedCards.unmatched.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(Spacing.md))
                        }
                        renderRound(finalRound, isFinal = true)
                        val runDone = runningMessageId == null ||
                            run.messages.none { it.id == runningMessageId }
                        if (runDone && outputs.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(Spacing.md))
                            OutputFilesCard(outputs)
                        }
                    }
                }
                // 中断态提示条（1.24.9）：整组最后一轮被落成 STATUS_INTERRUPTED 时显示，
                // 说明「上下文耗尽，任务未完成」并提供「继续」入口。
                if (rounds.lastOrNull()?.message?.status == STATUS_INTERRUPTED) {
                    Spacer(modifier = Modifier.height(Spacing.sm))
                    InterruptedNotice(onContinue = onContinue)
                }
                // 聚合 meta 默认收起（ℹ 展开）；整组跑完才出快捷操作行（流式中不出现）
                AssistantFooter(
                    metaKey = run.anchorId,
                    metaText = metaText,
                    // 双保险：即便调用方传了 id，也只在本组确实含这条运行中消息时才算「流式中」。
                    showActions = runningMessageId == null ||
                        run.messages.none { it.id == runningMessageId },
                    onCopy = onCopy,
                    onRegenerate = onRegenerate,
                    onSpeak = onSpeak,
                    onMore = { showMenu = true }
                )
            }
        }
    }

    if (showMenu) {
        MessageActionsSheet(
            showRegenerate = true,
            onCopy = { showMenu = false; onCopy() },
            onSelectCopy = { showMenu = false; onSelectingChange(true) },
            onRegenerate = { showMenu = false; onRegenerate() },
            onDelete = { showMenu = false; onDelete() },
            onDismiss = { showMenu = false },
            onSpeak = onSpeak?.let { speak -> { showMenu = false; speak() } },
            onBranch = onBranch?.let { branch -> { showMenu = false; branch() } },
            onFavorite = onFavorite?.let { favorite -> { showMenu = false; favorite() } },
            onWebView = onWebView?.let { web -> { showMenu = false; web() } },
            onQuote = onQuote?.let { quote -> { showMenu = false; quote() } }
        )
    }
}

/** 组气泡头部：一次提问只画一个头像 + 一条发送者/模型/时间。 */
@Composable
private fun RunHeader(model: String?, timestamp: String, appearance: ThemeSettings) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        RoleAvatar(role = ROLE_ASSISTANT)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs + 2.dp)
        ) {
            Text(
                text = "AI",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (appearance.showModelName && !model.isNullOrBlank()) {
                Text(
                    text = model,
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
}


/** 任务产出的文件清单：最终回答下方一张卡，点某个文件复制它的路径。 */
@Composable
internal fun OutputFilesCard(files: List<OutputFile>) {
    val context = LocalContext.current
    val copiedText = stringResource(R.string.runflow_outputs_copied)
    var visibleCount by remember(files) { mutableIntStateOf(RunOutputs.MAX_SHOWN.coerceAtMost(files.size)) }
    val shown = files.take(visibleCount)
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(Radius.lg),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.38f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(Spacing.md)) {
            Text(
                text = stringResource(R.string.runflow_outputs_title, files.size),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            shown.forEach { file ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clip(RoundedCornerShape(Radius.sm))
                        .clickable(role = Role.Button) {
                            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                as? android.content.ClipboardManager
                            clipboard?.setPrimaryClip(
                                android.content.ClipData.newPlainText("path", file.path)
                            )
                            android.widget.Toast.makeText(context, copiedText, android.widget.Toast.LENGTH_SHORT).show()
                        }
                        .padding(vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(Radius.sm)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Description,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(9.dp).size(19.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(Spacing.md))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = file.name,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (file.dir.isNotEmpty()) {
                            Text(
                                text = file.dir,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.outline,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Surface(
                        color = if (file.written) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            text = stringResource(
                                if (file.written) R.string.runflow_outputs_written else R.string.runflow_outputs_edited
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (file.written) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 4.dp)
                        )
                    }
                }
            }
            if (visibleCount < files.size) {
                Text(
                    text = stringResource(
                        R.string.runflow_outputs_more,
                        minOf(RunOutputs.PAGE_SIZE, files.size - visibleCount),
                        files.size - visibleCount
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(Radius.sm))
                        .clickable(role = Role.Button) {
                            visibleCount = RunOutputs.nextVisibleCount(files.size, visibleCount)
                        }
                        .padding(vertical = Spacing.xs)
                )
            }
        }
    }
}

/**
 * 实时任务进度条：一行「任务进度 · 第 x/y 步」+ 窗口内的步骤。
 *
 * 与 [OutputFilesCard] 的区别：那是「跑完之后留下了什么」，这是「跑到哪儿了」。
 * 数据源是会话级单一 TaskStateEntity，所以只在运行中的那组渲染（由调用方用 running 把关），
 * 空列表或已收尾时直接退场，不占任何高度。
 */
@Composable
private fun TaskProgressRow(steps: List<TaskStep>) {
    // 全部收尾时不再整块退场：用户要看到「6/6 完成」的收尾态。
    // 原来的 isFinished → return 是「执行着执行着进度条就没了」的直接触发点之一。
    if (steps.isEmpty()) return
    val finished = TaskProgress.isFinished(steps)
    // 收尾态只留一行结论（窗口此时恒为空，逐行列步骤没有意义）
    val visible = if (finished) emptyList() else TaskProgress.window(steps)
    // 折叠提示：窗口只保留当前步往后 VISIBLE_WINDOW 行，长计划里前面的步骤一行都不显示。
    // 不告知的话用户会看到「第 8/12 步」下面只有 4 行，判定进度没显示全（1.23.93 修）。
    val hiddenBefore = if (finished) 0 else TaskProgress.hiddenBefore(steps, visible)
    val hiddenAfter = if (finished) 0 else TaskProgress.hiddenAfter(steps, visible)
    val doneCount = TaskProgress.doneCount(steps)
    val issueCount = TaskProgress.issueCount(steps)
    // 中途状态却没有任何可列的行（窗口内全被折叠）时，标题仍要出，别让卡片凭空消失
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(Radius.md),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Spacing.xs)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                Icon(
                    imageVector = Icons.Default.Checklist,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = stringResource(
                        if (finished) R.string.taskprogress_title_done else R.string.taskprogress_title,
                        TaskProgress.currentOrdinal(steps),
                        steps.size
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            // 已完成 / 出错步骤折成计数：它们不逐行占高，但必须有一行说明，
            // 否则「总数 12 步、只看到 4 行」就是用户眼里的「展示不完全」。
            if (hiddenBefore > 0) {
                TaskProgressSummaryLine(
                    text = stringResource(
                        R.string.taskprogress_hidden_before,
                        doneCount,
                        hiddenBefore
                    )
                )
            }
            // 只铺窗口内的未完成步骤：已完成的由「第 x/y 步」计数代表，不再逐行占高
            visible.forEach { step ->
                val done = step.status == STEP_DONE
                val active = step.status == STEP_IN_PROGRESS
                val failed = step.status == STEP_FAILED || step.status == STEP_BLOCKED
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = when {
                            done -> Icons.Default.Check
                            active -> Icons.Default.PlayArrow
                            // failed/blocked 必须与「未开始」区分：旧实现三种状态共用
                            // RadioButtonUnchecked，第 2 步失败时用户看到的是一个和待办一样的空圈。
                            failed -> Icons.Default.ErrorOutline
                            else -> Icons.Default.RadioButtonUnchecked
                        },
                        contentDescription = null,
                        tint = when {
                            done -> MaterialTheme.colorScheme.onSurfaceVariant
                            active -> MaterialTheme.colorScheme.primary
                            failed -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.outline
                        },
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = step.desc,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (active) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            // 窗口之后还有步骤没显示：同样要一行计数兜底
            if (hiddenAfter > 0) {
                TaskProgressSummaryLine(
                    text = stringResource(R.string.taskprogress_hidden_after, hiddenAfter)
                )
            }
            // 有失败/受阻步骤时补一句：这类步骤不算 done，也不能被「还有 N 步」含糊带过
            if (issueCount > 0 && !finished) {
                TaskProgressSummaryLine(
                    text = stringResource(R.string.taskprogress_issue_count, issueCount),
                    error = true
                )
            }
        }
    }
}

/** 步骤条里的折叠/异常计数行：小一号、灰色，失败态用 error 色。 */
@Composable
private fun TaskProgressSummaryLine(text: String, error: Boolean = false) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = if (error) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.outline
        },
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}
