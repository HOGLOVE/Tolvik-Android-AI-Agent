package com.mobileagent.agent

import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.net.WireMessage
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * 回灌历史（[HistoryItem]）的字符预算裁剪。
 *
 * 与 [trimHistoryByBudget]（按 [com.mobileagent.model.MessageEntity] 裁）的分工：
 * 那个只在开跑前裁一次；本函数在**工具轮次之间**再裁一次，因为长任务会跑几十轮，
 * 每轮都往 wireHistory 追加 assistant(tool_calls) + tool 结果，不裁就会一路膨胀到接口 400。
 *
 * 不变式与 [trimHistoryByBudget] 一致：至少保留最近 [minRecentMessages] 条；
 * 切点不能落在 tool 结果上（否则接口拒收孤儿 tool 消息）。
 */
internal fun trimHistoryItemsByBudget(
    items: List<HistoryItem>,
    maxChars: Int,
    minRecentMessages: Int = 6,
    floorChars: Int = 0,
    /**
     * 当前任务的用户原文（1.23.9）。非空时，裁头后若这条消息被裁出窗口，会把它（超长则截断到
     * [PINNED_TASK_MAX_CHARS]）固定在保留段之前。
     *
     * 为什么：`minRecentMessages` 只保护「最近几条」，不保护任务原文。大体积工具输出堆起来后，
     * 原文被整段裁掉，模型视野里只剩工具结果和排在末尾的记忆块，表现为「忘了任务、自问用户有没有发指令」。
     */
    pinUserText: String? = null
): List<HistoryItem> {
    if (items.isEmpty()) return items.toList()
    if (maxChars <= 0) return items.toList()
    // 入参规整：<=0 按 1 处理。用 coerce 而非 require——这是「至少留一条」的兜底，
    // 不该给现有调用方新增崩溃路径。1.21.14 修复 #6：minRecentMessages=0 且首条即超预算时
    // 首轮就 break，start 停在 items.size，下面的 while 会读 items[size] 越界。
    val minRecent = minRecentMessages.coerceAtLeast(1)
    // 滞回（1.21.30 L1）：先判总量是否已越预算。没越就整段保留，切点不动——
    // 这正是缓存前缀能复用的前提；一旦越了，直接回落到 floorChars 水位，而不是
    // 只丢掉刚越线的那一条。否则每追加一条消息切点就漂一格，供应商按最长公共前缀
    // 计价，128-token 粒度的匹配会反复落空（本项要修的就是这个）。
    val total = items.sumOf { wireItemCharCount(it) }
    // 水位必须低于预算才叫滞回；不合法（>=maxChars）时退回原语义，不做二次裁。
    val waterLine = if (floorChars in 1 until maxChars) floorChars else maxChars
    // 没越预算就整段保留。这一步不能省：下面 start 初值是 items.size，
    // 落进 subList(size, size) 会返回空列表，等于把整段历史丢掉。
    if (total <= maxChars) return items.toList()

    // 任务原文固定（1.23.9）。它会被放在保留段之前，体积必须先从水位里预留出来：
    // 否则「裁到水位 + 固定消息」下一轮又越预算，切点逐轮漂移，前缀缓存反复失效。
    // 只有它落在最近 minRecent 条之外才预留——在保护窗口内它本来就不会被裁。
    val pinIdx = if (pinUserText.isNullOrBlank()) -1 else items.indexOfLast { isTaskUserItem(it, pinUserText) }
    val pinned = if (pinIdx >= 0) clipPinnedTask(items[pinIdx]) else null
    val reserve = if (pinned != null && pinIdx < items.size - minRecent) wireItemCharCount(pinned) else 0

    var used = reserve
    var start = items.size
    for (i in items.indices.reversed()) {
        // 已预留的固定消息若恰好在保留段内，不重复计价
        val cost = if (i == pinIdx && reserve > 0) 0 else wireItemCharCount(items[i])
        val kept = items.size - i
        if (kept > minRecent && used + cost > waterLine) break
        used += cost
        start = i
    }
    if (start == 0) return items.toList()
    // 切点若落在 tool 结果上，向前回退到它的 assistant(tool_calls)。
    // start 上界也要夹住：等于 items.size 时下面会读 items[size]（越界），
    // 上面的 coerce 已让它不可达，这里留第二道防御。
    while (start in 1 until items.size && items[start].wire.role == ROLE_TOOL) start--
    if (start == 0) return items.toList()
    // 必须返回独立快照：调用方的模式是 wireHistory.clear() 后 addAll(返回值)，
    // 若返回 subList 视图，clear() 会令视图作废 → ConcurrentModificationException
    // （1.20.3 真机堆栈实证，长会话触发预算裁剪时必炸）。
    val tail = items.subList(start, items.size)
    if (pinned != null && pinIdx in 0 until start) {
        return buildList(tail.size + 1) {
            add(pinned)
            addAll(tail)
        }
    }
    return tail.toList()
}

