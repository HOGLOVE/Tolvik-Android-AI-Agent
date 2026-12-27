package com.mobileagent.data.mcp

import com.mobileagent.util.asBooleanOrNull
import com.mobileagent.util.asTextOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import com.mobileagent.model.ToolResult

/** MCP 工具结果正文的最大字符数（HTTP / stdio 两种传输共用）。 */
internal const val MCP_RESULT_MAX_CHARS = 8000

/**
 * 把 MCP `tools/call` 的 result 转成 [ToolResult]（纯函数，HTTP / stdio 客户端共用，便于单测）。
 *
 * - `content` 里 type=text 的取 text，其它类型原样序列化；多段以换行拼接。
 * - 拼出来为空白时退回整个 result 的 JSON。
 * - 截断到 [maxChars]；`isError == true` 时返回错误结果。
 */
internal fun formatMcpResult(result: JsonObject, maxChars: Int = MCP_RESULT_MAX_CHARS): ToolResult {
    val isError = result["isError"].asBooleanOrNull() == true
    val text = (result["content"] as? JsonArray).orEmpty().mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        if (obj["type"].asTextOrNull() == "text") {
            obj["text"].asTextOrNull()
        } else {
            obj.toString()
        }
    }.joinToString("\n")
    val full = text.ifBlank { result.toString() }
    val truncated = full.length > maxChars
    val body = if (truncated) full.take(maxChars) else full
    return ToolResult(text = body, isError = isError, truncated = truncated)
}
