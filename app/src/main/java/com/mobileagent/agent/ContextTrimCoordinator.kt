package com.mobileagent.agent

import com.mobileagent.model.MessageEntity
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.decodeAttachments
import com.mobileagent.model.Attachment
import java.io.File

/**
 * 从 [AgentRunner] 拆出的历史裁剪协作者（P2-3 第二批）。
 *
 * 装载阶段的裁剪入口 [trimHistory] 与配套的顶层纯函数（窗口裁剪、字符预算派生、
 * 按预算裁头、工具输出压缩、回灌计价、超长截断、工具配对修复）都在这里；
 * 全是纯函数、无状态、无 android 依赖。
 */

internal object ContextTrimCoordinator {
    /**
     * 按消息条数裁剪历史。
     * 只需丢弃窗口开头的孤儿 tool 消息（其前导 tool_calls 落在窗口外）；
     * 后续 repairToolPairing 还会兜底清理其余配对问题。
     *
     * 条数只是兜底（[MAX_HISTORY_MESSAGES]），真正的裁剪口径见 [trimHistoryByBudget]：
     * 工具密集会话里每条消息长度差异极大，按条数裁会「裁掉三条 = 丢掉半轮工具输出」
     * 或「留了四十条 = 全是短消息」，两种都错。
     */
    /**
     * [replayReasoning] 必须一路透传到 [wireCharCount]：预算计价要和**实际发送量**对齐。
     * 开关关闭时若仍按「含思考」计价，带思考的历史会被按超出实际体积的口径扣预算，
     * 长会话里是静默丢上下文，不报错、只在回答质量上显形（1.21.11 修）。
     */
    internal fun trimHistory(
        history: List<MessageEntity>,
        replayReasoning: Boolean,
        budgetChars: Int = MAX_HISTORY_CHARS,
        outputPolicyFor: (String?) -> ToolOutputPolicy = { ToolOutputPolicy.DEFAULT }
    ): List<MessageEntity> {
        // 先「压」再「删」：能原地压回预算就不裁头，前缀缓存才保得住（1.21.13）。
        // 压不动（几千条短消息这类病态）才回落到裁头，此时命中率让位于不超接口上限。
        val byBudget = spillHistoryToBudget(
            history, budgetChars, MIN_RECENT_MESSAGES, replayReasoning,
            outputPolicyFor = outputPolicyFor
        ) ?: trimHistoryByBudget(
            history, budgetChars, MIN_RECENT_MESSAGES, replayReasoning,
            floorChars = historyTrimFloorChars(budgetChars), outputPolicyFor = outputPolicyFor
        )
        return trimHistoryWindow(byBudget, MAX_HISTORY_MESSAGES)
    }
}

/**
 * 历史消息条数兜底上限。真正的裁剪口径是字符预算（见 [trimHistoryByBudget]），
 * 条数只防「极短消息堆到几千条」这种病态情况。原值 40 会误伤工具密集会话：
 * assistant(tool_calls) 与 tool 结果各占一条，40 条常常只覆盖 2~3 轮。
 */
internal const val MAX_HISTORY_MESSAGES = 200

/**
 * 触发摘要压缩的预算占上下文窗口的比例（与 [MAX_HISTORY_CHARS] 同一条不变式）。
 */
internal const val COMPRESS_BUDGET_RATIO = 0.85

/** 历史回灌的字符预算**回落值**（约 12k tokens），仅在未配置上下文窗口时使用。 */
private const val FALLBACK_HISTORY_CHARS = 48_000

/**
 * 历史回灌的字符预算**回落值**（约 12k tokens）。
 *
 * 1.21.36（P2-10）起已退化为 fallback：只有在设置里没填上下文窗口
 * （`contextWindowTokens <= 0`）时才用它，填了窗口走 [historyBudgetChars] 派生。
 * 保留常量是因为 [trimHistory] 的默认参数与既有注释口径仍引用它。
 *
 * 口径与 [ContextCompressor.DEFAULT_THRESHOLD_CHARS]（40_000）配套：
 * 压缩阈值必须小于预算，才能保证「先摘要、后裁剪」，否则预算先砍掉的部分
 * 永远进不了摘要，等于直接丢历史。
 */
internal const val MAX_HISTORY_CHARS = FALLBACK_HISTORY_CHARS

/** 预算裁剪后至少保留的最近消息条数，避免一条超长工具输出把上下文削成一条。 */
internal const val MIN_RECENT_MESSAGES = 6

