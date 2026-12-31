package com.mobileagent.ui.chat

import com.mobileagent.agent.SubAgentRun
import com.mobileagent.agent.ToolDecision
import com.mobileagent.data.task.TaskStep
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.PersonaEntity
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.SessionOverride
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.model.withRunOverrides
import com.mobileagent.net.NativeToolProgress

data class ChatUiState(
    val sessionId: Long? = null,
    val sessions: List<SessionEntity> = emptyList(),
    /** 处于「被手动停止、尚未完成」状态的会话 id（抽屉里打 ⚡ 徽标）。 */
    val interruptedSessionIds: Set<Long> = emptySet(),
    val messages: List<MessageEntity> = emptyList(),
    val toolCalls: List<ToolCallEntity> = emptyList(),
    val input: String = "",
    val running: Boolean = false,
    val currentRound: Int = 0,
    val maxRounds: Int = 0,
    val error: String? = null,
    val settings: AppSettings = AppSettings(),
    val sidebarOpen: Boolean = false,
    val pendingConfirmation: PendingConfirmation? = null,
    val runningTool: String? = null,
    /**
     * 当前会话活跃任务的计划步骤（任务进度条数据源）。
     * 只存内存：它随 TaskStateEntity 实时刷新，不进消息表；会话切走即清空，
     * 避免上一会话的进度条画到下一个会话上。
     */
    val taskSteps: List<TaskStep> = emptyList(),
    /** 当前助手消息正在执行的供应商原生工具进度。 */
    val nativeToolProgress: NativeToolProgress? = null,
    /**
     * 本轮 reasoning 增量累积（仅内存、不落库）：Round 边界清空。
     * 只用来给气泡实时渲染「正在想」的草稿，与正文 [MessageEntity.content] 无关。
     */
    val thinkingDraft: String = "",
    /**
     * 当前思考段是否仍在流式输出。
     *
     * ToolStart / 首个正文 Delta / Round / 收尾之后置 false：思考已经结束，卡片该收成一行，
     * 不能因为草稿还没清空就继续显示「思考中…」。
     */
    val thinkingStreaming: Boolean = false,
    /** 已结束思考段的耗时（毫秒）；未结束或没有思考段时为 null。 */
    val thinkingMs: Long? = null,
    val pendingAttachments: List<Attachment> = emptyList(),
    /** 模型转写进行中。 */
    val voiceBusy: Boolean = false,
    val personas: List<PersonaEntity> = emptyList(),
    val subAgentRuns: List<SubAgentRun> = emptyList(),

    /** 待发送的引用目标（长按消息 → 引用）；发送后清空。 */
    val quoted: QuotedMessage? = null,
    /**
     * 「待发送」队列：AI 执行期间用户发送的消息只入队不执行，任务结束自动续发。
     * 仅存内存，进程被杀即丢。
     */
    val queuedMessages: List<QueuedMessage> = emptyList(),

    /**
     * 每条助手消息「本轮注入了几条长期记忆」：messageId → 条数。
     *
     * 只存内存、不落库：这是透明度信息（气泡 meta 行的「记忆 n」），进程重启后消息照常显示，
     * 只是不再带这个计数。条目上限由 ChatViewModel 控制，超出丢最旧，避免长会话无限增长。
     */
    val injectedMemoryCounts: Map<Long, Int> = emptyMap(),

    /**
     * 当前会话的运行配置覆盖（1.23.42）：模型 / 思考档 / 执行节奏。
     * 空 = 全部继承全局。切换会话时从 sessions 行重算，不写全局设置。
     */
    val sessionOverride: SessionOverride = SessionOverride.NONE,
    /** 当前会话正在执行任务时锁定的工作区名称；非运行中为 null（顶栏跟随全局激活工作区）。 */
    val lockedWorkspaceName: String? = null
) {
    /**
     * 本会话实际生效的设置（全局 + 覆盖）。
     * UI 显示与派发都读它，避免「输入栏显示 Kimi、实际请求打 DeepSeek」这类错位。
     */
    val effectiveSettings: AppSettings get() = settings.withRunOverrides(sessionOverride)
}

/** 引用回复的目标消息快照。 */
data class QuotedMessage(
    val id: Long,
    val role: String,
    val summary: String
)

data class PendingConfirmation(
    val toolName: String,
    val argsJson: String,
    val respond: (ToolDecision) -> Unit,
    /** 文件类工具的 diff 预演；null 时浮层只显示参数 JSON。 */
    val diffPreview: String? = null,
    /** 只接受「本次允许」：设置类工具按次确认，隐藏「本会话总是允许」。 */
    val perCallOnly: Boolean = false
)
