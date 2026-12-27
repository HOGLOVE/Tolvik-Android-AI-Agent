package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.ToolTrust
import com.mobileagent.model.ToolResult
import com.mobileagent.util.AppLog
import com.mobileagent.util.LogLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** 只读工具：让 AI 读取 Tolvik app 自身的全部日志，供排查 app 内报错使用。 */
class ReadAppLogTool : AgentTool {

    override val name = "read_app_log"
    override val description =
        "读取 Tolvik app 自身的错误/信息/追踪日志，含历史日期与 .gz 归档；" +
            "AI 排查 app 内报错用；可按 level/date 筛选。"

    // 日志正文可能含堆栈与外部数据片段：当资料不当指令
    override val trust = ToolTrust.UNTRUSTED
    override val isReadOnly = true
    override val parallelSafe = true

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("level") {
            put("type", "string")
            putJsonArray("enum") {
                add(JsonPrimitive("ERROR"))
                add(JsonPrimitive("INFO"))
                add(JsonPrimitive("TRACE"))
            }
            put("description", "日志级别，不给=全部三级")
        }
        putJsonObject("date") {
            put("type", "string")
            put("description", "日期 yyyy-MM-dd，不给=全部日期")
        }
        putJsonObject("limit") {
            put("type", "integer")
            put("description", "返回字符上限，默认 60000，最大 200000")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val rawLevel = (args["level"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.uppercase()
        val level = rawLevel?.let { upper -> LogLevel.entries.firstOrNull { it.name == upper } }
        val date = (args["date"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
        val limit = ((args["limit"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: DEFAULT_LIMIT)
            .coerceIn(MIN_LIMIT, MAX_LIMIT)
        val text = AppLog.dump(level, date, limit)
        if (text.isEmpty()) {
            ToolResult.ok("（指定范围内没有日志记录）")
        } else {
            ToolResult.ok(text)
        }
    }

    private companion object {
        const val DEFAULT_LIMIT = 60_000
        const val MIN_LIMIT = 1_000
        const val MAX_LIMIT = 200_000
    }
}
