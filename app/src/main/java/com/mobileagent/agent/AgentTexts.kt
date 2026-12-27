package com.mobileagent.agent

import com.mobileagent.agent.sidecar.SidecarPrompts

/**
 * AgentRunner 落进会话里的**用户可见**文案。
 *
 * 这些字符串会被写进 `message.content` 并显示在气泡里（「模型没有返回内容」
 * 「已达到最大工具调用轮次」），必须跟随界面语言；但 AgentRunner 是纯 JVM 类、
 * 拿不到 Context（拿 Context 会把单测拖进 Robolectric），所以由调用方注入。
 *
 * 默认实现是历史写死的中文，保持纯测试与子代理路径的既有行为不变。
 */
data class AgentTexts(
    /** 模型返回空内容时的提示；参数是 `，finish_reason=xxx` 后缀（可能为空串）。 */
    val noContent: (String) -> String,
    /** 达到工具轮次上限时的提示；参数是上限值。 */
    val roundLimit: (Int) -> String,
    /**
     * 任务规划旁路（P2-7②）的提示词；参数是任务原文（目标）。
     *
     * 走注入而不是写死在 [TaskPlanner] 里：TaskPlanner 是纯 JVM 类、拿不到 Context，
     * 而提示词要跟随界面语言（英文用户不该让规划模型输出中文步骤）。
     */
    val plannerPrompt: (String) -> String,
    /** 子任务 token 预算耗尽提示（1.23.34）；参数是 (已用, 总额)。 */
    val subtaskBudgetExhausted: (Int, Int) -> String = { used, total ->
        "子任务 token 预算已用尽（$used / $total），停止继续请求；已完成的结果保留在上文。"
    },
    /** 子任务工具调用预算耗尽提示（1.23.34）；参数是上限次数。 */
    val toolCallLimit: (Int) -> String = { max ->
        "子任务工具调用预算已用尽（上限 $max 次），停止执行工具；已收集的结果保留在上文。"
    },
    /** 子任务输出预算耗尽提示（1.23.34）；参数是上限 tokens。 */
    val outputBudgetExhausted: (Int) -> String = { max ->
        "子任务输出预算已用尽（上限 $max tokens），按已有内容收尾。"
    },
    /** 团队预算预留被拒（1.23.43）；参数是拒绝原因。 */
    val teamBudgetDenied: (String) -> String = { reason ->
        "团队预算不足或已被其他成员预留占用（$reason），本子任务停止继续请求；已完成的结果保留在上文。"
    },
    /** 批准额度低于最小可请求量（1.23.43）；参数是实际批准 tokens。 */
    val teamBudgetGrantTooSmall: (Int) -> String = { granted ->
        "团队剩余预算不足以支撑最小合理请求（批准 $granted tokens），" +
            "本子任务停止继续请求；已完成的结果保留在上文。"
    },
    /**
     * 子代理会话的标题（1.23.108，DB v37）。
     *
     * 子代理会话落库后会在工具调用记录页的会话下拉里露出（那里读 `sessionDao.observeAll()`），
     * 所以它是用户可见文案，必须跟随界面语言。默认值保持中文，与上面几条一致——
     * 纯 JVM 单测与子代理路径不注入时行为不变。
     */
    val subAgentSessionTitle: () -> String = { "子代理" },
    /**
     * 上下文压缩失败（重试一次仍失败 / 摘要校验不过）时的用户可见提示（1.24.9）。
     *
     * 压缩失败不阻断对话，但历史从此只增不减、长会话会被顶爆，而用户看不到任何征兆，
     * 所以明确告知本轮未能收缩历史（与 [noContent] 同一条落库通道，跟随界面语言）。
     */
    val contextCompressFailed: () -> String = {
        "（上下文压缩失败，本轮未能收缩历史；会话过长时回复质量可能下降。）"
    }
) {
    companion object {
        val Default: AgentTexts = AgentTexts(
            noContent = { suffix -> "（模型没有返回内容$suffix）" },
            roundLimit = { max -> "已达到最大工具调用轮次（$max），停止执行。" },
            plannerPrompt = SidecarPrompts.Default.plan,
        )
    }
}
