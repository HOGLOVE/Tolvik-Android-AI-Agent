package com.mobileagent.agent

import java.util.Base64
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 通用工具输出信封（1.23.33，任务书 3.1/3.5）。
 *
 * 职责：把「完整工具结果」转成「面向模型的交付文本 + 结构化摘要」。
 * - 小结果（不超过内联额度）按 FULL 原样返回，字节级与旧版一致，不附加任何元数据；
 * - 超预算结果裁剪内联并附加 [TOOL_RESULT_META_TAG] 元数据块，明确标示不完整、
 *   给出完整结果引用与续读参数，绝不把摘要伪装成完整结果；
 * - 完整结果本体由宿主落库（messages 表），引用为稳定的 msg#<id>，
 *   会话归属校验由续读入口（recall_history）执行。
 *
 * 渲染只依赖稳定输入（全文、策略、元数据、引用、模型窗口），
 * 保证本轮生成与后续从 DB 重建回灌时文本一致（前缀缓存确定性）。
 * 全部为纯函数，便于 JVM 单测。
 */

/** 结构化摘要块标记：独占一行，后跟紧凑 JSON。 */
internal const val TOOL_RESULT_META_TAG = "[tool_result_meta]"

/** 低于此内联额度时降级为仅摘要（出错结果除外，错因必须可见）。 */
internal const val MIN_SUMMARY_INLINE_CHARS = 512

/**
 * 摘要块的初始预留字符数：先按此值裁剪正文，再用实际摘要块长度收敛，
 * 保证「正文 + 摘要块」整体不超过获配额度（1.23.33 融合修订版，任务书 Batch 2）。
 */
internal const val META_RESERVE_CHARS = 900

/**
 * 低于此额度连「短提示 + 摘要块」都放不下：只发最短提示，
 * 仍明确告知完整结果引用，绝不把摘要伪装成完整结果。
 */
internal const val MIN_META_DELIVERY_CHARS = 260

/**
 * 预算耗尽时的最短交付提示长度上限。
 *
 * 工具消息正文不能为空（OpenAI 兼容接口要求 tool 消息有内容），因此预算耗尽时
 * 仍必须发一条最短提示。这段 mandatory 开销由 [newToolOutputLedger] 在预算
 * 种子阶段按本轮 tool 条数一次性预留到协议池，不在交付时临时超支。
 */
internal const val MIN_DELIVERY_CHARS = 128

/**
 * 熔断阈值（1.23.38）：连续这么多条交付都只剩最短提示，就认定单条工具输出交付额度已用尽，
 * 提示语升级为「停止调用工具、直接总结」。
 *
 * 为什么需要：预算耗尽时模型会持续换招（换工具、换参数、换 offset），每招都
 * 拿到一句「预算已用尽」。没有明确停止指令时，它会一直试到轮次上限，把时间
 * 和额度耗光，用户看到的就是「卡住」。3 次留出一次「偶然结果过大」的容错。
 */
internal const val EXHAUSTION_BREAKER_THRESHOLD = 3

/**
 * 熔断提示（1.23.38）：必须是可执行指令，而不是又一条「已用尽」的说明。
 * 1.24.6 起不再带「recall_history 定向读取」出路——单条输出额度用尽时恢复通道
 * 同样拿不到正文，提示模型去调只会再循环一轮；改为直接要求停止并给结论。
 */
internal const val BREAKER_NOTICE =
    "（单条工具输出额度已用尽，上下文已耗尽——这是中断，不是完成。请停止调用工具，" +
        "严格按三段输出：已完成：… / 未完成：… / 下一步建议：…）"

/** 熔断文案的识别标记（测试与日志筛选用）：出现在交付文本里即表示熔断已生效。 */
internal const val BREAKER_NOTICE_MARK = "单条工具输出额度已用尽"

/** 概览长度上限（字符）。 */
internal const val META_OVERVIEW_CHARS = 400

/** 预览里的换行压缩：顶层常量，避免每条耗尽交付都重新编译（并行批次里尤其明显）。 */
private val NEWLINE_RUN = Regex("\\s*\\n\\s*")

/**
 * 通用结构化摘要（任务书 3.5 的全部字段；未知量允许为空）。
 * [extensions] 为按结果类型增加的扩展字段（续读参数等）。
 */
