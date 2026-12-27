package com.mobileagent.voice

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mobileagent.net.OpenAiClient
import com.mobileagent.ui.chat.components.ComposerPrimaryAction
import com.mobileagent.ui.chat.components.resolveComposerPrimaryAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 「录音 → 转写 → 回填输入框 → 不自动发送」链路的设备侧自动化回归。
 *
 * 用本机回环 HTTP 桩替代外部网关（上游 502 时不阻断验收），
 * 真实生成 m4a 并走 OpenAiClient 的 multipart 上传与 JSON 解析，
 * 最后断言回填语义与输入栏主按钮切为 SEND（而非自动派发）。
 *
 * 测试内自授权 RECORD_AUDIO，无需外部 adb 前置操作。
 */
@RunWith(AndroidJUnit4::class)
class VoiceTranscribeFillbackInstrumentedTest {

    private fun context(): Context = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun grantRecordAudio() = requireRecordAudioPermission(context())

    @Test
    fun recordedAudioTranscribesAndOnlyFillsInput() {
        val recorder = VoiceRecorder(context())
        var startError = recorder.start()
        if (startError != null) {
            Thread.sleep(1000)
            startError = recorder.start()
        }
        assertEquals("应能开始录音", null, startError)
        Thread.sleep(600)
        val audio: File = recorder.stop() ?: error("stop 未返回有效录音文件")
        try {
            val capturedRequest = AtomicReference<String>()
            val server = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
            val worker = thread(start = true) {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val buffer = ByteArray(8192)
                    val request = StringBuilder()
                    // 按 Content-Length 读完整请求（避免 TCP 分片导致 multipart 尾部截断）。
                    var contentLength = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        request.append(String(buffer, 0, read, Charsets.ISO_8859_1))
                        val text = request.toString()
                        val headerEnd = text.indexOf("\r\n\r\n")
                        if (headerEnd >= 0) {
                            if (contentLength == 0) {
                                contentLength = Regex("Content-Length: (\\d+)", RegexOption.IGNORE_CASE)
                                    .find(text.substring(0, headerEnd))
                                    ?.groupValues?.get(1)?.toIntOrNull() ?: 0
                            }
                            if (text.length - (headerEnd + 4) >= contentLength) break
                        }
                    }
                    capturedRequest.set(request.toString())
                    val response = "{\"text\":\"VOICE_FILLBACK_OK\"}".toByteArray(Charsets.UTF_8)
                    socket.getOutputStream().use { out ->
                        val header = (
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                "Content-Length: ${response.size}\r\nConnection: close\r\n\r\n"
                            ).toByteArray(Charsets.ISO_8859_1)
                        out.write(header, 0, header.size)
                        out.write(response, 0, response.size)
                        out.flush()
                    }
                }
            }

            val client = OpenAiClient(
                baseUrl = "http://127.0.0.1:${server.localPort}/v1",
                apiKey = "sk-local-stub"
            )
            val transcript = client.transcribe(audio, "gpt-6.1-sol")
            worker.join(10_000)
            server.close()

            assertEquals("VOICE_FILLBACK_OK", transcript)
            val request = capturedRequest.get().orEmpty()
            assertTrue("应请求转写端点: $request", request.startsWith("POST /v1/audio/transcriptions"))
            assertTrue("应携带 Authorization: $request", request.contains("Authorization: Bearer sk-local-stub"))
            assertTrue("应以 multipart 上传音频: $request", request.contains("name=\"file\""))
            assertTrue("应传递转写模型: $request", request.contains("name=\"model\""))

            val filledInput = appendVoiceText("", transcript)
            assertEquals("转写结果应只回填输入框", "VOICE_FILLBACK_OK", filledInput)
            assertEquals(
                "回填后主按钮应切为发送，不自动派发任务",
                ComposerPrimaryAction.SEND,
                resolveComposerPrimaryAction(
                    running = false,
                    hasSendableContent = filledInput.isNotBlank(),
                    enabled = true
                )
            )
        } finally {
            audio.delete()
            recorder.release()
        }
    }
}
