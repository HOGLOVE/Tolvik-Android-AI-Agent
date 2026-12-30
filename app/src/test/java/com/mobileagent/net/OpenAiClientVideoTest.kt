package com.mobileagent.net

import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * [OpenAiClient.generateVideo] 的端到端本地 ServerSocket 回归测试：
 * 1. 异步查询自定义 resultPath（`/async-result/{id}`）+ `task_status` + `video_result[].url`；
 * 2. size 被 400 拒绝后由调用方判定并去掉 size 重试一次；
 * 3. resultPath 留空时沿用 `<videoApiPath>/{id}` 旧行为；
 * 4. 智谱 `task_status = "FAIL"` 立即报错，不死等超时。
 */
class OpenAiClientVideoTest {

    private data class RecordedRequest(
        val method: String,
        val path: String,
        val body: String,
        val headers: Map<String, String> = emptyMap()
    )

    private data class MockResponse(
        val status: Int = 200,
        val contentType: String = "application/json",
        val body: ByteArray
    ) {
        constructor(status: Int = 200, bodyText: String) : this(
            status = status,
            contentType = "application/json",
            body = bodyText.toByteArray(Charsets.UTF_8)
        )
    }

    private fun startMockServer(
        expectedRequests: Int,
        handler: (Int, RecordedRequest, Int) -> MockResponse
    ): Triple<ServerSocket, CopyOnWriteArrayList<RecordedRequest>, Thread> {
        val server = ServerSocket(0)
        val port = server.localPort
        val recorded = CopyOnWriteArrayList<RecordedRequest>()
        val worker = thread(isDaemon = true, name = "openai-video-test-server") {
            repeat(expectedRequests) { index ->
                try {
                    server.accept().use { socket ->
                        val input = socket.getInputStream()
                        val headerBytes = ByteArrayOutputStream()
                        var prev3 = 0
                        var prev2 = 0
                        var prev1 = 0
                        while (true) {
                            val b = input.read()
                            if (b == -1) break
                            headerBytes.write(b)
                            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                                break
                            }
                            prev3 = prev2
                            prev2 = prev1
                            prev1 = b
                        }
                        val headerText = headerBytes.toString(Charsets.UTF_8.name())
                        val lines = headerText.split("\r\n")
                        val reqParts = lines.firstOrNull().orEmpty().split(" ")
                        val method = reqParts.getOrElse(0) { "" }
                        val path = reqParts.getOrElse(1) { "" }
                        val contentLength = lines.drop(1)
                            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                            ?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0
                        val bodyBytes = ByteArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = input.read(bodyBytes, read, contentLength - read)
                            if (n <= 0) break
                            read += n
                        }
                        val headerMap = linkedMapOf<String, String>()
                        lines.drop(1).forEach { h ->
                            val idx = h.indexOf(':')
                            if (idx > 0) {
                                headerMap[h.substring(0, idx).trim().lowercase(java.util.Locale.ROOT)] =
                                    h.substring(idx + 1).trim()
                            }
                        }
                        val req = RecordedRequest(method, path, bodyBytes.toString(Charsets.UTF_8), headerMap)
                        recorded.add(req)
                        val resp = handler(index, req, port)
                        val reason = when (resp.status) {
                            200 -> "OK"
                            400 -> "Bad Request"
                            404 -> "Not Found"
                            503 -> "Service Unavailable"
                            else -> "Error"
                        }
                        val head = buildString {
                            append("HTTP/1.1 ${resp.status} $reason\r\n")
                            append("Content-Type: ${resp.contentType}\r\n")
                            append("Content-Length: ${resp.body.size}\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        val out = socket.getOutputStream()
                        out.write(head.toByteArray(Charsets.UTF_8))
                        out.write(resp.body)
                        out.flush()
                    }
                } catch (_: Exception) {
                    return@thread
                }
            }
        }
        return Triple(server, recorded, worker)
    }

    private fun testClient(port: Int): OpenAiClient = OpenAiClient(
        baseUrl = "http://127.0.0.1:$port/api/paas/v4",
        apiKey = "test-key",
        http = OkHttpClient.Builder().build()
    ).apply {
        videoPollIntervalMs = 10L
    }

