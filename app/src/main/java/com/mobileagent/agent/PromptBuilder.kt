package com.mobileagent.agent

import com.mobileagent.data.repo.MemoryInjection
import com.mobileagent.data.task.TaskSnapshot
import com.mobileagent.data.task.TaskSnapshots
import com.mobileagent.model.ROLE_SYSTEM
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.Verbosity
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.WireMessage
import com.mobileagent.util.AppLog
import kotlinx.serialization.json.JsonPrimitive

/**
 * 提示词装配（第 4 阶段从 [AgentRunner] 抽出的 PromptBuilder）。
 *
 * 职责边界：把回灌历史、静态/动态 system 段组装成最终 `messages` 列表，并把本轮
 * 实际请求的三段前缀哈希交给 [PrefixCacheWatcher]。不读库、不发网络、不写消息。
 *
 * 前缀缓存不变量（与抽取前逐行一致，勿改顺序与文案）：
 * - 静态 system 段（风格/语言/人设/联网）始终置顶为 messages[0]；
 * - 摘要 → 未完成任务快照 → 续跑兜底 → 恢复的 server_tool_calls 依次在历史之前；
 * - 任务锚点/长期记忆/相关技能作为独立 system 插在全部历史之后、本轮用户提问之前；
 * - 所有 system 段均保持 ROLE_SYSTEM，不触碰 thinking 块（reasoningContent 由历史装配负责）。
 */
internal class PromptBuilder {

