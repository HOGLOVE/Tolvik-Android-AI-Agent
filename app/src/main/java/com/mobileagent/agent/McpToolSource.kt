package com.mobileagent.agent

import com.mobileagent.agent.tools.McpTool
import com.mobileagent.data.mcp.McpConnection
import com.mobileagent.model.McpServerConfig

/** 一个 MCP 服务提供的工具来源。 */
class McpToolSource(
    private val server: McpServerConfig,
    private val connection: McpConnection
) : ToolSource {

    override val id: String = "mcp:${server.id}"
    override val displayName: String = server.name
    override val kind: SourceKind = SourceKind.MCP

    val toolNames: List<String> = server.tools.map { mcpToolName(server, it.name) }

    /** 内容指纹：服务配置 + 工具清单。连接对象不进指纹（重连不影响工具定义）。 */
    override fun cacheKey(): Any = server

    override fun tools(): List<AgentTool> = server.tools.map { def ->
        McpTool(
            connection = connection,
            serverId = server.id,
            serverName = server.name,
            remoteName = def.name,
            name = mcpToolName(server, def.name),
            def = def
        )
    }
}

private val UNSAFE_MCP_TOOL_CHARS = Regex("[^A-Za-z0-9_]")

/** 生成全局唯一的工具名：mcp_<服务id前4>_<工具名>。 */
fun mcpToolName(server: McpServerConfig, tool: String): String =
    "mcp_${server.id.take(4)}_${tool.replace(UNSAFE_MCP_TOOL_CHARS, "_")}"