@Serializable
internal data class ToolResultMeta(
    @SerialName("result_type") val resultType: String = ToolOutputMetadata.RESULT_TYPE_TEXT,
    @SerialName("total_count") val totalCount: Int? = null,
    @SerialName("returned_count") val returnedCount: Int? = null,
    @SerialName("omitted_count") val omittedCount: Int? = null,
    @SerialName("current_range") val currentRange: String? = null,
    @SerialName("has_more") val hasMore: Boolean = false,
    @SerialName("full_result_ref") val fullResultRef: String? = null,
    val overview: String? = null,
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val extensions: Map<String, String> = emptyMap()
)

internal data class EnvelopedToolResult(
    val text: String,
    val meta: ToolResultMeta?,
    val strategy: ToolOutputStrategy
)

private val metaJson = Json {
    encodeDefaults = true
    explicitNulls = false
}

/** 把元数据渲染成附在交付文本后的摘要块。 */
internal fun renderToolResultMetaBlock(meta: ToolResultMeta): String =
    TOOL_RESULT_META_TAG + metaJson.encodeToString(ToolResultMeta.serializer(), meta)

/**
 * 策略决策（任务书 3.1）：工具显式策略 > 元数据建议 > AUTO 启发式。
 * 任何策略都受内联额度约束；预算不足时降级而不是静默丢弃。
 * 出错结果永不降级为仅摘要——错因必须留在模型可见文本里。
 */
internal fun decideToolOutputStrategy(
    policy: ToolOutputPolicy,
    metadata: ToolOutputMetadata,
    totalChars: Int,
    capChars: Int,
    hasRef: Boolean,
    failure: Boolean
): ToolOutputStrategy {
    val requested = if (policy.strategy != ToolOutputStrategy.AUTO) policy.strategy else metadata.suggestedStrategy
    // 分页只在「宿主确实能按页续读」且「一页放得下有效正文」时才成立。
    // 判定只看能力元数据与额度，不看工具名（任务书 Batch 2 / Batch 8）。
    // 宿主落库后所有结果都能按 offset/cursor 续读（full_result_ref + recall_history），
    // 不依赖工具自声明分页能力；工具自声明只是额外信息。1.23.86 起把 rereadableByRef
    // 也计入 canPage，否则没有分页标签的内置工具（run_shell/read_file/grep…）只能落
    // head+tail 摘要，模型拿到 2.5K 就得反复续读。
    val canPage = hasRef && (
        metadata.supportsPaging || metadata.supportsOffset || metadata.supportsCursor ||
            metadata.rereadableByRef || requested == ToolOutputStrategy.PAGED
        ) && capChars >= ToolOutputBudget.MIN_USEFUL_PAGE_CHARS
    val candidate = when (requested) {
        ToolOutputStrategy.SUMMARY -> ToolOutputStrategy.SUMMARY
        ToolOutputStrategy.FULL ->
            if (totalChars <= capChars) ToolOutputStrategy.FULL
            else if (hasRef) ToolOutputStrategy.SUMMARY_WITH_REFERENCE
            else ToolOutputStrategy.TRUNCATE
        ToolOutputStrategy.TRUNCATE, ToolOutputStrategy.PAGED, ToolOutputStrategy.SUMMARY_WITH_REFERENCE ->
            if (totalChars <= capChars) ToolOutputStrategy.FULL
            else if (!hasRef) ToolOutputStrategy.TRUNCATE
            else if (capChars < MIN_SUMMARY_INLINE_CHARS) ToolOutputStrategy.SUMMARY
            else if (canPage) ToolOutputStrategy.PAGED
            else ToolOutputStrategy.SUMMARY_WITH_REFERENCE
        ToolOutputStrategy.AUTO ->
            if (totalChars <= capChars) ToolOutputStrategy.FULL
            else if (!hasRef) ToolOutputStrategy.TRUNCATE
            else if (capChars < MIN_SUMMARY_INLINE_CHARS) ToolOutputStrategy.SUMMARY
            else if (canPage) ToolOutputStrategy.PAGED
            else ToolOutputStrategy.SUMMARY_WITH_REFERENCE
    }
    if (failure && candidate == ToolOutputStrategy.SUMMARY) {
        return if (hasRef) ToolOutputStrategy.SUMMARY_WITH_REFERENCE else ToolOutputStrategy.TRUNCATE
    }
    return candidate
}

/**
 * 渲染面向模型的交付文本。FULL 时原样返回（不附元数据）；
 * 其余策略裁剪内联并附加结构化摘要块，且**整体**不超过获配额度。
 *
 * [ledger] 非 null 时走「原子预留 → 渲染 → 结算」：剩余预算实时扣减，
 * 并行交付不会各自拿到同一份未扣减快照（任务书 Batch 5）。
 * [ledger] 为 null 时保持纯函数语义与 1.23.33 初版口径（便于单测与轨迹归档）。
 */
