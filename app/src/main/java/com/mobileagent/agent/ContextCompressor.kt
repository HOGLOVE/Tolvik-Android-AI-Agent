package com.mobileagent.agent

import com.mobileagent.agent.sidecar.SidecarPrompts
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.Attachment
import com.mobileagent.model.decodeAttachments
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** 上下文压缩的判定与提示词构造（纯逻辑，便于单测）。 */
object ContextCompressor {

    /**
     * 触发压缩的字符阈值（约 13k tokens）。
     *
     * 原值 12_000（约 4k tokens）过小：单条工具输出上限就有 8000 字符，
     * 两三条工具结果即触发压缩，而压缩提示词又明确要求丢弃工具中间输出，
     * 于是「用户追问上一轮细节」时模型手上只剩摘要——这是「读不到前文」的主因之一。
     * 该值必须**小于** [AgentRunner] 的历史裁剪预算（48_000），否则裁剪先发生、
     * 压缩永不触发，等于跳过摘要直接丢历史。
     */
    const val DEFAULT_THRESHOLD_CHARS = 40_000

    /** 最近多少条消息始终保留原文、不参与压缩。 */
    const val KEEP_RECENT = 20

    /**
     * 摘要输入里单条消息的上限（1.21.34 起 2000→6000：工具消息不再额外截到 2000，
     * 而是先用 [clipToolOutputForModel] 保错误行再截，避免摘要模型根本看不到错因）。
     */
    const val MAX_ITEM_CHARS = 6000

    /** 每条摘要消息为工具名/参数留出固定份额，避免长参数挤掉工具结果正文。 */
    const val MAX_CALL_TEXT_CHARS = 2_500

    /**
     * 单次压缩请求送给摘要模型的总字符预算上限。
     * 避免前一次压缩失败后历史滚雪球，一次性塞入十几万字符把摘要模型撑爆或触发网关超时。
     */
    const val MAX_COMPRESS_INPUT_CHARS = 48_000

    /**
     * 从待压缩的 [older] 中切出单次可安全压缩的前缀批次：
     * - 扣除已有摘要占用后，按总字符预算顺序纳入消息（至少 1 条）；
     * - 若截断点紧跟 [ROLE_TOOL] 消息，继续把整组工具结果纳进本批，避免拆散 assistant(tool_calls) 与 tool 配对；
     * - 若整段 [older] 未超预算，原样返回。
     */
    fun selectCompressBatch(
        older: List<MessageEntity>,
        previousSummaryChars: Int = 0,
        maxInputChars: Int = MAX_COMPRESS_INPUT_CHARS,
        maxMessages: Int = Int.MAX_VALUE,
        outputPolicyFor: (String?) -> ToolOutputPolicy = { ToolOutputPolicy.DEFAULT }
    ): List<MessageEntity> {
        if (older.size <= 1) return older
        val budget = (maxInputChars - previousSummaryChars).coerceAtLeast(12_000)
        var used = 0
        var endIndex = 0
        while (endIndex < older.size) {
            if (endIndex > 0 && endIndex >= maxMessages) break
            val msg = older[endIndex]
            val itemChars = minOf(
                estimatedMessageChars(msg, outputPolicyFor(msg.name)) + structuredCallText(msg).length,
                MAX_ITEM_CHARS
            ) + 32
            if (endIndex > 0 && used + itemChars > budget) break
            used += itemChars
            endIndex++
        }
        // 不在 assistant(tool_calls) 与其紧随的 tool 结果之间切断
        while (endIndex < older.size && older[endIndex].role == ROLE_TOOL) {
            endIndex++
        }
        return if (endIndex >= older.size) older else older.subList(0, endIndex)
    }

    /**
     * 需要压缩的消息（传入顺序的前段）；不足或不超阈值时返回空。
     * [summaryUpToId] 之前的消息已被压缩过，不再重复处理。
     */
    fun compressible(
        messages: List<MessageEntity>,
        summaryUpToId: Long?,
        thresholdChars: Int = DEFAULT_THRESHOLD_CHARS,
        thresholdTokens: Int = 0,
        outputPolicyFor: (String?) -> ToolOutputPolicy = { ToolOutputPolicy.DEFAULT }
    ): List<MessageEntity> {
        if (messages.size <= KEEP_RECENT) return emptyList()
        val older = messages.dropLast(KEEP_RECENT).filter { it.id > (summaryUpToId ?: 0L) }
        if (older.isEmpty()) return emptyList()
        val chars = messages.sumOf { estimatedMessageChars(it, outputPolicyFor(it.name)) + structuredCallText(it).length }
        if (chars > thresholdChars) return older
        // 条数 + token 双约束：任一到达即压缩（thresholdTokens = 0 表示未配置窗口，只看字符）。
        if (thresholdTokens > 0 &&
            messages.sumOf {
                TokenBudget.estimateTokensFromCharCount(estimatedMessageChars(it, outputPolicyFor(it.name))) +
                    TokenBudget.estimateTokens(structuredCallText(it))
            } > thresholdTokens
        ) {
            return older
        }
        return emptyList()
    }

