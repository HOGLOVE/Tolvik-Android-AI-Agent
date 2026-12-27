package com.mobileagent.data.export

import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.SessionEntity
import com.mobileagent.model.decodeAttachments
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * 会话导出（WP-3.1）：把一个会话的消息流转成 Markdown / JSON 文本。
 *
 * 刻意**不引用 Android**（没有 Context、没有 R）——文案与格式化由调用方注入，
 * 于是整个文件能在 JVM 单测里直接跑。导出内容必须是安全快照：
 *  - 正文/标题里的凭据 token 一律脱敏（[redactExportSecrets]）；
 *  - 附件只保留「类型:文件名」安全引用，绝不把应用私有目录绝对路径写进导出文件；
 *  - 工具输出、思考过程默认不导出，且放进动态围栏里，正文里出现更长的反引号串也不会破结构。
 */

/** 导出格式。 */
enum class ExportFormat { MARKDOWN, JSON }

/** 导出选项：工具输出 / 思考过程 / 附件引用各自开关。 */
data class ExportOptions(
    val format: ExportFormat = ExportFormat.MARKDOWN,
    val includeToolOutput: Boolean = false,
    val includeReasoning: Boolean = false,
    val includeAttachments: Boolean = true
)

/** 脱敏占位符。用方括号形式，便于在导出文件里 grep 到「这里有凭据但没导出」。 */
const val EXPORT_REDACTED = "[REDACTED]"

/**
 * 常见凭据模式。覆盖 GitHub 个人/细粒度/OAuth token 与常见 sk- 前缀 Key。
 * 只匹配"看起来像真 token"的长串，普通文本不会误伤。
 */
private val SECRET_PATTERNS = listOf(
    Regex("gh[pousr]_[A-Za-z0-9]{20,}"),
    Regex("github_pat_[A-Za-z0-9_]{20,}"),
    Regex("sk-[A-Za-z0-9_-]{20,}"),
    Regex("(?:gsk_|xai-|hf_|AIza)[A-Za-z0-9_-]{16,}")
)

private val BEARER_TOKEN_PATTERN = Regex("(?i)(\\bBearer\\s+)[A-Za-z0-9._~+/=-]{16,}")
private val BASIC_AUTH_PATTERN = Regex("(?i)(\\bBasic\\s+)[A-Za-z0-9+/=._-]{12,}")
private val KEY_VALUE_SECRET_PATTERN = Regex(
    """(?i)(\b(?:api[_-]?key|access[_-]?token|refresh[_-]?token|id[_-]?token|client[_-]?secret|password|set-cookie)"?\s*[:=]\s*"?)(?!\[REDACTED\])[^"\s,}&#]+"""
)

/** 把正文里出现的凭据 token 换成 [EXPORT_REDACTED]。纯函数、可叠加，顺序无关。 */
fun redactExportSecrets(text: String): String {
    var out = text
    for (pattern in SECRET_PATTERNS) out = out.replace(pattern, EXPORT_REDACTED)
    out = out.replace(BEARER_TOKEN_PATTERN) { m -> "${m.groupValues[1]}$EXPORT_REDACTED" }
    out = out.replace(BASIC_AUTH_PATTERN) { m -> "${m.groupValues[1]}$EXPORT_REDACTED" }
    out = out.replace(KEY_VALUE_SECRET_PATTERN) { m -> "${m.groupValues[1]}$EXPORT_REDACTED" }
    return out
}

/**
 * 包裹一段正文所需的代码围栏：至少三个反引号，且比正文里最长连续反引号串再多一个。
 * 这样正文即使自带 ``` 围栏，外层围栏也不会提前闭合（Markdown 围栏规则）。
 */
fun fenceFor(content: String): String {
    var longest = 0
    var run = 0
    for (c in content) {
        if (c == '`') {
            run++
            if (run > longest) longest = run
        } else {
            run = 0
        }
    }
    return "`".repeat(maxOf(3, longest + 1))
}

/**
 * 附件安全引用：只保留「类型:文件名」，丢掉 [Attachment.path]（应用私有目录绝对路径）。
 * 路径属于设备本地信息，导出到外部文件既无意义又可能泄露目录结构。
 */
