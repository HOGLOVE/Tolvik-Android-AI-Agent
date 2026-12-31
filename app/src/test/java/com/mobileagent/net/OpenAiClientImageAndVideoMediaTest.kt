package com.mobileagent.net

import com.mobileagent.agent.tools.generateImageWithFallback
import com.mobileagent.agent.tools.imageArtifactPath
import com.mobileagent.agent.tools.resolveVideoImageUrl
import com.mobileagent.agent.tools.resolveVideoResultPathTemplate
import com.mobileagent.agent.tools.submitWithParamFallback
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiClientImageAndVideoMediaTest {

    private val json = Json { ignoreUnknownKeys = true }

    private data class CapturedReq(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String
    )

    private fun mockHttpClient(
        responder: (index: Int, req: CapturedReq) -> Triple<Int, String, ByteArray>
    ): Pair<OkHttpClient, MutableList<CapturedReq>> {
        val captured = mutableListOf<CapturedReq>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                val cap = CapturedReq(
                    method = req.method,
                    path = req.url.encodedPath + (req.url.encodedQuery?.let { "?$it" }.orEmpty()),
                    headers = req.headers.names().associateWith { req.header(it).orEmpty() },
                    body = buf.readUtf8()
                )
                val idx = captured.size
                captured += cap
                val (code, contentType, bytes) = responder(idx, cap)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("Mock")
                    .header("Content-Type", contentType)
                    .body(bytes.toResponseBody(contentType.toMediaType()))
                    .build()
            }
            .build()
        return client to captured
    }

    @Test
    fun detectImageFormat_identifiesPngJpegWebpGifAndFallback() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A)
        val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val webp = "RIFF1234WEBP".encodeToByteArray()
        val gif = "GIF89a".encodeToByteArray()
        val unknown = byteArrayOf(0x01, 0x02, 0x03)

        assertEquals(DetectedImageFormat("png", "image/png"), detectImageFormat(png))
        assertEquals(DetectedImageFormat("jpg", "image/jpeg"), detectImageFormat(jpg))
        assertEquals(DetectedImageFormat("webp", "image/webp"), detectImageFormat(webp))
        assertEquals(DetectedImageFormat("gif", "image/gif"), detectImageFormat(gif))
        assertEquals(DetectedImageFormat("png", "image/png"), detectImageFormat(unknown))
    }

    @Test
    fun detectImageProtocol_routesAgnesDashScopeAndOpenAi() {
        assertEquals(ImageProtocol.AGNES_IMAGE, detectImageProtocol("/images/generations", "agnes-image-2.5-flash"))
        assertEquals(
            ImageProtocol.DASHSCOPE_NATIVE,
            detectImageProtocol("/api/v1/services/aigc/text2image/image-synthesis", "wanx2.1-t2i-turbo")
        )
        assertEquals(
            ImageProtocol.DASHSCOPE_NATIVE,
            detectImageProtocol("/api/v1/services/aigc/multimodal-generation/generation", "qwen-image-plus")
        )
        assertEquals(ImageProtocol.OPENAI_COMPAT, detectImageProtocol("/images/generations", "doubao-seedream-5-0"))
    }

    @Test
    fun buildImageSubmitPayload_openAiCompatSingleAndMultiRef() {
        val single = buildImageSubmitPayload(
            protocol = ImageProtocol.OPENAI_COMPAT,
            prompt = "cyberpunk cat",
            model = "doubao-seedream-5-0",
            size = "2K",
            options = ImageGenerationOptions(
                ratio = "16:9",
                negativePrompt = "blurry",
                imageUrls = listOf("https://cdn.example.com/a.jpg"),
                seed = 42L,
                watermark = false,
                promptExtend = false
            )
        )
        assertEquals("https://cdn.example.com/a.jpg", single["image"]?.jsonPrimitive?.content)
        assertEquals("16:9", single["aspect_ratio"]?.jsonPrimitive?.content)
        assertEquals("blurry", single["negative_prompt"]?.jsonPrimitive?.content)
        assertEquals(42L, single["seed"]?.jsonPrimitive?.long)
        assertFalse(single["watermark"]!!.jsonPrimitive.boolean)
        assertFalse(single["prompt_extend"]!!.jsonPrimitive.boolean)

        val multi = buildImageSubmitPayload(
            protocol = ImageProtocol.OPENAI_COMPAT,
            prompt = "fuse two characters",
            model = "doubao-seedream-5-0",
            size = "2K",
            options = ImageGenerationOptions(
                imageUrls = listOf("https://cdn.example.com/a.jpg", "https://cdn.example.com/b.jpg")
            )
        )
        val arr = multi["image"]!!.jsonArray
        assertEquals(2, arr.size)
        assertEquals("https://cdn.example.com/b.jpg", arr[1].jsonPrimitive.content)
    }

    @Test
    fun buildImageSubmitPayload_agnesExtraBodyAndTopLevelFallback() {
        val opts = ImageGenerationOptions(
            ratio = "9:16",
            imageUrls = listOf("https://storage.googleapis.com/a.png"),
            seed = 7L
        )
        val primary = buildImageSubmitPayload(
            protocol = ImageProtocol.AGNES_IMAGE,
            prompt = "portrait",
            model = "agnes-image-2.5-flash",
            size = "2K",
            options = opts,
            useAgnesTopLevelImage = false
        )
        assertEquals("9:16", primary["ratio"]?.jsonPrimitive?.content)
        assertNull(primary["image"])
        val extra = primary["extra_body"]!!.jsonObject
        assertEquals("url", extra["response_format"]?.jsonPrimitive?.content)
        assertEquals("https://storage.googleapis.com/a.png", extra["image"]!!.jsonArray[0].jsonPrimitive.content)

        val fallback = buildImageSubmitPayload(
            protocol = ImageProtocol.AGNES_IMAGE,
            prompt = "portrait",
            model = "agnes-image-2.5-flash",
            size = "2K",
            options = opts,
            useAgnesTopLevelImage = true
        )
        assertEquals("https://storage.googleapis.com/a.png", fallback["image"]!!.jsonArray[0].jsonPrimitive.content)
        assertNull(fallback["extra_body"]!!.jsonObject["image"])
    }

    @Test
    fun buildImageSubmitPayload_dashScopeMultimodalAndImageSynthesis() {
        val mm = buildImageSubmitPayload(
            protocol = ImageProtocol.DASHSCOPE_NATIVE,
            prompt = "oil painting",
            model = "qwen-image-plus",
            size = "1024x1024",
            options = ImageGenerationOptions(
                negativePrompt = "lowres",
                imageUrls = listOf("https://cdn.example.com/ref.png"),
                watermark = false,
                promptExtend = true
            ),
            path = "/api/v1/services/aigc/multimodal-generation/generation"
        )
        val content = mm["input"]!!.jsonObject["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        assertEquals("https://cdn.example.com/ref.png", content[0].jsonObject["image"]?.jsonPrimitive?.content)
        assertEquals("oil painting", content[1].jsonObject["text"]?.jsonPrimitive?.content)
        assertEquals("1024*1024", mm["parameters"]!!.jsonObject["size"]?.jsonPrimitive?.content)

        val syn = buildImageSubmitPayload(
            protocol = ImageProtocol.DASHSCOPE_NATIVE,
            prompt = "mountain",
            model = "wanx2.1-t2i-turbo",
            size = "1280x720",
            options = ImageGenerationOptions(negativePrompt = "text", seed = 99L),
            path = "/api/v1/services/aigc/text2image/image-synthesis"
        )
        assertEquals("mountain", syn["input"]!!.jsonObject["prompt"]?.jsonPrimitive?.content)
        assertEquals("1280*720", syn["parameters"]!!.jsonObject["size"]?.jsonPrimitive?.content)
        assertEquals(99L, syn["parameters"]!!.jsonObject["seed"]?.jsonPrimitive?.long)
    }

    @Test
    fun generateImageDetailed_agnesRetriesTopLevelImageOn400AndPreservesSourceUrl() {
        val imgUrl = "https://api.agnes.test/files/out.jpg"
        val jpgBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        val (http, captured) = mockHttpClient { index, _ ->
            when (index) {
                0 -> Triple(400, "application/json", """{"error":"unexpected extra_body.image"}""".toByteArray())
                1 -> Triple(200, "application/json", """{"data":[{"url":"$imgUrl"}]}""".toByteArray())
                else -> Triple(200, "image/jpeg", jpgBytes)
            }
        }
        val client = OpenAiClient(baseUrl = "https://api.agnes.test/v1", apiKey = "sk-test", http = http)
        val result = client.generateImageDetailed(
            prompt = "hero shot",
            model = "agnes-image-2.5-flash",
            size = "2K",
            path = "/images/generations",
            options = ImageGenerationOptions(
                ratio = "16:9",
                imageUrls = listOf("https://cdn.example.com/ref.png")
            )
        )
        assertEquals(imgUrl, result.sourceUrl)
        assertEquals(jpgBytes.toList(), result.bytes.toList())
        assertEquals(DetectedImageFormat("jpg", "image/jpeg"), detectImageFormat(result.bytes))

        val req1 = json.parseToJsonElement(captured[0].body).jsonObject
        assertNull(req1["image"])
        assertTrue(req1["extra_body"]!!.jsonObject["image"] is JsonArray)

        val req2 = json.parseToJsonElement(captured[1].body).jsonObject
        assertTrue(req2["image"] is JsonArray)
        assertNull(req2["extra_body"]!!.jsonObject["image"])
    }

    @Test
    fun generateImageDetailed_dashScopeAsyncSubmitsAndPollsTask() {
        val imgUrl = "https://dashscope.test/oss/img1.webp"
        val webpBytes = "RIFF1234WEBPdata".encodeToByteArray()
        val (http, captured) = mockHttpClient { index, _ ->
            when (index) {
                0 -> Triple(200, "application/json", """{"output":{"task_id":"img-task-1","task_status":"PENDING"}}""".toByteArray())
                1 -> Triple(200, "application/json", """{"output":{"task_id":"img-task-1","task_status":"RUNNING"}}""".toByteArray())
                2 -> Triple(200, "application/json", """{"output":{"task_id":"img-task-1","task_status":"SUCCEEDED","results":[{"url":"$imgUrl"}]}}""".toByteArray())
                else -> Triple(200, "image/webp", webpBytes)
            }
        }
        val client = OpenAiClient(
            baseUrl = "https://dashscope.test/compatible-mode/v1",
            apiKey = "sk-ds",
            http = http
        ).apply { videoPollIntervalMs = 1L }

        val result = client.generateImageDetailed(
            prompt = "snowy peak",
            model = "wanx2.1-t2i-turbo",
            size = "1024x1024",
            path = "/api/v1/services/aigc/text2image/image-synthesis"
        )
        assertEquals(imgUrl, result.sourceUrl)
        assertEquals(DetectedImageFormat("webp", "image/webp"), detectImageFormat(result.bytes))

        assertEquals("/api/v1/services/aigc/text2image/image-synthesis", captured[0].path)
        assertEquals("enable", captured[0].headers[DASHSCOPE_ASYNC_HEADER])

        assertEquals("/api/v1/tasks/img-task-1", captured[1].path)
        assertNull(captured[1].headers[DASHSCOPE_ASYNC_HEADER])
    }

    @Test
    fun generateImageWithFallback_stripsOptionalExtrasThenSizeOn400() {
        val calls = mutableListOf<Pair<String, ImageGenerationOptions>>()
        val fake = object : OpenAiClient(baseUrl = "https://example.com", apiKey = "k") {
            override fun generateImageDetailed(
                prompt: String,
                model: String,
                size: String,
                path: String,
                options: ImageGenerationOptions
            ): GeneratedImageResult {
                calls += size to options
                if (options.ratio.isNotBlank()) {
                    throw ApiHttpException(400, retryAfterMs = null, message = "HTTP 400: unknown field aspect_ratio")
                }
                if (size.isNotBlank()) {
                    throw ApiHttpException(400, retryAfterMs = null, message = "HTTP 400: invalid size")
                }
                return GeneratedImageResult(byteArrayOf(1, 2, 3), "https://cdn.example.com/ok.png")
            }
        }
        val res = generateImageWithFallback(
            client = fake,
            prompt = "test",
            model = "dall-e-3",
            size = "2K",
            imagePath = "/images/generations",
            options = ImageGenerationOptions(ratio = "16:9", imageUrls = listOf("https://cdn.example.com/ref.png"))
        )
        assertEquals("https://cdn.example.com/ok.png", res.sourceUrl)
        assertEquals(3, calls.size)
        assertEquals(listOf("https://cdn.example.com/ref.png"), calls[1].second.imageUrls)
        assertEquals("", calls[1].second.ratio)
        assertEquals("", calls[2].first)
    }

    @Test
    fun imageArtifactPath_respectsDetectedExtensionAndSanitizesName() = runBlocking {
        assertEquals("images/hero_shot.jpg", imageArtifactPath(now = 1L, extension = "jpg", customName = "hero_shot.png"))
        assertEquals("images/scene_01.webp", imageArtifactPath(now = 1L, extension = "webp", customName = "../../scene..01"))
    }

    @Test
    fun buildVideoSubmitPayload_mapsReferenceImagesAudioPromptExtendSeedWatermark() {
        val agnesRef = buildVideoSubmitPayload(
            protocol = VideoProtocol.AGNES_VIDEO,
            prompt = "character walking",
            model = "agnes-video-2.5-flash",
            size = "720P",
            durationSeconds = 5,
            imageUrl = "",
            referenceImages = listOf("https://cdn.example.com/c1.png", "https://cdn.example.com/c2.png"),
            seed = 123L
        )
        assertEquals("reference", agnesRef["mode"]?.jsonPrimitive?.content)
        assertEquals(2, agnesRef["images"]!!.jsonArray.size)
        assertEquals(123L, agnesRef["seed"]?.jsonPrimitive?.long)
        assertNull(agnesRef["first_frame"])

        val dsWan3 = buildVideoSubmitPayload(
            protocol = VideoProtocol.DASHSCOPE_NATIVE,
            prompt = "cinematic pan",
            model = "wan3.0-r2v",
            size = "720P",
            durationSeconds = 5,
            imageUrl = "",
            referenceImages = listOf("https://cdn.example.com/char.png"),
            audio = true,
            promptExtend = false,
            seed = 888L,
            watermark = false
        )
        val media = dsWan3["input"]!!.jsonObject["media"]!!.jsonArray
        assertEquals("reference_image", media[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("https://cdn.example.com/char.png", media[0].jsonObject["url"]?.jsonPrimitive?.content)
        val params = dsWan3["parameters"]!!.jsonObject
        assertTrue(params["audio"]!!.jsonPrimitive.boolean)
        assertFalse(params["prompt_extend"]!!.jsonPrimitive.boolean)
        assertEquals(888L, params["seed"]?.jsonPrimitive?.long)
        assertFalse(params["watermark"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun submitWithParamFallback_stripsExtendedParamsOn400() {
        var callCount = 0
        val fake = object : OpenAiClient(baseUrl = "https://example.com", apiKey = "k") {
            override fun submitVideoTask(
                prompt: String,
                model: String,
                size: String,
                durationSeconds: Int?,
                path: String,
                imageUrl: String,
                resolution: String,
                ratio: String,
                lastImageUrl: String,
                negativePrompt: String,
                referenceImages: List<String>,
                audio: Boolean?,
                promptExtend: Boolean?,
                seed: Long?,
                watermark: Boolean?
            ): VideoSubmitResult {
                callCount++
                if (audio != null || watermark != null) {
                    throw ApiHttpException(400, retryAfterMs = null, message = "HTTP 400: unknown field audio")
                }
                return VideoSubmitResult.Pending("vid-ok")
            }
        }
        val res = submitWithParamFallback(
            client = fake,
            prompt = "waves",
            model = "generic-video",
            size = "",
            duration = null,
            videoPath = "/videos/generations",
            resolvedImageUrl = "",
            audio = true,
            watermark = false
        )
        assertEquals(VideoSubmitResult.Pending("vid-ok"), res)
        assertEquals(2, callCount)
    }

    @Test
    fun generateImageDetailed_decodesDataUriInUrlFieldAndRejectsHtmlDownload() {
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val b64 = java.util.Base64.getEncoder().encodeToString(pngBytes)
        val (http1, _) = mockHttpClient { _, _ ->
            Triple(200, "application/json", """{"data":[{"url":"data:image/png;base64,$b64"}]}""".toByteArray())
        }
        val client1 = OpenAiClient(baseUrl = "https://api.test/v1", apiKey = "k", http = http1)
        val res = client1.generateImageDetailed("cat", "gpt-image-1")
        assertNull(res.sourceUrl)
        assertEquals(pngBytes.toList(), res.bytes.toList())

        val (http2, _) = mockHttpClient { idx, _ ->
            if (idx == 0) {
                Triple(200, "application/json", """{"data":[{"url":"https://api.test/expired.png"}]}""".toByteArray())
            } else {
                Triple(200, "text/html; charset=utf-8", "<html>403 expired</html>".toByteArray())
            }
        }
        val client2 = OpenAiClient(baseUrl = "https://api.test/v1", apiKey = "k", http = http2)
        val err = runCatching { client2.generateImageDetailed("cat", "gpt-image-1") }.exceptionOrNull()
        assertTrue(err is java.io.IOException && err.message.orEmpty().contains("非图片内容"))
    }

    @Test
    fun dashScopeImageSynthesis_doesNotDuplicateNegativePromptInParameters() {
        val syn = buildImageSubmitPayload(
            protocol = ImageProtocol.DASHSCOPE_NATIVE,
            prompt = "forest",
            model = "wanx2.1-t2i-turbo",
            size = "1024x1024",
            options = ImageGenerationOptions(negativePrompt = "blurry"),
            path = "/api/v1/services/aigc/text2image/image-synthesis"
        )
        assertEquals("blurry", syn["input"]!!.jsonObject["negative_prompt"]?.jsonPrimitive?.content)
        assertNull(syn["parameters"]!!.jsonObject["negative_prompt"])
    }

    @Test
    fun resolveVideoResultPathTemplate_infersAgnesPollPathByModel() {
        val inferred = resolveVideoResultPathTemplate(
            configuredPath = "",
            providerId = "zhipu",
            videoBaseUrl = "",
            videoApiPath = "/videos",
            model = "agnes-video-2.5-flash"
        )
        assertEquals(AGNES_DEFAULT_RESULT_PATH, inferred)
    }

    @Test
    fun resolveVideoImageUrl_rejectsMalformedDataUri() {
        val noComma = resolveVideoImageUrl("data:image/png;base64") { Result.failure(AssertionError()) }
        assertTrue(noComma.isFailure)
        val emptyPayload = resolveVideoImageUrl("data:image/png;base64,") { Result.failure(AssertionError()) }
        assertTrue(emptyPayload.isFailure)
    }

    @Test
    fun imageAndVideoUrlFor_blocksHttpsDowngradeAndCrossPort() {
        val client = OpenAiClient(baseUrl = "https://api.example.com/v1", apiKey = "sk-secret")
        val downgradeErr = runCatching {
            client.generateImageDetailed("cat", "gpt-image-1", path = "http://api.example.com/v1/images/generations")
        }.exceptionOrNull()
        assertTrue(downgradeErr is java.io.IOException && downgradeErr.message.orEmpty().contains("降级"))

        val portErr = runCatching {
            client.submitVideoTask("cat", "sora-2", path = "https://api.example.com:8443/v1/videos")
        }.exceptionOrNull()
        assertTrue(portErr is java.io.IOException && portErr.message.orEmpty().contains("跨端口"))
    }

    @Test
    fun toolSchemaGroups_autoActivatesMediaGenForKeyframeAndImageToImage() {
        val k1 = com.mobileagent.agent.ToolSchemaGroups.activeLazyGroupsFrom(emptyList(), listOf("用这两张图做首尾帧转场"))
        val k2 = com.mobileagent.agent.ToolSchemaGroups.activeLazyGroupsFrom(emptyList(), listOf("图生图把背景换成海边"))
        assertTrue(com.mobileagent.agent.ToolSchemaGroups.GROUP_MEDIA_GEN in k1)
        assertTrue(com.mobileagent.agent.ToolSchemaGroups.GROUP_MEDIA_GEN in k2)
    }

    @Test
    fun resolveMediaDownloadUrl_handlesTeleAiRelativePathsAndGenericRelativePaths() {
        val teleAiBase = "https://api-maas.teleai.com.cn/v1"
        assertEquals(
            "https://api-maas.teleai.com.cn/aipaas-file/lm/bucket/out.mp4?Expires=7200&Signature=abc%2B1",
            resolveMediaDownloadUrl("/bucket/out.mp4?Expires=7200&Signature=abc%2B1", teleAiBase)
        )
        assertEquals(
            "https://api-maas.teleai.com.cn/aipaas-file/lm/bucket/out.mp4?Expires=7200",
            resolveMediaDownloadUrl("bucket/out.mp4?Expires=7200", teleAiBase)
        )
        assertEquals(
            "https://api-maas.teleai.com.cn/aipaas-file/lm/bucket/out.mp4?Expires=7200",
            resolveMediaDownloadUrl("/aipaas-file/lm/bucket/out.mp4?Expires=7200", teleAiBase)
        )
        assertEquals(
            "https://api.example.com/v1/files/vid_1.mp4?sig=ok",
            resolveMediaDownloadUrl("/v1/files/vid_1.mp4?sig=ok", "https://api.example.com/v1")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4",
            resolveMediaDownloadUrl("//cdn.example.com/v.mp4", "https://api.example.com/v1")
        )
        assertEquals(
            "https://other.cdn.com/final.mp4?a=1",
            resolveMediaDownloadUrl("https://other.cdn.com/final.mp4?a=1", teleAiBase)
        )
        // Non-HTTP schemes must remain raw so downstream HTTP URL parsing rejects them
        assertEquals("file:///etc/passwd", resolveMediaDownloadUrl("file:///etc/passwd", teleAiBase))
        assertEquals("ftp://evil.com/x.mp4", resolveMediaDownloadUrl("ftp://evil.com/x.mp4", teleAiBase))
        assertEquals("javascript:alert(1)", resolveMediaDownloadUrl("javascript:alert(1)", teleAiBase))
    }

    @Test
    fun pollVideoTask_downloadsTeleAiRelativeVideoUrlViaProxyPrefix() {
        val fakeMp4 = byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70)
        val (http, captured) = mockHttpClient { idx, _ ->
            if (idx == 0) {
                Triple(
                    200,
                    "application/json",
                    """{"status":"succeeded","video_url":"/xing-video/clip.mp4?Expires=7200&Signature=xyz"}""".toByteArray()
                )
            } else {
                Triple(200, "video/mp4", fakeMp4)
            }
        }
        val client = OpenAiClient(
            baseUrl = "https://api-maas.teleai.com.cn/v1",
            apiKey = "sk-teleai",
            http = http
        )
        val res = client.pollVideoTask(
            taskId = "task-123",
            path = "/videos/generations",
            resultPath = "/videos/generations/{id}",
            model = "Xing-Video2.0"
        )
        assertTrue(res is VideoPollResult.Completed)
        assertTrue(fakeMp4.contentEquals((res as VideoPollResult.Completed).bytes))
        assertEquals(2, captured.size)
        assertEquals("/aipaas-file/lm/xing-video/clip.mp4?Expires=7200&Signature=xyz", captured[1].path)
    }
}
