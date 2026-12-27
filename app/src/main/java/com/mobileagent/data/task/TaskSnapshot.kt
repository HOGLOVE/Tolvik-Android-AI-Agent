package com.mobileagent.data.task

import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.ToolCallEntity

/**
 * 用户手动停止一次生成后留下的「未完成任务」。
 *
 * 背景：分享截图进 app 会 newSession()，新会话没有历史上下文，AI 只能看图加猜工作区状态，
 * 于是答非所问。把被打断的任务提炼成快照，在新会话/带入会话时注入，模型才有东西可复述。
 *
 * 中断的判定口径见 [isInterrupted]：只认 [INTERRUPTED_MARKER] + [STATUS_ERROR]，
 * 与 AgentRunner.failAssistant(markCancelled = true) 的写入一一对应。
 */
data class TaskSnapshot(
    val sessionId: Long,
    val sessionTitle: String,
    /** 触发这次任务的用户消息（中断那条 assistant 之前最近一条 user）。 */
    val userText: String,
    /** 中断前这个会话已执行的工具调用，按时间正序，最多 [MAX_TOOL_CALLS] 条。 */
    val toolCalls: List<ToolCallDigest>,
    /** 中断发生的时间（中断 assistant 消息的 createdAt）。 */
    val interruptedAt: Long,
    /**
     * 结构化检查点渲染文本（1.21.34）：来自 TaskStateEntity.checkpointJson 时非空。
     * 非空时 [renderForModel] 直接用它（含目标/步骤表/已完成动作/产物），不再复述旧格式。
     */
    val checkpointText: String? = null
) {
    /** 给模型看的文本：复述任务 + 已做的步骤，并明确要求先确认再动手。 */
    fun renderForModel(): String {
        // 新路径：结构化检查点已含目标/进度/续跑指引，直接用，避免与新格式重复表述
        checkpointText?.takeIf { it.isNotBlank() }?.let { return it }
        return buildString {
        append("以下是本机最近一次被用户手动停止、尚未完成的任务。\n")
        append("会话标题：").append(sessionTitle.ifBlank { "(未命名)" }).append('\n')
        append("用户当时的请求：").append(userText.ifBlank { "(无文本，可能只发了附件)" }).append('\n')
        if (toolCalls.isNotEmpty()) {
            append("中断前已执行的工具调用（共 ").append(toolCalls.size).append(" 步）：\n")
            toolCalls.forEach { append("- ").append(it.describe()).append('\n') }
        }
        append(
            "该任务尚未完成。请先用一两句话向用户复述这个任务与已完成的步骤，再问是否继续；" +
                "不要根据工作区文件（HANDOVER.md、build.status 等）猜测任务内容。"
        )
        append("若用户本条消息的意图与该任务无关，直接处理新意图即可，不要复述、核对或更正本快照。")
        }
    }

    /**
     * 这个快照在 [now] 时刻是否还值得自动注入。
     *
     * 只约束「新会话自动带上最近一次中断任务」这条路径：用户随手停掉的旧任务若一直
     * 跟到几天后的新会话开头，会抢走当前意图的注意力。显式带入（carryOver）不受此限。
     * 中断时间落在未来属于时钟异常，同样按不新鲜处理。
     */
    fun isFreshAt(now: Long): Boolean = now - interruptedAt in 1..MAX_AGE_MS

    companion object {
        /** 快照自动注入的保鲜期：24 小时。 */
        const val MAX_AGE_MS = 24L * 60 * 60 * 1000
    }
}

/** 一次工具调用的精简记录：只留模型复述任务需要的部分，避免把整段结果塞进上下文。 */
data class ToolCallDigest(
    val name: String,
    val ok: Boolean,
    /** 参数 JSON 截断后的预览。 */
    val argsPreview: String,
    /** 结果正文截断后的预览。 */
    val resultPreview: String
) {
    fun describe(): String {
        val status = if (ok) "完成" else "失败"
        val args = argsPreview.ifBlank { "(无参数)" }
        val result = resultPreview.ifBlank { "(无输出)" }
        return "$name（$status）：参数 $args；结果 $result"
    }
}