fun safeAttachmentRefs(attachmentsJson: String?): List<String> =
    decodeAttachments(attachmentsJson).map { a ->
        val kind = when (a.kind) {
            Attachment.KIND_IMAGE -> "image"
            Attachment.KIND_TEXT -> "text"
            else -> "other"
        }
        "$kind:${redactExportSecrets(a.name)}"
    }

private fun roleLabel(role: String): String = when (role) {
    "user" -> "User"
    "assistant" -> "Assistant"
    "tool" -> "Tool"
    "system" -> "System"
    else -> role
}

/** Markdown 导出。[formatTime] 由调用方注入（本地化或 epoch 均可），默认 epoch 毫秒字符串。 */
fun exportConversationMarkdown(
    session: SessionEntity,
    messages: List<MessageEntity>,
    options: ExportOptions = ExportOptions(),
    formatTime: (Long) -> String = { it.toString() }
): String = buildString {
    appendLine("# ${redactExportSecrets(session.title)}")
    appendLine()
    val visible = if (options.includeToolOutput) messages else messages.filterNot { it.role == com.mobileagent.model.ROLE_TOOL }
    appendLine("_${visible.size} messages_")
    for (msg in visible) {
        appendLine()
        append("## ${roleLabel(msg.role)}")
        append(" · ${formatTime(msg.createdAt)}")
        msg.model?.let { append(" · `$it`") }
        appendLine()
        appendLine()
        appendLine(redactExportSecrets(msg.content))
        if (options.includeReasoning && !msg.reasoningContent.isNullOrBlank()) {
            appendLine()
            val fence = fenceFor(msg.reasoningContent)
            appendLine("$fence reasoning")
            appendLine(redactExportSecrets(msg.reasoningContent))
            appendLine(fence)
            appendLine()
        }
        if (options.includeToolOutput && !msg.toolCallsJson.isNullOrBlank()) {
            appendLine()
            val fence = fenceFor(msg.toolCallsJson)
            appendLine("$fence tool-calls")
            appendLine(redactExportSecrets(msg.toolCallsJson))
            appendLine(fence)
            appendLine()
        }
        if (options.includeAttachments) {
            val refs = safeAttachmentRefs(msg.attachmentsJson)
            if (refs.isNotEmpty()) {
                appendLine()
                refs.forEach { appendLine("- [$it]") }
            }
        }
    }
}

/** JSON 导出。时间原样输出 epoch 毫秒（脚本侧自行格式化）；所有文本同样脱敏。 */
fun exportConversationJson(
    session: SessionEntity,
    messages: List<MessageEntity>,
    options: ExportOptions = ExportOptions()
): String = buildJsonObject {
    put("title", redactExportSecrets(session.title))
    val visible = if (options.includeToolOutput) messages else messages.filterNot { it.role == com.mobileagent.model.ROLE_TOOL }
    put("messageCount", visible.size)
    putJsonArray("messages") {
        for (msg in visible) {
            add(buildJsonObject {
                put("role", msg.role)
                put("createdAt", msg.createdAt)
                msg.model?.let { put("model", it) }
                put("content", redactExportSecrets(msg.content))
                if (options.includeReasoning) {
                    msg.reasoningContent?.let { put("reasoning", redactExportSecrets(it)) }
                }
                if (options.includeToolOutput) {
                    msg.toolCallsJson?.let { put("toolCalls", redactExportSecrets(it)) }
                }
                if (options.includeAttachments) {
                    val refs = safeAttachmentRefs(msg.attachmentsJson)
                    if (refs.isNotEmpty()) {
                        putJsonArray("attachments") { refs.forEach { add(it) } }
                    }
                }
            })
        }
    }
}.toString()

/** 统一出口：按 [options.format] 分派。 */
fun exportConversation(
    session: SessionEntity,
    messages: List<MessageEntity>,
    options: ExportOptions = ExportOptions(),
    formatTime: (Long) -> String = { it.toString() }
): String = when (options.format) {
    ExportFormat.MARKDOWN -> exportConversationMarkdown(session, messages, options, formatTime)
    ExportFormat.JSON -> exportConversationJson(session, messages, options)
}