/** 固定的任务原文最多保留多少字符（超出截断，截断是确定性的，跨轮逐字一致）。 */
internal const val PINNED_TASK_MAX_CHARS = 8_000

private const val PINNED_TASK_CLIP_NOTICE = "\n…（任务原文较长，此处只保留开头）"

/**
 * 该条历史是否就是「当前任务的用户原文」。
 *
 * 在 [matchesUserText]（相等 / 带附件块的前缀）之外，认「已被截断固定过」的形态：
 * 原文超过 [PINNED_TASK_MAX_CHARS] 时，固定后的文本是原文开头加提示，
 * 下一次裁剪必须仍能认出它，否则固定消息会在第二次裁剪时丢掉。
 */
internal fun isTaskUserItem(item: HistoryItem, userText: String): Boolean {
    if (matchesUserText(item.wire, userText)) return true
    val task = userText.trim()
    if (task.length <= PINNED_TASK_MAX_CHARS) return false
    if (item.wire.role != ROLE_USER) return false
    val text = userMessageText(item.wire.content) ?: return false
    return text.startsWith(safeHead(task, PINNED_TASK_MAX_CHARS))
}

private fun safeHead(text: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return text
    var end = maxChars
    if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
    return text.substring(0, end)
}

private fun safeTail(text: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return text
    var start = text.length - maxChars
    if (start < text.length && Character.isLowSurrogate(text[start])) start++
    return text.substring(start)
}

/** 固定前的体积控制：只截断纯文本正文；多模态数组（带图）原样保留。幂等。 */
private fun clipPinnedTask(item: HistoryItem): HistoryItem {
    val text = (item.wire.content as? JsonPrimitive)?.contentOrNull ?: return item
    if (text.length <= PINNED_TASK_MAX_CHARS + PINNED_TASK_CLIP_NOTICE.length) return item
    val clipped = safeHead(text, PINNED_TASK_MAX_CHARS) + PINNED_TASK_CLIP_NOTICE
    return HistoryItem(item.wire.copy(content = JsonPrimitive(clipped)), item.images)
}

/**
 * 预算超限时**不出手裁头**，改为原地压缩最老的几条工具输出。
 *
 * 原因：供应商的前缀缓存按「消息序列最长公共前缀」计价命中。从头部删消息等于把
 * 缓存前缀清零——每裁一次，system 段之后的全部 token 都变成 miss，长任务里表现为
 * 缓存命中率长期只有个位数百分比。改成本地压缩后：被压的那条仍在原位，
 * 占位文本由「原文长度」确定性生成，同一条原内容在任何一轮、任何一个 run 里
 * 都压出同一个字符串，因此前缀断点只会单调向后移动，不会回退。
 *
 * 与 [trimHistoryItemsByBudget] / [trimHistoryByBudget] 的分工：本函数先跑，
 * 压完仍超预算（极端情况：几千条短消息）才回落到裁头。
 */
internal const val SPILL_HEAD_CHARS = 300
internal const val SPILL_TAIL_CHARS = 120

/** 压缩标记：已带它的正文不再二次压缩（幂等，前缀才能跨轮稳定）。 */
private const val SPILL_MARK = "为稳定缓存前缀"

/** 压缩占位文本；同一原文长度 → 同一文本。 */
internal fun spillNotice(omitted: Int): String = "\n…（$SPILL_MARK，已省略 $omitted 字符）…\n"

/**
 * 把一条工具输出正文压到「头 [SPILL_HEAD_CHARS] + 尾 [SPILL_TAIL_CHARS]」。
 *
 * @return 压缩后的正文；不可压（已压过 / 本来就短 / 压完不更短）时返回 null
 */
