package com.mobileagent.model

/**
 * 回复篇幅档位。默认 [NORMAL]：不额外限制回答长度，让模型按任务复杂度决定展开程度。
 */
enum class Verbosity {
    /** 结论先行，禁过程旁白，限制篇幅。 */
    CONCISE,

    /** 不额外约束，按人设与问题本身决定篇幅。 */
    NORMAL,

    /** 允许展开细节，适合排查问题时主动要求。 */
    DETAILED;

    companion object {
        /**
         * 解析持久化值。缺失（null/空串）、旧版本未知值与异常值统一回落到
         * [Defaults.VERBOSITY]（NORMAL），保证旧配置升级后行为可预期。
         */
        fun fromName(raw: String?): Verbosity =
            entries.firstOrNull { it.name == raw?.trim() } ?: Defaults.VERBOSITY
    }
}