object TaskSnapshots {
    /** 用户点「停止」时写进助手消息正文的占位符；与 AgentRunner.failAssistant 保持一致。 */
    const val INTERRUPTED_MARKER = "（已停止生成）"

    /** 快照里最多保留多少次工具调用；再多对复述任务没有帮助，只会挤占上下文。 */
    const val MAX_TOOL_CALLS = 12

    /** 预览文本的最大长度。 */
    const val PREVIEW_CHARS = 200

    /**
     * 这个会话的最后一次运行是不是被用户手动停止的。
     *
     * 口径：整段消息的**最后一条**必须是 content == [INTERRUPTED_MARKER] 且 status == error 的
     * assistant 消息。要求它是最后一条而不是「最后一条 assistant」：用户停止后又发了新消息，
     * 说明注意力已经转到别的事上，不该再算未完成。
     */
    fun isInterrupted(messages: List<MessageEntity>): Boolean {
        val last = messages.lastOrNull() ?: return false
        return last.role == ROLE_ASSISTANT &&
            last.content == INTERRUPTED_MARKER &&
            last.status == STATUS_ERROR
    }

    /**
     * 从会话数据提炼未完成任务；不是中断态返回 null。
     *
     * @param messages 该会话全部消息，按时间正序
     * @param toolCalls 该会话全部工具调用记录，按时间正序（只取中断前已发生的）
     */
    fun buildTaskSnapshot(
        session: SessionEntity,
        messages: List<MessageEntity>,
        toolCalls: List<ToolCallEntity>
    ): TaskSnapshot? {
        if (!isInterrupted(messages)) return null
        val interrupted = messages.last()
        val userText = messages.lastOrNull { it.role == ROLE_USER && it.id < interrupted.id }
            ?.content
            .orEmpty()
        val before = toolCalls
            .filter { it.createdAt <= interrupted.createdAt }
            .takeLast(MAX_TOOL_CALLS)
            .map { call ->
                ToolCallDigest(
                    name = call.name,
                    ok = call.ok,
                    argsPreview = preview(call.argsJson),
                    resultPreview = preview(call.resultText)
                )
            }
        return TaskSnapshot(
            sessionId = session.id,
            sessionTitle = session.title,
            userText = userText,
            toolCalls = before,
            interruptedAt = interrupted.createdAt
        )
    }

    /**
     * 命中这些词视为「用户要求继续之前的事」。
     * 新会话里说这种话又带不进任何上下文时，要拦住模型拿工作区文件瞎猜（见 [continuationGuard]）。
     */
    private val CONTINUATION_HINTS = listOf("继续", "接着", "接着说", "刚才", "continu", "resume", "go on")

    /** 去掉首尾空白后的预览；空串原样返回。 */
    fun preview(text: String): String {
        val trimmed = text.trim()
        if (trimmed.length <= PREVIEW_CHARS) return trimmed
        return trimmed.take(PREVIEW_CHARS) + "…"
    }

    /**
     * 本会话定不了「继续什么」时给模型的兜底指令；不需要兜底返回 null。
     *
     * 只在两种条件同时满足时触发：用户这句话像在要求继续，且本次请求没有注入任何任务快照。
     * 有历史或有快照时模型自己能看出来，不必多这句。
     */
    fun continuationGuard(userText: String, hasCarryOver: Boolean): String? {
        if (hasCarryOver) return null
        val text = userText.trim()
        if (text.isEmpty()) return null
        val lower = text.lowercase()
        val hit = CONTINUATION_HINTS.any { hint ->
            hint.lowercase() in lower
        }
        if (!hit) return null
        return "用户要求继续之前的任务，但当前会话里没有任何可确定的任务上下文。" +
            "请直接问用户要继续哪一件事（可提示有 recall_task 工具可列出未完成任务），" +
            "不要根据工作区文件（HANDOVER.md、build.status 等）猜测任务内容。"
    }
}
