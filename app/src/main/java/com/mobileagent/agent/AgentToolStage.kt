package com.mobileagent.agent

import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.TaskStateDao
import com.mobileagent.data.task.TaskCheckpointCollector
import com.mobileagent.data.task.TaskStateBlock
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.TASK_FAILED
import com.mobileagent.model.TaskStateEntity
import com.mobileagent.model.encodeAttachments
import com.mobileagent.util.AppLog
import com.mobileagent.util.humanizeError
import kotlinx.coroutines.CancellationException

/** [AgentToolStage.execute] 的控制流信号：表达原 run() 里两处跳转。 */
internal enum class ToolStageSignal {
    /** 本轮工具全部正常收尾，继续下一轮。 */
    CONTINUE,
    /** 工具阶段抛出异常并已发 Error 事件，调用方直接 `return@flow`。 */
    END_FLOW,
    /** 防空转硬停已落库，调用方 `break` 退出轮次循环。 */
    BREAK
}

/** 工具执行阶段的返回值：把原方法里就地回写的 3 个标量加上控制流信号打包带出。 */
internal class ToolStageOutcome(
    val toolCallCounter: Int,
    val lastCheckpointCallCount: Int,
    val lastAssistantMessageId: Long,
    val signal: ToolStageSignal
)

/**
 * 工具执行、防空转评估与检查点周期落库协作者（从 [AgentRunner] 抽出）。
 */
