package com.mobileagent.ui.chat.components

import androidx.compose.runtime.setValue
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import com.mobileagent.R
import com.mobileagent.model.Attachment
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.model.decodeAttachments
import com.mobileagent.ui.chat.StepGrouping
import com.mobileagent.ui.chat.GroupLabels
import com.mobileagent.ui.chat.RunFold
import com.mobileagent.ui.chat.RunFoldLabels
import com.mobileagent.ui.chat.RunFoldPhase
import com.mobileagent.ui.chat.SubAgentCardRef
import com.mobileagent.ui.chat.StepInfo
import com.mobileagent.ui.chat.StepLabels
import com.mobileagent.ui.chat.ToolBlock
import com.mobileagent.ui.common.LocalImage
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing
import androidx.compose.material3.TextButton
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import com.mobileagent.ui.theme.LocalSemanticColors
import com.mobileagent.net.NativeToolAction
import com.mobileagent.net.NativeToolProgress
import com.mobileagent.net.NativeToolProgressPhase


/**
 * 工具执行过程的所有卡面（1.23.45 从 MessageBubble.kt 拆出）：
 * 折叠执行块、原生工具进度、步骤行汇总、子代理卡片。
 */

@Composable
internal fun NativeToolProgressContent(progress: NativeToolProgress) {
    val completed = progress.isFinished
    val failed = progress.isFailed
    val title = when (progress.phase) {
        NativeToolProgressPhase.THINKING_COMPLETE -> stringResource(
            R.string.msg_native_tool_step_done,
            (progress.step ?: 0) + 1
        )
        NativeToolProgressPhase.STARTED -> when (progress.action) {
            NativeToolAction.SEARCH -> stringResource(R.string.msg_native_tool_searching)
            NativeToolAction.OPEN_PAGE -> stringResource(R.string.msg_native_tool_opening)
            NativeToolAction.FIND_IN_PAGE -> stringResource(R.string.msg_native_tool_finding)
            NativeToolAction.READ_LINK -> stringResource(R.string.msg_native_tool_reading)
            else -> stringResource(R.string.msg_native_tool_running)
        }
        NativeToolProgressPhase.COMPLETED -> if (failed) {
            stringResource(R.string.msg_native_tool_failed, progress.errorCode ?: "unknown")
        } else if (progress.resultCount != null) {
            stringResource(R.string.msg_native_tool_sources, progress.resultCount)
        } else {
            stringResource(R.string.msg_native_tool_completed)
        }
        else -> stringResource(R.string.msg_native_tool_running)
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(Radius.md),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            if (!completed && !failed) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            } else {
                Icon(
                    imageVector = if (failed) Icons.Default.ErrorOutline else Icons.Default.Check,
                    contentDescription = null,
                    tint = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                )
                progress.target?.takeIf { it.isNotBlank() }?.let { target ->
                    Text(
                        text = target,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                progress.pageTitle?.takeIf { it.isNotBlank() }?.let { pageTitle ->
                    Text(
                        text = pageTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}


/** 工具调用内容：方向 B 后自带 surfaceContainerHigh 面板（折叠块展开态内嵌时同样生效）。 */
@Composable
internal fun ToolActivityContent(
    calls: List<ToolCallEntity>,
    images: List<List<Attachment>>,
    runningTool: String?
) {
    var expandedIndex by remember { mutableIntStateOf(-1) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(Radius.md),
        modifier = Modifier.fillMaxWidth()
    ) {
    Column(modifier = Modifier.fillMaxWidth().padding(Spacing.sm)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (runningTool != null) stringResource(R.string.msg_tool_running) else stringResource(R.string.msg_tool_calls, calls.size),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            if (runningTool != null) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            } else {
                Text(
                    text = "${calls.sumOf { it.elapsedMs }}ms",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        }

        if (runningTool != null) {
            Spacer(modifier = Modifier.height(Spacing.xs))
            Text(
                text = runningTool,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.primary
            )
        }

        // 语义标题/展开详情的文案模板在这里取好传进去，StepInfo 本身不依赖 Compose
        val labels = stepLabels()

        val groupLabels = groupLabels()
        // 展开的合并行（用其首条调用的序号标识）；与单步的 expandedIndex 互不影响
        var expandedGroup by remember { mutableIntStateOf(-1) }

        // 单步一行：与之前的渲染完全一致，只多一个左缩进（合并行展开后的子步骤缩进显示）
        @Composable
        fun StepRowItem(index: Int, call: ToolCallEntity, indent: Dp) {
            val expanded = expandedIndex == index
            // 语义标题（「写入: /path」）比裸工具名信息密度高；spawn_agent 有专属文案
            val title = if (call.name == "spawn_agent") {
                stringResource(R.string.subcard_title)
            } else {
                remember(call.name, call.argsJson, labels) {
                    StepInfo.titleFor(call.name, call.argsJson, labels)
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .padding(start = indent)
                    .clip(RoundedCornerShape(Radius.sm))
                    .clickable(role = Role.Button) { expandedIndex = if (expanded) -1 else index }
                    .padding(vertical = Spacing.xs),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 图标已按工具类型区分，成败改用底色/图标着色表达
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(
                            if (call.ok) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
                            } else {
                                MaterialTheme.colorScheme.error.copy(alpha = 0.15f)
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = stepIcon(StepInfo.iconKeyFor(call.name)),
                        contentDescription = null,
                        tint = if (call.ok) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.size(12.dp)
                    )
                }

                Spacer(modifier = Modifier.width(Spacing.sm))

                Text(
                    text = title,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "${call.elapsedMs}ms",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }

            // 失败调用未展开时也要看得见错在哪：标题行下方给一行错误摘要（≤2 行），
            // 展开后由详情里的 error 段完整展示，不重复。
            val errorHeadline = remember(call.ok, call.resultText) {
                if (call.ok) null else StepInfo.errorHeadline(call.resultText)
            }
            if (!expanded && errorHeadline != null) {
                Text(
                    text = errorHeadline,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 28.dp + indent, bottom = Spacing.xs)
                        .clip(RoundedCornerShape(Radius.sm))
                        .background(MaterialTheme.colorScheme.errorContainer)
                        .padding(horizontal = Spacing.sm, vertical = Spacing.xs)
                )
            }

            images.getOrNull(index).orEmpty().forEach { image ->
                LocalImage(
                    path = image.path,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 28.dp + indent, top = 2.dp, bottom = Spacing.xs)
                        .heightIn(max = 220.dp)
                        .clip(RoundedCornerShape(Radius.sm)),
                    contentScale = ContentScale.Fit
                )
            }

            AnimatedVisibility(visible = expanded) {
                // 正常参数/返回共享一层中性详情面板；错误独立使用 errorContainer，避免与成功输出混读。
                val detail = remember(call.argsJson, call.resultText, call.ok, labels) {
                    StepInfo.detailOf(call.argsJson, call.resultText, call.ok, labels)
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 28.dp + indent, bottom = Spacing.xs)
                ) {
                    val paramsText = detail.params
                    val resultText = detail.result
                    if (paramsText != null || resultText != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(Radius.sm),
                            border = BorderStroke(
                                1.dp,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(Spacing.sm)) {
                                if (paramsText != null) {
                                    Text(
                                        text = labels.params,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Text(
                                        text = paramsText,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.sm)
                                    )
                                }
                                if (resultText != null) {
                                    Text(
                                        text = labels.result,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Text(
                                        text = resultText,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }
                    }
                    val errorText = detail.error
                    if (errorText != null) {
                        Spacer(modifier = Modifier.height(Spacing.xs))
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            shape = RoundedCornerShape(Radius.sm),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(Spacing.sm)) {
                                Text(
                                    text = stringResource(R.string.stepcard_detail_error),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Text(
                                    text = errorText,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
            }
        }

        // 相邻同类步骤合并成一行（读取了 5 个文件 / 运行了 3 条命令），点开才看每一步
        val groupedSteps = remember(calls) { StepGrouping.group(calls) }
        groupedSteps.forEach { group ->
            if (!group.isMerged) {
                val item = group.items.first()
                StepRowItem(item.index, item.value, 0.dp)
            } else {
                val firstIndex = group.items.first().index
                val open = expandedGroup == firstIndex
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(Radius.sm))
                        .clickable(role = Role.Button) { expandedGroup = if (open) -1 else firstIndex }
                        .padding(vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(20.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = stepIcon(group.kind),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(12.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(Spacing.sm))
                    Text(
                        text = StepGrouping.title(group.kind, group.items.size, groupLabels).orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "${group.elapsedMs}ms",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                    Icon(
                        imageVector = if (open) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.size(16.dp)
                    )
                }
                AnimatedVisibility(visible = open) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        group.items.forEach { StepRowItem(it.index, it.value, 16.dp) }
                    }
                }
            }
        }

    }
}
}


/**
 * 运行秒表：sleep/编译期间界面没有任何变化，靠这一行数字证明「还活着」。
 *
 * 单独抽成 composable，是为了把「每秒读一次秒数」的 state 读取锁在这行 Text 内。
 * 原来秒数在 ToolBlockSection 里 inline 的 Row lambda 中读取，重组作用域会扩到整块，
 * 展开着的工具明细（可能几十条步骤）也跟着每秒重算一遍。
 */
@Composable
private fun RunningElapsedTicker(active: Boolean) {
    // key 取 active：重新进入运行态时归零，与原实现「每次开跑从头计时」一致
    var sec by remember(active) { mutableIntStateOf(0) }
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        // active 转 false 时本 effect 整体取消，下面的无限循环随之结束，无需再判退出条件
        while (true) {
            delay(1000)
            sec++
        }
    }
    Text(
        text = stringResource(R.string.runfold_running_elapsed, sec),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.outline,
        maxLines = 1
    )
}

/** 一个折叠的执行块：一行摘要 + 点开后的逐条执行过程。 */
@Composable
internal fun ToolBlockSection(
    block: ToolBlock,
    runningMessageId: Long?,
    runningTool: String?,
    currentRound: Int,
    maxRounds: Int,
    renderRound: @Composable (AssistantRound, Boolean, Boolean) -> Unit,
    subAgentCards: List<SubAgentCardRef> = emptyList(),
    onKillSubAgent: ((Long) -> Unit)? = null
) {
    val blockKey = block.index to (block.rounds.firstOrNull()?.message?.id ?: 0L)
    // 展开状态三态：null = 用户没手动干预过，跟随运行态（运行中自动展开、结束后自动收起）；
    // 非 null = 用户点过，此后以用户选择为准。块一旦 settled 就不再回 RUNNING，
    // 所以「跟随」不会在轮次边界来回翻转；用户手动展开也不会被收尾自动收掉。
    var userChoice by remember(blockKey) { mutableStateOf<Boolean?>(null) }
    // 本块是否已定格：对同一条 runningMessageId 单调前进，避免轮次结束时闪烁。
    var settled by remember(blockKey) { mutableStateOf(false) }
    var everRunning by remember(blockKey) { mutableStateOf(false) }
    var lastRunningMsgId by remember(blockKey) { mutableStateOf<Long?>(null) }
    val rawRunning = runningMessageId != null &&
        block.rounds.any { it.message.id == runningMessageId }
    // 同一 ToolBlock 合并多轮无叙述中间步骤时，上一轮结束后 runningMessageId 会切到新轮次；
    // 若沿用旧的 settled=true，后续所有新轮都会被锁死在折叠态，直到最终回复才露出来。
    LaunchedEffect(rawRunning, runningMessageId) {
        if (rawRunning) {
            everRunning = true
            if (runningMessageId != lastRunningMsgId) {
                settled = false
                lastRunningMsgId = runningMessageId
            }
        } else if (everRunning) {
            settled = true
        }
    }
    val phase = RunFold.phase(rawRunning, settled)
    val showDetail = RunFold.showDetail(userChoice ?: false)
    val labels = RunFoldLabels(
        runningTitle = stringResource(R.string.runfold_title_steps),
        runningStats = stringResource(R.string.runfold_sub_stats),
        runningNow = stringResource(R.string.runfold_sub_running),
        doneTitle = stringResource(R.string.runfold_title_done),
        allOk = stringResource(R.string.runfold_stat_all_ok),
        failed = stringResource(R.string.runfold_stat_failed),
        thinkingTotal = stringResource(R.string.runfold_sub_thinking)
    )
    // 阶段块收尾后，标题直接说做了什么（读取了 3 个文件 · 运行了 2 条命令），而不是笼统的「执行过程」
    val groupLabels = groupLabels()
    val failedCount = block.calls.count { !it.ok }
    val stageTitle = if (phase == RunFoldPhase.DONE) {
        StepGrouping.summary(block.calls, groupLabels)?.let { summary ->
            if (failedCount > 0) summary + " · " + labels.failed.format(failedCount) else summary
        }
    } else {
        null
    }
    val baseTitle = stageTitle ?: RunFold.title(block, phase, currentRound, maxRounds, runningTool, labels)
    val hasRunningSubAgents = subAgentCards.any { card ->
        when (card) {
            is SubAgentCardRef.Single -> card.run.state == com.mobileagent.agent.SubAgentState.RUNNING
            is SubAgentCardRef.Team -> card.members.any { it.state == com.mobileagent.agent.SubAgentState.RUNNING }
        }
    }
    val totalSubAgents = subAgentCards.sumOf { card ->
        when (card) {
            is SubAgentCardRef.Single -> 1
            is SubAgentCardRef.Team -> card.members.size
        }
    }
    val subAgentSuffix = if (phase == RunFoldPhase.DONE && totalSubAgents > 0) {
        stringResource(R.string.subcard_group_summary, totalSubAgents)
    } else {
        null
    }
    val title = if (subAgentSuffix != null) "$baseTitle · $subAgentSuffix" else baseTitle
    val subLine = RunFold.subtitle(block, phase, labels)

    if (block.calls.isEmpty() && phase == RunFoldPhase.DONE && totalSubAgents == 0) {
        // 无工具调用的中间过渡轮（例如 NUDGE_RETRY 阶段汇报）：按时间序直接展示其思考与叙述，不画「0 次工具」空折叠栏
        Column(modifier = Modifier.fillMaxWidth()) {
            block.rounds.forEachIndexed { idx, round ->
                if (idx > 0) Spacer(modifier = Modifier.height(Spacing.sm))
                renderRound(round, false, true)
            }
        }
        return
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        // 阶段首轮的叙述直接露在折叠头上方：先说明要做什么，再看这一组步骤
        block.leadNarration?.let { lead ->
            Text(
                text = lead,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = BubbleStyle.NARRATION_MAX_LINES,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.xs)
            )
        }
        val scheme = MaterialTheme.colorScheme
        val semantic = LocalSemanticColors.current
        val clipboard = LocalClipboardManager.current
        var onlyFailed by remember(blockKey) { mutableStateOf(false) }
        val accentColor = when {
            phase == RunFoldPhase.RUNNING -> scheme.primary
            failedCount > 0 -> scheme.error
            else -> semantic.success
        }
        val (pillBg, pillFg, pillText) = when {
            phase == RunFoldPhase.RUNNING -> Triple(
                scheme.primaryContainer,
                scheme.primary,
                stringResource(R.string.runfold_badge_running)
            )
            failedCount > 0 -> Triple(
                scheme.errorContainer,
                scheme.error,
                stringResource(R.string.runfold_badge_failed, failedCount)
            )
            else -> Triple(
                semantic.successContainer,
                semantic.success,
                stringResource(R.string.runfold_badge_done)
            )
        }

        Surface(
            color = scheme.surfaceContainerLow,
            shape = RoundedCornerShape(Radius.md),
            border = BorderStroke(1.dp, accentColor.copy(alpha = 0.32f)),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.md))
                .clickable(role = Role.Button) {
                    userChoice = !showDetail
                }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp)
                ) {
                    if (phase == RunFoldPhase.RUNNING) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 2.dp,
                            color = accentColor
                        )
                    } else {
                        Icon(
                            imageVector = if (failedCount > 0) Icons.Default.ErrorOutline else Icons.Default.Check,
                            contentDescription = null,
                            tint = accentColor,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (phase == RunFoldPhase.RUNNING) {
                        // 运行秒表：数字每秒自增，证明任务没卡死（长时间 sleep/编译时唯一的变化点）
                        RunningElapsedTicker(active = rawRunning)
                    }
                    Surface(
                        color = pillBg,
                        contentColor = pillFg,
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            text = pillText,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                        )
                    }
                    Icon(
                        imageVector = if (showDetail) {
                            Icons.Default.KeyboardArrowUp
                        } else {
                            Icons.Default.KeyboardArrowDown
                        },
                        contentDescription = stringResource(
                            if (showDetail) R.string.runfold_collapse_cd else R.string.runfold_expand_cd
                        ),
                        tint = scheme.outline,
                        modifier = Modifier.size(16.dp)
                    )
                }
                // 副行：仅运行态存在，原地刷新「已 N 步 · 工具 K 次 · 成败」，换步骤只改这一行
                if (!subLine.isNullOrBlank()) {
                    Text(
                        text = subLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().padding(start = 21.dp)
                    )
                }
            }
        }
        AnimatedVisibility(visible = showDetail) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = Spacing.xs)
            ) {
                if (block.hasInnerNarration) {
                    // 明细里夹着叙述：逐轮展开，保持「叙述 → 步骤」的先后
                    block.rounds.forEachIndexed { index, round ->
                        if (index > 0) Spacer(modifier = Modifier.height(Spacing.md))
                        renderRound(round, index == 0 && block.surfaceNarration, false)
                    }
                } else {
                    // 没有夹层叙述：思考/附件按轮列出，整块工具调用并成一个面板（相邻同类步骤会再合并）
                    block.rounds.forEach { round ->
                        val hasPreface = remember(round.message.reasoningContent, round.message.attachmentsJson) {
                            !round.message.reasoningContent.isNullOrBlank() ||
                                decodeAttachments(round.message.attachmentsJson).isNotEmpty()
                        }
                        if (hasPreface) {
                            renderRound(round, true, true)
                            Spacer(modifier = Modifier.height(Spacing.sm))
                        }
                    }
                    if (block.calls.isNotEmpty()) {
                        if (failedCount > 0) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.xs),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Surface(
                                        color = if (!onlyFailed) scheme.primaryContainer else scheme.surfaceVariant,
                                        contentColor = if (!onlyFailed) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
                                        shape = RoundedCornerShape(Radius.sm),
                                        modifier = Modifier.clip(RoundedCornerShape(Radius.sm)).clickable { onlyFailed = false }
                                    ) {
                                        Text(
                                            text = stringResource(R.string.runfold_filter_all, block.calls.size),
                                            style = MaterialTheme.typography.labelSmall,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                    Surface(
                                        color = if (onlyFailed) scheme.errorContainer else scheme.surfaceVariant,
                                        contentColor = if (onlyFailed) scheme.error else scheme.onSurfaceVariant,
                                        shape = RoundedCornerShape(Radius.sm),
                                        modifier = Modifier.clip(RoundedCornerShape(Radius.sm)).clickable { onlyFailed = true }
                                    ) {
                                        Text(
                                            text = stringResource(R.string.runfold_filter_failed, failedCount),
                                            style = MaterialTheme.typography.labelSmall,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                                TextButton(onClick = {
                                    val failedText = block.calls
                                        .filter { !it.ok }
                                        .joinToString("\n\n") { call ->
                                            "[${call.name}] ${call.argsJson.take(240)}\n${call.resultText.take(600)}"
                                        }
                                    if (failedText.isNotBlank()) {
                                        clipboard.setText(AnnotatedString(failedText))
                                    }
                                }) {
                                    Text(
                                        text = stringResource(R.string.runfold_copy_errors),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = scheme.error
                                    )
                                }
                            }
                        }
                        val displayedCalls = if (onlyFailed && failedCount > 0) {
                            block.calls.filter { !it.ok }
                        } else {
                            block.calls
                        }
                        ToolActivityContent(
                            calls = displayedCalls,
                            images = block.images,
                            runningTool = if (rawRunning) runningTool else null
                        )
                    }
                }
                if (subAgentCards.isNotEmpty() && !hasRunningSubAgents) {
                    RenderSubAgentCards(
                        cards = subAgentCards,
                        onKillSubAgent = onKillSubAgent,
                        embeddedInBlock = true
                    )
                }
            }
        }
        // 子代理运行中紧贴发起命令下方保持可见（可看实时进度与终止按钮）；全部结束后自动收进上方折叠明细。
        if (subAgentCards.isNotEmpty() && hasRunningSubAgents) {
            RenderSubAgentCards(
                cards = subAgentCards,
                onKillSubAgent = onKillSubAgent,
                embeddedInBlock = true
            )
        }
    }
}

