package com.mobileagent.ui.chat

import com.mobileagent.model.Attachment
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatAttachmentClassifyTest {

    @Test
    fun classifyUserAttachment_detectsVideoEvenWhenPickerReturnsOctetStreamOrBlank() {
        val (mime1, kind1) = classifyUserAttachment("application/octet-stream", "clip.mp4")
        assertEquals("video/mp4", mime1)
        assertEquals(Attachment.KIND_VIDEO, kind1)

        val (mime2, kind2) = classifyUserAttachment("", "recording.MOV")
        assertEquals("video/quicktime", mime2)
        assertEquals(Attachment.KIND_VIDEO, kind2)

        val (mime3, kind3) = classifyUserAttachment("video/webm", "unnamed")
        assertEquals("video/webm", mime3)
        assertEquals(Attachment.KIND_VIDEO, kind3)
    }

    @Test
    fun classifyUserAttachment_detectsImageTextAndOther() {
        val (imgMime, imgKind) = classifyUserAttachment("", "photo.webp")
        assertEquals("image/webp", imgMime)
        assertEquals(Attachment.KIND_IMAGE, imgKind)

        val (_, txtKind) = classifyUserAttachment("application/octet-stream", "notes.md")
        assertEquals(Attachment.KIND_TEXT, txtKind)

        val (_, otherKind) = classifyUserAttachment("application/pdf", "spec.pdf")
        assertEquals(Attachment.KIND_OTHER, otherKind)
    }
}
