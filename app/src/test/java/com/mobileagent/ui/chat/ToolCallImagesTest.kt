package com.mobileagent.ui.chat

import com.mobileagent.model.Attachment
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.encodeAttachments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCallImagesTest {

    private val image = Attachment("/a.jpg", "a.jpg", "image/jpeg", Attachment.KIND_IMAGE)
    private val textFile = Attachment("/a.txt", "a.txt", "text/plain", Attachment.KIND_TEXT)

    private fun toolMessage(callId: String?, attachments: List<Attachment>) = MessageEntity(
        id = 1,
        sessionId = 1,
        role = ROLE_TOOL,
        content = "已截屏",
        toolCallsJson = null,
        toolCallId = callId,
        name = "device",
        model = null,
        status = STATUS_OK,
        createdAt = 0,
        attachmentsJson = encodeAttachments(attachments)
    )

    private fun assistantMessage() = MessageEntity(
        id = 1,
        sessionId = 1,
        role = ROLE_ASSISTANT,
        content = "好的",
        toolCallsJson = "[]",
        toolCallId = null,
        name = null,
        model = null,
        status = STATUS_OK,
        createdAt = 0
    )

    @Test
    fun indexesToolMessagesByCallId() {
        val indexed = indexToolMessages(
            listOf(assistantMessage(), toolMessage("call_1", listOf(image)), toolMessage(null, emptyList()))
        )

        assertEquals(setOf("call_1"), indexed.keys)
    }

    @Test
    fun alignsImagesToCallOrder() {
        val indexed = indexToolMessages(
            listOf(toolMessage("call_1", listOf(image)), toolMessage("call_2", emptyList()))
        )

        val images = toolCallImages(listOf("call_1", "call_2", "call_3"), indexed)

        assertEquals(3, images.size)
        assertEquals(listOf(image), images[0])
        assertTrue(images[1].isEmpty())
        assertTrue(images[2].isEmpty())
    }

    @Test
    fun ignoresNonImageAttachments() {
        val indexed = indexToolMessages(listOf(toolMessage("call_1", listOf(textFile, image))))

        assertEquals(listOf(image), toolCallImages(listOf("call_1"), indexed)[0])
    }
}
