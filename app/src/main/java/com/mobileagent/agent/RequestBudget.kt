package com.mobileagent.agent

import com.mobileagent.net.ChatRequest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 最终请求预算预检。以真正序列化后的 JSON 长度为输入，避免只统计 message.content
 * 而漏掉工具 Schema、tool_calls、reasoning 回灌与多模态占位结构。
 * 这是保守估算，不替代服务端 tokenizer / usage。
 */
internal data class RequestBudgetEstimate(
    val serializedChars: Int,
    val estimatedInputTokens: Int,
    val contextWindowTokens: Int,
    val reservedOutputTokens: Int,
    val estimatedImageTokens: Int = 0,
    /** 显式安全余量（窗口的 5%）：吸收 tokenizer 差异与 JSON 结构开销；窗口未知时为 0。 */
    val safetyMarginTokens: Int = 0
) {
    val allowedInputTokens: Int
        get() = (contextWindowTokens - reservedOutputTokens - safetyMarginTokens).coerceAtLeast(0)
    val exceeds: Boolean get() = contextWindowTokens > 0 && estimatedInputTokens > allowedInputTokens
}

internal object RequestBudget {
    private val json = Json {
        explicitNulls = false
        encodeDefaults = true
    }

    fun estimate(
        request: ChatRequest,
        contextWindowTokens: Int,
        maxOutputTokens: Int? = null,
        fallbackOutputReserve: Int = DEFAULT_OUTPUT_RESERVE
    ): RequestBudgetEstimate {
        // 图片 data URL 可能是数 MB 的 base64，但服务端按图像 patch/token 计价，不能把
        // base64 字符误当文本 token。估算时将图像 payload 替换成短占位，再按每张图预留
        // IMAGE_TOKEN_ESTIMATE；文本、工具 Schema 与其余 JSON 仍按序列化长度估算。
        var imageCount = 0
        val sanitizedMessages = request.messages.map { message ->
            val sanitized = sanitizeImagePayload(message.content) { imageCount++ }
            message.copy(content = sanitized)
        }
        val serialized = json.encodeToString(ChatRequest.serializer(), request.copy(messages = sanitizedMessages))
        // 1.23.111：系数口径已统一到 estimateInputTokensFromChars（2.5 字符/token，
        // 含结构余量），此处不再额外乘任何系数。
        val chars = serialized.length
        val imageTokens = imageCount * IMAGE_TOKEN_ESTIMATE
        val tokens = estimateInputTokensFromChars(chars.toLong(), imageCount)
        val reserve = effectiveOutputReserve(
            contextWindowTokens = contextWindowTokens,
            maxOutputTokens = maxOutputTokens,
            effortReserve = fallbackOutputReserve
        )
        val safetyMargin = if (contextWindowTokens > 0) (contextWindowTokens * SAFETY_MARGIN_RATIO).toInt() else 0
        return RequestBudgetEstimate(chars, tokens, contextWindowTokens, reserve, imageTokens, safetyMargin)
    }

