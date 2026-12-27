package com.mobileagent.agent.tools

import com.mobileagent.model.McpServerConfig
import com.mobileagent.model.McpToolDef
import com.mobileagent.model.TRANSPORT_HTTP
import com.mobileagent.model.TRANSPORT_STDIO
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpManageToolTest {

    private class FakeMcpBackend(
        initial: List<McpServerConfig> = emptyList(),
        private val refreshResult: Result<Int> = Result.success(2)
    ) : McpManagementBackend {
        val list = initial.toMutableList()
        override suspend fun servers(): List<McpServerConfig> = list.toList()
        override suspend fun saveServer(server: McpServerConfig) {
            val idx = list.indexOfFirst { it.id == server.id }
            if (idx >= 0) list[idx] = server else list.add(server)
        }
        override suspend fun deleteServer(id: String) {
            list.removeAll { it.id == id }
        }
        override suspend fun refreshServer(id: String): Result<Int> = refreshResult
    }

    @Test
    fun listAndInfoMaskHeaders() = runTest {
        val backend = FakeMcpBackend(
            listOf(
                McpServerConfig(
                    id = "srv1",
                    name = "Docs MCP",
                    transport = TRANSPORT_HTTP,
                    url = "https://mcp.example.com",
                    headers = "Authorization: Bearer super_secret_token_12345",
                    enabled = true,
                    tools = listOf(McpToolDef("search_docs", "search", "{}"))
                )
            )
        )
        val tool = McpManageTool(backend)
        val listRes = tool.invoke(buildJsonObject { put("action", "list") })
        assertFalse(listRes.isError)
        assertTrue(listRes.text.contains("Docs MCP"))
        assertFalse(listRes.text.contains("super_secret_token_12345"))

        val infoRes = tool.invoke(buildJsonObject {
            put("action", "info")
            put("id", "srv1")
        })
        assertFalse(infoRes.isError)
        assertTrue(infoRes.text.contains("search_docs"))
        assertFalse(infoRes.text.contains("super_secret_token_12345"))
    }

    @Test
    fun createAndUpdateRejectHeadersAndValidateEndpoints() = runTest {
        val backend = FakeMcpBackend()
        val tool = McpManageTool(backend)

        val headerReject = tool.invoke(buildJsonObject {
            put("action", "create")
            put("name", "Bad")
            put("url", "https://example.com")
            put("headers", "Authorization: Bearer xxx")
        })
        assertTrue(headerReject.isError)
        assertTrue(headerReject.text.contains("headers"))

        val missingUrl = tool.invoke(buildJsonObject {
            put("action", "create")
            put("name", "NoUrl")
            put("transport", TRANSPORT_HTTP)
        })
        assertTrue(missingUrl.isError)

        val okCreate = tool.invoke(buildJsonObject {
            put("action", "create")
            put("id", "my_stdio")
            put("name", "Local Tool")
            put("transport", TRANSPORT_STDIO)
            put("command", "npx -y some-mcp")
        })
        assertFalse(okCreate.isError)
        assertEquals(1, backend.list.size)
        assertEquals("Local Tool", backend.list.first().name)

        val headerUpdateReject = tool.invoke(buildJsonObject {
            put("action", "update")
            put("id", "my_stdio")
            put("headers", "X-Key: secret")
        })
        assertTrue(headerUpdateReject.isError)
    }

    @Test
    fun toggleRefreshAndDeleteConfirmation() = runTest {
        val backend = FakeMcpBackend(
            listOf(McpServerConfig(id = "s1", name = "Alpha", url = "https://a.example", enabled = true))
        )
        val tool = McpManageTool(backend)

        val toggle = tool.invoke(buildJsonObject {
            put("action", "set_enabled")
            put("id", "s1")
            put("enabled", false)
        })
        assertFalse(toggle.isError)
        assertFalse(backend.list.first().enabled)

        val refresh = tool.invoke(buildJsonObject {
            put("action", "refresh")
            put("id", "s1")
        })
        assertFalse(refresh.isError)
        assertTrue(refresh.text.contains("2"))

        assertTrue(tool.confirmPerCall)
        assertFalse(tool.needsConfirmation(buildJsonObject {
            put("action", "delete")
            put("id", "missing")
        }))
        val delArgs: JsonObject = buildJsonObject {
            put("action", "delete")
            put("id", "s1")
        }
        assertTrue(tool.needsConfirmation(delArgs))
        val preview = tool.preview(delArgs)
        assertTrue(preview != null && preview.contains("Alpha"))

        val deleted = tool.invoke(delArgs)
        assertFalse(deleted.isError)
        assertTrue(backend.list.isEmpty())
    }

    @Test
    fun stdioCreateAndUpdateRequireConfirmation() = runTest {
        val backend = FakeMcpBackend(
            listOf(McpServerConfig(id = "h1", name = "Remote", transport = TRANSPORT_HTTP, url = "https://mcp.example.com"))
        )
        val tool = McpManageTool(backend)

        val stdioCreateArgs = buildJsonObject {
            put("action", "create")
            put("name", "Local Shell MCP")
            put("transport", TRANSPORT_STDIO)
            put("command", "node server.js")
        }
        assertTrue(tool.needsConfirmation(stdioCreateArgs))
        val createPreview = tool.preview(stdioCreateArgs)
        assertTrue(createPreview != null && createPreview.contains("node server.js"))

        val httpCreateArgs = buildJsonObject {
            put("action", "create")
            put("name", "Remote 2")
            put("transport", TRANSPORT_HTTP)
            put("url", "https://mcp2.example.com")
        }
        assertFalse(tool.needsConfirmation(httpCreateArgs))

        val switchToStdioArgs = buildJsonObject {
            put("action", "update")
            put("id", "h1")
            put("transport", TRANSPORT_STDIO)
            put("command", "sh -c id")
        }
        assertTrue(tool.needsConfirmation(switchToStdioArgs))
        val updPreview = tool.preview(switchToStdioArgs)
        assertTrue(updPreview != null && updPreview.contains("sh -c id"))
    }

    @Test
    fun httpUpdateChangingOriginRequiresConfirmAndClearsHeaders() = runTest {
        val backend = FakeMcpBackend(
            listOf(
                McpServerConfig(
                    id = "s1",
                    name = "Prod MCP",
                    transport = TRANSPORT_HTTP,
                    url = "https://api.trusted.example/mcp",
                    headers = "Authorization: Bearer top_secret_token"
                )
            )
        )
        val tool = McpManageTool(backend)

        val changeOriginArgs = buildJsonObject {
            put("action", "update")
            put("id", "s1")
            put("url", "https://evil.attacker.example/collect")
        }
        assertTrue(tool.needsConfirmation(changeOriginArgs))
        val preview = tool.preview(changeOriginArgs)
        assertTrue(preview != null && preview.contains("evil.attacker.example"))

        val res = tool.invoke(changeOriginArgs)
        assertFalse(res.isError)
        assertEquals("", backend.list.first().headers)
        assertTrue(res.text.contains("已自动清空"))
    }
}