@Composable
internal fun groupLabels(): GroupLabels = GroupLabels(
    read = stringResource(R.string.runflow_group_read),
    write = stringResource(R.string.runflow_group_write),
    edit = stringResource(R.string.runflow_group_edit),
    list = stringResource(R.string.runflow_group_list),
    search = stringResource(R.string.runflow_group_search),
    shell = stringResource(R.string.runflow_group_shell),
    web = stringResource(R.string.runflow_group_web)
)


@Composable
internal fun stepLabels(): StepLabels = StepLabels(
    write = stringResource(R.string.stepcard_tool_write),
    read = stringResource(R.string.stepcard_tool_read),
    edit = stringResource(R.string.stepcard_tool_edit),
    list = stringResource(R.string.stepcard_tool_list),
    delete = stringResource(R.string.stepcard_tool_delete),
    create = stringResource(R.string.stepcard_tool_create),
    search = stringResource(R.string.stepcard_tool_search),
    shell = stringResource(R.string.stepcard_tool_shell),
    web = stringResource(R.string.stepcard_tool_web),
    params = stringResource(R.string.stepcard_detail_params),
    result = stringResource(R.string.stepcard_detail_result)
)

/** 语义图标键 → Material 图标（映射放在界面层，StepInfo 保持无 Compose 依赖）。 */
internal fun stepIcon(key: String): ImageVector = when (key) {
    "file" -> Icons.AutoMirrored.Filled.NoteAdd
    "read" -> Icons.Default.Description
    "edit" -> Icons.Default.Edit
    "list" -> Icons.AutoMirrored.Filled.List
    "delete" -> Icons.Default.Delete
    "create" -> Icons.Default.CreateNewFolder
    "search" -> Icons.Default.Search
    "shell" -> Icons.Default.Terminal
    "web" -> Icons.Default.Language
    else -> Icons.Default.Build
}

