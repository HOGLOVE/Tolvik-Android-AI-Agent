package com.mobileagent.agent

/** 注入给模型的收尾指令文案。 */
internal object WrapUpTexts {
    const val ASK_FOR_CONCLUSION =
        "时间预算已用尽，请停止继续调用工具，直接基于目前已收集到的信息给出结论。" +
            "请严格按三段输出：已完成：… / 未完成：… / 下一步建议：…（尚未查清的内容明确标为未确认）。"

    /** 防空转提醒（LoopDetector/ProgressTracker 触发，同一 run 只注入一次）。 */
    const val NO_PROGRESS_NUDGE =
        "（系统提示）连续多轮工具调用没有产生新进展。请停止重复同一调用：换一种方法、" +
            "调整参数、或基于已有信息推进；确实受阻就用 task 工具更新状态，并向用户一句话说明障碍。"

    /** 防空转强停（非只读工具同参连发；下一轮若仍调工具则强制结束）。 */
    const val FORCE_STOP =
        "（系统提示）检测到重复执行：同一工具被连续多次以相同参数调用。请立即停止该循环，" +
            "基于目前已收集到的信息给出最终结论；未完成的部分明确标注为未完成。"

    /**
     * token 预算到 80% 时的提示。措辞刻意避开「停止」「必须结束」：
     * 团队还在跑别的成员，这一条只是告诉它「钱花掉大半了」，
     * 让它自己决定是收口还是再补一两次关键检索。
     */
    const val BUDGET_SIGNAL =
        "〔系统提示〕本团队本轮 token 预算已用掉约 80%。" +
            "若已有信息足够，请据此收束并给出结论；若还差关键信息，可再执行两三次工具调用补齐，" +
            "并在结论里标注尚未确认的部分。"
}

/**
 * 是否该在这一轮开始时注入收尾指令（纯函数，便于单测）。
 *
 * 条件：设了预算、已跑过至少一轮（首轮就收尾等于白跑一趟）、且预算已耗尽。
 */
internal fun shouldWrapUp(wrapUpAfterMs: Long?, round: Int, elapsedMs: Long): Boolean =
    wrapUpAfterMs != null && wrapUpAfterMs > 0L && round > 1 && elapsedMs >= wrapUpAfterMs
