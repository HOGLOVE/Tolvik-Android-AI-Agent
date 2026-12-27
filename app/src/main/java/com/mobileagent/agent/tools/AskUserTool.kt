package com.mobileagent.agent.tools

import kotlinx.serialization.json.JsonPrimitive
import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.AskUserRequest
import com.mobileagent.agent.AskUserResponse
import com.mobileagent.agent.currentRunScope
import com.mobileagent.agent.stringArg
import com.mobileagent.model.ToolResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** 解析并校验 ask_user 请求参数（纯函数，便于单测）。 */
internal fun parseAskUserRequest(args: JsonObject): Result<AskUserRequest> {
    val question = args.stringArg("question").trim()
    if (question.isEmpty()) {
        return Result.failure(IllegalArgumentException("question 不能为空"))
    }
    val arr = args["options"] as? JsonArray
        ?: return Result.failure(IllegalArgumentException("options 必须是 2-5 项字符串数组"))
    val options = arr.mapNotNull { el ->
        runCatching { el.jsonPrimitive.contentOrNull?.trim() }.getOrNull()
    }.filter { it.isNotEmpty() }.distinct()
    if (options.size !in 2..5) {
        return Result.failure(IllegalArgumentException("options 去重后必须为 2-5 项（当前 ${options.size} 项）"))
    }
    val isMulti = (args["is_multi_select"] as? JsonPrimitive)?.booleanOrNull ?: false
    return Result.success(
        AskUserRequest(
            question = question,
            options = options,
            isMultiSelect = isMulti
        )
    )
}

/**
 * 向用户发起结构化单选/多选澄清的后端工具协议：
 * - 不设固定超时（[timeoutMs] = null）；上层 UI 接入时需同时配合看门狗心跳或暂停看门狗。
 * - 优先读取当前协程 [RunScope.askUserHandler]（子代理/无 UI 环境下为 null，立即报错返回而不挂死）。
 */
class AskUserTool(
    private val fallbackHandler: (suspend (AskUserRequest) -> AskUserResponse)? = null
) : AgentTool {

    override val name = "ask_user"
    override val description = "遇到歧义或多候选方案时向用户发起结构化选项确认（2-5 项，支持单选/多选）"
    override val requiredArgs = listOf("question", "options")

    override val timeoutMs: Long? get() = null

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("question") {
            put("type", "string")
            put("description", "需要用户拍板的问题")
        }
        putJsonObject("options") {
            put("type", "array")
            put("description", "2-5 个简明、互斥的选项")
            putJsonObject("items") {
                put("type", "string")
            }
        }
        putJsonObject("is_multi_select") {
            put("type", "boolean")
            put("description", "是否允许多选，默认 false")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult {
        val request = parseAskUserRequest(args).getOrElse {
            return ToolResult.error(it.message ?: "ask_user 参数非法")
        }
        val handler = currentRunScope()?.askUserHandler ?: fallbackHandler
            ?: return ToolResult.error("当前会话未接入交互式选择卡片（如子代理或后台任务），请直接用文字向用户说明。")

        val response = handler(request)
        if (response.cancelled) {
            return ToolResult.error("用户取消了选择")
        }
        val parts = mutableListOf<String>()
        if (response.selectedOptions.isNotEmpty()) {
            parts += "已选：${response.selectedOptions.joinToString("、")}"
        }
        val free = response.freeText.trim()
        if (free.isNotEmpty()) {
            parts += "补充：$free"
        }
        return if (parts.isEmpty()) {
            ToolResult.error("用户未提交任何选项或说明")
        } else {
            ToolResult.ok(parts.joinToString("\n"))
        }
    }
}