internal fun spilledToolContent(content: String): String? {
    if (content.contains(SPILL_MARK)) return null
    if (content.length <= SPILL_HEAD_CHARS + SPILL_TAIL_CHARS) return null
    val head = safeHead(content, SPILL_HEAD_CHARS)
    val tail = safeTail(content, SPILL_TAIL_CHARS)
    val omitted = (content.length - head.length - tail.length).coerceAtLeast(0)
    val next = head + spillNotice(omitted) + tail
    return next.takeIf { it.length < content.length }
}

/**
 * 压缩后仍可接受的体积倍数：压完仍超过 [maxChars] × 该系数，才认为「堆的是不可压缩的
 * 长正文」，交回裁头。
 *
 * 为什么容忍超额：`MAX_HISTORY_CHARS` 只是自设预算（约 12k tokens），离模型窗口上限还很远，
 * 略超完全能发出去；而裁头一次就把整段前缀缓存清零。所以宁可变长一点，也不要白丢缓存。
 */
internal const val SPILL_TOLERANCE_FACTOR = 2

/**
 * 在不动消息顺序、不删任何消息的前提下把回灌体积压回预算内。
 *
 * 压缩顺序固定为「从最老往新」，且跳过最近 [minRecentMessages] 条：
 * 当前任务刚产生的工具结果必须原样保留，压缩它们等于让模型重跑。
 *
 * @return 压缩后的独立快照；不需要压缩、没有可压项、或压完仍超
 *         [maxChars] × [SPILL_TOLERANCE_FACTOR] 时返回 null，
 *         调用方据此回落到 [trimHistoryItemsByBudget] 的裁头逻辑
 */
/** 原地压缩触发后的滞回水位：一次性压到预算的 75%，避免紧贴预算线每轮抖动前缀。 */
internal fun historySpillFloorChars(budgetChars: Int): Int {
    if (budgetChars <= 1) return 0
    return ((budgetChars.toLong() * 3L) / 4L).toInt().coerceIn(1, budgetChars - 1)
}

internal fun spillHistoryItemsToBudget(
    items: List<HistoryItem>,
    maxChars: Int,
    minRecentMessages: Int = 6,
    floorChars: Int = historySpillFloorChars(maxChars),
    outputPolicyFor: (String?) -> ToolOutputPolicy = { ToolOutputPolicy.DEFAULT }
): List<HistoryItem>? {
    if (items.isEmpty()) return null
    if (maxChars <= 0) return null
    var total = items.sumOf { wireItemCharCount(it) }
    if (total <= maxChars) return null
    val waterLine = if (floorChars in 1 until maxChars) floorChars else maxChars
    val out = items.toMutableList()
    // 1.21.14 修复 #6b：与 [trimHistoryItemsByBudget] 同口径取下限 1。直接减 minRecentMessages 时，
    // 传负数会让 protectFrom 超过 items.size，下面的 out[i] 随即越界。
    val minRecent = minRecentMessages.coerceAtLeast(1)
    val protectFrom = (items.size - minRecent).coerceAtLeast(0)
    var changed = false
    for (i in 0 until protectFrom) {
        if (total <= waterLine) break
        val wire = out[i].wire
        if (wire.role != ROLE_TOOL) continue
        // 错误结果与 PREFIX 结果都必须原样保留；不能让通用头尾压缩器切掉错误行或文件中段。
        if (outputPolicyFor(wire.name).clipMode == ToolOutputClipMode.PREFIX) continue
        val content = (wire.content as? JsonPrimitive)?.contentOrNull ?: continue
        if (OutputClipping.looksLikeFailure(content)) continue
        val spilled = spilledToolContent(content) ?: continue
        val before = wireItemCharCount(out[i])
        val next = HistoryItem(wire.copy(content = JsonPrimitive(spilled)), out[i].images)
        val after = wireItemCharCount(next)
        if (after >= before) continue
        total -= (before - after)
        out[i] = next
        changed = true
    }
    return out.takeIf { changed && total <= maxChars * SPILL_TOLERANCE_FACTOR }
}