/**
 * 分页流式导出到 [writer]，避免超大导出会话把全量消息列表和整段导出字符串同时攒在内存里。
 * 返回实际导出的消息条数（含被过滤前由分页读出的总条数由调用方按需统计，这里返回总读出条数）。
 */
suspend fun exportConversationPaged(
    session: SessionEntity,
    writer: java.io.Writer,
    options: ExportOptions = ExportOptions(),
    formatTime: (Long) -> String = { it.toString() },
    pageSize: Int = 200,
    isCancelled: () -> Boolean = { false },
    fetchPage: suspend (afterCreatedAt: Long, afterId: Long, limit: Int) -> List<MessageEntity>
): Int? {
    var totalRead = 0
    var visibleCount = 0
    var afterCreatedAt = 0L
    var afterId = 0L
    when (options.format) {
        ExportFormat.MARKDOWN -> {
            writer.write("# ${redactExportSecrets(session.title)}\n")
            while (true) {
                if (isCancelled()) return null
                val page = fetchPage(afterCreatedAt, afterId, pageSize)
                if (page.isEmpty()) break
                totalRead += page.size
                afterCreatedAt = page.last().createdAt
                afterId = page.last().id
                for (msg in page) {
                    if (!options.includeToolOutput && msg.role == com.mobileagent.model.ROLE_TOOL) continue
                    visibleCount++
                    writer.write("\n## ${roleLabel(msg.role)} · ${formatTime(msg.createdAt)}")
                    msg.model?.let { writer.write(" · `$it`") }
                    writer.write("\n\n")
                    writer.write(redactExportSecrets(msg.content))
                    writer.write("\n")
                    if (options.includeReasoning && !msg.reasoningContent.isNullOrBlank()) {
                        val fence = fenceFor(msg.reasoningContent)
                        writer.write("\n$fence reasoning\n")
                        writer.write(redactExportSecrets(msg.reasoningContent))
                        writer.write("\n$fence\n\n")
                    }
                    if (options.includeToolOutput && !msg.toolCallsJson.isNullOrBlank()) {
                        val fence = fenceFor(msg.toolCallsJson)
                        writer.write("\n$fence tool-calls\n")
                        writer.write(redactExportSecrets(msg.toolCallsJson))
                        writer.write("\n$fence\n\n")
                    }
                    if (options.includeAttachments) {
                        val refs = safeAttachmentRefs(msg.attachmentsJson)
                        if (refs.isNotEmpty()) {
                            writer.write("\n")
                            refs.forEach { writer.write("- [$it]\n") }
                        }
                    }
                }
                if (page.size < pageSize) break
            }
            writer.write("\n_${visibleCount} messages_\n")
        }
        ExportFormat.JSON -> {
            val titleJson = kotlinx.serialization.json.JsonPrimitive(redactExportSecrets(session.title)).toString()
            writer.write("{\"title\":$titleJson,\"messages\":[")
            var first = true
            while (true) {
                if (isCancelled()) return null
                val page = fetchPage(afterCreatedAt, afterId, pageSize)
                if (page.isEmpty()) break
                totalRead += page.size
                afterCreatedAt = page.last().createdAt
                afterId = page.last().id
                for (msg in page) {
                    if (!options.includeToolOutput && msg.role == com.mobileagent.model.ROLE_TOOL) continue
                    visibleCount++
                    if (!first) writer.write(",")
                    first = false
                    val item = buildJsonObject {
                        put("role", msg.role)
                        put("createdAt", msg.createdAt)
                        msg.model?.let { put("model", it) }
                        put("content", redactExportSecrets(msg.content))
                        if (options.includeReasoning) {
                            msg.reasoningContent?.let { put("reasoning", redactExportSecrets(it)) }
                        }
                        if (options.includeToolOutput) {
                            msg.toolCallsJson?.let { put("toolCalls", redactExportSecrets(it)) }
                        }
                        if (options.includeAttachments) {
                            val refs = safeAttachmentRefs(msg.attachmentsJson)
                            if (refs.isNotEmpty()) {
                                putJsonArray("attachments") { refs.forEach { add(it) } }
                            }
                        }
                    }
                    writer.write(item.toString())
                }
                if (page.size < pageSize) break
            }
            writer.write("],\"messageCount\":$visibleCount}")
        }
    }
    writer.flush()
    return totalRead
}