internal fun renderToolResultEnvelope(
    fullText: String,
    isError: Boolean,
    policy: ToolOutputPolicy = ToolOutputPolicy.DEFAULT,
    metadata: ToolOutputMetadata = ToolOutputMetadata.DEFAULT,
    fullResultRef: String? = null,
    windowTokens: Int = 0,
    ledger: ToolOutputBudgetLedger? = null
): EnvelopedToolResult {
    val failure = isError || OutputClipping.looksLikeFailure(fullText)
    // 恢复通道（1.23.38）：工具声明了 recoveryChars 时，额度由它自己保证，
    // 不被共享剩余预算收紧——否则「用 recall_history 续读」读回来还是同一句
    //「预算已用尽」，模型会在换招中卡死。防滥用靠每轮调用次数（ledger 内计量），
    // 且恢复额度不占主预算，保证本轮生成与下一轮回灌重建的口径一致。
    val recoveryCap = policy.recoveryChars.coerceIn(0, ToolOutputPolicy.MAX_RECOVERY_CHARS)
    val desiredInline = if (recoveryCap > 0) {
        ToolInlineBudget.inlineCapChars(policy, failure, windowTokens, null).coerceAtMost(recoveryCap)
    } else {
        ToolInlineBudget.inlineCapChars(policy, failure, windowTokens, ledger?.snapshot())
    }
    if (ledger == null) {
        // 纯函数路径（单测/轨迹归档）：额度只约束内联正文，摘要块作为协议开销另计，
        // 与 1.23.33 初版逐字一致。
        return renderWithinCap(fullText, isError, failure, policy, metadata, fullResultRef, desiredInline, null)
    }
    // 真实交付路径：向分配器申请「正文额度 + 摘要块开销」，整体不得超过获配总量。
    val errorFloor = if (failure) ToolInlineBudget.MIN_ERROR_INLINE_CHARS else 0
    val reservation = ledger.reserve(
        requestedChars = desiredInline + META_RESERVE_CHARS,
        floorChars = errorFloor + META_RESERVE_CHARS,
        allowRecovery = recoveryCap > 0
    )
    val granted = reservation.grantedChars
    val rendered = renderWithinCap(
        fullText, isError, failure, policy, metadata, fullResultRef,
        inlineCap = minOf(desiredInline, granted - META_RESERVE_CHARS),
        totalCap = granted,
        breaker = ledger.exhaustionStreak() >= EXHAUSTION_BREAKER_THRESHOLD
    )
    ledger.settle(reservation, rendered.text)
    return rendered
}

/**
 * 在给定额度内渲染（纯函数）。
 * [inlineCap] 约束内联正文（策略判定与裁剪都按它）；
 * [totalCap] 非 null 时是「正文 + 摘要块」的硬上限，收敛后仍放不下就退到最短提示。
 */
