package com.mobileagent.data.mcp

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCP over stdio 的响应解析契约。
 *
 * 端到端跑进程需要 `/system/bin/sh`，JVM 单测里没有，所以把真正容易出错的那一层
 * （一行 JSON-RPC 怎么判成功/失败）抽成纯函数单独钉住。
 */
class McpRpcResponseTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun objectResultIsParsed() {
        val parsed = parseRpcResponse("""{"jsonrpc":"2.0","id":1,"result":{"tools":[]}}""", json)
        assertTrue(parsed is RpcResponse.Ok)
        assertEquals("""{"tools":[]}""", (parsed as RpcResponse.Ok).result.toString())
    }

    @Test
    fun missingResultIsTreatedAsEmptyObject() {
        // 个别 server 的 notifications 回包没有 result 字段，不能因此抛异常
        val parsed = parseRpcResponse("""{"jsonrpc":"2.0","id":1}""", json)
        assertTrue(parsed is RpcResponse.Ok)
        assertEquals("{}", (parsed as RpcResponse.Ok).result.toString())
    }

    @Test
    fun errorFieldIsFailureNotSilentSuccess() {
        // 关键回归点：服务端报错必须冒泡成失败，不能被当成「空结果成功」
        val parsed = parseRpcResponse(
            """{"jsonrpc":"2.0","id":1,"error":{"code":-32601,"message":"Method not found"}}""",
            json
        )
        assertTrue(parsed is RpcResponse.Failure)
        assertTrue((parsed as RpcResponse.Failure).text.contains("Method not found"))
    }

    @Test
    fun stringErrorIsFailure() {
        val parsed = parseRpcResponse("""{"id":2,"error":"boom"}""", json)
        assertTrue(parsed is RpcResponse.Failure)
        assertTrue((parsed as RpcResponse.Failure).text.contains("boom"))
    }

    @Test
    fun nonJsonLineIsFailureWithSnippet() {
        // server 把普通日志打到 stdout 时不应该是 NPE/强转崩溃
        val parsed = parseRpcResponse("Starting MCP server v1.2.0", json)
        assertTrue(parsed is RpcResponse.Failure)
        assertTrue((parsed as RpcResponse.Failure).text.contains("不是合法 JSON"))
    }

    @Test
    fun resultOfWrongShapeFallsBackToEmptyObject() {
        // result 是数组/字符串时不能抛 ClassCastException
        val parsed = parseRpcResponse("""{"id":3,"result":[1,2]}""", json)
        assertTrue(parsed is RpcResponse.Ok)
        assertEquals("{}", (parsed as RpcResponse.Ok).result.toString())
    }
}
