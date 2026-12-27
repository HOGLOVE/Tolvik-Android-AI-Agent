package com.mobileagent.agent

/**
 * 工具结果的通用内联策略。策略由工具声明、由注册表提供给执行与历史回灌层，
 * 宿主不根据某个工具名写分支。超出内联预算时必须给出明确省略说明。
 *
 * 1.23.33：在原有字符裁剪参数之上增加通用输出策略与可选元数据。
 * 旧字段与默认值原样保留——未声明新能力的旧工具/旧插件行为不变。
 */
enum class ToolOutputClipMode {
    /** 保留头尾，适合日志、搜索结果等可摘要文本。 */
    HEAD_TAIL,
    /** 保留连续前缀，适合可按页/行号续读的文件和文档。 */
    PREFIX
}

/**
 * 面向模型的结果交付策略（1.23.33，任务书 3.1）。
 * 由宿主结合工具元数据、结果大小与模型上下文预算统一决策，
 * 不针对单个工具或单个模型写特判。
 */
enum class ToolOutputStrategy {
    /** 完整返回（结果不超过内联额度时）。 */
    FULL,
    /** 按预算截断（无可用完整结果引用时的兜底）。 */
    TRUNCATE,
    /** 分页读取：摘要 + 引用 + 明确的续读参数。 */
    PAGED,
    /** 仅返回结构化摘要（预算极度紧张时）。 */
    SUMMARY,
    /** 摘要 + 完整结果引用。 */
    SUMMARY_WITH_REFERENCE,
    /** 由宿主按结果大小与剩余预算自动选择。 */
    AUTO
}

/**
 * 工具自描述的通用输出元数据（1.23.33，任务书 3.2）。
 * 全部字段可选、带安全默认值；旧插件不实现任何新字段也能正常运行。
 * [extras] 为扩展位，宿主不解释其中内容，仅透传给结构化摘要。
 */
data class ToolOutputMetadata(
    /** 结果类型（text / json / records …），宿主按文本处理未知类型。 */
    val resultType: String = RESULT_TYPE_TEXT,
    /** 预计输出大小（字符）；null = 未知，以实际结果长度为准。 */
    val estimatedSizeChars: Int? = null,
    /** 是否支持分页续读。 */
    val supportsPaging: Boolean = false,
    /** 是否支持按偏移量读取。 */
    val supportsOffset: Boolean = false,
    /** 是否支持游标分页。 */
    val supportsCursor: Boolean = false,
    /** 是否可生成结构化摘要。 */
    val supportsSummary: Boolean = true,
    /** 完整结果能否通过引用重新读取（宿主落库后默认可读）。 */
    val rereadableByRef: Boolean = true,
    /** 工具建议的输出策略；AUTO 表示交由宿主决策。 */
    val suggestedStrategy: ToolOutputStrategy = ToolOutputStrategy.AUTO,
    /** 单次分页返回的最大字符量建议。 */
    val maxPageChars: Int = DEFAULT_MAX_PAGE_CHARS,
    /** 结果是否为结构化数据（JSON 等）。 */
    val structuredData: Boolean = false,
    /** 扩展字段（向前兼容，宿主不解释）。 */
    val extras: Map<String, String> = emptyMap()
) {
    companion object {
        const val RESULT_TYPE_TEXT = "text"
        const val DEFAULT_MAX_PAGE_CHARS = 12_000
        val DEFAULT = ToolOutputMetadata()
    }
}

data class ToolOutputPolicy(
    val maxInlineChars: Int = DEFAULT_INLINE_CHARS,
    /**
     * 生成侧单条结果的交付天花板（字符，1.23.86）。
     *
     * 与 [maxInlineChars] 分开的原因：交付要尽量给全（模型一次能读完），回灌要尽量小
     * （长会话里每条 tool 消息都留满额度会把预算吃穿）。默认取 [maxInlineChars]，
     * 工具/插件显式声明了更小额度时两者一致；宿主 [DEFAULT] 走 [DEFAULT_DELIVERY_INLINE_CHARS]。
     */
    val deliveryMaxInlineChars: Int = maxInlineChars,
    val clipMode: ToolOutputClipMode = ToolOutputClipMode.HEAD_TAIL,
    val continuationHint: String = "请缩小查询范围后继续读取",
    val errorMaxChars: Int = DEFAULT_ERROR_MAX_CHARS,
    /** 交付策略；AUTO 由宿主按结果大小与上下文预算决策（1.23.33）。 */
    val strategy: ToolOutputStrategy = ToolOutputStrategy.AUTO,
    /**
     * 恢复通道标志（1.23.38）：非 0 表示该工具是「结果找回入口」，
     * 上下文预算耗尽时仍按自身额度全额交付，不受共享剩余预算钳制。
     *
     * 为什么必须有：预算耗尽的提示会告诉模型「用 recall_history 分页读取」，
     * 而 recall_history 自己的输出也走同一份预算，读回来仍是「预算已用尽」，
     * 模型只能不断换招直至卡死（1.23.38 前的死锁）。
     *
     * 取值即该工具单次可交付的字符上限（0 = 普通工具，行为不变）。
     * 防滥用靠 [ToolOutputBudgetLedger] 的「每轮恢复调用次数」计量，
     * 而不是字符记账——字符记账会让本轮生成的文本与下一轮回灌重建不一致，
     * 破坏前缀缓存确定性。
     */
    val recoveryChars: Int = 0
) {
    init {
        require(maxInlineChars >= 0)
        require(deliveryMaxInlineChars >= 0)
        require(errorMaxChars >= 0)
        require(recoveryChars >= 0)
    }

    companion object {
        /**
         * 工具默认的**回灌口径**上限（字符）：历史重建与 `wireCharCount` 计价都走它。
         *
         * 1.23.86 起交付与回灌分档：生成侧单条工具结果放宽到
         * [DEFAULT_DELIVERY_INLINE_CHARS]（24_000），否则 grep/sed/ls 这类正常长度的
         * 输出都会被降级成 head+tail 摘要；但历史里每条 tool 消息都留 24_000 会让
         * 长会话几条工具输出就吃穿预算，所以回灌仍按 2_500 收口。
         */
        const val DEFAULT_INLINE_CHARS = 2_500

        /** 生成侧单条工具结果的交付天花板（字符），与 [MAX_TOOL_PAGE_CHARS] / [DEFAULT_ERROR_MAX_CHARS] 对齐。 */
        const val DEFAULT_DELIVERY_INLINE_CHARS = 24_000
        const val DEFAULT_ERROR_MAX_CHARS = 24_000

        /** 恢复额度硬上限：工具/插件声明再大也按此钳制（宿主护栏，1.23.38）。 */
        const val MAX_RECOVERY_CHARS = 16_000

        val DEFAULT = ToolOutputPolicy(deliveryMaxInlineChars = DEFAULT_DELIVERY_INLINE_CHARS)
    }
}