private fun renderWithinCap(
    fullText: String,
    isError: Boolean,
    failure: Boolean,
    policy: ToolOutputPolicy,
    metadata: ToolOutputMetadata,
    fullResultRef: String?,
    inlineCap: Int,
    totalCap: Int?,
    /** 熔断已触发：最短提示要明确要求停止调用工具，否则模型会继续换招（1.23.38）。 */
    breaker: Boolean = false
): EnvelopedToolResult {
    val cap = inlineCap.coerceAtLeast(0)
    val hardCap = totalCap ?: Int.MAX_VALUE
    val total = fullText.length
    val strategy = decideToolOutputStrategy(policy, metadata, total, cap, fullResultRef != null, failure)
    if (strategy == ToolOutputStrategy.FULL) return EnvelopedToolResult(fullText, null, strategy)

    // 额度连最短摘要块都放不下：只发最短提示（仍带引用），不静默丢弃、也不超支。
    if (hardCap < MIN_META_DELIVERY_CHARS) {
        // 获配额度连摘要块都放不下：只发最短提示。提示本身也受额度钳制；
        // 额度为 0（总额与协议池都已用尽）时仍留 1 个字符——tool 消息协议要求非空，
        // 这是唯一允许的「协议最小开销」，已在播种时按条数预留。
        val notice = budgetExhaustedNotice(fullResultRef, failure, fullText, breaker)
        val capLen = maxOf(hardCap, 1)
        val safeNotice = if (notice.length > capLen && Character.isHighSurrogate(notice[capLen - 1])) {
            notice.substring(0, (capLen - 1).coerceAtLeast(1))
        } else {
            notice.take(capLen)
        }
        return EnvelopedToolResult(safeNotice, null, ToolOutputStrategy.SUMMARY)
    }

    val warnings = mutableListOf<String>()
    if (fullResultRef == null) warnings += "完整结果引用不可用，被省略内容无法通过引用找回"
    // 插件安全上限截断状态（二次完善 Batch 4）：标记随正文落库，生成与回灌两侧
    // 都从文本本身识别，口径一致；被截断的结果绝不伪装成完整结果。
    if (fullText.endsWith(com.mobileagent.agent.plugin.PLUGIN_TRUNCATION_NOTICE)) {
        warnings += "插件输出已在宿主安全上限处截断，结果不完整，剩余内容不可恢复"
    }
    val requested = if (policy.strategy != ToolOutputStrategy.AUTO) policy.strategy else metadata.suggestedStrategy
    if (requested == ToolOutputStrategy.FULL && total > cap) warnings += "上下文预算不足，FULL 已降级为 $strategy"

    val headTail = failure || effectiveClipMode(policy, failure) == ToolOutputClipMode.HEAD_TAIL
    val summaryOnly = strategy == ToolOutputStrategy.SUMMARY
    val pageChars = effectivePageChars(metadata, cap)

    // 摘要块长度随 retained/range 的数字位数变化：先按预留值裁剪，再按实际块长收敛。
    var reserve = META_RESERVE_CHARS
    var last: EnvelopedToolResult? = null
    repeat(4) {
        val bodyCap = minOf(cap, hardCap - reserve - 1).coerceAtLeast(0)
        val inlineText: String
        val retained: Int
        val range: String
        val resumeOffset: Int
        if (summaryOnly || bodyCap <= 0) {
            inlineText = SUMMARY_ONLY_NOTICE
            retained = 0
            range = "summary"
            resumeOffset = 0
        } else {
            val effectivePolicy = if (failure) {
                policy.copy(errorMaxChars = bodyCap)
            } else {
                policy.copy(maxInlineChars = bodyCap)
            }
            val clipped = clipToolOutputForModelDetailed(fullText, isError, effectivePolicy)
            inlineText = clipped.text
            retained = clipped.retainedOriginalChars
            range = if (headTail) "head+tail $retained/$total" else "0–$retained"
            resumeOffset = if (headTail) clipped.headChars else retained
        }
        val meta = ToolResultMeta(
            resultType = metadata.resultType,
            totalCount = total,
            returnedCount = retained,
            omittedCount = total - retained,
            currentRange = range,
            hasMore = retained < total,
            fullResultRef = fullResultRef,
            overview = overviewOf(fullText),
            errors = if (isError) listOf(firstErrorSignal(fullText) ?: "工具报告执行失败") else emptyList(),
            warnings = warnings,
            extensions = buildMap {
                put("strategy", strategy.name)
                if (fullResultRef != null) {
                    put("resume_tool", "recall_history")
                    put("resume_offset", resumeOffset.toString())
                    put("page_chars", pageChars.toString())
                }
                putAll(metadata.extras)
            }
        )
        val block = renderToolResultMetaBlock(meta)
        val text = inlineText + "\n" + block
        val candidate = EnvelopedToolResult(text, meta, strategy)
        last = candidate
        if (text.length <= hardCap) return candidate
        // 单调收敛：预留至少为实际块长，且按超出量递增——裁剪器可能附带续读提示
        // 使正文略超 bodyCap，只按块长回设会在两个值之间震荡，最终误退到最短提示。
        reserve = maxOf(reserve, block.length, reserve + (text.length - hardCap))
    }
    // 307~600 字符残余预算下，摘要块常因 overview（最长 200 字）略超额度：
    // 退回「预算已耗尽」前先尝试置空 overview（必要时再清 warnings），保住结构化引用。
    last?.meta?.let { meta ->
        // 若此前尝试的是带正文的策略，降级为 SUMMARY_ONLY_NOTICE 时必须把
        // returnedCount / currentRange / strategy / resume_offset 同步归零，避免模型跳过未交付的首段。
        val summaryMeta = meta.copy(
            returnedCount = 0,
            omittedCount = total,
            currentRange = "summary",
            hasMore = total > 0,
            overview = null,
            extensions = meta.extensions + buildMap {
                put("strategy", ToolOutputStrategy.SUMMARY.name)
                if (fullResultRef != null) put("resume_offset", "0")
            }
        )
        val compactCandidates = listOf(
            summaryMeta,
            summaryMeta.copy(warnings = emptyList())
        )
        for (compactMeta in compactCandidates) {
            val compactText = SUMMARY_ONLY_NOTICE + "\n" + renderToolResultMetaBlock(compactMeta)
            if (compactText.length <= hardCap) {
                return EnvelopedToolResult(compactText, compactMeta, ToolOutputStrategy.SUMMARY)
            }
        }
    }
    // 收敛失败（摘要块本身接近额度）：退到最短提示，保证不超支。
    val fallback = budgetExhaustedNotice(fullResultRef, failure, fullText, breaker)
    return if (fallback.length <= hardCap) {
        EnvelopedToolResult(fallback, last?.meta, ToolOutputStrategy.SUMMARY)
    } else {
        val compactRef = fullResultRef?.takeIf { it.isNotBlank() }?.let { "ref=$it" }
        val safeText = if (compactRef != null && compactRef.length <= hardCap) {
            compactRef
        } else {
            if (hardCap > 1 && fallback.length > hardCap && Character.isHighSurrogate(fallback[hardCap - 1])) {
                fallback.substring(0, hardCap - 1)
            } else {
                fallback.take(hardCap)
            }
        }
        EnvelopedToolResult(safeText, null, ToolOutputStrategy.SUMMARY)
    }
}

