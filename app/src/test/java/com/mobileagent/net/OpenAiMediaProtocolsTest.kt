package com.mobileagent.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiMediaProtocolsTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun detectImageFormatRecognizesPngJpegWebpGifAndFallback() {
        assertEquals(
            DetectedImageFormat("png", "image/png"),
            detectImageFormat(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        )
        assertEquals(
            DetectedImageFormat("jpg", "image/jpeg"),
            detectImageFormat(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
        )
        assertEquals(
            DetectedImageFormat("webp", "image/webp"),
            detectImageFormat("RIFF1234WEBP".toByteArray())
        )
        assertEquals(
            DetectedImageFormat("gif", "image/gif"),
            detectImageFormat("GIF89a...".toByteArray())
        )
        assertEquals(
            DetectedImageFormat("png", "image/png"),
            detectImageFormat(byteArrayOf(0x00, 0x01, 0x02))
        )
    }

    @Test
    fun detectImageProtocolRoutesDashScopeAgnesAndOpenAiCompat() {
        assertEquals(
            ImageProtocol.DASHSCOPE_NATIVE,
            detectImageProtocol("/api/v1/services/aigc/text2image/image-synthesis", "wanx2.1")
        )
        assertEquals(
            ImageProtocol.AGNES_IMAGE,
            detectImageProtocol("/images/generations", "agnes-image-pro")
        )
        assertEquals(
            ImageProtocol.OPENAI_COMPAT,
            detectImageProtocol("/v1/images/generations", "gpt-image-1")
        )
    }

    @Test
    fun buildImageSubmitPayloadAndExtractImagePayloadFields() {
        val payload = buildImageSubmitPayload(
            protocol = ImageProtocol.OPENAI_COMPAT,
            prompt = "a red fox",
            model = "gpt-image-1",
            size = "1024x1024",
            options = ImageGenerationOptions(ratio = "1:1", negativePrompt = "blur", seed = 42L)
        )
        assertEquals("gpt-image-1", payload["model"]?.jsonPrimitive?.content)
        assertEquals("a red fox", payload["prompt"]?.jsonPrimitive?.content)
        assertEquals("1024x1024", payload["size"]?.jsonPrimitive?.content)
        assertEquals("blur", payload["negative_prompt"]?.jsonPrimitive?.content)
        assertEquals("42", payload["seed"]?.jsonPrimitive?.content)

        val resp = json.parseToJsonElement(
            """{"data":[{"url":"https://cdn.example.com/a.png","b64_json":"AAAA"}]}"""
        ).jsonObject
        val extracted = extractImagePayloadFields(resp)
        assertEquals("https://cdn.example.com/a.png", extracted.url)
        assertEquals("AAAA", extracted.b64Json)
    }

    @Test
    fun resolveVideoUrlHandlesAbsoluteAndRelativePaths() {
        assertEquals(
            "https://api.example.com/v1/videos",
            resolveVideoUrl("https://api.example.com/v1", "/videos")
        )
        assertEquals(
            "https://dashscope.aliyuncs.com/api/v1/tasks/123",
            resolveVideoUrl("https://dashscope.aliyuncs.com/compatible-mode/v1", "/api/v1/tasks/123")
        )
        assertEquals(
            "https://api.example.com/agnesapi?video_id=1",
            resolveVideoUrl("https://api.example.com/v1", "/agnesapi?video_id=1")
        )
        assertEquals(
            "https://other.example.com/poll?id=1",
            resolveVideoUrl("https://api.example.com/v1", "https://other.example.com/poll?id=1")
        )
    }

    @Test
    fun synthesizeSizeAndNormalizeDashScopeSize() {
        assertEquals("1280*720", normalizeDashScopeVideoSize("1280x720"))
        assertEquals("1920x1080", synthesizeSizeFromResolutionAndRatio("1080p", "16:9", separator = 'x'))
        assertEquals("720*1280", synthesizeSizeFromResolutionAndRatio("720p", "9:16", separator = '*'))
    }

    @Test
    fun resolveVideoPollPathSubstitutesIdAndModelAndRejectsTraversal() {
        assertEquals(
            "/agnesapi?video_id=vid_123&model_name=agnes-video-v1",
            resolveVideoPollPath(
                resolvedPath = "/agnesapi",
                resultPath = AGNES_DEFAULT_RESULT_PATH,
                taskId = "vid_123",
                model = "agnes-video-v1"
            )
        )
        assertEquals(
            "/api/v1/tasks/task_99",
            resolveVideoPollPath(
                resolvedPath = "/api/v1/services/aigc/video-generation/video-synthesis",
                resultPath = DASHSCOPE_DEFAULT_RESULT_PATH,
                taskId = "task_99"
            )
        )
        assertEquals(
            "/v1/videos/job_7",
            resolveVideoPollPath(
                resolvedPath = "/v1/videos",
                resultPath = "",
                taskId = "job_7"
            )
        )
        val traversal = runCatching {
            resolveVideoPollPath("/v1/videos", "", "../escape")
        }.exceptionOrNull()
        assertTrue("Path traversal taskId must be rejected", traversal is IllegalArgumentException)

        val missingModel = runCatching {
            resolveVideoPollPath("/agnesapi", AGNES_DEFAULT_RESULT_PATH, "vid_1", model = "")
        }.exceptionOrNull()
        assertTrue("Missing model for {model} template must fail", missingModel is IllegalArgumentException)
    }

    @Test
    fun extractVideoTaskFieldsHandlesNestedOutputAndErrors() {
        val root = json.parseToJsonElement(
            """{"output":{"task_id":"t_42","task_status":"FAILED","message":"quota exceeded"}}"""
        ) as JsonObject
        assertEquals("t_42", extractVideoTaskId(root))
        assertEquals("failed", extractVideoTaskStatus(root))
        assertEquals("quota exceeded", extractVideoFailureMessage(root, "FAILED"))

        val simple = JsonObject(mapOf("id" to JsonPrimitive("v_1"), "status" to JsonPrimitive("running")))
        assertEquals("v_1", extractVideoTaskId(simple))
        assertEquals("running", extractVideoTaskStatus(simple))
    }
}
