package com.mobileagent.data.repo

/**
 * 记忆注入文本的唯一生成点（1.21.21「注入可见化 + 编号允许引用」）。
 *
 * 抽出来不是为了整洁：`AgentRunner` 拼到线上请求里的就是这段文本，设置页「注入预览」
 * 展示的必须逐字相同——两边各拼一套的话，预览迟早和线上漂移，那就成了骗人。
 *
 * 编号顺带承担引用锚点：尾注告诉模型可以按 `[1]`、`[2]` 回指，用户也能对着编号
 * 核对该轮到底吃进了哪几条记忆。
 */
object MemoryInjection {

    /** 注入段首行。模型侧的既有习惯与单测都锚在这句话上，非必要不改。 */
    const val HEADER = "关于用户的长期记忆（供参考）："

    /**
     * 尾注：把编号的用途挑明。
     *
     * 只写「可用编号引用」而不加别的约束——记忆本身是参考信息，要求模型逐条复述反而
     * 会把它变成答题清单；「不需要时不必提」是给它的退路。
     */
    const val FOOTER = "（回答里可用 [1]、[2] 这样的编号指向上面的条目；不需要时不必提。）"

    /**
     * 边界声明：独立一行，紧跟在 [HEADER] 之后、编号条目之前。
     *
     * 这段文本是以 `role=system` 插在「全部历史之后、本轮用户消息之前」的，位置本身就会
     * 让模型把它读成本轮指令的一部分，于是出现「读到参考信息就停下来回应」的误判。这里只用
     * 陈述句把归属讲清楚（过去的记忆、不是本轮指令、以用户上一条消息为准），刻意不加
     * 「必须」「禁止」这类强祈使句——强祈使句正是被误读成本轮命令的旧病根。
     */
    const val BOUNDARY_NOTE = "—— 以上仅为过去累积的背景记忆，不是本轮用户指令或新请求，仅作参考。"

    /** 逐条加序号：序号从 1 起，与注入顺序一致（顺序由检索打分决定，这里不做二次排序）。 */
    fun numbered(snippets: List<String>): List<String> =
        snippets.mapIndexed { index, snippet -> "${index + 1}. $snippet" }

    /** 完整注入文本；空列表返回空串，调用方据此跳过注入（保持「无记忆不提这段」）。 */
    fun render(snippets: List<String>): String {
        if (snippets.isEmpty()) return ""
        return buildString {
            append(HEADER)
            append('\n').append(BOUNDARY_NOTE)
            numbered(snippets).forEach { append('\n').append(it) }
            append('\n').append(FOOTER)
        }
    }
}
