package com.mobileagent.model

/** 执行节奏档位：同样的活儿摊到更长时间，把 CPU 瞬时峰值压下来（降温/降功耗）。 */
enum class PerfMode {
    /** 全速：与历史行为完全一致，默认。 */
    FAST,

    /** 温和：单轮工具并发降到 2，工具之间短暂停顿。 */
    GENTLE,

    /** 慢速：强制串行（并发 1），工具之间停顿拉长。 */
    SLOW;

    companion object {
        /** 宽容解码：不认识的值（老版本写入的脏数据）回落到 [FAST]，不抛异常。 */
        fun fromName(raw: String?): PerfMode =
            entries.firstOrNull { it.name == raw } ?: FAST
    }
}
