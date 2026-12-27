package com.mobileagent.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class NonStreamCancellationTest {

    @Test
    fun `canceling OpenAI non-stream request closes response socket`() = runBlocking {
        assertNonStreamCallIsCancelled { baseUrl, http ->
            OpenAiClient(baseUrl = baseUrl, apiKey = "test-key", http = http, streamingHttp = http)
        }
    }

    @Test
    fun `canceling Anthropic non-stream request closes response socket`() = runBlocking {
        assertNonStreamCallIsCancelled { baseUrl, http ->
            AnthropicClient(baseUrl = baseUrl, apiKey = "test-key", anthropicHttp = http, anthropicStreamingHttp = http)
        }
    }

    private suspend fun CoroutineScope.assertNonStreamCallIsCancelled(
        createClient: (baseUrl: String, http: OkHttpClient) -> OpenAiClient
    ) {
        val server = ServerSocket(0)
        val requestReceived = CountDownLatch(1)
        val peerClosed = CountDownLatch(1)
        val serverThread = thread(isDaemon = true, name = "non-stream-cancel-test-server") {
            try {
                server.accept().use { peer ->
                    val reader = peer.getInputStream().bufferedReader()
                    while (reader.readLine()?.isNotEmpty() == true) Unit
                    val body = "{\"choices\":["
                    val response = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: application/json\r\n")
                        append("Content-Length: 10000\r\n")
                        append("Connection: keep-alive\r\n\r\n")
                        append(body)
                    }
                    peer.getOutputStream().write(response.toByteArray(Charsets.UTF_8))
                    peer.getOutputStream().flush()
                    requestReceived.countDown()
                    // Body intentionally remains incomplete. Cancellation must close the socket.
                    while (peer.getInputStream().read() != -1) Unit
                    peerClosed.countDown()
                }
            } catch (_: Exception) {
                requestReceived.countDown()
                peerClosed.countDown()
            }
        }

        try {
            val http = OkHttpClient.Builder()
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
            val client = createClient("http://127.0.0.1:${server.localPort}/v1", http)
            val request = ChatRequest(
                model = "test-model",
                messages = listOf(WireMessage("user", JsonPrimitive("ping"))),
                stream = false
            )
            // 必须用 Dispatchers.IO：runBlocking 是单线程事件循环，下面阻塞式 latch.await
            // 会占住该线程，默认 launch 继承同一线程时请求根本发不出去。
            val job = launch(Dispatchers.IO) { client.chatCancellable(request) }

            assertTrue("test server did not receive the request", requestReceived.await(2, TimeUnit.SECONDS))
            withTimeout(2_500) { job.cancelAndJoin() }
            assertTrue("cancellation did not close the HTTP socket", peerClosed.await(2, TimeUnit.SECONDS))
        } finally {
            server.close()
            serverThread.join(1_000)
        }
    }
}