/**
 * 裁头触发后回落的滞回水位（1.21.30 L1）。
 *
 * 取预算的一半作为基准，但**不得低于** [ContextCompressor.DEFAULT_THRESHOLD_CHARS]：
 * 水位若低于压缩阈值，历史会先被裁到水位，之后再也凑不到压缩阈值——
 * 等于跳过「先摘要、后裁剪」的次序，直接丢历史。实测预算 48_000 的一半是 24_000，
 * 远低于阈值 40_000，所以这个钳制必须写在这里，不能靠调用方自觉。
 *
 * @return 合法水位；返回值不在 `1 until budgetChars` 范围内时表示「不做滞回」，
 *         调用方按旧语义处理（整段与预算比较，越线即裁）。
 */
internal fun historyTrimFloorChars(budgetChars: Int): Int {
    if (budgetChars <= 1) return 0
    val raised = maxOf(budgetChars / 2, ContextCompressor.DEFAULT_THRESHOLD_CHARS)
    return if (raised in 1 until budgetChars) raised else 0
}

/**
 * 单条回灌历史占用的字符量：正文 + 工具调用的参数 JSON。
 *
 * tool 正文按 `toolItem` 落进 wireHistory 时的口径算（那里已用
 * [clipToolOutputForModel] 截断过），所以这里直接量当前长度即可。
 * 图片不计——它由 [visionIndices] 单独限量。
 */
internal fun wireItemCharCount(item: HistoryItem): Int {
    val wire = item.wire
    val contentChars = com.mobileagent.net.estimateWireContentChars(wire.content)
    val callChars = wire.toolCalls?.sumOf { it.function.arguments.length } ?: 0
    // 思考过程也要计价：回传开关打开后它同样进线上请求。这与 AgentRunner 里
    // wireCharCount 的加法必须同步——两处任漏一处，实际体积都会静默超出预算。
    val reasoningChars = wire.reasoningContent?.length ?: 0
    return contentChars + callChars + reasoningChars
}

/**
 * 预检超限时的**最后一道降级**：从头部丢弃整段历史，直到让出的字符数覆盖 [needChars]。
 *
 * 只在 `RequestBudgetEstimate.exceeds` 为真时调用——正常路径（预算层已按同一口径
 * 留出 8% 结构余量）不会走到这里。与 `trimHistoryByBudget` 的区别：本函数作用在
 * **已渲染**的 wire 历史，字符量与预检同源；且不留水位、不做滞回，只求本次发得出去。
 *
 * 两条不变式（与裁剪器一致）：
 * 1. 至少保留最近 [minRecent] 条，避免一条超长工具输出把历史削空；
 * 2. 新窗口首条不能是 tool 消息（其 assistant(tool_calls) 已被丢弃 → 接口 400）。
 *
 * @return 丢弃后的历史；无法降级（条数不够或无需丢弃）时返回空列表，调用方据此判失败。
 */
internal fun degradeHistoryForBudget(
    items: List<HistoryItem>,
    needChars: Int,
    replayReasoning: Boolean = false,
    minRecent: Int = 6
): List<HistoryItem> {
    if (items.size <= minRecent || needChars <= 0) return emptyList()
    val limit = items.size - minRecent
    var cut = 0
    var freed = 0
    while (cut < limit && freed < needChars) {
        freed += historyItemChars(items[cut], replayReasoning)
        cut++
    }
    // 首条不能是 tool：先尝试向后跳过孤儿结果；若撞上 limit 仍停在 tool 上，
    // 则向前回退到完整保留该组 assistant(tool_calls) + tool 配对，绝不返回以孤儿 tool 开头的列表。
    while (cut < limit && items[cut].wire.role == ROLE_TOOL) cut++
    if (cut < items.size && items[cut].wire.role == ROLE_TOOL) {
        while (cut > 0 && items[cut].wire.role == ROLE_TOOL) cut--
    }
    if (cut <= 0) return emptyList()
    return items.subList(cut, items.size).toList()
}