    /**
     * 摘要的固定小节：顺序即输出顺序。
     *
     * 为什么要固定：自由格式摘要每轮结构都不一样，模型下次读它要重新摸索「哪句是结论」；
     * 且多轮摘要滚动合并时会越写越散。固定小节让每一次摘要都可预测、可逐节合并。
     */
    val SUMMARY_SECTIONS: List<String> = listOf(
        "用户目标",
        "关键背景",
        "决定与结论",
        "工具结果与产物",
        "错误与解决",
        "待办事项",
        "当前状态"
    )

    /**
     * 构造压缩提示词：按固定小节输出，保留目标/结论/路径/报错原文，丢弃寒暄与中间输出。
     *
     * @param prompts 旁路提示词出口；默认 [SidecarPrompts.Default]，调用方可按设置传入覆盖版。
     * @param strictHint true = 上次摘要校验失败后重试：重试措辞由 [prompts] 的 summary 实现
     *   在**末尾**追加，本方法不再自己拼，避免同一措辞被追加两次。
     */
    fun buildPrompt(
        previousSummary: String?,
        newMessages: List<MessageEntity>,
        outputPolicyFor: (String?) -> ToolOutputPolicy = { ToolOutputPolicy.DEFAULT },
        prompts: SidecarPrompts = SidecarPrompts.Default,
        strictHint: Boolean = false
    ): String {
        val transcript = newMessages.joinToString("\n") { message ->
            val label = roleLabel(message.role)
            val toolName = message.name?.takeIf { message.role == ROLE_TOOL }?.let { " [$it]" }.orEmpty()
            val calls = takeCodePointSafe(structuredCallText(message), MAX_CALL_TEXT_CHARS)
            val body = takeCodePointSafe(
                messageText(message, outputPolicyFor(message.name)),
                (MAX_ITEM_CHARS - calls.length).coerceAtLeast(0)
            )
            "$label$toolName: $calls$body"
        }
        // 拼装好的 transcript 交给旁路提示词中心；strict 重试措辞也由它统一在末尾追加，
        // 调用方（SummaryManager）不再在返回值之后拼接，否则同一措辞会被追加两次。
        return prompts.summary(previousSummary, transcript, strictHint)
    }

    private fun takeCodePointSafe(s: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (s.length <= maxChars) return s
        var cut = maxChars
        if (cut in 1 until s.length && Character.isLowSurrogate(s[cut])) {
            cut -= 1
        }
        return s.substring(0, cut)
    }

    private fun roleLabel(role: String): String = when (role) {
        ROLE_USER -> "用户"
        ROLE_ASSISTANT -> "助手"
        ROLE_TOOL -> "工具"
        else -> role
    }

    /**
     * 摘要输入保真：工具消息先过 [clipToolOutputForModel]（错误行保护），
     * 其余消息原样。解决「摘前每条硬截 2000 字符把错因截掉」的根因之一（RC2）。
     */
    internal fun messageText(
        message: MessageEntity,
        outputPolicy: ToolOutputPolicy = ToolOutputPolicy.DEFAULT
    ): String = when (message.role) {
        ROLE_TOOL -> clipToolOutputForModel(message.content, isError = message.status == STATUS_ERROR, policy = outputPolicy)
        ROLE_USER -> message.content + attachmentTranscript(message)
        else -> message.content
    }

    /** 快速预算估值不读取附件正文；文件实际注入上限为 MAX_ATTACHMENT_CHARS。 */
    internal fun estimatedMessageChars(message: MessageEntity, outputPolicy: ToolOutputPolicy): Int {
        if (message.role != ROLE_USER) return messageText(message, outputPolicy).length
        val base = message.content.length
        val attachments = decodeAttachments(message.attachmentsJson)
        return base + attachments.sumOf { attachment ->
            when (attachment.kind) {
                Attachment.KIND_TEXT -> minOf(File(attachment.path).length(), MAX_ATTACHMENT_CHARS.toLong()).toInt() + 256
                Attachment.KIND_IMAGE -> IMAGE_ATTACHMENT_ESTIMATE_CHARS
                else -> 256
            }
        }
    }

