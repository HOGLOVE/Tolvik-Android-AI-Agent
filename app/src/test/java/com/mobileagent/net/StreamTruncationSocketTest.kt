package com.mobileagent.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 干净断流（FIN）的客户端到真实 socket 集成路径（WP-1.5）。
 *
 * [StreamTruncationTest] 只测纯函数 isStreamTruncated，看不到连接生命周期：
 * 中转站/弱网提前关闭连接时 okio 读 EOF 不抛异常，若不去校验 DONE/finish_reason，
 * 半截回复会被当完整回复。这里用 ServerSocket 真实吐出「一个内容 chunk + FIN」，
 * 证明 OpenAiClient.stream() 在连接层把它判为失败而不是静默 emit Completed。
 */
class StreamTruncationSocketTest {

    private fun serveThenFin(
        body: String,
        requestReceived: CountDownLatch
    ): Pair<ServerSocket, Thread> {
        val server = ServerSocket(0)
        val serverThread = thread(isDaemon = true, name = "stream-fin-test-server") {
            try {
                server.accept().use { peer ->
                    val reader = peer.getInputStream().bufferedReader()
                    while (reader.readLine()?.isNotEmpty() == true) Unit
                    val response = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: text/event-stream\r\n")
                        append("Connection: close\r\n\r\n")
                        append(body)
                    }
                    peer.getOutputStream().write(response.toByteArray(Charsets.UTF_8))
                    peer.getOutputStream().flush()
                    requestReceived.countDown()
                    // use{} 退出即关闭 socket → 客户端读到 FIN（EOF），无 [DONE]、无 finish_reason
                }
            } catch (_: Exception) {
                requestReceived.countDown()
            }
        }
        return server to serverThread
    }

    private fun clientFor(server: ServerSocket): OpenAiClient {
        val http = OkHttpClient.Builder()
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        return OpenAiClient(
            baseUrl = "http://127.0.0.1:${server.localPort}/v1",
            apiKey = "test-key",
            http = http,
            streamingHttp = http
        )
    }

    private fun request() = ChatRequest(
        model = "test-model",
        messages = listOf(WireMessage("user", JsonPrimitive("ping")))
    )

    /**
     * stream() 是 cold flow + flowOn(IO)：必须在 IO 协程里启动 collect 请求才会真正发出，
     * 主线程再等服务端收到请求的 latch（与 OpenAiClientCancellationTest 同构）。
     */
    private suspend fun CoroutineScope.collect(
        server: ServerSocket,
        received: CountDownLatch
    ): Pair<List<StreamEvent>, Throwable?> {
        val events = mutableListOf<StreamEvent>()
        var thrown: Throwable? = null
        val job = launch(Dispatchers.IO) {
            try {
                clientFor(server).stream(request()).collect { events += it }
            } catch (t: Throwable) {
                thrown = t
            }
        }
        assertTrue("test server did not receive the request", received.await(2, TimeUnit.SECONDS))
        job.join()
        return events to thrown
    }

    @Test
    fun `干净FIN且无DONE无finish_reason判为IOException而非静默完成`() = runBlocking {
        val received = CountDownLatch(1)
        // 一个内容 chunk，随后服务端正常关闭；既无 [DONE] 也无 finish_reason
        val chunk = "data: {\"choices\":[{\"delta\":{\"content\":\"半截回复\"}}]}\n\n"
        val (server, serverThread) = serveThenFin(chunk, received)
        try {
            val (events, thrown) = collect(server, received)
            assertTrue("应判为 IOException，实际=$thrown", thrown is IOException)
            assertTrue("消息应点明中断", thrown!!.message?.contains("中断") == true)
            // 断流前的内容事件仍已发出，但绝不能出现 Completed 假成功
            assertTrue("断流前应收到内容 chunk", events.any { it is StreamEvent.Content })
            assertTrue("不得 emit Completed 假成功", events.none { it is StreamEvent.Completed })
        } finally {
            server.close()
            serverThread.join(1_000)
        }
    }

    @Test
    fun `服务端带finish_reason的正常结束不误判截断`() = runBlocking {
        val received = CountDownLatch(1)
        // 有 finish_reason 但无 [DONE]：合法结束，不应抛 IOException
        val chunk = "data: {\"choices\":[{\"delta\":{\"content\":\"完整回复\"},\"finish_reason\":\"stop\"}]}\n\n"
        val (server, serverThread) = serveThenFin(chunk, received)
        try {
            val (events, thrown) = collect(server, received)
            assertTrue("不应抛异常，实际=$thrown", thrown == null)
            val completed = events.filterIsInstance<StreamEvent.Completed>().single()
            assertEquals("完整回复", completed.content)
            assertEquals("stop", completed.finishReason)
        } finally {
            server.close()
            serverThread.join(1_000)
        }
    }

    @Test
    fun `流中途错误帧走IOException而非静默完成`() = runBlocking {
        val received = CountDownLatch(1)
        val chunk = "data: {\"error\":{\"message\":\"insufficient quota\",\"type\":\"rate_limit\"}}\n\n"
        val (server, serverThread) = serveThenFin(chunk, received)
        try {
            val (events, thrown) = collect(server, received)
            assertTrue("错误帧应抛 IOException，实际=$thrown", thrown is IOException)
            assertTrue("错误详情应带出", thrown!!.message?.contains("insufficient quota") == true)
            assertTrue("错误帧不得 emit Completed", events.none { it is StreamEvent.Completed })
        } finally {
            server.close()
            serverThread.join(1_000)
        }
    }
}
