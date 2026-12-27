package com.mobileagent.agent.tools

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonPrimitive
import com.mobileagent.agent.AgentTool
import com.mobileagent.data.task.TaskSnapshot
import com.mobileagent.data.task.TaskSnapshots
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import com.mobileagent.model.ToolResult

/**
 * recall_task：让模型自己查出「最近有哪些被用户停止、还没做完的任务」。
 *
 * 存在的意义：新会话里用户说「继续」时，模型手里没有任何历史，只能猜。
 * 有这个工具它就能先列出未完成任务、再追问用户要继续哪一个。
 *
 * 两个数据源都用 lambda 注入，避免工具反过来依赖 ChatRepository（循环初始化）。
 */
class RecallTaskTool(
    private val recent: suspend (Int) -> List<TaskSnapshot>,
    private val tail: suspend (Long) -> TaskSnapshot?
) : AgentTool {

    override val name = "recall_task"
    override val description =
        "列出本机最近被用户手动停止、尚未完成的任务（按时间倒序）；" +
            "给出 session_id 时可读取某一个的完整快照。用户说「继续/接着刚才」而当前会话又没有上下文时先用它。"

    // 只读本地数据库，可并行执行
    override val isReadOnly = true
    override val parallelSafe = true

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("session_id") {
            put("type", "integer")
            put("description", "要读取的会话 id；不给则列出最近的未完成任务")
        }
        putJsonObject("limit") {
            put("type", "integer")
            put("description", "列出多少条，默认 5，最大 20")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val sessionId = (args["session_id"] as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull
        if (sessionId != null) {
            val snapshot = tail(sessionId)
                ?: return@withContext ToolResult.error(
                    "会话 $sessionId 没有未完成的任务（可能已完成，或从未被手动停止）"
                )
            return@withContext ToolResult.ok(snapshot.renderForModel())
        }
        val limit = ((args["limit"] as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull
            ?.coerceIn(1L, MAX_LIMIT.toLong())?.toInt() ?: DEFAULT_LIMIT)
            .coerceIn(1, MAX_LIMIT)
        val snapshots = recent(limit)
        if (snapshots.isEmpty()) {
            return@withContext ToolResult.ok("当前没有被手动停止的未完成任务。")
        }
        ToolResult.ok(
            buildString {
                append("最近的未完成任务（共 ").append(snapshots.size).append(" 条，按时间倒序）：\n")
                snapshots.forEachIndexed { index, snapshot ->
                    append(index + 1).append(". ")
                        .append("[session_id=").append(snapshot.sessionId).append("] ")
                        .append(snapshot.sessionTitle.ifBlank { "(未命名)" })
                        .append("（").append(formatTime(snapshot.interruptedAt)).append("）\n")
                    append("   请求：").append(
                        TaskSnapshots.preview(snapshot.userText).ifBlank { "(无文本，可能只发了附件)" }
                    ).append('\n')
                    if (snapshot.toolCalls.isNotEmpty()) {
                        append("   已执行 ").append(snapshot.toolCalls.size).append(" 步工具调用：")
                        append(
                            snapshot.toolCalls.joinToString("、") { it.name }
                        ).append('\n')
                    }
                }
                append("要看某一个的完整内容，请带 session_id 再调用一次。")
            }
        )
    }

    private fun formatTime(millis: Long): String =
        java.time.Instant.ofEpochMilli(millis)
            .atZone(java.time.ZoneId.systemDefault())
            .format(TIME_FORMATTER)

    private companion object {
        const val DEFAULT_LIMIT = 5
        const val MAX_LIMIT = 20
        val TIME_FORMATTER: java.time.format.DateTimeFormatter =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    }
}
