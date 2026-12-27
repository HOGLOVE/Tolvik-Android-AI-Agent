package com.mobileagent.data.mcp

import com.mobileagent.model.McpToolDef
import kotlinx.serialization.json.JsonObject
import com.mobileagent.model.ToolResult

/** 与一个 MCP 服务通信的抽象（HTTP / stdio 各自实现）。 */
interface McpConnection {
    suspend fun listTools(): List<McpToolDef>
    suspend fun callTool(name: String, args: JsonObject): ToolResult
}
