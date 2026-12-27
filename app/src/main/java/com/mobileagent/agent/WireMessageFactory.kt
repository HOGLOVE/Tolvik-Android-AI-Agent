package com.mobileagent.agent

import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_ERROR
import com.mobileagent.model.STATUS_STREAMING
import com.mobileagent.model.ToolResult
import com.mobileagent.model.decodeAttachments
import com.mobileagent.net.AnthropicStreamAccumulator
import com.mobileagent.net.WireMessage
import com.mobileagent.net.WireToolCall
import com.mobileagent.net.decodeWireToolCalls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 从 AgentRunner 拆出的「消息装配」协作者：把 DB 消息实体装配成回灌给模型的
 * Wire 消息（含工具结果、图片/文本附件、视觉注入）。
 * 全部为无状态的顶层 internal 函数（[MAX_VISION_IMAGES] 为文件级私有常量），纯搬移自 AgentRunner。
 */

/**
 * 判断一条消息能否安全回灌给模型：assistant 必须至少有 content 或 tool_calls
 * （否则 OpenAI 兼容接口报 "content or tool_calls must be set"），失败占位消息不回灌，
 * tool 必须有内容。
 */
internal fun MessageEntity.isSendable(): Boolean = when (role) {
    // STATUS_STREAMING 一律不回灌：上一轮被取消/进程被杀会留下半截 streaming 消息，
    // 回灌给接口就是一条「没有内容也没有 tool_calls 的 assistant」，直接报 400。
    ROLE_ASSISTANT -> status != STATUS_ERROR && status != STATUS_STREAMING &&
        (content.isNotBlank() || !toolCallsJson.isNullOrBlank() || !serverToolCallsJson.isNullOrBlank())
    ROLE_TOOL -> content.isNotBlank()
    else -> true
}

internal fun MessageEntity.toWireMessage(
    replayReasoning: Boolean = false,
    outputPolicy: ToolOutputPolicy = ToolOutputPolicy.DEFAULT,
    /** 工具输出信封上下文（1.23.33）；null 时沿用旧裁剪口径（轨迹归档等路径保持不变）。 */
    toolEnvelope: ToolEnvelopeContext? = null
): WireMessage {
    val calls = decodeWireToolCalls(toolCallsJson).takeIf { it.isNotEmpty() }
    return WireMessage(
        role = role,
        content = contentFor(this, outputPolicy, toolEnvelope),
        // 思考过程回传（开关开才带）：DeepSeek / Kimi 思考模式要求带 tool_calls 的
        // assistant 消息把 reasoning_content 一并回灌，否则接口 400。默认关——
        // 本项目用户常配中转站 / Ollama，默认发等于向不认识该字段的端点塞字段。
        // 关时保持 null，配合 Json 的 explicitNulls=false 线上请求字节级零变化。
        reasoningContent = if (replayReasoning) {
            AnthropicStreamAccumulator.stripRedactedThinkingPlaceholder(reasoningContent)
        } else null,
        toolCalls = calls,
        serverToolCalls = serverToolCallsJson?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() },
        annotations = annotationsJson?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() },
        toolCallId = toolCallId,
        name = name
    )
}

/** 工具结果回灌：文本给模型，图片留待 [withVision] 按需注入。 */
internal fun toolItem(
    call: WireToolCall,
    result: ToolResult,
    outputPolicy: ToolOutputPolicy = ToolOutputPolicy.DEFAULT
): HistoryItem = HistoryItem(
    wire = WireMessage(
        role = ROLE_TOOL,
        // 失败输出放宽上限并保错误行（与 contentFor 的计价口径一致）
        content = JsonPrimitive(clipToolOutputForModel(result.text, result.isError, outputPolicy)),
        toolCallId = call.id,
        name = call.function.name
    ),
    images = result.attachments.filter { it.kind == Attachment.KIND_IMAGE }
)