internal class AgentToolStage(
    private val toolExecutionEngine: ToolExecutionEngine,
    private val messageDao: MessageDao,
    private val clock: () -> Long,
    private val readOnlyToolNames: Set<String>,
    private val checkpointEveryCalls: Int,
    private val forceStopNotice: String
) {
    suspend fun execute(
        settings: AppSettings,
        outcome: RoundOutcome,
        assistantMessageId: Long,
        sessionId: Long,
        runScope: RunScope,
        wireHistory: MutableList<HistoryItem>,
        sessionApproved: MutableSet<String>,
        autoDenyConfirmation: Boolean,
        readKeys: ReadCache,
        injectedKeys: MutableSet<String>,
        userText: String,
        systemPromptChars: Int,
        activeLazyGroups: Set<String> = emptySet(),
        replayReasoning: Boolean,
        round: Int,
        toolCallCounter: Int,
        lastCheckpointCallCount: Int,
        lastAssistantMessageId: Long,
        runAttachments: MutableList<Attachment>,
        taskState: TaskStateEntity?,
        taskStateDao: TaskStateDao?,
        checkpointCollector: TaskCheckpointCollector?,
        loopDetector: LoopDetector,
        progressTracker: ProgressTracker,
        wrapUpStage: WrapUpStage,
        pathRules: List<PathRuleDecorator.PathRule>,
        onToolHeartbeat: () -> Unit = {},
        onActivateLazyGroups: (Set<String>) -> Unit = {},
        onRefreshToolSchemas: () -> Unit = {},
        emit: suspend (AgentEvent) -> Unit
    ): ToolStageOutcome {
        var toolCalls = toolCallCounter
        var checkpointCalls = lastCheckpointCallCount
        var lastMessageId = lastAssistantMessageId
        val succeededFingerprints = mutableListOf<String>()
        val roundCallKeys = mutableSetOf<String>()

        try {
            val decorators: List<ToolResultDecorator> = if (pathRules.isEmpty()) {
                emptyList()
            } else {
                listOf(PathRuleDecorator { pathRules })
            }
            toolExecutionEngine.executeToolCalls(
                settings = settings,
                outcome = outcome,
                assistantMessageId = assistantMessageId,
                sessionId = sessionId,
                runScope = runScope,
                wireHistory = wireHistory,
                sessionApproved = sessionApproved,
                autoDenyConfirmation = autoDenyConfirmation,
                readCache = readKeys,
                emit = { emit(it) },
                taskUserText = userText,
                systemPromptChars = systemPromptChars,
                replayReasoning = replayReasoning,
                decorators = decorators,
                injectedKeys = injectedKeys,
                onToolHeartbeat = onToolHeartbeat,
                activeLazyGroups = activeLazyGroups,
                onActivateLazyGroups = onActivateLazyGroups,
                onToolResult = { name, args, ok, result, attachments ->
                    toolCalls++
                    if (ok) succeededFingerprints += "$name#${args.hashCode()}"
                    roundCallKeys += LoopDetector.argsKeyFor(name, args)
                    loopDetector.onCall(name, args, result, ok)
                    checkpointCollector?.record(name, args, ok, result)
                    val calledGroup = ToolSchemaGroups.groupOf(name)
                    if (calledGroup in ToolSchemaGroups.LAZY_GROUPS) {
                        onActivateLazyGroups(setOf(calledGroup))
                    } else if (ok && (name == "install_plugin" || name == "plugin" || name == "mcp_manage")) {
                        onRefreshToolSchemas()
                    }
                    for (a in attachments) {
                        if (runAttachments.none { it.path == a.path }) {
                            runAttachments.add(a)
                        }
                    }
                }
            )
            if (runAttachments.isNotEmpty()) {
                messageDao.findById(assistantMessageId)?.let { cur ->
                    val encoded = encodeAttachments(runAttachments)
                    if (cur.attachmentsJson != encoded) {
                        messageDao.update(cur.copy(attachmentsJson = encoded))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.error("agent", "工具执行阶段异常：${humanizeError(e)}", e)
            emit(AgentEvent.Error(humanizeError(e)))
            return ToolStageOutcome(toolCalls, checkpointCalls, lastMessageId, ToolStageSignal.END_FLOW)
        }

        progressTracker.onRoundEnd(round, succeededFingerprints)
        checkpointCalls = syncCheckpointIfDue(
            taskState = taskState,
            checkpointCollector = checkpointCollector,
            taskStateDao = taskStateDao,
            toolCallCounter = toolCalls,
            lastCheckpointCallCount = checkpointCalls,
            wrapUpStage = wrapUpStage,
            round = round
        )
        val stall = progressTracker.stallRounds(round)
        val loopSignal = loopDetector.evaluate(readOnlyNames = readOnlyToolNames)
        when (
            val guard = wrapUpStage.loopGuard(
                pendingToolCalls = outcome.toolCalls.size,
                stall = stall,
                signal = loopSignal,
                roundCallKeys = roundCallKeys,
                triggerKey = loopDetector.lastArgsKey()
            )
        ) {
            WrapUpStage.LoopGuard.None -> Unit
            is WrapUpStage.LoopGuard.GraceRound -> {
                AppLog.info("agent", "防空转强停：${loopDetector.describeStall()}")
                wireHistory.add(guard.notice)
            }
            is WrapUpStage.LoopGuard.Nudge -> {
                AppLog.info("agent", "防空转提醒：连续 $stall 轮无进展")
                wireHistory.add(guard.notice)
            }
            WrapUpStage.LoopGuard.HardStop -> {
                checkpointCollector?.let { collector ->
                    val state = taskState
                    if (taskStateDao != null && state != null) {
                        val cp = collector.snapshot(round, clock())
                        taskStateDao.finishWithCheckpoint(state.id, TASK_FAILED, cp.encode(), clock())
                    }
                }
                val forcedMessageId = messageDao.insert(
                    MessageEntity(
                        sessionId = sessionId,
                        role = ROLE_ASSISTANT,
                        content = forceStopNotice,
                        toolCallsJson = null,
                        toolCallId = null,
                        name = null,
                        model = settings.model,
                        status = STATUS_OK,
                        createdAt = clock()
                    )
                )
                lastMessageId = forcedMessageId
                AppLog.info("agent", "防空转：宽限轮后仍在重复调用工具，已强制结束本次任务")
                return ToolStageOutcome(toolCalls, checkpointCalls, lastMessageId, ToolStageSignal.BREAK)
            }
        }
        return ToolStageOutcome(toolCalls, checkpointCalls, lastMessageId, ToolStageSignal.CONTINUE)
    }

    private suspend fun syncCheckpointIfDue(
        taskState: TaskStateEntity?,
        checkpointCollector: TaskCheckpointCollector?,
        taskStateDao: TaskStateDao?,
        toolCallCounter: Int,
        lastCheckpointCallCount: Int,
        wrapUpStage: WrapUpStage,
        round: Int
    ): Int {
        if (taskState != null && checkpointCollector != null && taskStateDao != null) {
            val steps = TaskStateBlock.parseSteps(taskState.planJson)
            checkpointCollector.syncSteps(steps)
            checkpointCollector.syncNotes(taskState.notes)
            val due = toolCallCounter - lastCheckpointCallCount >= checkpointEveryCalls ||
                wrapUpStage.forceStopArmed
            if (due) {
                val cp = checkpointCollector.snapshot(round, clock())
                taskStateDao.updateCheckpoint(taskState.id, cp.encode(), clock())
                return toolCallCounter
            }
        }
        return lastCheckpointCallCount
    }
}