    /**
     * 字符数 → 保守输入 token 估算的**唯一口径**（1.23.34 最终预算闭环修复）：
     * 2.5 字符/token + 每张图 [IMAGE_TOKEN_ESTIMATE]。
     * 预检（estimate）、原子预留估算与 usage 缺失结算都必须经此函数，
     * 避免不同层各自实现估算器导致口径漂移（任务书 3.1）。
     */
    fun estimateInputTokensFromChars(chars: Long, imageCount: Int): Int {
        // chars ÷ 2.5 等价于 chars × 2 ÷ 5，向上取整（= (chars×2+4)/5）。
        // 1.23.36：改用整数运算——Double 在 57600 这类整数边界会算出 57600.00000000001，
        // ceil 后变成 57601，导致「按额度铺满」的请求被判超限 1 token（线上 58607 的同类误差）。
        //
        // 1.23.111 系数校准：基础口径由 3 字符/token 下调为 2.5。真机三组 usage 实测
        // （estimated vs prompt_tokens：55376/62113、46608/51789、46720/51883）反推出
        // 真实约 2.476～2.501 字符/token，旧口径系统性低估 11%，导致预检把已超窗口的
        // 请求判为「还有余量」而放行，上游直接回 400。
        // 取 2.5（实测区间上沿）而非 2.48：多估 0.8% 的 token，宁可提前拒绝也不撞墙。
        val safeChars = chars.coerceAtLeast(0L)
        val textTokens = (safeChars * 2L + 4L) / 5L
        return (textTokens + imageCount.toLong() * IMAGE_TOKEN_ESTIMATE)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * [estimateInputTokensFromChars] 的**逆运算**：给定输入 token 额度，返回可容纳的
     * **正文/工具输出字符数**。
     *
     * 1.23.36 修复（R1）：预算层（历史水位 [historyBudgetChars]、工具输出账本
     * `chain.inputChars`）此前直接用 `tokens × 3` 算字符额度，而预检把序列化后的
     * 字符按另一套系数换算。两个口径不一致，水位一旦用满就**必然**被预检拒绝
     * （实测 162797 字符 / 58607 tokens 对 57600 额度，超 1007 tokens）。
     * 预算层必须走本函数，才能与预检同口径。
     *
     * 1.23.111 系数校准后本函数与 [estimateInputTokensFromChars] 严格互逆
     * （2.5 字符/token，整数 5/2）。调用方不得再自行乘任何系数，否则又会漂移。
     */
    fun contentCharsForInputTokens(tokens: Int): Int {
        if (tokens <= 0) return 0
        // 2.5 = 5/2，用整数运算向下取整，与 estimateInputTokensFromChars 精确互逆。
        return (tokens.toLong() * 5L / 2L)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * 输出预留的**唯一口径**（1.23.34 合并修复）：预检（estimate）与预算计划
     * （ContextBudgetManager.plan）必须调用同一函数，避免两层各自钳制产生撞墙。
     *
     * 三道钳制，逐条可解释：
     * 1. effort 派生预留先钳在 [0, MAX_OUTPUT_RESERVE]；
     * 2. 模型声明了 max_output_tokens → 预留不得超过它（输出限制不是窗口）；
     * 3. 窗口已知 → 预留不得超过窗口的一半。缺失输出限制的小窗口模型不再被
     *    固定 65,536 预留吃光整个窗口而误拒绝（合并计划书 4.2）。
     * 窗口未知（<=0）时不做第 3 道钳制，保持旧 Provider 的保守降级行为。
     */
    fun effectiveOutputReserve(
        contextWindowTokens: Int,
        maxOutputTokens: Int?,
        effortReserve: Int
    ): Int {
        var reserve = effortReserve.coerceIn(0, MAX_OUTPUT_RESERVE)
        maxOutputTokens?.takeIf { it > 0 }?.let { reserve = minOf(reserve, it) }
        if (contextWindowTokens > 0) {
            reserve = minOf(reserve, (contextWindowTokens * MAX_OUTPUT_RESERVE_RATIO).toInt().coerceAtLeast(1))
        }
        return reserve
    }

    /**
     * 推理档位 → 预留输出 tokens 的唯一口径（1.23.24 提取为共享函数）。
     *
     * 预检（estimate 调用方）与历史裁剪（historyBudgetChars 派生输入额度）必须用
     * 同一映射：此前裁剪层按全窗口×0.65 派生历史预算、预检层却按 effort 预留 64K
     * 输出，两层各自为政，长会话+多工具时裁剪放行的请求会被预检拒绝
     * （实测 62479 > 62464 仅差 15 tokens）。
     *
     * 1.23.36 修复（R3）：此前 `low / medium / high / 无档位` 统一回落 65,536，
     * 等于「思考档位对预留没有任何区分度」——用户把 high 降到 low 也救不回预算。
     * 现按档位分四级，并以 [MAX_OUTPUT_RESERVE_RATIO] 限制占窗口比例。
     * 无档位（旧 Provider）仍按 high 兜底，保持既有语义。
     */
    fun outputReserveFor(reasoningEffort: String?): Int = when (reasoningEffort) {
        "none", "low" -> DEFAULT_OUTPUT_RESERVE
        "medium" -> MEDIUM_EFFORT_OUTPUT_RESERVE
        "high" -> HIGH_EFFORT_OUTPUT_RESERVE
        "max" -> MAX_OUTPUT_RESERVE
        else -> HIGH_EFFORT_OUTPUT_RESERVE
    }

    private fun sanitizeImagePayload(element: JsonElement?, onImage: () -> Unit): JsonElement? = when (element) {
        is JsonObject -> JsonObject(element.mapValues { (key, value) ->
            if (key == "image_url") onImage()
            if ((key == "image_url" || key == "url") && value is JsonPrimitive && value.isString && value.content.startsWith("data:")) {
                JsonPrimitive("data:image-payload-omitted")
            } else sanitizeImagePayload(value, onImage) ?: value
        })
        is JsonArray -> JsonArray(element.map { sanitizeImagePayload(it, onImage) ?: it })
        else -> element
    }

    /**
     * 基础估算口径：中日韩文本 2.5 字符 ≈ 1 token。
     *
     * 1.23.111 由 3.0 校准而来：真机 usage 三组反推实测 2.476～2.501（见
     * [estimateInputTokensFromChars]）。取上沿 2.5 留 0.8% 安全边际，
     * 与 [contentCharsForInputTokens] 的 5/2 严格互逆。
     * 旧口径的有效系数是 3 ÷ 1.08 = 2.778（系数 × 结构余量），校准后余量已内建，
     * 有效系数直接取 2.5，不再二次相乘。
     */
    const val CHARS_PER_TOKEN = 2.5
    /** 显式安全余量比例（1.23.34 合并修复，吸收第二套口径）：窗口的 5%。 */
    const val SAFETY_MARGIN_RATIO = 0.05
    /**
     * 输出预留最多占窗口的比例（1.23.36 修复 R3）。
     *
     * 原值 0.5（半窗）在 128K 窗口下把输入额度压到 57,600（45%），而实测单轮输出
     * 只有 2,305 tokens——96% 的预留被浪费。改为四分之一窗口后，128K 窗口的输入
     * 额度回到 89,600（+55%），仍远高于单轮实际输出。
     */
    const val MAX_OUTPUT_RESERVE_RATIO = 0.25
    const val DEFAULT_OUTPUT_RESERVE = 8_192
    /** medium 档预留（1.23.36 新增，此前与 high 同为 65,536）。 */
    const val MEDIUM_EFFORT_OUTPUT_RESERVE = 16_384
    const val MAX_OUTPUT_RESERVE = 131_072
    /** high 档预留（1.23.36：65,536 → 32,768，思考模型实测远用不满）。 */
    const val HIGH_EFFORT_OUTPUT_RESERVE = 32_768
    const val IMAGE_TOKEN_ESTIMATE = 1_024
}
