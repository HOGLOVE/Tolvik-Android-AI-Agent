package com.mobileagent.ui.chat

import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.decodeAttachments

/** 会话内的工具结果消息，按 tool_call_id 索引。 */
internal fun indexToolMessages(messages: List<MessageEntity>): Map<String, MessageEntity> =
    messages
        .filter { it.role == ROLE_TOOL }
        .mapNotNull { message -> message.toolCallId?.let { it to message } }
        .toMap()

/**
 * 按调用顺序取出每个工具调用对应的图片（如 device 截屏）。
 * 工具调用记录与工具结果消息都按执行顺序入库，且与 assistant 的 tool_calls 同序，
 * 因此用调用顺序对齐是可靠的。
 */
internal fun toolCallImages(
    callIds: List<String>,
    toolMessages: Map<String, MessageEntity>
): List<List<Attachment>> = callIds.map { callId ->
    toolMessages[callId]
        ?.let { decodeAttachments(it.attachmentsJson) }
        ?.filter { it.kind == Attachment.KIND_IMAGE }
        .orEmpty()
}
