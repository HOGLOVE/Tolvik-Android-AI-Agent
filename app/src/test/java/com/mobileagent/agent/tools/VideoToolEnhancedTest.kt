package com.mobileagent.agent.tools

import com.mobileagent.data.workspace.InternalWorkspace
import com.mobileagent.data.workspace.Workspace
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.model.AppSettings
import com.mobileagent.model.Attachment
import com.mobileagent.model.ProviderConfig
import com.mobileagent.net.ApiHttpException
import com.mobileagent.net.DASHSCOPE_DEFAULT_RESULT_PATH
import com.mobileagent.net.OpenAiClient
import com.mobileagent.net.VideoPollResult
import com.mobileagent.net.VideoSubmitResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VideoToolEnhancedTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeVideoClient(
        private val onSubmit: (String, String, String, Int?, String, String) -> VideoSubmitResult = { _, _, _, _, _, _ ->
            VideoSubmitResult.Pending("task-default")
        },
        private val onPoll: (String, String, String, Long) -> VideoPollResult = { _, _, _, _ ->
            VideoPollResult.Completed(byteArrayOf(1, 2, 3, 4))
        }
    ) : OpenAiClient(baseUrl = "https://example.com", apiKey = "k") {
        val submitCalls = mutableListOf<Pair<String, Int?>>()
        val pollCalls = mutableListOf<Triple<String, String, String>>()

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
            submitCalls += size to durationSeconds
            return onSubmit(prompt, model, size, durationSeconds, path, imageUrl)
        }

        override fun pollVideoTask(
            taskId: String,
            path: String,
            resultPath: String,
            maxWaitMs: Long,
            model: String
        ): VideoPollResult {
            pollCalls += Triple(taskId, path, resultPath)
            return onPoll(taskId, path, resultPath, maxWaitMs)
        }
    }

    @Test
    fun submitWithParamFallback_stripsSizeThenDurationOn1214() {
        val fake = FakeVideoClient(
            onSubmit = { _, _, size, duration, _, _ ->
                if (size.isNotBlank()) {
                    throw ApiHttpException(400, retryAfterMs = null, message = "HTTP 400: invalid size")
                }
                if (duration != null) {
                    throw ApiHttpException(400, retryAfterMs = null, message = "HTTP 400: {\"error\":{\"code\":\"1214\",\"message\":\"invalid duration\"}}")
                }
                VideoSubmitResult.Pending("ok-task")
            }
        )
        val res = submitWithParamFallback(
            client = fake,
            prompt = "sunset",
            model = "wan3.0-video",
            size = "1280x720",
            duration = 10,
            videoPath = "/videos/generations",
            resolvedImageUrl = ""
        )
        assertEquals(VideoSubmitResult.Pending("ok-task"), res)
        assertEquals(
            listOf("1280x720" to 10, "" to 10, "" to null),
            fake.submitCalls
        )
    }

    @Test
    fun resolveVideoResultPathTemplate_defaultsToDashScopeTasksWhenApiPathIsVideoSynthesis() {
        val inferred = resolveVideoResultPathTemplate(
            configuredPath = "",
            providerId = "custom:tokenplan",
            videoBaseUrl = "https://token-plan.cn-beijing.maas.aliyuncs.com",
            videoApiPath = "/api/v1/services/aigc/video-generation/video-synthesis"
        )
        assertEquals(DASHSCOPE_DEFAULT_RESULT_PATH, inferred)

        val zhipuDefault = resolveVideoResultPathTemplate(
            configuredPath = "",
            providerId = "zhipu",
            videoBaseUrl = "",
            videoApiPath = "/videos/generations"
        )
        assertEquals("/async-result/{id}", zhipuDefault)
    }

    @Test
    fun resolveVideoImageUrl_invokesCompressorAndRewritesMime() {
        val rawBytes = ByteArray(16) { 0x55 }
        var compressorCalled = false
        val uri = resolveVideoImageUrl(
            rawImageUrl = "frames/shot1.png",
            readWorkspaceBytes = { Result.success(rawBytes) },
            compressImage = { _, _ ->
                compressorCalled = true
                byteArrayOf(0x01, 0x02) to "image/jpeg"
            }
        ).getOrThrow()
        assertTrue(compressorCalled)
        assertTrue(uri.startsWith("data:image/jpeg;base64,"))
    }

    @Test
    fun videoArtifactPath_supportsCustomNameAndPromptSlug() = runBlocking {
        assertEquals(
            "videos/scene_01.mp4",
            videoArtifactPath(now = 100L, prompt = "ignored", customName = "scene_01")
        )
        assertEquals(
            "videos/cat_running-100.mp4",
            videoArtifactPath(now = 100L, prompt = "cat running!")
        )
    }

    @Test
    fun videoArtifactPath_sanitizesDoubleDotsAndTraversal() = kotlinx.coroutines.runBlocking {
        val path = videoArtifactPath(now = 1L, prompt = "ignored", customName = "../../scene..01")
        assertEquals("videos/scene_01.mp4", path)
        assertTrue(!path.contains(".."))
    }

    @Test
    fun videoImageMaxEdge_isRaisedTo1280() {
        assertEquals(1280, VIDEO_IMAGE_MAX_EDGE)
    }
}