    suspend fun buildMessages(
        history: List<HistoryItem>,
        personaPrompt: String?,
        searchEnabled: Boolean,
        memories: List<String>,
        visionEnabled: Boolean,
        contextSummary: String?,
        carryOver: TaskSnapshot? = null,
        userText: String = "",
        verbosity: Verbosity = Verbosity.NORMAL,
        /** 已渲染好的「输出语言」指令；null = 不注入（单测/未提供语言时）。 */
        outputLanguageInstruction: String? = null,
        /** 是否注入「命令串行化 + 少重复读」的执行策略（run_shell 启用时）。 */
        execStrategyEnabled: Boolean = false,
        /**
         * 预置好的任务状态块正文；null = 不注入。
         *
         * 1.21.12 起不再在此处现算：是否补回目标由 [run] 按当前裁剪后的历史判定；
         * 持久化任务状态存在时，进度块会随轮次更新并注入每轮请求。
         */
        taskAnchorText: String? = null,
        /** 服务商原生工具模式下，本轮不会声明本地函数/MCP/Skill/插件工具。 */
        nativeToolsOnly: Boolean = false,
        /** 是否按当前供应商协议回传归档消息中的 reasoning_content。 */
        replayReasoning: Boolean = false,
        /** 当前模型/端点是否支持 server_tool_calls 历史协议字段。 */
        replayNativeToolTraces: Boolean = false,
        /**
         * 本轮相关技能的注入文本（1.23.97）；null/空白 = 不注入。
         *
         * 刻意**不**拼进 system 正文：那段要跨轮逐字一致才能命中前缀缓存，而本参数按本轮
         * 输入筛选、每轮都不同。它进的是「历史之后、本轮用户提问之前」的独立 system 消息，
         * 与长期记忆同一条通道。
         */
        skillRelevantText: String? = null,
        /** 第 2 轮起工具循环中重召回的补充记忆：追加在历史尾部，避免回插第 1 轮 user 前撕裂前缀缓存。 */
        extraMemories: List<String> = emptyList(),
        /** 工具循环后续轮次（round > 1）将变化的任务锚点追加在历史尾部，保护首轮建立的前缀缓存。 */
        insertAnchorAtTail: Boolean = false,
        /** 是否注入 read_file 相关执行策略（read_file 启用时）；放末尾避免破坏位置参数调用。 */
        readFileEnabled: Boolean = true,
        /** 会话内跨轮新增的差量技能文本（方案 2）；追加在历史尾部以保护前序前缀。 */
        deltaSkillText: String? = null
    ): List<WireMessage> = buildList {
        // 按稳定性从高到低排列开头 system 段（均保持 ROLE_SYSTEM，不动权威性与单测契约）：
        // 1. 纯静态 systemWithStrategy 置顶（兼容 messages[0].role == "system" 的上游约束，并最大化前缀命中）
        val systemWithStrategy = systemSegmentText(
            verbosity = verbosity,
            outputLanguageInstruction = outputLanguageInstruction,
            personaPrompt = personaPrompt,
            searchEnabled = searchEnabled,
            nativeToolsOnly = nativeToolsOnly,
            execStrategyEnabled = execStrategyEnabled,
            readFileEnabled = readFileEnabled
        )
        if (systemWithStrategy.isNotBlank()) {
            add(WireMessage(role = ROLE_SYSTEM, content = JsonPrimitive(systemWithStrategy)))
        }
        // 2. 摘要仅在触发压缩时变化
        val visibleSummary = NativeToolTraceArchive.visibleSummary(contextSummary)
        if (visibleSummary.isNotBlank()) {
            add(
                WireMessage(
                    role = ROLE_SYSTEM,
                    content = JsonPrimitive("以下是更早对话的摘要，供参考：\n$visibleSummary")
                )
            )
        }
        // 3. 未完成任务快照紧跟摘要之后：都在历史之前，模型先看到「要接着做什么」
        if (carryOver != null) {
            add(WireMessage(role = ROLE_SYSTEM, content = JsonPrimitive(carryOver.renderForModel())))
        }
        // 4. 用户像在要求「继续」，但本次没有任何任务上下文：拦住模型拿工作区文件瞎猜
        TaskSnapshots.continuationGuard(userText, carryOver != null)?.let { guard ->
            add(WireMessage(role = ROLE_SYSTEM, content = JsonPrimitive(guard)))
        }
        // 摘要覆盖的旧 assistant 消息不再从 messages 表逐条回灌；但 server_tool_calls
        // 是协议状态，不是可摘要的自然语言。按原顺序恢复其完整 JSON 负载。
        if (replayNativeToolTraces) {
            addAll(NativeToolTraceArchive.restore(contextSummary, replayReasoning))
        }
        val compatibleHistory = if (replayNativeToolTraces) history else history.map { item ->
            item.copy(wire = item.wire.copy(serverToolCalls = null))
        }
        val wire = withVision(compatibleHistory, visionEnabled)
        // 任务锚点（1.21.7；1.21.12 改为外部判定 + 同一 run 只注入一次）：历史被预算裁剪后
        // 可能把本次任务的原文裁出去（长任务几十轮必发），模型只剩最近几条工具结果时会说
        // 「你没给我任务」然后自发乱干。正文非空即在全部历史之后插入一条 system 把它钉回来。
        val anchor = taskAnchorText?.let {
            WireMessage(role = ROLE_SYSTEM, content = JsonPrimitive(it))
        }
        val memoryMessage = memoryWireMessage(memories)
        // 本轮相关技能（1.23.97）：与记忆同一条通道（历史之后、本轮提问之前）。
        // 排序在记忆之后：记忆是「关于用户」，技能是「怎么做」，先给背景再给工具指引。
        val skillMessage = skillRelevantText?.takeIf { it.isNotBlank() }?.let {
            WireMessage(role = ROLE_SYSTEM, content = JsonPrimitive(it))
        }
        // 五节报告骨架（1.21.13 从 system 段挪到此处）已于 1.21.43 整体删除：
        // 它以 system 消息插在本轮用户消息之前，模型与用户都会读成「用户要求的格式」，
        // 而用户从未设置过。输出结构交给风格指令即可。
        val extraMemoryMessage = memoryWireMessage(extraMemories)
        val insertables = buildList {
            if (!insertAnchorAtTail) anchor?.let { add(it) }
            memoryMessage?.let { add(it) }
            skillMessage?.let { add(it) }
        }
        val deltaSkillMessage = deltaSkillText?.takeIf { it.isNotBlank() }?.let {
            WireMessage(role = ROLE_SYSTEM, content = JsonPrimitive(it))
        }
        val tailInsertables = buildList {
            if (insertAnchorAtTail) anchor?.let { add(it) }
            extraMemoryMessage?.let { add(it) }
            deltaSkillMessage?.let { add(it) }
        }
        if (insertables.isEmpty()) {
            addAll(wire)
        } else {
            // 独立 system 消息（锚点在前、记忆次之），位置在全部历史之后、
            // 本轮新用户消息之前：挨着当前提问放，比埋在 system 长串末尾更容易被模型用上；
            // 也避免它们挤占人设/风格段——那一段必须跨轮逐字一致，才能命中前缀缓存。
            val userIndex = wire.indexOfLast { matchesUserText(it, userText) }
            // 兜底：本轮用户消息带图片时 content 是多模态数组，文本匹配会落空；退到「最后一条 user」，
            // 它同样是本轮的提问（或收尾指令），插入在它前面依旧满足「历史之后」。
            val insertAt = if (userIndex >= 0) userIndex else wire.indexOfLast { it.role == ROLE_USER }
            if (insertAt >= 0) {
                addAll(wire.subList(0, insertAt))
                addAll(insertables)
                addAll(wire.subList(insertAt, wire.size))
            } else {
                // 外发序列里一条 user 消息都没有：任务原文已被裁出窗口，锚点/记忆只能挂在末尾。
                // 这正是「模型自问用户有没有发指令」的现场，留痕便于对照（1.23.9）。
                AppLog.info(
                    "context",
                    "外发序列无 user 消息：锚点=${anchor != null} 记忆=${memoryMessage != null}，" +
                        "历史 ${wire.size} 条"
                )
                addAll(wire)
                addAll(insertables)
            }
        }
        if (tailInsertables.isNotEmpty()) {
            addAll(tailInsertables)
        }
    }