/**
 * 按消息条数裁剪历史（纯函数，便于单测）。
 * 只需丢弃窗口开头的孤儿 tool 消息（其前导 tool_calls 落在窗口外）；
 * 后续 repairToolPairing 还会兜底清理其余配对问题。
 * 注意：绝不能按「窗口内第一条 user 对齐」裁剪——工具调用密集的会话里，
 * 窗口可能被 assistant/tool 消息塞满，窗口内唯一的 user 就是刚发的新消息，
 * 按它对齐等于把整段历史丢掉，模型只剩系统提示词 + 新消息（已复现过该事故）。
 */
/** 条数兜底窗口的滞回水位：超限后回落到 80%，避免超过 200 条后每轮滑窗 1 条清空前缀缓存。 */
internal fun historyWindowFloorMessages(maxMessages: Int): Int {
    if (maxMessages <= 1) return maxMessages
    return ((maxMessages.toLong() * 4L) / 5L).toInt().coerceIn(1, maxMessages - 1)
}

internal fun trimHistoryWindow(
    history: List<MessageEntity>,
    maxMessages: Int,
    floorMessages: Int = historyWindowFloorMessages(maxMessages)
): List<MessageEntity> {
    if (history.size <= maxMessages) return history
    val targetKeep = if (floorMessages in 1 until maxMessages) floorMessages else maxMessages
    val recent = history.takeLast(targetKeep)
    // 窗口开头必须是 assistant（带 tool_calls）或 user；孤儿 tool 会被接口拒收，
    // repairToolPairing 只清理窗口内部，窗口边界的孤儿只能在这里处理。
    val firstNonTool = recent.indexOfFirst { it.role != ROLE_TOOL }
    // 独立快照：调用方虽是立即消费，但返回视图就是给未来埋雷（同族 CME 已两次上线）
    return if (firstNonTool >= 0) recent.subList(firstNonTool, recent.size).toList() else emptyList()
}

/**
 * 未配置上下文窗口时的历史字符预算回落值。
 *
 * 与 `MAX_HISTORY_CHARS` 是同一个数：常量升级为文件级副本（原 AgentRunner
 * private companion 成员对跨文件默认参数不可见），供 [historyBudgetChars] 与
 * [trimHistory] 的默认参数使用。改一处必须改两处。
 */

/**
 * 历史回灌预算相对上下文窗口的占比：留 35% 给本轮系统提示、工具 schema、JSON
 * 结构开销与回复。
 *
 * 与 `TokenBudget.COMPRESS_WINDOW_RATIO`（0.5，压缩阈值）不是同一条口径：那个决定
 * 「何时开始摘要」，这个决定「回灌上限」。0.65 必须大于它，否则还没摘要就被裁掉。
 *
 * 字符换算不在本文件做：统一走 [RequestBudget.contentCharsForInputTokens]，
 * 保证「预算层字符额度」与「预检层 token 估算」互为逆运算（1.23.36 修复 R1）。
 */
private const val HISTORY_WINDOW_RATIO = 0.65

/** 本地内存/请求体保护上限；远高于旧 240K 字符硬顶，但不盲目填满百万 token 窗口。 */
internal const val LOCAL_HISTORY_MAX_CHARS = 1_500_000

/**
 * 图片按固定占位成本计入预算；具体 token 数以模型 usage 为准。
 *
 * 1.23.111 系数校准：占位 3_072→2_560 与 2.5 字符/token 配套，
 * 保证每张图仍折算 1024 tokens（2560 ÷ 2.5），与 `RequestBudget.IMAGE_TOKEN_ESTIMATE`
 * 及 `RequestDiagnostics` 的 image_url 占位一致。
 */
internal const val IMAGE_ATTACHMENT_ESTIMATE_CHARS = 2_560

/**
 * 由设置的上下文窗口（token）派生历史回灌的**字符**预算（纯函数，便于单测）。
 *
 * - `contextWindowTokens <= 0`（未配置）→ 返回 [FALLBACK_HISTORY_CHARS]（48_000），
 *   与派生前的行为**逐字一致**，未填窗口的用户无感；
 * - 否则 `（windowTokens − outputReserveTokens）× 0.65` 得历史 token 额度，再经
 *   [RequestBudget.contentCharsForInputTokens] 换算成字符；钳在 [24_000, LOCAL_HISTORY_MAX_CHARS]。
 *
 * `outputReserveTokens`（默认 0 = 不扣减，兼容旧口径）必须与预算预检
 * [RequestBudget.outputReserveFor] 同源派生：历史预算来自「输入额度」而非全窗口，
 * 否则会出现裁剪层放行、预检层拒绝的撞墙（1.23.24 修）。
 *
 * 1.23.36 修复（R1）：字符换算必须走 [RequestBudget.contentCharsForInputTokens]，
 * 即 `× 3 ÷ SAFETY_FACTOR`。此前直接 `× 3`，比预检口径宽 8%——历史按水位用满时，
 * 序列化后的 JSON 结构开销会把请求顶过预检上限，表现为长会话必定失败
 * （实测 162797 字符 / 58607 tokens，额度 57600）。
 *
 * 同时修正地板：原实现无条件 `coerceIn(24_000, …)`，在 8K 这类小窗口下地板反而
 * 高于整个输入额度（6,000 tokens ≈ 16,666 字符），裁到 24,000 仍然必超。
 * 现在地板取 `min(24_000, 输入额度字符数)`——小窗口按真实额度走，不硬抬。
 */
