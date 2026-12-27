package com.mobileagent.agent

import com.mobileagent.model.Attachment
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.net.WireMessage
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionInjectionTest {

    private fun image(path: String) =
        Attachment(path = path, name = "shot.jpg", mime = "image/jpeg", kind = Attachment.KIND_IMAGE)

    private fun item(role: String, text: String, images: List<Attachment> = emptyList()) =
        HistoryItem(WireMessage(role = role, content = JsonPrimitive(text)), images)

    @Test
    fun keepsOnlyTheLatestImageBearingItems() {
        val history = listOf(
            item(ROLE_TOOL, "a", listOf(image("/a.jpg"))),
            item(ROLE_TOOL, "b"),
            item(ROLE_TOOL, "c", listOf(image("/c.jpg")))
        )

        assertEquals(setOf(2), visionIndices(history, 1))
        assertEquals(setOf(0, 2), visionIndices(history, 2))
        assertTrue(visionIndices(history, 2).containsAll(setOf(0, 2)))
    }

    @Test
    fun noImagesOrZeroLimitMeansNothingToSend() {
        assertTrue(visionIndices(listOf(item(ROLE_TOOL, "b")), 1).isEmpty())
        assertTrue(visionIndices(emptyList(), 1).isEmpty())
        assertTrue(visionIndices(listOf(item(ROLE_TOOL, "a", listOf(image("/a.jpg")))), 0).isEmpty())
    }

    @Test
    fun visionMessageCarriesTextThenImages() {
        val message = visionMessage(listOf(imagePart("data:image/jpeg;base64,AAA")))

        assertEquals(ROLE_USER, message.role)
        val content = message.content!!.jsonArray
        assertEquals(2, content.size)
        assertEquals("text", content[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(
            "data:image/jpeg;base64,AAA",
            content[1].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content
        )
    }
}
