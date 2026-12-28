package com.mobileagent.ui.common

import com.mobileagent.model.Attachment
import org.junit.Assert.assertEquals
import org.junit.Test

class AttachmentPartitionTest {

    @Test
    fun partitionAttachmentsForDisplay_isMutuallyExclusiveAndClassifiesByMimeOrKind() {
        val videoByMimeEvenIfKindImage = Attachment(
            path = "/tmp/a.mp4",
            name = "a.mp4",
            mime = "video/mp4",
            kind = Attachment.KIND_IMAGE
        )
        val imageByMimeOnly = Attachment(
            path = "/tmp/b.webp",
            name = "b.webp",
            mime = "image/webp",
            kind = Attachment.KIND_OTHER
        )
        val pdfDoc = Attachment(
            path = "/tmp/c.pdf",
            name = "c.pdf",
            mime = "application/pdf",
            kind = Attachment.KIND_OTHER
        )
        val plainText = Attachment(
            path = "/tmp/d.txt",
            name = "d.txt",
            mime = "text/plain",
            kind = Attachment.KIND_TEXT
        )

        val res = partitionAttachmentsForDisplay(
            listOf(videoByMimeEvenIfKindImage, imageByMimeOnly, pdfDoc, plainText)
        )

        assertEquals(listOf(videoByMimeEvenIfKindImage), res.videos)
        assertEquals(listOf(imageByMimeOnly), res.images)
        assertEquals(listOf(pdfDoc, plainText), res.others)
        // 总数守恒，无重复归类
        assertEquals(4, res.videos.size + res.images.size + res.others.size)
    }
}