    // system 段正文与字符估算已提到顶层 [SystemPromptEstimate.kt]（1.23.39）：
    // 团队派发前的预算预检必须复用同一份文本，不能另写一套估算口径。
    /** 把长期记忆拼成一条独立 system 消息；为空则不注入（保持旧行为：无记忆不提这段）。 */
    private fun memoryWireMessage(memories: List<String>): WireMessage? {
        // 文本由 MemoryInjection 统一生成：设置页「注入预览」调的是同一个函数，
        // 预览与线上因此逐字一致（1.21.21）。
        val text = MemoryInjection.render(memories)
        if (text.isEmpty()) return null
        return WireMessage(role = ROLE_SYSTEM, content = JsonPrimitive(text))
    }

    /**
     * 把本轮实际请求的三段前缀哈希交给 [PrefixCacheWatcher]（从 requestRound 移入）。
     *
     * 只观测、不改变请求内容；比对工具表、开头 system 段、去掉末尾最新消息后的
     * 稳定历史前缀（64 位 FNV-1a），以及影响缓存桶的模型/推理档位/温度配置，
     * 任一变化都会记入 lastChangedSegments。
     */
    fun observeHashes(request: ChatRequest, prefixCacheWatcher: PrefixCacheWatcher?) {
        val leadingSystems = request.messages.takeWhile { it.role == ROLE_SYSTEM }
        val nonLeadingHistory = request.messages.drop(leadingSystems.size)
        // 只哈希去掉尾部最新一条消息后的稳定历史前缀，并用 64 位 FNV-1a 覆盖全段，
        // 避免只看前 4 条 + 32 位 hashCode 导致原地压缩中段工具输出时误报「裁头」。
        val stableHistory = if (nonLeadingHistory.size > 1) {
            nonLeadingHistory.dropLast(1)
        } else {
            emptyList()
        }
        prefixCacheWatcher?.observeHashes(
            toolsHash = PrefixCacheWatcher.fnv1a64(
                request.tools.orEmpty().joinToString("\n") { tool ->
                    "${tool.type}:${tool.function?.name.orEmpty()}:${tool.function?.description.orEmpty()}:${tool.function?.parameters?.toString().orEmpty()}"
                }
            ),
            staticSystemHash = PrefixCacheWatcher.fnv1a64(
                leadingSystems.joinToString("\n---\n") { msg ->
                    msg.content?.toString().orEmpty()
                }
            ),
            historyPrefixHash = PrefixCacheWatcher.fnv1a64(
                stableHistory.joinToString("\n") { msg ->
                    "${msg.role}:${msg.toolCallId.orEmpty()}:${msg.toolCalls?.toString().orEmpty()}:${msg.reasoningContent.orEmpty()}:${msg.serverToolCalls?.toString().orEmpty()}:${PrefixCacheWatcher.fnv1a64(msg.content?.toString().orEmpty())}"
                }
            ),
            configHash = PrefixCacheWatcher.fnv1a64(
                "${request.model}|${request.reasoningEffort.orEmpty()}|${request.temperature?.toString().orEmpty()}"
            )
        )
    }
}