private fun effectiveClipMode(policy: ToolOutputPolicy, failure: Boolean): ToolOutputClipMode =
    if (failure) ToolOutputClipMode.HEAD_TAIL else policy.clipMode

/**
 * 单页字符数：工具建议值受硬上限与当前额度双重钳制，
 * 保证摘要里给出的 page_chars 是宿主真的能兑现的值（任务书 Batch 3.6/3.7）。
 */
internal fun effectivePageChars(metadata: ToolOutputMetadata, cap: Int): Int =
    minOf(metadata.maxPageChars, MAX_TOOL_PAGE_CHARS, cap.coerceAtLeast(1))

/** 单页硬上限：任何工具声明都不能让一次续读读回超过这个量。 */
internal const val MAX_TOOL_PAGE_CHARS = 24_000

private const val SUMMARY_ONLY_NOTICE =
    "（结果过大或上下文预算不足，仅返回结构化摘要；完整内容请按 full_result_ref 续读）"

/** 预算耗尽时的最短提示：必须非空（tool 消息协议要求），且明确指向完整结果。 */
private fun budgetExhaustedNotice(ref: String?, failure: Boolean, fullText: String, breaker: Boolean = false): String {
    // 熔断（1.23.38）：连续多次只剩最短提示时，上下文已确实没有空间，
    // 再提示「去 recall_history 读」只会让模型继续换招。此时只给一条
    // 明确指令——停止调用工具、用已有信息总结；仍答不出就建议用户新开会话（1.24.6 起不再提定向读取）。
    if (breaker) {
        return BREAKER_NOTICE.take(MIN_DELIVERY_CHARS)
    }
    // 预览成功与失败结果都带：此前成功结果只剩一句「预算已用尽」，模型拿不到任何内容
    // （连 `echo hello` 的 hello 都看不到）。
    val suffix = buildString {
        append("（上下文预算已用尽，未内联正文")
        if (ref != null) append("；完整结果 ").append(ref).append("，可用 recall_history 分页读取")
        append("）")
    }
    // 预览额度按「总上限 - 提示语 - 1 个空格」动态算，不再硬截 40：
    // 固定 40 会把 `sh: nonexistent_cmd_xyz: not found` 这类较长错因切在中间，
    // 模型只看到「not 」，错因依然不可读（ToolOutputBudgetTest 的耗尽用例即此）。
    val room = (MIN_DELIVERY_CHARS - suffix.length - 1).coerceAtLeast(0)
    val preview = if (room <= 0) {
        null
    } else {
        // 1.24.10：大 diff 的头部通常是无关上下文，优先用 --stat 汇总行，
        // 模型一眼能看出改了多少文件/多少行；没有汇总行时退回原文首段（exit= 行仍保留）。
        safeTakeHead(diffStatSignal(fullText) ?: fullText.trim().replace(NEWLINE_RUN, " / "), room).ifEmpty { null }
    }
    val head = if (failure) firstErrorSignal(fullText)?.let { safeTakeHead(it, room) } ?: preview else preview
    return safeTakeHead(
        buildString {
            if (head != null) append(head).append(' ')
            append(suffix)
        },
        MIN_DELIVERY_CHARS
    )
}

