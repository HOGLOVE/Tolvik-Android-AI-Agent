package com.mobileagent.audit

import com.mobileagent.data.mcp.McpHttpClient
import com.mobileagent.data.workspace.InternalWorkspace
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class AuditRound4RegressionTest {

    @Test
    fun mcpHttpClientInitializesOnlyOnceUnderConcurrentCalls() = runBlocking {
        val initCalls = AtomicInteger(0)
        val mockHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val bodyBuf = okio.Buffer()
                req.body?.writeTo(bodyBuf)
                val bodyStr = bodyBuf.readUtf8()
                val json = if (bodyStr.contains("\"initialize\"")) {
                    initCalls.incrementAndGet()
                    Thread.sleep(50)
                    """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2024-11-05"}}"""
                } else {
                    """{"jsonrpc":"2.0","id":2,"result":{"tools":[]}}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Mcp-Session-Id", "sess-1")
                    .body(json.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val client = McpHttpClient(
            url = "https://example.com/mcp",
            http = mockHttp
        )

        val results = (1..4).map { async { client.listTools() } }.awaitAll()
        assertEquals(4, results.size)
        assertEquals("Concurrent listTools must only send initialize once", 1, initCalls.get())
    }

    @Test
    fun internalWorkspaceReadTextSliceCountsTotalLinesInSinglePass() {
        val dir = Files.createTempDirectory("ws-slice-test").toFile()
        try {
            val ws = InternalWorkspace(dir)
            val content = (1..10).joinToString("\n") { "line-$it" }
            ws.write("sample.txt", content).getOrThrow()

            val slice = ws.readTextSlice("sample.txt", startLine = 2, endLine = 4, maxChars = 1000).getOrThrow()
            assertEquals("line-2\nline-3\nline-4", slice.content)
            assertEquals(2, slice.startLine)
            assertEquals(4, slice.endLine)
            assertEquals(10, slice.totalLines)
            assertTrue(!slice.truncated)

            val capped = ws.readTextSlice("sample.txt", startLine = 1, endLine = null, maxChars = 10).getOrThrow()
            assertEquals(10, capped.totalLines)
            assertTrue(capped.truncated)
        } finally {
            dir.deleteRecursively()
        }
    }
}
