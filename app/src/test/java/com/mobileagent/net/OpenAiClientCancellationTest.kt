package com.mobileagent.net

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

class OpenAiClientCancellationTest {

    @Test
    fun `canceling stream collection closes a response blocked between SSE chunks`() = runBlocking {
        val server = ServerSocket(0)
        val requestReceived = CountDownLatch(1)
        val contentReceived = CountDownLatch(1)
        val peerClosed = CountDownLatch(1)
        val serverThread = thread(isDaemon = true, name = "stream-cancel-test-server") {
            try {
                server.accept().use { peer ->
                    val requestReader = peer.getInputStream().bufferedReader()
                    while (requestReader.readLine()?.isNotEmpty() == true) {
                        // Read request headers before writing the streaming response.
                    }
                    val firstEvent = "data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\n\n"
                    val response = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: text/event-stream\r\n")
                        append("Content-Length: 10000\r\n")
                        append("Connection: keep-alive\r\n\r\n")
                        append(firstEvent)
                    }
                    peer.getOutputStream().write(response.toByteArray(Charsets.UTF_8))
                    peer.getOutputStream().flush()
                    requestReceived.countDown()

                    // The declared response body is intentionally incomplete. A correct cancel
                    // must close the OkHttp socket instead of waiting for the long read timeout.
                    runCatching {
                        while (peer.getInputStream().read() != -1) Unit
                    }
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
            val client = OpenAiClient(
                baseUrl = "http://127.0.0.1:${server.localPort}/v1",
                apiKey = "test-key",
                http = http,
                streamingHttp = http
            )
            val streamJob = launch(Dispatchers.IO) {
                client.stream(
                    ChatRequest(
                        model = "test-model",
                        messages = listOf(WireMessage("user", JsonPrimitive("ping")))
                    )
                ).collect { event ->
                    if (event is StreamEvent.Content) contentReceived.countDown()
                }
            }

            assertTrue("test server did not receive the request", requestReceived.await(2, TimeUnit.SECONDS))
            assertTrue("stream did not parse the first SSE event", contentReceived.await(2, TimeUnit.SECONDS))
            withTimeout(2_500) { streamJob.cancelAndJoin() }
            assertTrue("cancellation did not close the HTTP socket", peerClosed.await(2, TimeUnit.SECONDS))
        } finally {
            server.close()
            serverThread.join(1_000)
        }
    }
}