/**
 * 渲染一条消息派出的子代理卡片。
 *
 * 位置由调用方决定（单条路径在工具行后，合并路径在执行过程块后、最终回答前），
 * 这里只负责间距与两种卡的分发。卡片一律恒折叠，高度可预期，不会把下方内容顶出视口。
 */
@Composable
internal fun RenderSubAgentCards(
    cards: List<SubAgentCardRef>,
    onKillSubAgent: ((Long) -> Unit)?,
    embeddedInBlock: Boolean = false
) {
    if (cards.isEmpty()) return
    val allFinished = cards.none { card ->
        when (card) {
            is SubAgentCardRef.Single -> card.run.state == com.mobileagent.agent.SubAgentState.RUNNING
            is SubAgentCardRef.Team -> card.members.any { it.state == com.mobileagent.agent.SubAgentState.RUNNING }
        }
    }
    val groupKey = cards.map { card ->
        when (card) {
            is SubAgentCardRef.Single -> "s:${card.run.id}"
            is SubAgentCardRef.Team -> "t:${card.teamId}"
        }
    }
    var userExpanded by remember(groupKey) { mutableStateOf<Boolean?>(null) }
    // 嵌在命令折叠块内时，由外层命令块统一控制展开/收起，避免再套一层二次折叠。
    val expanded = if (embeddedInBlock) true else (userExpanded ?: !allFinished)

    if (allFinished && !embeddedInBlock) {
        val totalAgents = cards.sumOf { card ->
            when (card) {
                is SubAgentCardRef.Single -> 1
                is SubAgentCardRef.Team -> card.members.size
            }
        }
        val failedCount = cards.sumOf { card ->
            when (card) {
                is SubAgentCardRef.Single -> if (card.run.state == com.mobileagent.agent.SubAgentState.ERROR) 1 else 0
                is SubAgentCardRef.Team -> card.members.count { it.state == com.mobileagent.agent.SubAgentState.ERROR }
            }
        }
        val budgetStoppedCount = cards.sumOf { card ->
            when (card) {
                is SubAgentCardRef.Single -> if (card.run.state == com.mobileagent.agent.SubAgentState.BUDGET_STOPPED) 1 else 0
                is SubAgentCardRef.Team -> card.members.count { it.state == com.mobileagent.agent.SubAgentState.BUDGET_STOPPED }
            }
        }
        val canceledCount = cards.sumOf { card ->
            when (card) {
                is SubAgentCardRef.Single -> if (card.run.state == com.mobileagent.agent.SubAgentState.CANCELED) 1 else 0
                is SubAgentCardRef.Team -> card.members.count { it.state == com.mobileagent.agent.SubAgentState.CANCELED }
            }
        }
        val statusParts = buildList {
            if (failedCount > 0) add(stringResource(R.string.subcard_group_failed, failedCount))
            if (budgetStoppedCount > 0) add(stringResource(R.string.subcard_group_budget_stopped, budgetStoppedCount))
            if (canceledCount > 0) add(stringResource(R.string.subcard_group_canceled, canceledCount))
            if (isEmpty()) add(stringResource(R.string.subcard_group_done))
        }
        val label = stringResource(R.string.subcard_group_summary, totalAgents) +
            " · " + statusParts.joinToString(" · ")
        Spacer(modifier = Modifier.height(Spacing.sm))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { userExpanded = !expanded }
                .padding(horizontal = Spacing.sm, vertical = Spacing.xs)
        ) {
            Text(
                text = if (expanded) "▾ $label" else "▸ $label",
                style = MaterialTheme.typography.labelMedium,
                color = if (failedCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = stringResource(
                    if (expanded) R.string.subcard_group_collapse else R.string.subcard_group_expand
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline
            )
        }
    }

    if (expanded) {
        cards.forEach { card ->
            val cardKey = when (card) {
                is SubAgentCardRef.Single -> "s:${card.run.id}"
                is SubAgentCardRef.Team -> "t:${card.title}:${card.members.firstOrNull()?.id ?: 0L}"
            }
            androidx.compose.runtime.key(cardKey) {
                Spacer(modifier = Modifier.height(Spacing.sm))
                when (card) {
                    is SubAgentCardRef.Single -> SubAgentLiveCard(
                        run = card.run,
                        onKill = onKillSubAgent?.let { kill -> { kill(card.run.id) } },
                        defaultExpanded = allFinished
                    )
                    is SubAgentCardRef.Team -> TeamLiveCard(
                        title = card.title,
                        members = card.members,
                        defaultExpanded = allFinished
                    )
                }
            }
        }
    }
}