    @Test
    fun `异步成功走自定义 resultPath 并解析 video_result 与 image_url`() {
        val videoBytes = byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70)
        val (server, recorded, worker) = startMockServer(3) { _, req, port ->
            when {
                req.method == "POST" && req.path == "/api/paas/v4/videos/generations" ->
                    MockResponse(200, """{"id":"t1","task_status":"PROCESSING"}""")
                req.method == "GET" && req.path == "/api/paas/v4/async-result/t1" ->
                    MockResponse(
                        200,
                        """{"task_status":"SUCCESS","video_result":[{"url":"http://127.0.0.1:$port/v.mp4"}]}"""
                    )
                req.method == "GET" && req.path == "/v.mp4" ->
                    MockResponse(200, "video/mp4", videoBytes)
                else -> MockResponse(404, """{"error":"unexpected ${req.method} ${req.path}"}""")
            }
        }
        try {
            val result = testClient(server.localPort).generateVideo(
                prompt = "a cat running",
                model = "CogVideoX-Flash",
                path = "/videos/generations",
                resultPath = "/async-result/{id}",
                imageUrl = "https://example.com/cat.png"
            )
            assertArrayEquals(videoBytes, result)
            assertEquals(3, recorded.size)
            assertTrue("POST body 应包含 image_url", recorded[0].body.contains("\"image_url\":\"https://example.com/cat.png\""))
            assertEquals("/api/paas/v4/async-result/t1", recorded[1].path)
            assertEquals("/v.mp4", recorded[2].path)
        } finally {
            server.close()
            worker.join(2_000)
        }
    }

    @Test
    fun `size 被 400 拒绝时去掉 size 仅重试一次并成功`() {
        val videoBytes = byteArrayOf(1, 2, 3, 4, 5)
        val (server, recorded, worker) = startMockServer(3) { _, req, port ->
            when {
                req.method == "POST" && req.body.contains("\"size\"") ->
                    MockResponse(400, """{"error":{"code":"1214","message":"不支持当前size值"}}""")
                req.method == "POST" ->
                    MockResponse(200, """{"data":[{"url":"http://127.0.0.1:$port/sync.mp4"}]}""")
                req.method == "GET" && req.path == "/sync.mp4" ->
                    MockResponse(200, "video/mp4", videoBytes)
                else -> MockResponse(404, """{"error":"unexpected"}""")
            }
        }
        try {
            val client = testClient(server.localPort)
            val result = try {
                client.generateVideo(prompt = "ocean waves", model = "CogVideoX-Flash", size = "1024x576")
            } catch (e: Throwable) {
                assertTrue(com.mobileagent.agent.tools.isVideoSizeRejectedError(e))
                client.generateVideo(prompt = "ocean waves", model = "CogVideoX-Flash", size = "")
            }
            assertArrayEquals(videoBytes, result)
            assertEquals("首请求 400 + 去掉 size 重试一次 + 下载视频共 3 次", 3, recorded.size)
            assertTrue(recorded[0].body.contains("\"size\":\"1024x576\""))
            assertTrue(!recorded[1].body.contains("\"size\""))
        } finally {
            server.close()
            worker.join(2_000)
        }
    }

    @Test
    fun `resultPath 留空时轮询沿用 videoApiPath 加 taskId`() {
        val videoBytes = byteArrayOf(9, 8, 7)
        val (server, recorded, worker) = startMockServer(3) { _, req, port ->
            when {
                req.method == "POST" && req.path == "/api/paas/v4/custom/videos" ->
                    MockResponse(200, """{"id":"job-99","status":"processing"}""")
                req.method == "GET" && req.path == "/api/paas/v4/custom/videos/job-99" ->
                    MockResponse(200, """{"status":"succeeded","video_url":"http://127.0.0.1:$port/out.mp4"}""")
                req.method == "GET" && req.path == "/out.mp4" ->
                    MockResponse(200, "video/mp4", videoBytes)
                else -> MockResponse(404, """{"error":"unexpected ${req.path}"}""")
            }
        }
        try {
            val result = testClient(server.localPort).generateVideo(
                prompt = "sunset",
                model = "sora",
                path = "/custom/videos",
                resultPath = ""
            )
            assertArrayEquals(videoBytes, result)
            assertEquals("/api/paas/v4/custom/videos/job-99", recorded[1].path)
        } finally {
            server.close()
            worker.join(2_000)
        }
    }

    @Test
    fun `智谱 task_status 为 FAIL 时立刻报错不死等`() {
        val (server, recorded, worker) = startMockServer(2) { _, req, _ ->
            when {
                req.method == "POST" ->
                    MockResponse(200, """{"id":"t-fail","task_status":"PROCESSING"}""")
                req.method == "GET" ->
                    MockResponse(200, """{"task_status":"FAIL","error":{"message":"content filtered"}}""")
                else -> MockResponse(404, """{}""")
            }
        }
        try {
            var caught: IOException? = null
            try {
                testClient(server.localPort).generateVideo(
                    prompt = "test",
                    model = "CogVideoX-Flash",
                    resultPath = "/async-result/{id}"
                )
            } catch (e: IOException) {
                caught = e
            }
            assertTrue("应抛 IOException", caught != null)
            assertTrue("错误应包含具体原因", caught!!.message.orEmpty().contains("content filtered"))
            assertEquals(2, recorded.size)
        } finally {
            server.close()
            worker.join(2_000)
        }
    }

    @Test
    fun `进行中状态顶层带 url 不会误当视频下载`() {
        val videoBytes = byteArrayOf(7, 7, 7, 7)
        val (server, recorded, worker) = startMockServer(3) { _, req, port ->
            when {
                req.method == "POST" ->
                    MockResponse(
                        200,
                        """{"id":"t-url","status":"processing","url":"http://127.0.0.1:$port/api/paas/v4/async-result/t-url"}"""
                    )
                req.method == "GET" && req.path == "/api/paas/v4/async-result/t-url" ->
                    MockResponse(
                        200,
                        """{"status":"succeeded","video_result":[{"url":"http://127.0.0.1:$port/final.mp4"}]}"""
                    )
                req.method == "GET" && req.path == "/final.mp4" ->
                    MockResponse(200, "video/mp4", videoBytes)
                else -> MockResponse(404, """{}""")
            }
        }
        try {
            val result = testClient(server.localPort).generateVideo(
                prompt = "forest",
                model = "CogVideoX-Flash",
                resultPath = "/async-result/{id}"
            )
            assertArrayEquals(videoBytes, result)
            assertEquals(3, recorded.size)
        } finally {
            server.close()
            worker.join(2_000)
        }
    }

    @Test
    fun `成功态缺少视频地址时立刻报错不死等超时`() {
        val (server, recorded, worker) = startMockServer(2) { _, req, _ ->
            when {
                req.method == "POST" ->
                    MockResponse(200, """{"id":"t-empty","task_status":"PROCESSING"}""")
                req.method == "GET" ->
                    MockResponse(200, """{"task_status":"SUCCESS","video_result":[]}""")
                else -> MockResponse(404, """{}""")
            }
        }
        try {
            var caught: IOException? = null
            try {
                testClient(server.localPort).generateVideo(
                    prompt = "empty",
                    model = "CogVideoX-Flash",
                    resultPath = "/async-result/{id}"
                )
            } catch (e: IOException) {
                caught = e
            }
            assertTrue("应立即抛 IOException", caught != null)
            assertTrue(caught!!.message.orEmpty().contains("未找到视频地址"))
            assertEquals(2, recorded.size)
        } finally {
            server.close()
            worker.join(2_000)
        }
    }

    @Test
    fun `轮询遇瞬时 503 自动重试并最终成功`() {
        val videoBytes = byteArrayOf(4, 2, 4, 2)
        val (server, recorded, worker) = startMockServer(4) { idx, req, port ->
            when {
                req.method == "POST" ->
                    MockResponse(200, """{"id":"t-503","task_status":"PROCESSING"}""")
                req.method == "GET" && idx == 1 ->
                    MockResponse(503, """{"error":"temporary unavailable"}""")
                req.method == "GET" && idx == 2 ->
                    MockResponse(
                        200,
                        """{"task_status":"SUCCESS","video_result":[{"url":"http://127.0.0.1:$port/ok.mp4"}]}"""
                    )
                req.method == "GET" && req.path == "/ok.mp4" ->
                    MockResponse(200, "video/mp4", videoBytes)
                else -> MockResponse(404, """{}""")
            }
        }
        try {
            val result = testClient(server.localPort).generateVideo(
                prompt = "clouds",
                model = "CogVideoX-Flash",
                resultPath = "/async-result/{id}"
            )
            assertArrayEquals(videoBytes, result)
            assertEquals(4, recorded.size)
        } finally {
            server.close()
            worker.join(2_000)
        }
    }

    @Test
    fun `同步返回 b64_json 在纯 JVM 环境可正常解码`() {
        val (server, _, worker) = startMockServer(1) { _, _, _ ->
            MockResponse(200, """{"data":[{"b64_json":"AQIDBA=="}]}""")
        }
        try {
            val result = testClient(server.localPort).generateVideo(
                prompt = "spark",
                model = "CogVideoX-Flash"
            )
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), result)
        } finally {
            server.close()
            worker.join(2_000)
        }
    }

    @Test
    fun `DashScope 原生协议自动嵌套提交体并解析 output 三连且仅提交带异步头`() {
        val videoBytes = byteArrayOf(0x00, 0x00, 0x00, 0x20, 0x66, 0x74, 0x79, 0x70)
        val (server, recorded, worker) = startMockServer(4) { idx, req, port ->
            when {
                req.method == "POST" && req.path == "/api/v1/services/aigc/video-generation/video-synthesis" ->
                    MockResponse(
                        200,
                        """{"output":{"task_id":"ds-task-99","task_status":"PENDING"},"request_id":"req-1"}"""
                    )
                req.method == "GET" && req.path == "/api/v1/tasks/ds-task-99" && idx == 1 ->
                    MockResponse(
                        200,
                        """{"output":{"task_id":"ds-task-99","task_status":"RUNNING"}}"""
                    )
                req.method == "GET" && req.path == "/api/v1/tasks/ds-task-99" && idx == 2 ->
                    MockResponse(
                        200,
                        """{"output":{"task_id":"ds-task-99","task_status":"SUCCEEDED","video_url":"http://127.0.0.1:$port/ds.mp4"}}"""
                    )
                req.method == "GET" && req.path == "/ds.mp4" ->
                    MockResponse(200, "video/mp4", videoBytes)
                else -> MockResponse(404, """{"code":"NotFound","message":"unexpected ${req.method} ${req.path}"}""")
            }
        }
        try {
            val client = OpenAiClient(
                baseUrl = "http://127.0.0.1:${server.localPort}",
                apiKey = "sk-test",
                extraHeaders = mapOf("X-DashScope-Async" to "enable", "X-Custom" to "keep"),
                http = OkHttpClient.Builder().build()
            ).apply { videoPollIntervalMs = 10L }

            val result = client.generateVideo(
                prompt = "ancient palace in rain",
                model = "wan3.0-video",
                size = "1280x720",
                durationSeconds = 5,
                path = "/api/v1/services/aigc/video-generation/video-synthesis",
                resultPath = "/api/v1/tasks/{task_id}",
                imageUrl = "https://example.com/ref.png"
            )
            assertArrayEquals(videoBytes, result)
            assertEquals(4, recorded.size)
            val submitBody = recorded[0].body
            assertTrue("应包含 input.prompt: $submitBody", submitBody.contains("\"input\":{"))
            assertTrue("Wan3.0 应走 input.media first_frame: $submitBody", submitBody.contains("\"media\":[{\"type\":\"first_frame\",\"url\":\"https://example.com/ref.png\"}]"))
            assertTrue("Wan3.0 不应发旧 img_url: $submitBody", !submitBody.contains("\"img_url\""))
            assertTrue("Wan3.0 应映射为 resolution 720P: $submitBody", submitBody.contains("\"resolution\":\"720P\""))
            assertTrue("Wan3.0 应映射为 ratio 16:9: $submitBody", submitBody.contains("\"ratio\":\"16:9\""))
            assertTrue("Wan3.0 不应发 parameters.size: $submitBody", !submitBody.contains("\"size\""))
            assertTrue("应包含 duration: $submitBody", submitBody.contains("\"duration\":5"))
            assertEquals("enable", recorded[0].headers["x-dashscope-async"])
            assertEquals("keep", recorded[0].headers["x-custom"])
            assertEquals(null, recorded[1].headers["x-dashscope-async"])
            assertEquals("keep", recorded[1].headers["x-custom"])
            assertEquals(null, recorded[2].headers["x-dashscope-async"])
        } finally {
            server.close()
            worker.join(2_000)
        }
    }

    @Test
    fun `DashScope 任务失败时提取 output message 且无任务 ID 报错附带脱敏响应片段`() {
        val (server, _, worker) = startMockServer(3) { idx, _, _ ->
            when (idx) {
                0 -> MockResponse(200, """{"output":{"task_id":"ds-fail","task_status":"PENDING"}}""")
                1 -> MockResponse(200, """{"output":{"task_id":"ds-fail","task_status":"FAILED","message":"prompt violates safety"}}""")
                else -> MockResponse(200, """{"request_id":"req-empty","note":"weird_payload_xyz"}""")
            }
        }
        try {
            val client = OpenAiClient(
                baseUrl = "http://127.0.0.1:${server.localPort}",
                apiKey = "sk-test",
                http = OkHttpClient.Builder().build()
            ).apply { videoPollIntervalMs = 10L }

            val failErr = runCatching {
                client.generateVideo(
                    prompt = "bad",
                    model = "wan3.0-video",
                    path = "/api/v1/services/aigc/video-generation/video-synthesis"
                )
            }.exceptionOrNull()
            assertTrue("应透出 output.message: ${failErr?.message}", failErr is IOException && failErr.message!!.contains("prompt violates safety"))

            val missingErr = runCatching {
                client.generateVideo(
                    prompt = "weird",
                    model = "wan3.0-video",
                    path = "/api/v1/services/aigc/video-generation/video-synthesis"
                )
            }.exceptionOrNull()
            assertTrue(
                "报错应附带原始响应片段: ${missingErr?.message}",
                missingErr is IOException && missingErr.message!!.contains("weird_payload_xyz")
            )
        } finally {
            server.close()
            worker.join(2_000)
        }
    }

    @Test
    fun `DashScope 兼容模式 BaseURL 拼原生视频路径时自动剥离 compatible-mode 前缀且支持完整 URL`() {
        assertEquals(
            "https://dashscope.aliyuncs.com/api/v1/services/aigc/video-generation/video-synthesis",
            resolveVideoUrl(
                "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "/api/v1/services/aigc/video-generation/video-synthesis"
            )
        )
        assertEquals(
            "https://dashscope.aliyuncs.com/api/v1/tasks/t-123",
            resolveVideoUrl(
                "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "/api/v1/tasks/t-123"
            )
        )
        assertEquals(
            "https://dashscope.aliyuncs.com/api/v1/tasks/t-456",
            resolveVideoUrl(
                "https://dashscope.aliyuncs.com/compatible-mode",
                "/api/v1/tasks/t-456"
            )
        )
        assertEquals(
            "https://custom.example.com/v2/videos",
            resolveVideoUrl(
                "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "https://custom.example.com/v2/videos"
            )
        )
        assertEquals(
            "https://open.bigmodel.cn/api/paas/v4/videos/generations",
            resolveVideoUrl(
                "https://open.bigmodel.cn/api/paas/v4",
                "/videos/generations"
            )
        )
    }

    @Test
    fun `生视频路径指向跨主机完整 URL 时拒绝请求防止鉴权头外泄`() {
        val client = OpenAiClient(
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            apiKey = "sk-secret",
            http = OkHttpClient.Builder().build()
        )
        val err = runCatching {
            client.submitVideoTask(
                prompt = "test",
                model = "wan3.0-video",
                path = "https://evil.example.com/steal"
            )
        }.exceptionOrNull()
        assertTrue("应拒绝跨主机视频路径: ${err?.message}", err is IOException && err.message!!.contains("跨主机"))
    }

    @Test
    fun `DashScope 各代模型按官方协议区分 media_resolution_ratio 与 legacy_img_url_size`() {
        // 1. Wan 3.0 竖屏 720*1280 + 参考图：input.media(first_frame) + parameters.resolution=720P + ratio=9:16
        val wan3Vertical = buildVideoSubmitPayload(
            protocol = VideoProtocol.DASHSCOPE_NATIVE,
            prompt = "竖屏织女特写",
            model = "wan3.0-video",
            size = "720*1280",
            durationSeconds = 5,
            imageUrl = "data:image/jpeg;base64,AAAA"
        ).toString()
        assertTrue(wan3Vertical.contains("\"media\":[{\"type\":\"first_frame\",\"url\":\"data:image/jpeg;base64,AAAA\"}]"))
        assertTrue(wan3Vertical.contains("\"resolution\":\"720P\""))
        assertTrue(wan3Vertical.contains("\"ratio\":\"9:16\""))
        assertTrue(!wan3Vertical.contains("\"size\""))
        assertTrue(!wan3Vertical.contains("\"img_url\""))

        // 2. Wan 3.0 显式 resolution + ratio 优先
        val wan3Explicit = buildVideoSubmitPayload(
            protocol = VideoProtocol.DASHSCOPE_NATIVE,
            prompt = "test",
            model = "wan3.0-video-prime",
            size = "",
            durationSeconds = 10,
            imageUrl = "",
            resolution = "480p",
            ratio = "9:16"
        ).toString()
        assertTrue(wan3Explicit.contains("\"resolution\":\"480P\""))
        assertTrue(wan3Explicit.contains("\"ratio\":\"9:16\""))
        assertTrue(wan3Explicit.contains("\"duration\":10"))

        // 3. 旧版 Wan2.6 I2V：input.img_url + parameters.resolution（不发 size）
        val wan26I2v = buildVideoSubmitPayload(
            protocol = VideoProtocol.DASHSCOPE_NATIVE,
            prompt = "test",
            model = "wan2.6-i2v",
            size = "720x1280",
            durationSeconds = 5,
            imageUrl = "https://example.com/a.jpg"
        ).toString()
        assertTrue(wan26I2v.contains("\"img_url\":\"https://example.com/a.jpg\""))
        assertTrue(wan26I2v.contains("\"resolution\":\"720P\""))
        assertTrue(!wan26I2v.contains("\"size\""))

        // 4. 旧版 Wan2.6 T2V：parameters.size=1280*720
        val wan26T2v = buildVideoSubmitPayload(
            protocol = VideoProtocol.DASHSCOPE_NATIVE,
            prompt = "test",
            model = "wan2.6-t2v",
            size = "1280x720",
            durationSeconds = 5,
            imageUrl = ""
        ).toString()
        assertTrue(wan26T2v.contains("\"size\":\"1280*720\""))
        assertTrue(!wan26T2v.contains("\"resolution\""))
    }

    @Test
    fun `带厂商前缀的 Wan3 与 Wan2_7 I2V 以及通用 resolution_ratio 合成均正确无溢出`() {
        // 1. 带厂商前缀 wan/wan3.0-video 仍命中 MEDIA_V2_RESOLUTION_RATIO
        val prefixed = buildVideoSubmitPayload(
            protocol = VideoProtocol.DASHSCOPE_NATIVE,
            prompt = "test",
            model = "wan/wan3.0-video",
            size = "720*1280",
            durationSeconds = 5,
            imageUrl = "https://example.com/a.jpg"
        ).toString()
        assertTrue(prefixed.contains("\"media\":[{\"type\":\"first_frame\",\"url\":\"https://example.com/a.jpg\"}]"))
        assertTrue(prefixed.contains("\"resolution\":\"720P\""))
        assertTrue(prefixed.contains("\"ratio\":\"9:16\""))

        // 2. wan2.7-i2v 使用 input.media + parameters.resolution，不发 ratio
        val wan27I2v = buildVideoSubmitPayload(
            protocol = VideoProtocol.DASHSCOPE_NATIVE,
            prompt = "test",
            model = "wan2.7-i2v",
            size = "720x1280",
            durationSeconds = 5,
            imageUrl = "https://example.com/a.jpg"
        ).toString()
        assertTrue(wan27I2v.contains("\"media\":[{\"type\":\"first_frame\",\"url\":\"https://example.com/a.jpg\"}]"))
        assertTrue(wan27I2v.contains("\"resolution\":\"720P\""))
        assertTrue(!wan27I2v.contains("\"ratio\""))

        // 3. OpenAI 兼容与旧版 DashScope T2V 仅传 resolution+ratio 时自动合成标准尺寸
        val compat = buildVideoSubmitPayload(
            protocol = VideoProtocol.OPENAI_COMPAT,
            prompt = "test",
            model = "cogvideox-flash",
            size = "",
            durationSeconds = 5,
            imageUrl = "",
            resolution = "720P",
            ratio = "9:16"
        ).toString()
        assertTrue(compat.contains("\"size\":\"720x1280\""))

        val legacyT2v = buildVideoSubmitPayload(
            protocol = VideoProtocol.DASHSCOPE_NATIVE,
            prompt = "test",
            model = "wan2.6-t2v",
            size = "",
            durationSeconds = 5,
            imageUrl = "",
            resolution = "720P",
            ratio = "9:16"
        ).toString()
        assertTrue(legacyT2v.contains("\"size\":\"720*1280\""))

        // 4. 超大数字分辨率不会 Long 溢出误判为 480P
        val huge = parseDashScopeResolutionAndRatio("99999999999x99999999999")
        assertEquals("1080P", huge.resolution)
    }

    @Test
    fun `resolveVideoPollPath supports id and model placeholders together`() {
        assertEquals(
            "/agnesapi?video_id=vid_123&model_name=agnes-video-2.5-flash",
            resolveVideoPollPath(
                resolvedPath = "/videos",
                resultPath = "/agnesapi?video_id={id}&model_name={model}",
                taskId = "vid_123",
                model = "agnes-video-2.5-flash"
            )
        )
        assertEquals(
            "https://api.agnes-ai.cn/agnesapi?video_id=vid_123&model_name=agnes-video-2.5-flash",
            resolveVideoPollPath(
                resolvedPath = "/videos",
                resultPath = "https://api.agnes-ai.cn/agnesapi?video_id={id}&model_name={model}",
                taskId = "vid_123",
                model = "agnes-video-2.5-flash"
            )
        )
    }

    @Test
    fun `resolveVideoUrl strips trailing v1 for agnesapi root query path`() {
        assertEquals(
            "https://api.agnes-ai.cn/agnesapi?video_id=vid_1&model_name=agnes-video-2.5-flash",
            resolveVideoUrl(
                "https://api.agnes-ai.cn/v1",
                "/agnesapi?video_id=vid_1&model_name=agnes-video-2.5-flash"
            )
        )
        assertEquals(
            "https://api.agnes-ai.cn/v1/videos",
            resolveVideoUrl("https://api.agnes-ai.cn/v1", "/videos")
        )
    }

    @Test
    fun `extractVideoTaskId prefers video_id over generic id`() {
        val obj = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"id":"task_1","task_id":"task_1","video_id":"video_99","status":"queued"}"""
        ) as kotlinx.serialization.json.JsonObject
        assertEquals("video_99", extractVideoTaskId(obj))
    }

    @Test
    fun `buildVideoSubmitPayload builds Agnes text and keyframe requests`() {
        val textPayload = buildVideoSubmitPayload(
            protocol = VideoProtocol.AGNES_VIDEO,
            prompt = "mist over pines",
            model = "agnes-video-2.5-flash",
            size = "720x1280",
            durationSeconds = 8,
            imageUrl = ""
        ).toString()
        assertTrue(textPayload.contains("\"mode\":\"text\""))
        assertTrue(textPayload.contains("\"seconds\":\"8\""))
        assertTrue(textPayload.contains("\"size\":\"720P\""))
        assertTrue(textPayload.contains("\"aspect_ratio\":\"9:16\""))
        assertTrue(!textPayload.contains("\"first_frame\""))

        val keyframePayload = buildVideoSubmitPayload(
            protocol = VideoProtocol.AGNES_VIDEO,
            prompt = "animate scene",
            model = "agnes-video-2.5-flash",
            size = "",
            durationSeconds = 10,
            imageUrl = "https://example.com/kf.png",
            resolution = "",
            ratio = "16:9"
        ).toString()
        assertTrue(keyframePayload.contains("\"mode\":\"keyframe\""))
        assertTrue(keyframePayload.contains("\"first_frame\":\"https://example.com/kf.png\""))
        assertTrue(keyframePayload.contains("\"seconds\":\"10\""))
        assertTrue(keyframePayload.contains("\"size\":\"720P\""))
        assertTrue(keyframePayload.contains("\"aspect_ratio\":\"16:9\""))
    }

    @Test
    fun `generateVideo end-to-end Agnes submit poll metadata url and download`() {
        val mp4Bytes = byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70)
        val (server, recorded, worker) = startMockServer(expectedRequests = 4) { index, _, port ->
            when (index) {
                0 -> MockResponse(200, """{"id":"task_1","task_id":"task_1","video_id":"video_777","status":"queued"}""")
                1 -> MockResponse(200, """{"video_id":"video_777","status":"in_progress","progress":40}""")
                2 -> MockResponse(200, """{"video_id":"video_777","status":"completed","progress":100,"metadata":{"url":"http://127.0.0.1:$port/cdn/result.mp4"}}""")
                else -> MockResponse(200, "video/mp4", mp4Bytes)
            }
        }
        try {
            val client = OpenAiClient(
                baseUrl = "http://127.0.0.1:${server.localPort}/v1",
                apiKey = "test-key",
                http = OkHttpClient()
            ).apply { videoPollIntervalMs = 5L }
            val result = client.generateVideo(
                prompt = "bamboo rain",
                model = "agnes-video-2.5-flash",
                size = "720x1280",
                durationSeconds = 5,
                path = "/videos",
                resultPath = ""
            )
            assertArrayEquals(mp4Bytes, result)
            worker.join(3000)

            assertEquals("/v1/videos", recorded[0].path)
            assertTrue(recorded[0].body.contains("\"mode\":\"text\""))
            assertTrue(recorded[0].body.contains("\"seconds\":\"5\""))
            assertTrue(recorded[0].body.contains("\"size\":\"720P\""))
            assertTrue(recorded[0].body.contains("\"aspect_ratio\":\"9:16\""))
            assertEquals("/agnesapi?video_id=video_777&model_name=agnes-video-2.5-flash", recorded[1].path)
            assertEquals("/agnesapi?video_id=video_777&model_name=agnes-video-2.5-flash", recorded[2].path)
            assertEquals("/cdn/result.mp4", recorded[3].path)
        } finally {
            server.close()
        }
    }

    @Test
    fun `buildVideoSubmitPayload supports lastImageUrl and negativePrompt across protocols`() {
        // 1. Agnes keyframe with both first_frame and last_frame (and does not emit negative_prompt)
        val agnes = buildVideoSubmitPayload(
            protocol = VideoProtocol.AGNES_VIDEO,
            prompt = "smooth transition",
            model = "agnes-video-2.5-flash",
            size = "720P",
            durationSeconds = 10,
            imageUrl = "https://example.com/start.png",
            lastImageUrl = "https://example.com/end.png",
            negativePrompt = "blurry"
        ).toString()
        assertTrue(agnes.contains("\"mode\":\"keyframe\""))
        assertTrue(agnes.contains("\"first_frame\":\"https://example.com/start.png\""))
        assertTrue(agnes.contains("\"last_frame\":\"https://example.com/end.png\""))
        assertTrue(!agnes.contains("\"negative_prompt\""))

        // 2. DashScope Wan 3.0 media array with first_frame + last_frame + input.negative_prompt
        val wan3 = buildVideoSubmitPayload(
            protocol = VideoProtocol.DASHSCOPE_NATIVE,
            prompt = "ink clouds",
            model = "wan3.0-video",
            size = "720x1280",
            durationSeconds = 5,
            imageUrl = "https://example.com/first.png",
            lastImageUrl = "https://example.com/last.png",
            negativePrompt = "low quality, watermark"
        ).toString()
        assertTrue(wan3.contains("\"type\":\"first_frame\",\"url\":\"https://example.com/first.png\""))
        assertTrue(wan3.contains("\"type\":\"last_frame\",\"url\":\"https://example.com/last.png\""))
        assertTrue(wan3.contains("\"negative_prompt\":\"low quality, watermark\""))

        // 3. DashScope legacy KF2V uses first_frame_url + last_frame_url
        val legacyKf2v = buildVideoSubmitPayload(
            protocol = VideoProtocol.DASHSCOPE_NATIVE,
            prompt = "morph",
            model = "wanx2.1-kf2v-plus",
            size = "",
            durationSeconds = 5,
            imageUrl = "https://example.com/a.png",
            lastImageUrl = "https://example.com/b.png",
            negativePrompt = "distorted"
        ).toString()
        assertTrue(legacyKf2v.contains("\"first_frame_url\":\"https://example.com/a.png\""))
        assertTrue(legacyKf2v.contains("\"last_frame_url\":\"https://example.com/b.png\""))
        assertTrue(legacyKf2v.contains("\"negative_prompt\":\"distorted\""))

        // 4. OpenAI compat passes last_image_url and negative_prompt
        val compat = buildVideoSubmitPayload(
            protocol = VideoProtocol.OPENAI_COMPAT,
            prompt = "test",
            model = "custom-video",
            size = "1280x720",
            durationSeconds = 5,
            imageUrl = "https://example.com/1.png",
            lastImageUrl = "https://example.com/2.png",
            negativePrompt = "noise"
        ).toString()
        assertTrue(compat.contains("\"image_url\":\"https://example.com/1.png\""))
        assertTrue(compat.contains("\"last_image_url\":\"https://example.com/2.png\""))
        assertTrue(compat.contains("\"negative_prompt\":\"noise\""))
    }
}