// ============================================================================
// 超限降级的水位（1.23.118）
//
// 问题：`degradeHistoryForBudget` 的丢弃结果只活在本次请求的局部变量里，没回写会话。
// 下一轮从 DB 重新装配，同一批历史再次超限，同一会话「再发一句永远失败」。
//
// 为什么不能直接用 messageId 当水位：[HistoryItem] 不带 DB id（见 VisionInjection.kt），
// 从 wire 列表无法反查「丢弃了哪些 DB 消息」。因此这里改用**内容锚点**：
// 把「被丢弃部分的最后一条」压成一个可持久化的字符串（严格哈希 + 宽松哈希），
// 下一轮装配后在重建好的 wire 历史里按锚点定位，丢弃锚点及其之前的所有条目。
//
// 为什么要「宽松哈希」：tool 结果的渲染文本依赖 ToolOutputBudgetLedger 的预算播种，
// 同一批 DB 消息在不同轮次可能渲染出不同长度/截断位置（严格哈希失配）。但
// toolCallId / tool_calls 的 id 是模型生成的稳定标识，跨轮不变，用它做第二道匹配。
// 普通 user/assistant 消息没有这种强身份，宽松锚点为空，只能严格匹配——避免把
// 「两条都叫 user 的消息」误判成同一条而把历史裁到只剩最近一条。
//
// 水位不写进任何现有函数：生成、解析、应用、嵌入/剥离全部是新增纯函数，
// 由调用方（AgentRunner / ContextAssembly）决定存到会话的哪个字段。
// ============================================================================

/**
 * 水位字符串前缀。整串格式：
 * `tolvik-history-watermark-v1|<丢弃条数>|<严格锚点哈希>|<宽松锚点哈希或 ->`
 *
 * 只含 ASCII 与十六进制数字，可直接塞进 `contextSummary` 之类的文本列。
 */
internal const val HISTORY_WATERMARK_PREFIX = "tolvik-history-watermark-v1"

/** 没有强身份（无 toolCallId / tool_calls）时宽松锚点的占位符。 */
private const val NO_LOOSE_ANCHOR = "-"

/** 锚点各字段的分隔符：控制字符，正常消息文本里不会出现。 */
private const val ANCHOR_SEP = "\u0000"

/** 严格锚点只采样正文前若干字符，避免对整段长正文逐字符哈希。 */
private const val ANCHOR_CONTENT_SAMPLE_CHARS = 256

/** FNV-1a 64 位偏移基（0xcbf29ce484222325，按有符号 Long 记为负值）。 */
private const val FNV_OFFSET_BASIS = -0x340d631b7bdddcdbL

/** FNV-1a 64 位质数（0x100000001b3）。 */
private const val FNV_PRIME = 0x100000001b3L

/** 嵌入文本的水位块（HTML 注释形态，与 NativeToolTraceArchive 同一套约定）。 */
private const val WATERMARK_BLOCK_PREFIX = "<!--TOLVIK_HISTORY_WATERMARK_V1:"
private const val WATERMARK_BLOCK_SUFFIX = "-->"

/** 解析后的水位：丢弃条数 + 锚点的严格/宽松哈希。 */
internal data class HistoryWatermark(
    val droppedCount: Int,
    val strictHash: String,
    val looseHash: String?
)

/**
 * 应用水位的结果。
 *
 * [matched] 表示锚点仍在重建后的历史里（水位有效）；为 false 说明历史已被摘要/裁剪
 * 推进过，调用方可以把持久化的水位清掉，避免它永久失效地挂在会话上。
 * [dropped] 是本次实际丢弃的条数（可能因 [minRecent] 保护而小于锚点位置）。
 */
internal data class HistoryWatermarkOutcome(
    val items: List<HistoryItem>,
    val matched: Boolean,
    val dropped: Int
)

/**
 * 由一次超限降级的结果生成水位（纯函数）。
 *
 * @param items 当轮降级前的完整 wire 历史
 * @param degraded [degradeHistoryForBudget] 的返回值（必须是 [items] 的尾部子序列）
 * @return 可持久化的水位字符串；没有丢弃、或 [degraded] 不是尾部子序列时返回 null
 *         （宁可不写水位，也不写一个定位不到的错误锚点）
 */
internal fun degradeHistoryWatermark(
    items: List<HistoryItem>,
    degraded: List<HistoryItem>
): String? {
    if (items.isEmpty() || degraded.isEmpty()) return null
    if (degraded.size >= items.size) return null
    val dropped = items.size - degraded.size
    // 校验 degraded 确实是 items 的尾部：degradeHistoryForBudget 的契约如此，
    // 调用方若传错列表，下面算出的锚点会指向一条根本没被丢弃的消息。
    if (items.subList(dropped, items.size) != degraded) return null
    val anchor = items[dropped - 1]
    val loose = historyLooseAnchorHash(anchor) ?: NO_LOOSE_ANCHOR
    return "$HISTORY_WATERMARK_PREFIX|$dropped|${historyStrictAnchorHash(anchor)}|$loose"
}