internal fun historyBudgetChars(contextWindowTokens: Int, outputReserveTokens: Int = 0): Int {
    if (contextWindowTokens <= 0) return FALLBACK_HISTORY_CHARS
    val inputWindowTokens = (contextWindowTokens - outputReserveTokens).coerceAtLeast(0)
    val historyTokens = (inputWindowTokens * HISTORY_WINDOW_RATIO).toInt()
    val budget = RequestBudget.contentCharsForInputTokens(historyTokens)
    // 地板至少 1：返回 0 会被下游当成「未配置预算」而整段放行（trimHistory 的 maxChars<=0 分支）。
    val floor = minOf(MIN_HISTORY_CHARS, RequestBudget.contentCharsForInputTokens(inputWindowTokens))
        .coerceAtLeast(1)
    return budget.coerceIn(floor, LOCAL_HISTORY_MAX_CHARS)
}

/** 历史预算的期望下限（避免极小窗口把历史削成零）；实际不会超过输入额度。 */
private const val MIN_HISTORY_CHARS = 24_000

/**
 * 主模型与备用模型共用的历史预算：按所有候选模型中最严格的输入额度裁剪。
 * 未知窗口按既有 48K 字符保守回退，避免备用模型能力缺失时沿用主模型的大窗口。
 */
internal fun strictestHistoryBudgetChars(modelBudgets: List<Pair<Int, Int>>): Int {
    if (modelBudgets.isEmpty()) return FALLBACK_HISTORY_CHARS
    return modelBudgets.minOf { (windowTokens, outputReserveTokens) ->
        historyBudgetChars(windowTokens, outputReserveTokens)
    }
}

/**
 * 按字符预算裁剪历史（纯函数，便于单测）。
 *
 * 从尾部向前累计「回灌长度」（见 [wireCharCount]），超预算就在切点截断。
 * 与 [trimHistoryWindow] 的分工：条数是兜底，预算是主口径——工具密集会话里
 * 一条工具输出 8000 字符，一条寒暄 20 字符，按条数裁无法表达「保留多少上下文」。
 *
 * 两条不变式：
 * 1. 至少保留最近 [minRecentMessages] 条（除非列表本身更短），避免一条超长输出吞掉整个上下文；
 * 2. 切点不能落在 assistant(tool_calls) 与其 tool 结果之间——否则接口 400。
 *    这里向前回退到带 tool_calls 的 assistant，不依赖下游 repairToolPairing 兜底
 *    （下游只修窗口内部配对的残缺，边界孤儿由它兜底代价更高）。
 */
internal fun trimHistoryByBudget(
    history: List<MessageEntity>,
    maxChars: Int,
    minRecentMessages: Int = 6,
    replayReasoning: Boolean = false,
    floorChars: Int = 0,
    outputPolicyFor: (String?) -> ToolOutputPolicy = { ToolOutputPolicy.DEFAULT }
): List<MessageEntity> {
    if (history.isEmpty()) return history
    if (maxChars <= 0) return history
    // 滞回（1.21.30 L1）：与 [trimHistoryItemsByBudget] 同口径——没越预算就整段保留，
    // 越了才回落到 floorChars 水位。切点不随每条新消息逐格漂移，前缀缓存才能复用。
    var used = 0
    var total = 0
    for (i in history.indices.reversed()) total += wireCharCount(history[i], replayReasoning, outputPolicyFor(history[i].name))
    val waterLine = if (floorChars in 1 until maxChars) floorChars else maxChars
    // 同 [trimHistoryItemsByBudget]：未越预算整段保留，否则 start 停在 size，
    // subList(size, size) 会返回空列表，把历史全丢掉。
    if (total <= maxChars) return history
    var start = history.size
    val minRecent = minRecentMessages.coerceAtLeast(1)
    for (i in history.indices.reversed()) {
        val cost = wireCharCount(history[i], replayReasoning, outputPolicyFor(history[i].name))
        val kept = history.size - i
        val mustKeep = kept <= minRecent
        if (!mustKeep && used + cost > waterLine) break
        used += cost
        start = i
    }
    if (start == 0) return history
    // 切点若落在 tool 结果上，向前回退到它的 assistant(tool_calls)。
    // start 上界必须夹住：滞回分支里「未越预算」时 start 停在 history.size，
    // 这时直接读 history[start] 会越界（本函数的滞回改造才让它成为可达路径）。
    while (start in 1 until history.size && history[start].role == ROLE_TOOL) start--
    // 同上：返回独立快照，不与父列表共享
    return history.subList(start, history.size).toList()
}

