package com.mobileagent.net

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class OpenAiClientNativeWebToolsTest {

    @Test
    fun `stream emits native tool progress and preserves final citations`() = runBlocking {
        val server = ServerSocket(0)
        val serverThread = thread(isDaemon = true, name = "native-web-stream-test-server") {
            try {
                server.accept().use { peer ->
                    val input = peer.getInputStream().bufferedReader()
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                    }

                    val frames = listOf(
                        """data: {"choices":[{"index":0,"delta":{},"server_tool_event":{"type":"call_started","step":0,"call":{"action":{"type":"search","queries":["Tolvik release notes"]}}}}]}""",
                        """data: {"choices":[{"index":0,"delta":{},"server_tool_event":{"type":"call_completed","step":0,"call":{"status":"completed","sources":[{"url":"https://example.com","title":"Example"}]}}}]}""",
                        """data: {"choices":[{"index":0,"delta":{"content":"Found it.","annotations":[{"type":"url_citation","url_citation":{"url":"https://example.com","title":"Example","start_index":0,"end_index":5}}],"server_tool_calls":[{"index":0,"calls":[]} ]},"finish_reason":"stop"}]}""",
                        "data: [DONE]"
                    ).joinToString("\n\n", postfix = "\n\n")
                    val bytes = frames.toByteArray(Charsets.UTF_8)
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    peer.getOutputStream().write(headers.toByteArray(Charsets.UTF_8))
                    peer.getOutputStream().write(bytes)
                    peer.getOutputStream().flush()
                }
            } catch (_: Exception) {
                // Assertions below will fail if the response was not delivered.
            }
        }

        try {
            val http = OkHttpClient.Builder()
                .callTimeout(10, TimeUnit.SECONDS)
                .build()
            val client = OpenAiClient(
                baseUrl = "http://127.0.0.1:${server.localPort}/v1",
                apiKey = "test-key",
                http = http,
                streamingHttp = http
            )
            val events = mutableListOf<StreamEvent>()
            client.stream(
                ChatRequest(
                    model = "test-model",
                    messages = listOf(WireMessage("user", JsonPrimitive("search"))),
                    stream = true
                )
            ).collect { events += it }

            val progress = events.filterIsInstance<StreamEvent.ProviderToolEvent>()
            assertEquals(2, progress.size)
            val first = DeepSeekNativeToolAdapter.parseProgress(progress[0].payload)
            val second = DeepSeekNativeToolAdapter.parseProgress(progress[1].payload)
            assertEquals(NativeToolProgressPhase.STARTED, first?.phase)
            assertEquals(NativeToolAction.SEARCH, first?.action)
            assertEquals("Tolvik release notes", first?.target)
            assertTrue(second?.isFinished == true)

            val completed = events.filterIsInstance<StreamEvent.Completed>().single()
            assertEquals("Found it.", completed.content)
            assertNotNull(completed.serverToolCalls)
            assertNotNull(completed.annotations)
        } finally {
            server.close()
            serverThread.join(1_000)
        }
    }
}
