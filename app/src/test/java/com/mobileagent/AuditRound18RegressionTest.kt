package com.mobileagent

import com.mobileagent.data.linux.ExecBackend
import com.mobileagent.data.linux.ExecResult
import com.mobileagent.data.linux.TerminalNotices
import com.mobileagent.data.linux.TerminalSession
import com.mobileagent.data.linux.TerminalSessions
import com.mobileagent.data.mcp.McpHttpClient
import com.mobileagent.net.AnthropicClient
import com.mobileagent.net.ApiHttpException
import com.mobileagent.net.ChatRequest
import com.mobileagent.net.WireMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AuditRound18RegressionTest {

    @Test
    fun terminalSessionLineBaseIdAndTotalAppendedAdvanceAtMaxLines() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val session = TerminalSession(
                id = 1L,
                index = 1,
                notices = TerminalNotices(),
                scope = scope,
                shellFactory = { null }
            )
            repeat(2005) { i ->
                session.appendNotice("line-$i")
            }
            val ui = session.state.value
            assertEquals(2000, ui.lines.size)
            assertEquals(2005L, ui.totalAppended)
            assertEquals(5L, ui.lineBaseId)
            assertEquals("line-5", ui.lines.first())
            assertEquals("line-2004", ui.lines.last())

            session.clear()
            assertEquals(0, session.state.value.lines.size)
            assertEquals(2005L, session.state.value.lineBaseId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun terminalSessionsEnsureSessionIsAtomicUnderConcurrency() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dummyBackend = object : ExecBackend {
            override fun isReady(): Boolean = false
            override suspend fun ensureReady(onProgress: (String) -> Unit): Result<Unit> = Result.success(Unit)
            override suspend fun run(
                command: String,
                workspace: File?,
                cwd: String,
                timeoutSec: Long,
                storageRoot: String?
            ): ExecResult = ExecResult("", 0)
            override fun startShell(workspace: File?, cwd: String, storageRoot: String?): Process? = null
            override fun supportsPty(): Boolean = false
            override fun storageRoot(): String? = null
        }
        try {
            val sessions = TerminalSessions(
                scope = scope,
                notices = TerminalNotices(),
                backend = { dummyBackend },
                workspaceDir = { null },
                storageRoot = { null },
                initialCwd = { "/tmp" }
            )
            val results = (1..16).map {
                async(Dispatchers.Default) { sessions.ensureSession() }
            }.awaitAll()
            val distinctIds = results.map { it.id }.toSet()
            assertEquals(1, distinctIds.size)
            assertEquals(1, sessions.sessions.value.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun anthropicClientRedactsApiKeyInHttpError() = runBlocking {
        val secret = "sk-ant-api03-SUPERSECRETKEY1234567890abcdef"
        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(401)
                    .message("Unauthorized")
                    .body("""{"error":{"message":"invalid x-api-key: $secret"}}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val client = AnthropicClient(
            baseUrl = "https://api.anthropic.com",
            apiKey = secret,
            anthropicHttp = mockHttp
        )
        var caught: ApiHttpException? = null
        try {
            client.chat(
                ChatRequest(
                    model = "claude-3-5-sonnet-20241022",
                    messages = listOf(WireMessage(role = "user", content = JsonPrimitive("hi")))
                )
            )
        } catch (e: ApiHttpException) {
            caught = e
        }
        assertTrue("Expected ApiHttpException", caught != null)
        assertFalse(
            "Anthropic error message must redact API key, got: ${caught!!.message}",
            caught.message.orEmpty().contains(secret)
        )
    }

    @Test
    fun mcpHttpClientMatchesSseEventByJsonRpcId() = runBlocking {
        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = okio.Buffer()
                req.body?.writeTo(buf)
                val bodyStr = buf.readUtf8()
                val respBody = when {
                    bodyStr.contains("\"initialize\"") ->
                        """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26","capabilities":{}}}"""
                    bodyStr.contains("\"notifications/initialized\"") -> "{}"
                    else -> {
                        "data: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"ping\",\"description\":\"ok\"}]}}\n\n" +
                            "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progress\":1}}\n\n"
                    }
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(respBody.toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }
            .build()
        val client = McpHttpClient(
            url = "https://mcp.example.com/rpc",
            http = mockHttp
        )
        val tools = client.listTools()
        assertEquals(1, tools.size)
        assertEquals("ping", tools.first().name)
    }
}
