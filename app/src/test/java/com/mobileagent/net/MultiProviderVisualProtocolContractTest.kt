package com.mobileagent.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiProviderVisualProtocolContractTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun detectImageAndVideoProtocolsAcrossMajorVendors() {
        assertEquals(ImageProtocol.OPENAI_COMPAT, detectImageProtocol("/images/generations", "gpt-image-1"))
        assertEquals(ImageProtocol.DASHSCOPE_NATIVE, detectImageProtocol("/services/aigc/text2image/image-synthesis", "wanx2.1-t2i-turbo"))

        assertEquals(VideoProtocol.OPENAI_COMPAT, detectVideoProtocol("/videos/generations", "sora-2"))
        assertEquals(VideoProtocol.DASHSCOPE_NATIVE, detectVideoProtocol("/services/aigc/video-generation/video-synthesis", "wan2.1-t2v-plus"))
    }

    @Test
    fun extractVideoTaskIdStatusAndFailureAcrossNestedVendorSchemas() {
        val dashScopeRunning = json.parseToJsonElement(
            """{"output":{"task_id":"ds_task_001","task_status":"RUNNING"}}"""
        ).jsonObject
        assertEquals("ds_task_001", extractVideoTaskId(dashScopeRunning))
        assertEquals("running", extractVideoTaskStatus(dashScopeRunning))

        val zhipuFailed = json.parseToJsonElement(
            """{"id":"zp_99","task_status":"FAIL","error":{"message":"content policy blocked"}}"""
        ).jsonObject
        assertEquals("zp_99", extractVideoTaskId(zhipuFailed))
        assertEquals("fail", extractVideoTaskStatus(zhipuFailed))
        assertTrue(extractVideoFailureMessage(zhipuFailed, "FAIL").contains("content policy blocked"))

        val relayDataWrapped = json.parseToJsonElement(
            """{"data":{"task_id":"relay_vid_778","status":"processing"}}"""
        ).jsonObject
        assertEquals("relay_vid_778", extractVideoTaskId(relayDataWrapped))
    }

    @Test
    fun resolveVideoPollPathSupportsPlaceholdersAndDefaultFallback() {
        val custom = resolveVideoPollPath(
            resolvedPath = "/videos/generations",
            resultPath = "/v1/tasks/{id}?model={model}",
            taskId = "task_42",
            model = "veo-3.0"
        )
        assertEquals("/v1/tasks/task_42?model=veo-3.0", custom)

        val fallback = resolveVideoPollPath(
            resolvedPath = "/videos/generations",
            resultPath = "",
            taskId = "task_42",
            model = "veo-3.0"
        )
        assertEquals("/videos/generations/task_42", fallback)
    }

    @Test
    fun detectImageFormatRecognizesPngJpegWebp() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00)
        val webp = "RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray(Charsets.ISO_8859_1)

        assertEquals("image/png", detectImageFormat(png).mime)
        assertEquals("image/jpeg", detectImageFormat(jpeg).mime)
        assertEquals("image/webp", detectImageFormat(webp).mime)
    }
}
