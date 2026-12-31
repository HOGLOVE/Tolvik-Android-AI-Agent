package com.mobileagent.ui.chat

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import com.mobileagent.R
import com.mobileagent.agent.SubAgentRun
import com.mobileagent.agent.SubAgentState
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ThemeSettings
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.net.decodeWireToolCalls
import com.mobileagent.ui.chat.components.AssistantRound
import com.mobileagent.ui.chat.components.AssistantRunBubble
import com.mobileagent.ui.chat.components.MessageBubble
import com.mobileagent.ui.chat.components.RunningIndicator
import com.mobileagent.ui.chat.components.SubAgentLiveCard
import com.mobileagent.ui.chat.components.TeamLiveCard
import com.mobileagent.ui.common.fadingTopEdge
import com.mobileagent.ui.theme.Spacing

/**
 * 聊天消息流列表（从 [ChatScreen] 抽出）：消息气泡渲染、合并助手轮次渲染、孤儿卡片与运行指示器。
 */
@Composable
internal fun ChatMessageList(
    state: ChatUiState,
    theme: ThemeSettings,
    displayItems: List<ChatItem>,
    toolCallsByMessage: Map<Long, List<ToolCallEntity>>,
    toolMessages: Map<String, MessageEntity>,
    subAgentRuns: List<SubAgentRun>,
    orphanCards: List<SubAgentCardRef>,
    listState: LazyListState,
    smoothStream: Boolean,
    streamTick: MutableIntState,
    hasEarlier: Boolean,
    totalMessages: Int,
    showRunningIndicator: Boolean,
    highlightedId: Long?,
    selectedMessageId: Long?,
    bottomSlackPx: Int,
    onSelectMessageChange: (Long?) -> Unit,
    onExitSelection: () -> Unit,
    onEditMessageRequest: (Long) -> Unit,
    onRecordPrependAnchor: (Pair<Int, Int>) -> Unit,
    actions: ChatActions
) {
    // 聊天字号：只缩放聊天区文字，不影响输入框与其他页面
    val density = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides Density(
            density = density.density,
            fontScale = density.fontScale * theme.chatFontScale
        )
    ) {
        val lastAssistantMessageId = remember(state.messages) {
            MessageGrouping.activeTrailingAssistant(state.messages)?.id
        }
        val renderBubble: @Composable (MessageEntity) -> Unit = { message ->
            val calls = remember(message.id, message.role, toolCallsByMessage) {
                if (message.role == ROLE_ASSISTANT) {
                    toolCallsByMessage[message.id].orEmpty()
                } else {
                    emptyList()
                }
            }
            val images = remember(message.id, message.toolCallsJson, calls, toolMessages) {
                if (calls.isEmpty()) {
                    emptyList()
                } else {
                    toolCallImages(
                        decodeWireToolCalls(message.toolCallsJson).map { it.id },
                        toolMessages
                    )
                }
            }
            MessageBubble(
                message = message,
                toolCalls = calls,
                toolImages = images,
                appearance = theme,
                runningTool = if (message.id == lastAssistantMessageId) state.runningTool else null,
                nativeToolProgress = if (message.id == lastAssistantMessageId) state.nativeToolProgress else null,
                runningMessageId = if (state.running && message.id == lastAssistantMessageId) message.id else null,
                cards = remember(subAgentRuns, message.id) { subAgentRuns.cardsFor(message.id) },
                onKillSubAgent = actions.onKillSubAgent,
                highlighted = message.id == highlightedId,
                onCopy = { actions.onCopyMessage(message) },
                onDelete = { actions.onDeleteMessage(message) },
                onRegenerate = { actions.onRegenerate(message) },
                onSpeak = if (message.role == ROLE_ASSISTANT) {
                    { actions.onSpeakMessage(message) }
                } else {
                    null
                },
                onEdit = { onEditMessageRequest(message.id) },
                onShare = { actions.onShareMessage(message) },
                onBranch = { actions.onBranchMessage(message) },
                onFavorite = { actions.onFavoriteMessage(message) },
                onWebView = { actions.onWebViewMessage(message) },
                onQuote = { actions.onQuoteMessage(message) },
                injectedMemories = state.injectedMemoryCounts[message.id] ?: 0,
                selecting = selectedMessageId == message.id,
                onSelectingChange = { active ->
                    if (active) {
                        onSelectMessageChange(message.id)
                    } else if (selectedMessageId == message.id) {
                        onSelectMessageChange(null)
                    }
                },
                onContinue = { actions.onResumeInterrupted(message.sessionId) }
            )
        }
        val renderItem: @Composable (ChatItem) -> Unit = { item ->
            when (item) {
                is UserItem -> renderBubble(item.message)
                is AssistantRun -> if (item.isSingle) {
                    renderBubble(item.messages.first())
                } else {
                    val target = item.actionTarget
                    val rounds = remember(item, toolCallsByMessage, toolMessages) {
                        item.messages.map { message ->
                            val calls = toolCallsByMessage[message.id].orEmpty()
                            val images = if (calls.isEmpty()) {
                                emptyList()
                            } else {
                                toolCallImages(
                                    decodeWireToolCalls(message.toolCallsJson).map { it.id },
                                    toolMessages
                                )
                            }
                            AssistantRound(message, calls, images)
                        }
                    }
                    val isLastGroup = item.messages.any { it.id == lastAssistantMessageId }
                    AssistantRunBubble(
                        run = item,
                        rounds = rounds,
                        appearance = theme,
                        showTaskProgress = theme.showTaskProgress,
                        runningMessageId = if (state.running && isLastGroup) lastAssistantMessageId else null,
                        runningTool = if (isLastGroup) state.runningTool else null,
                        currentRound = if (isLastGroup) state.currentRound else 0,
                        maxRounds = state.maxRounds,
                        taskSteps = if (isLastGroup) state.taskSteps else emptyList(),
                        thinkingDraft = if (isLastGroup) state.thinkingDraft else "",
                        thinkingMs = if (isLastGroup) state.thinkingMs else null,
                        thinkingStreaming = isLastGroup && state.thinkingStreaming,
                        highlighted = item.containsId(highlightedId ?: -1L),
                        onCopy = { actions.onCopyMessage(target) },
                        onDelete = { actions.onDeleteMessage(target) },
                        onRegenerate = { actions.onRegenerate(target) },
                        onSpeak = { actions.onSpeakMessage(target) },
                        onBranch = { actions.onBranchMessage(target) },
                        onFavorite = { actions.onFavoriteMessage(target) },
                        onWebView = { actions.onWebViewMessage(target) },
                        onQuote = { actions.onQuoteMessage(target) },
                        injectedMemories = state.injectedMemoryCounts[target.id] ?: 0,
                        cards = remember(subAgentRuns, item.anchorId, item.messages.size, item.messages.lastOrNull()?.id) {
                            subAgentRuns.cardsForAll(item.messages.map { it.id })
                        },
                        onKillSubAgent = actions.onKillSubAgent,
                        selecting = selectedMessageId == item.anchorId,
                        onSelectingChange = { active ->
                            if (active) {
                                onSelectMessageChange(item.anchorId)
                            } else if (selectedMessageId == item.anchorId) {
                                onSelectMessageChange(null)
                            }
                        },
                        onContinue = { actions.onResumeInterrupted(target.sessionId) }
                    )
                }
            }
        }
        CompositionLocalProvider(LocalStreamTick provides streamTick) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (smoothStream) Modifier.fadingTopEdge(Spacing.lg) else Modifier)
                    .then(
                        if (selectedMessageId != null) {
                            Modifier.exitSelectionOnOutsideTap(
                                listState = listState,
                                horizontalPaddingPx = bottomSlackPx.toFloat(),
                                onExit = onExitSelection
                            )
                        } else {
                            Modifier
                        }
                    ),
                contentPadding = PaddingValues(
                    horizontal = Spacing.lg,
                    vertical = Spacing.md
                ),
                verticalArrangement = Arrangement.spacedBy(Spacing.md)
            ) {
                if (hasEarlier) {
                    item(key = "load-earlier") {
                        TextButton(
                            onClick = {
                                onRecordPrependAnchor(
                                    listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                                )
                                actions.onLoadEarlier()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.chat_load_earlier, totalMessages))
                        }
                    }
                }
                items(
                    items = displayItems,
                    key = { it.key },
                    contentType = { item ->
                        when (item) {
                            is UserItem -> "user"
                            is AssistantRun -> if (item.messages.size > 1) "assistant_multi" else "assistant_single"
                        }
                    }
                ) { item ->
                    renderItem(item)
                }
                orphanCards.forEach { card ->
                    item(key = card.listKey()) {
                        when (card) {
                            is SubAgentCardRef.Single -> SubAgentLiveCard(
                                run = card.run,
                                onKill = if (card.run.state == SubAgentState.RUNNING) {
                                    { actions.onKillSubAgent(card.run.id) }
                                } else {
                                    null
                                }
                            )
                            is SubAgentCardRef.Team -> TeamLiveCard(
                                title = card.title,
                                members = card.members
                            )
                        }
                    }
                }
                if (showRunningIndicator) {
                    item(key = "running-indicator") {
                        RunningIndicator(
                            state.currentRound,
                            state.maxRounds,
                            state.runningTool
                        )
                    }
                }
            }
        }
    }
}

