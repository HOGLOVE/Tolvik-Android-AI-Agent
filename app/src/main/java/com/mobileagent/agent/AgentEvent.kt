package com.mobileagent.agent

import com.mobileagent.net.NativeToolProgress

/**
 * Agent 运行事件流（公共契约）。
 *
 * 2026-10-23 从 `AgentRunner.kt` 搬出：runner / 子代理 / 两个 ViewModel 都是它的
 * 消费方，契约不该住在 1500 行的实现文件里。同包搬移，所有 import 零改动。
 */
sealed interface AgentEvent {
    data class Delta(val text: String) : AgentEvent

    /**
     * 模型 reasoning（思考内容）增量。
     *
     * 仅供 UI 实时展示「正在想」的草稿；**不得**并入正文 `content`，**不得**回灌进请求上下文
     * ——与 [Delta] 严格区分。子代理（`SubAgentRunner`）只消费 [Delta] 拼卡片正文，
     * 本事件落到它的 `else -> Unit`，从而不会被当成正文混进结论。
     */
    data class ReasoningDelta(val text: String) : AgentEvent
    data class Round(val index: Int, val max: Int) : AgentEvent
    data class ToolStart(val name: String, val argsJson: String) : AgentEvent
    data class ToolEnd(val name: String, val ok: Boolean, val elapsedMs: Long) : AgentEvent

    /** 供应商侧工具进度（如网页搜索），与宿主本地工具事件分开。 */
    data class ProviderToolProgress(val progress: NativeToolProgress?) : AgentEvent

    /** 需要用户确认的工具调用。respond 参数：allowOnce / allowForSession / deny。 */
    data class ConfirmTool(
        val name: String,
        val argsJson: String,
        val respond: (ToolDecision) -> Unit,
        /** 文件类工具的 diff 预演；无则为 null（浮层只显示参数 JSON）。 */
        val diffPreview: String? = null,
        /**
         * 只接受「本次允许」：为 true 时浮层不显示「本会话总是允许」。
         * 设置类工具按次确认，显示一个点了也不生效的按钮属于误导。
         */
        val perCallOnly: Boolean = false
    ) : AgentEvent

    data class Error(val message: String) : AgentEvent
    data class Finished(val messageId: Long) : AgentEvent

    /**
     * 单次请求的 token 用量（不论成功或失败都会发一次）。
     *
     * 子代理的团队软预算要靠它累计：`run_team` 之前拿不到任何用量数据，
     * 于是 `budgetUsedTokens` 恒为 0，预算永不触发。
     * 供应商不回 usage 时 [tokens] 为 0，此时不参与预算（但仍是一次请求）。
     */
    data class Usage(val promptTokens: Int, val completionTokens: Int) : AgentEvent {
        val tokens: Int get() = promptTokens + completionTokens
    }

    /** 结构化澄清事件：UI 渲染单选/多选卡片并回调 [respond]。 */
    data class AskUser(
        val request: AskUserRequest,
        val respond: (AskUserResponse) -> Unit
    ) : AgentEvent
}

/** ask_user 请求载荷。 */
data class AskUserRequest(
    val question: String,
    val options: List<String>,
    val isMultiSelect: Boolean = false
)

/** ask_user 响应载荷。 */
data class AskUserResponse(
    val selectedOptions: List<String> = emptyList(),
    val freeText: String = "",
    val cancelled: Boolean = false
)

/** 确认浮层的三选一：允许一次 / 本会话总是允许 / 拒绝。 */
enum class ToolDecision { ALLOW_ONCE, ALLOW_FOR_SESSION, DENY }