/**
 * 工具输出信封上下文（1.23.33）：从 DB 重建回灌历史时携带，
 * 使重建文本与本轮 [toolItemEnveloped] 生成文本同口径。
 * [windowTokens] 取主/备模型最严上下文窗口（token），未知为 0（保守回落）。
 */
internal data class ToolEnvelopeContext(
    val windowTokens: Int,
    val metadataFor: (String?) -> ToolOutputMetadata = { ToolOutputMetadata.DEFAULT },
    /**
     * 剩余预算分配器（1.23.33 融合修订版 Batch 6）。回灌重建时必须与本轮同口径：
     * 按 DB 顺序逐条交付、逐条扣减，否则「本轮按剩余预算截短、恢复后按满额展开」
     * 会让同一条消息两次渲染不一致（前缀缓存失效 + 恢复即撑爆上下文）。
     * null = 不参与动态预算（纯函数渲染，保持 1.23.33 初版口径）。
     * 注意：本对象持有可变状态，只能用于一次顺序重建，不可跨请求复用。
     */
    val ledger: ToolOutputBudgetLedger? = null
)

/**
 * 信封版工具结果回灌（1.23.33）：小结果 FULL 原样；超预算结果裁剪内联 +
 * 结构化摘要 + 完整结果引用（msg#落库id）。完整全文已由 recordTool 落库。
 */
internal fun toolItemEnveloped(
    call: WireToolCall,
    result: ToolResult,
    outputPolicy: ToolOutputPolicy,
    outputMetadata: ToolOutputMetadata,
    fullResultRef: String?,
    windowTokens: Int,
    ledger: ToolOutputBudgetLedger? = null,
    /** 交付观测回调（1.23.34，3.6）：仅本轮交付路径传入；历史回灌重建不重复记日志。 */
    onRendered: ((EnvelopedToolResult) -> Unit)? = null
): HistoryItem {
    val rendered = renderToolResultEnvelope(
        fullText = result.text,
        isError = result.isError,
        policy = outputPolicy,
        metadata = outputMetadata,
        fullResultRef = fullResultRef,
        windowTokens = windowTokens,
        ledger = ledger
    )
    onRendered?.invoke(rendered)
    return HistoryItem(
        wire = WireMessage(
            role = ROLE_TOOL,
            // 截断修复（1.23.50）：输出预算可能砍掉不可信围栏的闭合行（PREFIX 档尤其常见），
            // 补一行闭合即可恢复结构；已闭合或非围栏文本原样返回，不影响 FULL 路径的逐字一致。
            content = JsonPrimitive(ToolTrustFence.ensureClosed(rendered.text)),
            toolCallId = call.id,
            name = call.function.name
        ),
        images = result.attachments.filter { it.kind == Attachment.KIND_IMAGE }
    )
}

/** 工具结果消息里的图片附件（user 消息的图片已并入 content，不在此处理）。 */
internal fun MessageEntity.toolImages(): List<Attachment> =
    if (role != ROLE_TOOL) {
        emptyList()
    } else {
        decodeAttachments(attachmentsJson).filter { it.kind == Attachment.KIND_IMAGE }
    }

/**
 * 按开关把带图工具结果转成图片发出去：紧随其后插入一条合成的 user 消息。
 * 只带最后 [MAX_VISION_IMAGES] 条，避免历史里逐张回灌导致 token 失控。
 */
