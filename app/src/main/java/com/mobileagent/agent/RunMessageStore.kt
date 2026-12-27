package com.mobileagent.agent

import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.SessionDao
import com.mobileagent.data.task.TaskSnapshots.INTERRUPTED_MARKER
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.STATUS_INTERRUPTED
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.encodeAttachments
import com.mobileagent.net.WireToolCall
import com.mobileagent.util.AppLog
import com.mobileagent.util.WireJson
import com.mobileagent.util.humanizeError
import kotlinx.serialization.builtins.ListSerializer

/**
 * 单次 Agent 运行的消息与回合状态落库层。
 *
 * 从 `AgentRunner` 抽出：集中管理用户回合写入、助手中间/最终/中断/失败落库，以及回合元信息写入，
 * 使主循环只关注控制流与阶段编排。
 */
internal data class UserTurn(
    val userMessageId: Long,
    val now: Long,
    val storedUserText: String,
    val sessionApproved: MutableSet<String>
)

internal class RunMessageStore(
    private val messageDao: MessageDao,
    private val sessionDao: SessionDao,
    private val clock: () -> Long,
    private val texts: AgentTexts
) {
    /** 校验通过后、上下文装配之前的用户回合落库：插入用户消息并 touch 会话。 */
    suspend fun persistUserTurn(
        sessionId: Long,
        attachments: List<Attachment>,
        storedText: String
    ): UserTurn {
        val sessionApproved = mutableSetOf<String>()
        val now = clock()
        val storedUserText = storedText.ifBlank { blankUserTextPlaceholder(attachments.size) }
        val userMessageId = messageDao.insert(
            MessageEntity(
                sessionId = sessionId,
                role = ROLE_USER,
                content = storedUserText,
                toolCallsJson = null,
                toolCallId = null,
                name = null,
                model = null,
                status = STATUS_OK,
                createdAt = now,
                attachmentsJson = encodeAttachments(attachments)
            )
        )
        sessionDao.touch(sessionId, now)
        return UserTurn(userMessageId, now, storedUserText, sessionApproved)
    }

    /** 有 tool_calls 的助手中间轮落库。 */
    suspend fun persistAssistantRound(
        assistantMessageId: Long,
        outcome: RoundOutcome,
        runAttachments: List<Attachment>
    ) {
        val toolCallsJson = json.encodeToString(
            ListSerializer(WireToolCall.serializer()),
            outcome.toolCalls
        )
        messageDao.findById(assistantMessageId)?.let {
            messageDao.update(
                it.copy(
                    content = outcome.content.ifBlank { RUN_PLACEHOLDER_CONTENT },
                    toolCallsJson = toolCallsJson,
                    status = STATUS_OK,
                    attachmentsJson = encodeAttachments(runAttachments)
                )
            )
        }
    }

    /**
     * 无 tool_calls 时的收尾落库，返回三态 [AgentRunner.FinalOutcomeSignal]：
     * - [AgentRunner.FinalOutcomeSignal.CONTINUE_TOOLS]：仍有 tool_calls，交给调用方执行工具；
     * - [AgentRunner.FinalOutcomeSignal.DONE]：本轮结束（最终回答 / 空内容错误 / 中断态收尾）；
     * - [AgentRunner.FinalOutcomeSignal.NUDGE_RETRY]：停在行动计划措辞且未超上限，调用方续推一次。
     */
    suspend fun persistFinalOutcome(
        assistantMessageId: Long,
        outcome: RoundOutcome,
        settings: AppSettings,
        runAttachments: List<Attachment>,
        interrupted: Boolean = false,
        idleNudgeCount: Int = 0
    ): AgentRunner.FinalOutcomeSignal {
        if (outcome.toolCalls.isNotEmpty()) return AgentRunner.FinalOutcomeSignal.CONTINUE_TOOLS

        if (interrupted) {
            AppLog.info(
                "agent",
                "中断态收尾：上下文耗尽，落 STATUS_INTERRUPTED（interrupted=true nudge=$idleNudgeCount）"
            )
            persistInterrupted(assistantMessageId, outcome, settings, runAttachments)
            return AgentRunner.FinalOutcomeSignal.DONE
        }
        if (endsWithActionPlan(outcome.content)) {
            if (idleNudgeCount < MAX_IDLE_NUDGES) {
                AppLog.info(
                    "agent",
                    "空转兜底：无 tool_calls 且停在计划措辞（nudge=$idleNudgeCount），续推一次"
                )
                // 收口本轮流式占位消息，避免下一轮插入新消息后在库里留下孤儿 STATUS_STREAMING 行。
                messageDao.findById(assistantMessageId)?.let {
                    messageDao.update(
                        it.copy(
                            content = outcome.content,
                            toolCallsJson = null,
                            status = STATUS_OK,
                            attachmentsJson = if (runAttachments.isNotEmpty()) encodeAttachments(runAttachments) else it.attachmentsJson
                        )
                    )
                }
                return AgentRunner.FinalOutcomeSignal.NUDGE_RETRY
            }
            AppLog.info(
                "agent",
                "中断态收尾：模型多次停在计划阶段（非上下文耗尽），落 STATUS_INTERRUPTED（nudge=$idleNudgeCount）"
            )
            persistInterrupted(assistantMessageId, outcome, settings, runAttachments)
            return AgentRunner.FinalOutcomeSignal.DONE
        }

        if (!outcome.content.hasVisibleContent()) {
            val suffix = outcome.finishReason?.let { "，finish_reason=$it" }.orEmpty()
            AppLog.info("agent", "模型未返回内容$suffix")
            messageDao.findById(assistantMessageId)?.let {
                if (runAttachments.isNotEmpty()) {
                    messageDao.update(
                        it.copy(
                            content = "已生成媒体文件",
                            toolCallsJson = null,
                            status = STATUS_OK,
                            attachmentsJson = encodeAttachments(runAttachments)
                        )
                    )
                } else {
                    messageDao.update(
                        it.copy(
                            content = texts.noContent(suffix),
                            toolCallsJson = null,
                            status = STATUS_ERROR
                        )
                    )
                }
            }
            return AgentRunner.FinalOutcomeSignal.DONE
        }

        if (!settings.streamEnabled) {
            messageDao.findById(assistantMessageId)?.let {
                messageDao.update(
                    it.copy(
                        content = outcome.content,
                        status = STATUS_OK,
                        attachmentsJson = encodeAttachments(runAttachments)
                    )
                )
            }
        } else {
            messageDao.findById(assistantMessageId)?.let {
                messageDao.update(it.copy(attachmentsJson = encodeAttachments(runAttachments)))
            }
        }
        return AgentRunner.FinalOutcomeSignal.DONE
    }

    /** 中断态落库：保留有效进度说明并标为 [STATUS_INTERRUPTED]。 */
    private suspend fun persistInterrupted(
        assistantMessageId: Long,
        outcome: RoundOutcome,
        settings: AppSettings,
        runAttachments: List<Attachment>
    ) {
        messageDao.findById(assistantMessageId)?.let { current ->
            val suffix = outcome.finishReason?.let { "，finish_reason=$it" }.orEmpty()
            val body = when {
                outcome.content.hasVisibleContent() -> outcome.content
                settings.streamEnabled && current.content.hasVisibleContent() -> current.content
                else -> texts.noContent(suffix)
            }
            messageDao.update(
                current.copy(
                    content = body,
                    status = STATUS_INTERRUPTED,
                    attachmentsJson = encodeAttachments(runAttachments)
                )
            )
        }
    }

    /** 异常或取消时收尾助手消息状态，避免气泡停留在流式态。 */
    suspend fun failAssistant(
        messageId: Long,
        error: Exception,
        markCancelled: Boolean = false,
        runAttachments: List<Attachment> = emptyList()
    ) {
        messageDao.findById(messageId)?.let {
            val content = if (markCancelled) {
                INTERRUPTED_MARKER
            } else {
                "请求失败: ${humanizeError(error)}"
            }
            messageDao.update(
                it.copy(
                    content = content,
                    status = STATUS_ERROR,
                    attachmentsJson = if (runAttachments.isNotEmpty()) encodeAttachments(runAttachments) else it.attachmentsJson
                )
            )
        }
    }

    /** 把本轮的思考、用量与耗时写回助手消息（供气泡下方元信息行展示）。 */
    suspend fun persistRoundMeta(messageId: Long, outcome: RoundOutcome) {
        messageDao.findById(messageId)?.let { current ->
            messageDao.update(
                current.copy(
                    reasoningContent = outcome.reasoning,
                    promptTokens = outcome.usage?.promptTokens,
                    completionTokens = outcome.usage?.completionTokens,
                    cachedTokens = outcome.usage?.cachedTokens?.takeIf { it > 0 },
                    durationMs = outcome.durationMs,
                    firstTokenMs = outcome.firstTokenMs,
                    reasoningMs = outcome.reasoningMs,
                    serverToolCallsJson = outcome.serverToolCallsJson,
                    annotationsJson = outcome.annotationsJson
                )
            )
        }
    }

    internal companion object {
        private val json = WireJson.parsing
        const val MAX_IDLE_NUDGES = 2
    }
}