/** 解析水位字符串；格式不合法（含被外部篡改）时返回 null。 */
internal fun parseHistoryDegradeWatermark(watermark: String?): HistoryWatermark? {
    val raw = watermark?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val parts = raw.split('|')
    if (parts.size != 4 || parts[0] != HISTORY_WATERMARK_PREFIX) return null
    val dropped = parts[1].toIntOrNull() ?: return null
    if (dropped <= 0) return null
    val strict = parts[2]
    if (strict.isEmpty()) return null
    val loose = parts[3].takeIf { it.isNotEmpty() && it != NO_LOOSE_ANCHOR }
    return HistoryWatermark(dropped, strict, loose)
}

/**
 * 在重建好的 wire 历史上应用水位（纯函数）。
 *
 * 匹配规则：先按严格哈希从后往前找锚点；失配且水位带宽松哈希时，再按宽松哈希找一次
 * （tool 结果跨轮渲染长度可能不同，但 toolCallId 不变）。
 *
 * 两条不变式与 [degradeHistoryForBudget] 一致：
 * 1. 至少保留最近 [minRecent] 条（下限 1，避免把历史裁空）；
 * 2. 新窗口首条不能是 tool 消息（其 assistant(tool_calls) 已被丢弃 → 接口 400）。
 *
 * @return 应用结果；[HistoryWatermarkOutcome.matched] 为 false 时 [items] 原样返回
 */
internal fun resolveHistoryDegradeWatermark(
    items: List<HistoryItem>,
    watermark: String?,
    minRecent: Int = 6
): HistoryWatermarkOutcome {
    val parsed = parseHistoryDegradeWatermark(watermark)
        ?: return HistoryWatermarkOutcome(items, false, 0)
    if (items.isEmpty()) return HistoryWatermarkOutcome(items, false, 0)
    var index = -1
    for (i in items.indices.reversed()) {
        if (historyStrictAnchorHash(items[i]) == parsed.strictHash) {
            index = i
            break
        }
    }
    if (index < 0 && parsed.looseHash != null) {
        for (i in items.indices.reversed()) {
            if (historyLooseAnchorHash(items[i]) == parsed.looseHash) {
                index = i
                break
            }
        }
    }
    if (index < 0) return HistoryWatermarkOutcome(items, false, 0)
    // 与 trimHistoryItemsByBudget 同口径：minRecent 下限 1，保证至少留一条。
    val keepRecent = minRecent.coerceAtLeast(1)
    val limit = (items.size - keepRecent).coerceAtLeast(0)
    var cut = (index + 1).coerceAtMost(limit)
    while (cut < limit && items[cut].wire.role == ROLE_TOOL) cut++
    if (cut < items.size && items[cut].wire.role == ROLE_TOOL) {
        while (cut > 0 && items[cut].wire.role == ROLE_TOOL) cut--
    }
    if (cut <= 0 || cut >= items.size) return HistoryWatermarkOutcome(items, true, 0)
    return HistoryWatermarkOutcome(items.subList(cut, items.size).toList(), true, cut)
}

/** [resolveHistoryDegradeWatermark] 的便捷版：只要裁剪后的列表。 */
internal fun applyHistoryDegradeWatermark(
    items: List<HistoryItem>,
    watermark: String?,
    minRecent: Int = 6
): List<HistoryItem> = resolveHistoryDegradeWatermark(items, watermark, minRecent).items

/**
 * 把水位嵌进一段可持久化文本（如 `contextSummary`）末尾的注释块里（纯函数）。
 *
 * @param text 原文本（已有旧水位块会先被剥离，保证只留一个）
 * @param watermark 水位；null/空/格式不合法表示清除旧水位
 * @return 嵌入后的文本；既无文本又无水位时返回 null
 *
 * 注意：该块是给程序读的，拼系统提示词/摘要提示词前必须先经
 * [stripHistoryDegradeWatermark] 剥离，否则会污染提示词并虚增系统段字符估算。
 */
