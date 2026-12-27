package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.data.mcp.McpConnection
import com.mobileagent.model.McpToolDef
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import com.mobileagent.model.ToolResult

/** 把 MCP 服务的一个工具包装成本应用可用的 [AgentTool]。 */
class McpTool(
    private val connection: McpConnection,
    private val serverId: String,
    private val serverName: String,
    private val remoteName: String,
    override val name: String,
    private val def: McpToolDef
) : AgentTool {

    override val description = "[$serverName] ${def.description}".trim()

    override val sourceId = "mcp:$serverId"

    private val schema: JsonObject =
        runCatching { Json.parseToJsonElement(def.inputSchemaJson).let { it as JsonObject } }
            .getOrElse { JsonObject(emptyMap()) }

    /** MCP 的 inputSchema 已是完整 JSON Schema，直接透传。 */
    override fun parametersSchema(): JsonObject = schema

    override fun properties(): JsonObject = JsonObject(emptyMap())

    override suspend fun invoke(args: JsonObject): ToolResult = connection.callTool(remoteName, args)
}