    /** 摘要提示词中保留可读附件片段；图片只保留名称/类型元信息。 */
    private fun attachmentTranscript(message: MessageEntity): String {
        val attachments = decodeAttachments(message.attachmentsJson)
        if (attachments.isEmpty()) return ""
        return attachments.joinToString(separator = "\n", prefix = "\n[附件信息\n", postfix = "\n]") { attachment ->
            when (attachment.kind) {
                Attachment.KIND_TEXT -> {
                    val read = readTextFile(attachment)
                    if (read == null) "附件 ${attachment.name}（文本不可读取；工作区副本可用 read_file 读取）"
                    else renderTextAttachment(
                        attachment.name,
                        read.content,
                        read.totalChars,
                        attachmentWorkspacePath(attachment)
                    )
                }
                Attachment.KIND_IMAGE -> "图片附件 ${attachment.name}（图像内容不进入文本摘要）"
                else -> "二进制附件 ${attachment.name}（未展开）"
            }
        }
    }

    /** 将 assistant 的工具调用名称与参数保留为摘要事实；不采集 reasoning_content。 */
    internal fun structuredCallText(message: MessageEntity): String {
        val calls = com.mobileagent.net.decodeWireToolCalls(message.toolCallsJson)
        // 空函数调用不渲染块（1.23.32 修）：1.23.31 移除了 isEmpty 守卫后，无工具调用的
        // 普通消息也会产出「[工具调用\n\n]」空块，污染摘要提示词并打断「label: 正文」格式。
        val functionCalls = if (calls.isEmpty()) "" else
            calls.joinToString(separator = "\n", prefix = "[工具调用\n", postfix = "\n]\n") { call ->
                "${call.function.name}(${call.function.arguments})"
            }
        val serverTrace = message.serverToolCallsJson
            ?.takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { Json.parseToJsonElement(raw) }.getOrNull() }
            ?.let(::redactOpaqueTraceFields)
            ?.toString()
            ?.let { "[服务端原生工具调用\n$it\n]\n" }
            .orEmpty()
        return functionCalls + serverTrace
    }

    /** 签名/认证字段只用于协议回传，不应复制进可见摘要模型的提示词。 */
    private fun redactOpaqueTraceFields(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.entries
            .filterNot { (key, _) -> key.equals("signature", true) || key.equals("authorization", true) || key.equals("api_key", true) }
            .associate { (key, value) -> key to redactOpaqueTraceFields(value) })
        is JsonArray -> JsonArray(element.map(::redactOpaqueTraceFields))
        else -> element
    }

    /**
     * 摘要输出校验（借 Claude Code auto-compact「续跑最小集」思想）。
     * 摘要可以缺别的，不能没有目标：三条硬门槛——
     * 1. 总长下限（空壳摘要直接拒）；
     * 2. 七个小节标题齐全（滚动合并的结构锚点）；
     * 3. 「用户目标」小节非空且不少于 8 字符。
     */
    fun validateSummary(text: String?): Boolean {
        val visible = NativeToolTraceArchive.visibleSummary(text)
        if (visible.isBlank()) return false
        if (visible.length < MIN_SUMMARY_CHARS) return false
        if (SUMMARY_SECTIONS.any { !visible.contains("## $it") }) return false
        val goal = visible.substringAfter("## 用户目标").split(SECTION_BOUNDARY_REGEX, limit = 2).first().trim()
        if (goal.isEmpty() || goal == "无") return false
        return goal.length >= MIN_GOAL_CHARS
    }

    /** 摘要总长下限。 */
    const val MIN_SUMMARY_CHARS = 120

    /** 「用户目标」小节的最短有效长度。 */
    const val MIN_GOAL_CHARS = 4

    /** 校验失败重试时追加的措辞。 */
    const val STRICT_HINT =
        "\n\n（上一次输出不完整：缺少小节或「用户目标」为空。必须逐小节输出，标题原样保留，「用户目标」不得写「无」。）"

    /** 自定义提示词模式下的摘要最短长度。 */
    const val MIN_CUSTOM_SUMMARY_CHARS = 60

    /** 规范化前至少要命中的标准小节数，才允许自动补齐缺失的空小节。 */
    private const val MIN_MATCHED_SECTIONS_FOR_REPAIR = 4

    private val SECTION_BOUNDARY_REGEX = Regex("\\r?\\n##\\s")
    private val CODE_FENCE_OPEN = Regex("^```[a-zA-Z0-9_-]*\\s*\\r?\\n")
    private val CODE_FENCE_CLOSE = Regex("\\r?\\n```\\s*$")
    private val HEADING_HASH_PREFIX = Regex("^#{1,6}\\s*")
    private val HEADING_INDEX_PREFIX = Regex("^(?:\\d+[.、)）]|（\\d+）|[一二三四五六七][、.])\\s*")

    /**
     * 规范化模型返回的摘要文本，修复常见无害格式漂移（不改实质内容）：
     * 1. 剥离外层 Markdown 代码围栏（如 ```markdown ... ```）；
     * 2. 把 `### 用户目标`、`##用户目标`、`## 1. 用户目标`、`**用户目标**`、`用户目标：` 等常见标题变体
     *    归一为标准 `## <小节名>`；
     * 3. 若已命中至少 4 个标准小节且包含「用户目标」，为缺失的小节补齐 `## <小节名>\n无`，
     *    避免纯问答场景漏写某个空小节就整份拒收。
     */
    fun normalizeSummary(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val stripped = stripOuterCodeFence(raw.trim())
        if (stripped.isBlank()) return null

        // 若原本就已经严格合法，原样返回（不改动换行与尾部空白）
        if (validateSummary(stripped)) return stripped

        val normalizedLines = stripped.lines().map { line ->
            canonicalSectionHeadingOrNull(line) ?: line
        }
        val normalized = normalizedLines.joinToString("\n").trim()

        val presentSections = SUMMARY_SECTIONS.filter { normalized.contains("## $it") }
        if (presentSections.size == SUMMARY_SECTIONS.size) {
            return normalized
        }
        if (presentSections.size >= MIN_MATCHED_SECTIONS_FOR_REPAIR && "用户目标" in presentSections) {
            val missing = SUMMARY_SECTIONS.filter { it !in presentSections }
            val repaired = buildString {
                append(normalized)
                missing.forEach { section ->
                    append("\n\n## ").append(section).append("\n无")
                }
            }
            return repaired
        }
        return normalized
    }

    /**
     * 统一的摘要准入入口：
     * - [isCustomPrompt] 为 true（用户自定义了摘要提示词）：去围栏后非空且长度 >= [MIN_CUSTOM_SUMMARY_CHARS] 即接受；
     * - 默认提示词：先 [normalizeSummary] 修复无害格式变体，再过 [validateSummary] 校验。
     * 不通过返回 null。
     */
    fun acceptSummary(raw: String?, isCustomPrompt: Boolean = false): String? {
        if (raw.isNullOrBlank()) return null
        if (isCustomPrompt) {
            val stripped = stripOuterCodeFence(raw.trim())
            val visible = NativeToolTraceArchive.visibleSummary(stripped).trim()
            return stripped.takeIf { visible.length >= MIN_CUSTOM_SUMMARY_CHARS }
        }
        val normalized = normalizeSummary(raw) ?: return null
        return normalized.takeIf { validateSummary(it) }
    }

    private fun stripOuterCodeFence(text: String): String {
        var out = text.trim()
        if (CODE_FENCE_OPEN.containsMatchIn(out) && CODE_FENCE_CLOSE.containsMatchIn(out)) {
            out = out.replaceFirst(CODE_FENCE_OPEN, "").replaceFirst(CODE_FENCE_CLOSE, "").trim()
        }
        return out
    }

    private fun canonicalSectionHeadingOrNull(line: String): String? {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return null
        // 去掉行首的 # 井号、序号（如 1. / 1、 / (1) / 一、）、加粗星号与行尾冒号
        val cleaned = trimmed
            .replace(HEADING_HASH_PREFIX, "")
            .replace(HEADING_INDEX_PREFIX, "")
            .replace("**", "")
            .replace("__", "")
            .trimEnd(':', '：', ' ')
            .trim()
        val matched = SUMMARY_SECTIONS.firstOrNull { it == cleaned } ?: return null
        // 仅当原行本身就是标题样式（带 # / 加粗 / 冒号 / 独立成行）才归一，避免误伤正文里的词
        val looksLikeHeading = trimmed.startsWith("#") ||
            trimmed.startsWith("**") ||
            trimmed.endsWith(":") ||
            trimmed.endsWith("：") ||
            cleaned == trimmed
        return if (looksLikeHeading) "## $matched" else null
    }
}