/**
 * 装载阶段的「不裁头」压缩：把最老的若干条工具输出原地压短到预算内。
 *
 * 与 [trimHistoryByBudget] 的区别是「删 vs 压」：裁头会清空前缀缓存（供应商按最长
 * 公共前缀计价），长会话里每进入工具轮就裁一次，命中率就被反复打回原点。这里压的是
 * 老工具输出的正文，消息条数、角色、顺序全不变，占位文本由原长度确定性生成，
 * 因此同一条历史在任何一轮都压出同一个字符串，前缀断点只向后移动。
 *
 * @return 压缩后的独立快照；不需要压缩、没有可压项、或压完仍超
 *         [maxChars] × 2（堆的是不可压缩长正文）时返回 null，
 *         调用方据此回落到 [trimHistoryByBudget] 的裁头逻辑
 */
internal fun spillHistoryToBudget(
    history: List<MessageEntity>,
    maxChars: Int,
    minRecentMessages: Int = 6,
    replayReasoning: Boolean = false,
    floorChars: Int = historySpillFloorChars(maxChars),
    outputPolicyFor: (String?) -> ToolOutputPolicy = { ToolOutputPolicy.DEFAULT }
): List<MessageEntity>? {
    if (history.isEmpty()) return null
    if (maxChars <= 0) return null
    var total = history.sumOf { wireCharCount(it, replayReasoning, outputPolicyFor(it.name)) }
    if (total <= maxChars) return null
    val waterLine = if (floorChars in 1 until maxChars) floorChars else maxChars
    val out = history.toMutableList()
    // 最近 N 条一律不动：那是本轮任务正在用的工具结果，压了等于逼模型重跑一遍
    val protectFrom = (history.size - minRecentMessages).coerceAtLeast(0)
    var changed = false
    for (i in 0 until protectFrom) {
        if (total <= waterLine) break
        val message = out[i]
        if (message.role != ROLE_TOOL) continue
        // 错误结果与连续前缀类结果都不能被通用头尾压缩破坏；超预算时交回裁剪器。
        if (message.status == STATUS_ERROR || OutputClipping.looksLikeFailure(message.content)) continue
        if (outputPolicyFor(message.name).clipMode == ToolOutputClipMode.PREFIX) continue
        val spilled = spilledToolContent(message.content) ?: continue
        val before = wireCharCount(message, replayReasoning, outputPolicyFor(message.name))
        val next = message.copy(content = spilled)
        val after = wireCharCount(next, replayReasoning, outputPolicyFor(next.name))
        if (after >= before) continue
        total -= (before - after)
        out[i] = next
        changed = true
    }
    // 压完仍明显超预算（>2 倍，说明堆的是不可压缩的长正文）才交回裁头；
    // 略超预算宁可接受——MAX_HISTORY_CHARS 只是自设预算，离模型窗口还远，
    // 而裁头一次的代价是把整段前缀缓存清零。与 items 版口径一致。
    return out.takeIf { changed && total <= maxChars * SPILL_TOLERANCE_FACTOR }
}

