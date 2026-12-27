package com.mobileagent.agent

/**
 * 是否已达轮次上限。0（或负数）= 不限制，永远返回 false；
 * [round] 从 1 计数，到达 [maxToolRounds] 的那一轮不再执行工具。
 */
internal fun isRoundLimitReached(round: Int, maxToolRounds: Int): Boolean =
    maxToolRounds > 0 && round >= maxToolRounds

/** 轮次循环的上界；不限制时取 Int.MAX_VALUE（循环实际由模型是否继续调用工具决定）。 */
internal fun roundLoopUpperBound(maxToolRounds: Int): Int =
    maxToolRounds.takeIf { it > 0 } ?: Int.MAX_VALUE

/**
 * 回灌历史的保守 token 估算（1.23.34 合并修复；最终闭环修复补全口径）：
 * 与 [RequestBudget] 同一估算函数（2.5 字符/token + 每张图 1024 tokens）。
 * 用于原子预算预留的额度估算与 usage 缺失时的 prompt 估算。
 *
 * 计入真正发送给模型的全部内容（任务书 3.1）：正文、思考回灌（reasoning_content /
 * reasoning）、tool_calls 的函数名与参数、tool 消息的 id/name 开销。
 * 单条消息文本按 200K 字符封顶：多模态 base64 可能数 MB，按图像计价而非文本，
 * 封顶避免预留估算被 base64 撑爆（图片成本另按每张 [RequestBudget.IMAGE_TOKEN_ESTIMATE] 计）。
 */
internal fun estimateWireHistoryTokens(history: List<HistoryItem>): Int {
    var imageCount = 0
    val chars = history.sumOf { item ->
        val wire = item.wire
        val toolCallChars = wire.toolCalls.orEmpty().sumOf { call ->
            call.id.length.toLong() + call.function.name.length + call.function.arguments.length
        }
        val text = (wire.content?.toString()?.length ?: 0).toLong() +
            (wire.reasoningContent?.length ?: 0) +
            (wire.reasoning?.length ?: 0) +
            (wire.toolCallId?.length ?: 0) +
            (wire.name?.length ?: 0) +
            toolCallChars
        imageCount += item.images.size
        text.coerceAtMost(200_000L)
    }
    return RequestBudget.estimateInputTokensFromChars(chars, imageCount)
}

/**
 * 一轮请求的输入估算（任务书 3.1）：回灌历史 + 系统提示词段 + 工具 Schema，
 * 与预检（[RequestBudget.estimate]）共用同一字符→token 口径。
 * 原子预留、usage 缺失结算与窗口未知时的失败保守结算都经此函数，避免口径漂移。
 */
internal fun estimateRoundInputTokens(history: List<HistoryItem>, systemChars: Int, schemaChars: Int): Int {
    val fixedChars = systemChars.coerceAtLeast(0).toLong() + schemaChars.coerceAtLeast(0)
    val fixedTokens = RequestBudget.estimateInputTokensFromChars(fixedChars, 0)
    return (estimateWireHistoryTokens(history).toLong() + fixedTokens)
        .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}
