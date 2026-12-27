package com.mobileagent.agent

import com.mobileagent.data.repo.MemoryInjection
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Verbosity

/**
 * system 段正文与字符估算（1.23.39 从 AgentRunner 私有方法提到顶层）。
 *
 * 为什么必须提到顶层：团队派发前的预算预检（[SubAgentRunner]）要用与真实请求**逐字同一份**
 * system 文本去算固定开销。留在 AgentRunner 里，预检只能另写一套口径，于是又会出现
 * 「预检说够、第一轮就批不出输出」的老问题（1.23.33 在系统段上已踩过一次）。
 *
 * 请求组装（buildMessages）与工具输出剩余预算估算（[estimateSystemPromptChars]）也必须
 * 走同一份文本，否则「预算按一套算、实际发另一套」会在系统段上重演。
 */
internal fun systemSegmentText(
    verbosity: Verbosity,
    outputLanguageInstruction: String?,
    personaPrompt: String?,
    searchEnabled: Boolean,
    nativeToolsOnly: Boolean,
    execStrategyEnabled: Boolean,
    readFileEnabled: Boolean = true
): String {
    val system = buildString {
        // 风格指令放最前：人设/技能/记忆文本都更长，放前面最稳，且末尾会声明冲突时以本段为先
        append(Brevity.buildBrevityInstruction(verbosity))
        if (!outputLanguageInstruction.isNullOrBlank()) {
            append("\n\n")
            append(outputLanguageInstruction)
        }
        if (!personaPrompt.isNullOrBlank()) {
            append("\n\n")
            append(personaPrompt)
        }
        if (searchEnabled) {
            if (isNotEmpty()) append("\n\n")
            if (nativeToolsOnly) {
                append("用户已选择供应商原生联网工具模式。本轮只提供服务商原生搜索/阅读能力，不提供 Tolvik 本地函数、MCP、Skill 或插件工具；不要声称已执行这些本地操作。请使用原生联网工具完成需要联网的步骤。")
            } else {
                append("用户已开启联网搜索模式。若请求声明了服务端联网工具，请优先使用该工具；否则使用当前可用的本地检索工具。")
            }
        }
        // 收尾结构（五节骨架）1.21.13 起不再拼进 system 段：它只在工具调用够多之后才出现，
        // 拼在这里等于在会话中途改写第一条消息 → 整个请求前缀作废，一次长任务的后续每轮都全量 miss。
        // 现在挂在历史之后，只影响尾部新增的那一条。
    }
    // 命令串行化 + 读缓存的执行策略：减少轮次与重复读取（纯文本提示，不改工具协议）
    val withStrategy = appendExecStrategy(system, enabled = execStrategyEnabled, readFileEnabled = readFileEnabled)
    // 不可信内容规则（1.23.44）：围栏标记在工具出口施加，但模型必须先在系统提示里
    // 知道这个标记的含义，否则会把围栏内的文字一并当成指令照做。放在最后，且是定值，
    // 不随轮次变化——系统段一旦中途改写，整个请求前缀就作废了。
    return if (withStrategy.isEmpty()) {
        ToolTrustFence.SYSTEM_RULE
    } else {
        withStrategy + "\n\n" + ToolTrustFence.SYSTEM_RULE
    }
}

/**
 * 本轮 system 段字符占用估算（任务书 Batch 2.3：剩余预算必须显式扣掉系统提示词）。
 *
 * 计入：摘要段、system 正文、长期记忆段。任务锚点/续跑快照在开跑时还未确定
 * （随轮次变化），不在此估算内——它们由历史裁剪护栏与协议预留兜底。
 */
internal fun estimateSystemPromptChars(
    settings: AppSettings,
    personaPrompt: String?,
    outputLanguageInstruction: String?,
    memories: List<String>,
    contextSummary: String?
): Int {
    val visibleSummary = NativeToolTraceArchive.visibleSummary(contextSummary)
    val execStrategyEnabled = settings.enabledTools.contains("run_shell")
    val readFileEnabled = settings.enabledTools.contains("read_file")
    // 联网说明两种文案取较长者：本轮传输方式尚未选定，按保守口径预留。
    val searchChars = maxOf(
        systemSegmentText(settings.verbosity, outputLanguageInstruction, personaPrompt, settings.searchEnabled, nativeToolsOnly = true, execStrategyEnabled = execStrategyEnabled, readFileEnabled = readFileEnabled).length,
        systemSegmentText(settings.verbosity, outputLanguageInstruction, personaPrompt, settings.searchEnabled, nativeToolsOnly = false, execStrategyEnabled = execStrategyEnabled, readFileEnabled = readFileEnabled).length
    )
    return searchChars + visibleSummary.length + MemoryInjection.render(memories).length
}

/**
 * 纯静态 system 段字符数（不含动态记忆与摘要），供 ToolOutputBudgetLedger
 * 计算稳定预算种子使用：避免记忆/摘要波动触发历史工具信封重截断。
 */
internal fun estimateStaticSystemPromptChars(
    settings: AppSettings,
    personaPrompt: String?,
    outputLanguageInstruction: String?
): Int {
    val execStrategyEnabled = settings.enabledTools.contains("run_shell")
    val readFileEnabled = settings.enabledTools.contains("read_file")
    return maxOf(
        systemSegmentText(settings.verbosity, outputLanguageInstruction, personaPrompt, settings.searchEnabled, nativeToolsOnly = true, execStrategyEnabled = execStrategyEnabled, readFileEnabled = readFileEnabled).length,
        systemSegmentText(settings.verbosity, outputLanguageInstruction, personaPrompt, settings.searchEnabled, nativeToolsOnly = false, execStrategyEnabled = execStrategyEnabled, readFileEnabled = readFileEnabled).length
    )
}