/** 单条消息回灌给接口时的字符量（tool 结果会被 [clipToolOutput] 截断后再算）。 */
internal fun wireCharCount(
    message: MessageEntity,
    replayReasoning: Boolean = false,
    outputPolicy: ToolOutputPolicy = ToolOutputPolicy.DEFAULT
): Int {
    val contentChars = if (message.role == ROLE_TOOL) {
        clipToolOutputForModel(message.content, isError = message.status == STATUS_ERROR, policy = outputPolicy).length
    } else {
        message.content.length
    }
    val callChars = message.toolCallsJson?.length ?: 0
    // 服务端原生工具轨迹与引用标注同样进入最终 WireMessage；不能只按正文计价。
    val nativeTraceChars = (message.serverToolCallsJson?.length ?: 0) + (message.annotationsJson?.length ?: 0)
    // 思考过程只在开关打开时才会回灌给接口，因此只在打开时计价：
    // 关闭时照旧相加，会让带思考的历史按超出实际发送量的体积扣预算，
    // 长会话里表现为静默丢掉真实上下文（1.21.11 修）。
    // 口径与 [trimHistoryItemsByBudget] 对齐——那边量的是已被 toWireMessage
    // 门控过的 wire.reasoningContent，天然只算「打开时」那部分。
    val reasoningChars = if (replayReasoning) (message.reasoningContent?.length ?: 0) else 0
    // user 文本附件会在 contentFor 展开后进入最终消息；预算按展开文本估算，不只看 DB 正文。
    // 图片没有统一的跨模型 token 公式，暂以保守占位计入，再由服务端 usage 校准。
    val attachmentChars = if (message.role == ROLE_USER) {
        decodeAttachments(message.attachmentsJson).sumOf { attachment ->
            when (attachment.kind) {
                Attachment.KIND_TEXT -> minOf(File(attachment.path).length(), MAX_ATTACHMENT_CHARS.toLong()).toInt() + 256
                Attachment.KIND_IMAGE -> IMAGE_ATTACHMENT_ESTIMATE_CHARS
                else -> 256
            }
        }
    } else 0
    return contentChars + callChars + nativeTraceChars + reasoningChars + attachmentChars
}

/**
 * 超长工具输出首尾截断（纯函数，便于单测）。
 * 单条工具输出上限 8000 字符，一条 `cat 大文件` 就足以吃掉四分之一预算；
 * 但工具输出常是「头几行是命令回显、尾部几行是结论」，所以保头 2000 + 尾 500。
 */
internal fun clipToolOutput(
    content: String,
    head: Int = TOOL_OUTPUT_HEAD_CHARS,
    tail: Int = TOOL_OUTPUT_TAIL_CHARS
): String {
    if (head < 0 || tail < 0) return content
    if (content.length <= head + tail) return content
    // 切点落在代理对中间时各让出 0.5 个码点：孤立代理进历史后会被序列化成 `�`
    // 或被 OpenAI 兼容接口直接拒收。PREFIX 分支早已对齐，HEAD_TAIL 这一半必须同口径。
    val headEnd =
        if (head in 1 until content.length && Character.isLowSurrogate(content[head])) head - 1 else head
    var tailStart = content.length - tail
    if (tailStart in 1 until content.length && Character.isLowSurrogate(content[tailStart])) tailStart += 1
    if (tailStart <= headEnd) return content
    val omitted = tailStart - headEnd
    return content.substring(0, headEnd) +
        "\n…（已省略 $omitted 字符）…\n" +
        content.substring(tailStart)
}

internal const val TOOL_OUTPUT_HEAD_CHARS = 2000
internal const val TOOL_OUTPUT_TAIL_CHARS = 500

/**
 * 修掉历史里的 tool 配对问题：
 * - assistant 声明了、但后面没有对应结果的 tool_call（上一次生成被取消/中断会留下半截记录）；
 * - 找不到前导 tool_calls 的孤儿 tool 消息（失败助手消息不回灌、消息被删除等）。
 * 两类都会让 OpenAI 兼容接口直接报 400，回灌前先对齐。
 */
internal fun repairToolPairing(items: List<HistoryItem>): List<HistoryItem> {
    val repaired = mutableListOf<HistoryItem>()
    var index = 0
    while (index < items.size) {
        val item = items[index]
        val wire = item.wire
        if (wire.role == ROLE_ASSISTANT && !wire.toolCalls.isNullOrEmpty()) {
            // 本轮的工具结果必须紧跟在 assistant 消息之后
            var end = index + 1
            while (end < items.size && items[end].wire.role == ROLE_TOOL) end++
            val answered = items.subList(index + 1, end)
                .mapNotNull { it.wire.toolCallId?.takeIf { id -> id.isNotBlank() } }
                .toSet()
            val seenCallIds = mutableSetOf<String>()
            val keptCalls = wire.toolCalls.filter {
                it.id.isNotBlank() && it.id in answered && seenCallIds.add(it.id)
            }
            val keptIds = keptCalls.map { it.id }.toSet()
            if (keptCalls.isNotEmpty() || wire.content != null) {
                repaired += HistoryItem(wire.copy(toolCalls = keptCalls.takeIf { it.isNotEmpty() }), item.images)
            }
            val emittedIds = mutableSetOf<String>()
            items.subList(index + 1, end).forEach { tool ->
                val callId = tool.wire.toolCallId
                if (callId != null && callId in keptIds && emittedIds.add(callId)) repaired += tool
            }
            index = end
        } else if (wire.role == ROLE_TOOL) {
            index++
        } else {
            repaired += item
            index++
        }
    }
    return repaired
}