private fun overviewOf(text: String): String? {
    val head = safeTakeHead(text, META_OVERVIEW_CHARS).replace('\n', ' ').trim()
    return head.ifEmpty { null }
}

private fun firstErrorSignal(text: String): String? =
    text.lineSequence()
        .firstOrNull { OutputClipping.isErrorLine(it) }
        ?.trim()
        ?.let { safeTakeHead(it, META_OVERVIEW_CHARS) }
        ?.ifEmpty { null }

private fun safeTakeHead(s: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (s.length <= maxChars) return s
    var end = maxChars
    if (end in 1 until s.length && Character.isHighSurrogate(s[end - 1]) && Character.isLowSurrogate(s[end])) {
        end -= 1
    }
    return s.substring(0, end)
}

/** diff 统计汇总行（如 `3 files changed, 12 insertions(+), 4 deletions(-)`）。 */
private val DIFF_STAT_LINE = Regex("""\d+ files? changed|\d+ insertions?\(\+|\d+ deletions?\(-""")

/** 大 diff 优先交付统计汇总行，避免最短提示只剩无信息量的文件头。 */
private fun diffStatSignal(text: String): String? =
    text.lineSequence().firstOrNull { DIFF_STAT_LINE.containsMatchIn(it) }?.trim()?.ifEmpty { null }

/** 完整结果引用：稳定的 msg#<数据库消息id>，不依赖临时数组下标。 */
internal object ToolResultRefs {
    private val REF_PATTERN = Regex("^msg#(\\d+)$")

    fun of(messageId: Long): String = "msg#$messageId"

    /** 解析引用；格式非法或非正 id 返回 null。 */
    fun parse(ref: String): Long? =
        REF_PATTERN.matchEntire(ref.trim())?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0 }
}

/**
 * 不透明分页游标（1.23.33 二次完善，任务书 Batch 2）。
 *
 * 载荷绑定四要素，缺一不可：
 * - 结果 id（引用唯一关联实际结果）；
 * - 会话 id（跨会话串用直接拒绝，先于正文读取）；
 * - **内容版本 = 全文 SHA-256**：任何内容修改（包括同长度替换）都使旧游标失效。
 *   上一版只用「UTF-16 长度 + 码点数」做指纹，"abcdef"→"uvwxyz" 这类同长度改写
 *   无法识别——已弃用；
 * - 偏移（UTF-16 码元，与 [chunkHistoryContent] 同口径）。
 *
 * 编码为 base64url(trc3|messageId|sessionId|sha256hex|offset)。
 * 旧版 trc1/trc2 载荷一律拒绝（指纹强度不足，无法安全复用）；调用方提示改用 offset 续读。
 */
internal object ToolResultCursor {

    /** 内容版本标识：全文 SHA-256（hex）。生成侧全文本就在内存，直接哈希。 */
    fun contentHash(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun encode(messageId: Long, offset: Int, sessionId: Long, contentHash: String): String {
        require(offset >= 0) { "offset 不能为负" }
        require(sessionId > 0) { "sessionId 必须为正" }
        require(contentHash.matches(HASH_PATTERN)) { "内容哈希格式非法" }
        val raw = "trc3|$messageId|$sessionId|$contentHash|$offset"
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray(Charsets.UTF_8))
    }

    /**
     * 解码并校验全部绑定；任一不符返回 null（由调用方给出明确错误，不泄露其他会话数据）。
     */
    fun decode(cursor: String, expectedMessageId: Long, expectedSessionId: Long, expectedContentHash: String): Int? {
        val raw = runCatching {
            String(Base64.getUrlDecoder().decode(cursor.trim()), Charsets.UTF_8)
        }.getOrNull() ?: return null
        val parts = raw.split("|")
        if (parts.size != 5 || parts[0] != "trc3") return null
        val id = parts[1].toLongOrNull() ?: return null
        val session = parts[2].toLongOrNull() ?: return null
        val hash = parts[3]
        val offset = parts[4].toIntOrNull() ?: return null
        if (id != expectedMessageId || session != expectedSessionId) return null
        if (!hash.matches(HASH_PATTERN) || hash != expectedContentHash) return null
        if (offset < 0) return null
        return offset
    }

    private val HASH_PATTERN = Regex("[0-9a-f]{64}")
}