/**
 * 在聊天内容区与顶栏旁路观察手势，不消费事件，不影响 LazyColumn 滚动或子控件点击。
 * 手指按下时立即递增信号，由 Composer 决定是否收起；不等待整段滚动结束。
 */
internal fun Modifier.observeOutsideComposerInteractions(
    enabled: Boolean,
    interactionSignal: MutableIntState
): Modifier {
    if (!enabled) return this
    return pointerInput(enabled, interactionSignal) {
        awaitEachGesture {
            awaitFirstDown(
                requireUnconsumed = false,
                pass = PointerEventPass.Initial
            )
            interactionSignal.intValue += 1
        }
    }
}

/**
 * 选择模式下的「点击空白退出」：只在选择模式期间挂载到 LazyColumn 上。
 */
internal fun Modifier.exitSelectionOnOutsideTap(
    listState: LazyListState,
    horizontalPaddingPx: Float,
    onExit: () -> Unit
): Modifier = pointerInput(listState, horizontalPaddingPx, onExit) {
    awaitEachGesture {
        val down = awaitFirstDown(
            requireUnconsumed = false,
            pass = PointerEventPass.Final
        )
        val up = waitForUpOrCancellation(pass = PointerEventPass.Final)
        if (up != null && !up.isConsumed) {
            val x = down.position.x
            val y = down.position.y
            val hitItem = listState.layoutInfo.visibleItemsInfo.any { item ->
                y >= item.offset && y <= item.offset + item.size &&
                    x >= horizontalPaddingPx && x <= size.width - horizontalPaddingPx
            }
            if (!hitItem) onExit()
        }
    }
}