internal fun embedHistoryDegradeWatermark(text: String?, watermark: String?): String? {
    val cleaned = stripHistoryDegradeWatermark(text)
    val valid = watermark?.takeIf { parseHistoryDegradeWatermark(it) != null }
    if (valid == null) return cleaned.ifBlank { null }
    val block = "$WATERMARK_BLOCK_PREFIX$valid$WATERMARK_BLOCK_SUFFIX"
    return if (cleaned.isBlank()) block else "$cleaned\n$block"
}

/** 从持久化文本里取出水位字符串；没有或格式不合法时返回 null。 */
internal fun extractHistoryDegradeWatermark(text: String?): String? {
    val raw = text ?: return null
    val start = raw.lastIndexOf(WATERMARK_BLOCK_PREFIX)
    if (start < 0) return null
    val valueStart = start + WATERMARK_BLOCK_PREFIX.length
    val end = raw.indexOf(WATERMARK_BLOCK_SUFFIX, valueStart)
    if (end < 0) return null
    return raw.substring(valueStart, end).trim().takeIf { parseHistoryDegradeWatermark(it) != null }
}

/** 剥离文本里所有水位注释块，返回干净的摘要文本（纯函数，幂等）。 */
internal fun stripHistoryDegradeWatermark(text: String?): String {
    if (text.isNullOrEmpty()) return ""
    var result: String = text
    while (true) {
        val start = result.lastIndexOf(WATERMARK_BLOCK_PREFIX)
        if (start < 0) return result.trim()
        val end = result.indexOf(WATERMARK_BLOCK_SUFFIX, start + WATERMARK_BLOCK_PREFIX.length)
        if (end < 0) return result.substring(0, start).trim()
        result = result.removeRange(start, end + WATERMARK_BLOCK_SUFFIX.length)
    }
}

/** FNV-1a 64 位哈希的十六进制表示（16 位定长，小写）。 */
private fun fnv1a64Hex(text: String): String {
    var hash = FNV_OFFSET_BASIS
    for (ch in text) {
        hash = hash xor ch.code.toLong()
        hash *= FNV_PRIME
    }
    return hash.toULong().toString(16).padStart(16, '0')
}

/** 严格锚点：角色 + 工具身份 + 正文长度/前缀 + 图片路径。跨轮内容不变时必命中。 */
private fun historyStrictAnchorHash(item: HistoryItem): String {
    val wire = item.wire
    val (contentLength, contentSample) = historyContentSample(wire)
    val text = buildString {
        append(wire.role).append(ANCHOR_SEP)
        append(wire.toolCallId.orEmpty()).append(ANCHOR_SEP)
        append(wire.name.orEmpty()).append(ANCHOR_SEP)
        append(wire.toolCalls?.joinToString(",") { it.id }.orEmpty()).append(ANCHOR_SEP)
        append(contentLength).append(ANCHOR_SEP)
        append(contentSample).append(ANCHOR_SEP)
        append(item.images.joinToString(",") { it.path })
    }
    return fnv1a64Hex(text)
}

/**
 * 宽松锚点：只用跨轮稳定的强身份（toolCallId / tool_calls 的 id）。
 * 普通 user/assistant 消息没有强身份，返回 null（不做宽松匹配）。
 */
private fun historyLooseAnchorHash(item: HistoryItem): String? {
    val wire = item.wire
    val callIds = wire.toolCalls?.joinToString(",") { it.id }.orEmpty()
    if (wire.toolCallId.isNullOrBlank() && callIds.isEmpty()) return null
    val text = listOf(wire.role, wire.toolCallId.orEmpty(), callIds, wire.name.orEmpty())
        .joinToString(ANCHOR_SEP)
    return fnv1a64Hex(text)
}

/** 正文的长度 + 采样前缀；多模态数组只取元素类型，避免把 base64 图片整段哈希。 */
private fun historyContentSample(wire: WireMessage): Pair<Int, String> =
    when (val content = wire.content) {
        null -> 0 to ""
        is JsonPrimitive -> {
            val text = content.contentOrNull.orEmpty()
            text.length to text.take(ANCHOR_CONTENT_SAMPLE_CHARS)
        }
        is JsonArray -> {
            val sample = content.take(4).joinToString(",") { part ->
                val obj = part as? JsonObject
                (obj?.get("type") as? JsonPrimitive)?.contentOrNull ?: part.toString().take(64)
            }
            content.size to sample
        }
        else -> content.toString().let { it.length to it.take(ANCHOR_CONTENT_SAMPLE_CHARS) }
    }