internal suspend fun withVision(
    history: List<HistoryItem>,
    enabled: Boolean,
    maxImages: Int = MAX_VISION_IMAGES,
    batchDrop: Int = 1
): List<WireMessage> {
    if (!enabled) return history.map { it.wire }
    val keep = batchVisionIndices(history, maxImages, batchDrop)
    if (keep.isEmpty()) return history.map { it.wire }
    return withContext(Dispatchers.IO) {
        buildList {
            val pending = mutableListOf<JsonElement>()
            history.forEachIndexed { index, item ->
                add(item.wire)
                if (index in keep) {
                    item.images.mapNotNull { imageDataUri(it)?.let(::imagePart) }
                        .forEach { pending += it }
                }
                // 同一轮的多个 tool 结果必须连续出现：画面消息等这组工具结果全部发完再插，
                // 否则夹在 tool 结果中间的 user 消息会被严格校验的服务端判成 400。
                val nextIsTool = history.getOrNull(index + 1)?.wire?.role == ROLE_TOOL
                if (pending.isNotEmpty() && !(item.wire.role == ROLE_TOOL && nextIsTool)) {
                    add(visionMessage(pending.toList()))
                    pending.clear()
                }
            }
        }
    }
}

/** 为一条消息构建 content：图片→多模态数组，文本附件→并入正文，其余为纯文本。 */
internal fun contentFor(
    entity: MessageEntity,
    outputPolicy: ToolOutputPolicy = ToolOutputPolicy.DEFAULT,
    toolEnvelope: ToolEnvelopeContext? = null
): JsonElement? {
    // 工具输出单独截断：与 [wireCharCount] 的计价口径必须一致，
    // 否则预算算的是一套、实际发的是另一套，长工具会话仍会撑爆上下文。
    // isError 用落库的 status 还原（recordTool：isError → STATUS_ERROR），
    // 与本轮 toolItem 的口径一致——否则同一条长失败输出本轮放宽、下一轮回灌被截短，
    // 前缀缓存从这条消息起整段失效（1.23.9）。
    if (entity.role == ROLE_TOOL) {
        return entity.content.ifBlank { null }?.let { full ->
            val isError = entity.status == STATUS_ERROR
            if (toolEnvelope == null) {
                JsonPrimitive(clipToolOutputForModel(full, isError = isError, policy = outputPolicy))
            } else {
                // 1.23.33：与本轮 toolItemEnveloped 同口径渲染（引用=稳定的 msg#id），
                // 保证恢复会话后摘要与引用不丢、且与生成时文本一致（前缀缓存）。
                // 与 toolItemEnveloped 对齐补齐不可信围栏闭合，避免截断后实时/回放字节失配。
                JsonPrimitive(
                    ToolTrustFence.ensureClosed(
                        renderToolResultEnvelope(
                            fullText = full,
                            isError = isError,
                            policy = outputPolicy,
                            metadata = toolEnvelope.metadataFor(entity.name),
                            fullResultRef = ToolResultRefs.of(entity.id),
                            windowTokens = toolEnvelope.windowTokens,
                            ledger = toolEnvelope.ledger
                        ).text
                    )
                )
            }
        }
    }
    if (entity.role != ROLE_USER) {
        // 1.23.33 融合修订版（Batch 6）：模型只发工具调用时，落库正文是 UI 占位符
        // "(调用工具中)"，而本轮外发的 assistant 消息 content 为 null。回灌若把占位符
        // 当正文发出去，同一条消息在生成与恢复后就不一致（前缀缓存从这条起失效，
        // 还会让工具输出剩余预算的种子两侧对不上）。这里按本轮口径还原为 null。
        if (entity.role == ROLE_ASSISTANT &&
            entity.content == RUN_PLACEHOLDER_CONTENT &&
            !entity.toolCallsJson.isNullOrBlank()
        ) {
            return null
        }
        return entity.content.ifBlank { null }?.let { JsonPrimitive(it) }
    }

    val attachments = decodeAttachments(entity.attachmentsJson)
    val images = attachments.filter { it.kind == Attachment.KIND_IMAGE }
    val textParts = buildList {
        if (entity.content.isNotBlank()) add(entity.content)
        attachments.filter { it.kind == Attachment.KIND_TEXT }.forEach { file ->
            val read = readTextFile(file)
            add(
                renderTextAttachment(
                    name = file.name,
                    content = read?.content,
                    totalChars = read?.totalChars ?: 0,
                    workspacePath = attachmentWorkspacePath(file)
                )
            )
        }
        attachments.filter { it.kind == Attachment.KIND_OTHER }.forEach {
            add("[附件 ${it.name}（二进制，未解析）]")
        }
    }
    val combined = textParts.joinToString("\n\n")

    if (images.isEmpty()) {
        // 正文为空时不能返回 null：content 为 null 的 user 消息在请求体里会丢掉整个
        // content 字段（explicitNulls = false），模型侧看到的就是「用户消息是空的」。
        return JsonPrimitive(combined.ifBlank { blankUserTextPlaceholder(attachments.size) })
    }

    return buildJsonArray {
        if (combined.isNotBlank()) {
            add(buildJsonObject {
                put("type", "text")
                put("text", combined)
            })
        }
        images.forEach { image ->
            imageDataUri(image)?.let { uri ->
                add(buildJsonObject {
                    put("type", "image_url")
                    putJsonObject("image_url") { put("url", uri) }
                })
            }
        }
    }
}

/**
 * filesDir 副本在工作区里的对应相对路径。
 *
 * 发送时 ChatViewModel 会把文本附件再复制一份到工作区 `.attachments/` 下，
 * 文件名与 filesDir 副本完全一致（同一个 UUID 前缀 + 原名），故可由此推出，
 * 不必往 Attachment 里加字段（那会改附件 JSON 的结构）。
 */
internal fun attachmentWorkspacePath(attachment: Attachment): String? {
    val fileName = java.io.File(attachment.path).name
    return if (fileName.isBlank()) null else "$ATTACHMENT_WORKSPACE_DIR/$fileName"
}

/**
 * 读取附件文本：只保留前 [MAX_ATTACHMENT_CHARS] 个字符，
 * 同时数出原文总长——注入块要靠它说明「已截断、完整原文在工作区副本」。
 * 超限部分只计数不入内存：超大文件不能整个读进来。
 */
internal fun readTextFile(attachment: Attachment): AttachmentText? {
    val file = java.io.File(attachment.path)
    if (!file.isFile) return null
    return try {
        val reader = file.reader(Charsets.UTF_8)
        try {
            val buffer = CharArray(MAX_ATTACHMENT_CHARS + 1)
            var kept = 0
            while (kept < buffer.size) {
                val read = reader.read(buffer, kept, buffer.size - kept)
                if (read <= 0) break
                kept += read
            }
            var total = kept
            val sink = CharArray(4096)
            while (true) {
                val read = reader.read(sink, 0, sink.size)
                if (read <= 0) break
                total += read
            }
            AttachmentText(String(buffer, 0, minOf(total, MAX_ATTACHMENT_CHARS)), total)
        } finally {
            reader.close()
        }
    } catch (e: java.io.IOException) {
        null
    }
}

internal fun imageDataUri(attachment: Attachment): String? = runCatching {
    val file = java.io.File(attachment.path)
    if (!file.isFile || file.length() > MAX_IMAGE_DATA_URI_BYTES) return null
    val mime = attachment.mime.ifBlank { "image/jpeg" }
    "data:$mime;base64," + java.util.Base64.getEncoder().encodeToString(file.readBytes())
}.getOrNull()

/** 单张图片转 data URI 的原始字节上限（16 MB），避免超大图片 Base64 编码触发 OOM。 */
private const val MAX_IMAGE_DATA_URI_BYTES = 16L * 1024L * 1024L

internal fun JsonElement?.asText(): String = (this as? JsonPrimitive)?.contentOrNull ?: ""

/** 是否包含可见内容（空白/零宽/控制字符不算）。 */
internal fun String.hasVisibleContent(): Boolean =
    any { !it.isWhitespace() && it != '\u200B' && it != '\uFEFF' && it != '\u2060' && it.code >= 0x20 }

/** 历史回灌最多随请求发送的图片张数（原在 AgentRunner companion，仅 [withVision] 使用）。 */
private const val MAX_VISION_IMAGES = 1
