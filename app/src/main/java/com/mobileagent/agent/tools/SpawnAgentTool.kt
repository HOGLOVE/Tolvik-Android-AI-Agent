package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.SubAgentRole
import com.mobileagent.agent.SubAgentRunner
import com.mobileagent.agent.ToolOutputClipMode
import com.mobileagent.agent.ToolOutputPolicy
import com.mobileagent.agent.byIdOrNull
import com.mobileagent.agent.unknownRoleMessage
import com.mobileagent.model.ToolResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 派生一个子代理完成自包含子任务，返回其结论。
 *
 * [role] 可选：指定 prefs 里的角色 id 时，子代理按该角色的提示词后缀 / 模型 / 工具子集运行。
 * 角色 id 写错时**明确报错并列出可用角色**，不静默降级成「无角色跑一遍」——
 * 否则用户会以为角色生效了，实际拿到的是默认子代理的产出。
 */
class SpawnAgentTool(
    private val runner: SubAgentRunner,
    private val settingsProvider: suspend () -> com.mobileagent.model.AppSettings,
    /** 入参是本轮子代理任务文本（spawn_agent 的 task），不是「最新会话」的最后一句。 */
    private val memoriesProvider: suspend (String) -> List<String>,
    /** 角色表来源（prefs）。默认空 = 未配置角色，此时传 role 会报「未知角色」。 */
    private val rolesProvider: suspend () -> List<SubAgentRole> = { emptyList() },
    /**
     * properties() 里给模型看的角色清单（1.21.23）。
     * properties() 不是 suspend，用不了 [rolesProvider]，所以这里读 ServiceLocator 的缓存设置。
     */
    private val availableRolesText: () -> String = { "" },
    /** 已安装技能名：role 填成技能名时能给出「这是技能不是角色」的提示。 */
    private val skillNamesProvider: suspend () -> List<String> = { emptyList() }
) : AgentTool {

    override val name = "spawn_agent"
    override val description =
        "把自包含的子任务派给一个子代理独立完成并返回其完整结论、关键执行步骤与续跑会话 id（子代理不能再派子代理）。" +
            "子代理结果可直接采用；如需补充细节可用返回的会话 id 通过 resume 追问，避免在主会话重复执行相同检索。" +
            "适合将可独立的检索/整理/写作等子工作分出去。"

    override val requiredArgs = listOf("task")

    override val parallelSafe = true

    // 子代理结论通常包含多段依据、执行步骤与尾部 resume 会话 id：放宽回灌上限并保留头尾，
    // 防止历史回放过早裁掉结论主体或续跑提示。
    override val outputPolicy: ToolOutputPolicy = ToolOutputPolicy(
        maxInlineChars = 10_000,
        deliveryMaxInlineChars = ToolOutputPolicy.DEFAULT_DELIVERY_INLINE_CHARS,
        clipMode = ToolOutputClipMode.HEAD_TAIL
    )

    // 自行管理时限：子代理跑完整多轮循环，耗时随任务规模变化，
    // 外层固定刀会把长任务砍成「超时已中止」，已烧的 token 全废。
    override val timeoutMs: Long? get() = null

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("task") {
            put("type", "string")
            put("description", "交给子代理的自包含任务描述，需清晰完整")
        }
        putJsonObject("role") {
            put("type", "string")
            put("description", "可选角色 id；不填则用默认子代理行为。当前可用角色：${availableRolesText()}")
        }
        putJsonObject("resume") {
            put("type", "integer")
            put(
                "description",
                "可选：上次子代理运行的会话 id，用于在原会话上继续跑（保留其历史消息）。" +
                    "不填则新开一个会话。仅当宿主启用子代理持久化时生效。"
            )
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult {
        val task = str(args, "task")
        if (task.isBlank()) return ToolResult.error("task 不能为空")

        val roleId = str(args, "role").trim().takeIf { it.isNotEmpty() }
        val role = if (roleId == null) {
            null
        } else {
            val roles = rolesProvider()
            roles.byIdOrNull(roleId) ?: return ToolResult.error(
                unknownRoleMessage(roleId, roles, skillNamesProvider())
            )
        }

        val detailed = runner.runDetailedResult(
            task, settingsProvider(), memoriesProvider(task), role = role,
            resumeSessionId = positiveLong(args, "resume")
        )
        // 1.23.108（批次 B-3）：把会话 id 附在结论末尾，模型下次才能填对 resume。
        // 走文本尾注而非工具结果元数据，是因为模型只能看到工具返回的正文。
        // 没有 id（内存版）时不追加——给个「无 id」的说明只会诱导模型乱填。
        val withResumeHint = if (detailed.subAgentSessionId != null) {
            detailed.text + resumeHint(detailed.subAgentSessionId)
        } else {
            detailed.text
        }
        if (detailed.budgetStopped) {
            val reason = detailed.stopReason?.takeIf { it.isNotBlank() } ?: "预算耗尽"
            return ToolResult.error("[子代理未完成：$reason]\n$withResumeHint")
        }
        return ToolResult.ok(withResumeHint, detailed.attachments)
    }

    /**
     * 尾注：告诉模型这条会话可以续跑。
     *
     * 用固定分隔符与结论正文隔开，避免模型把 id 当成结论的一部分。
     */
    private fun resumeHint(sessionId: Long): String =
        "\n\n—— 子代理会话 id：$sessionId（续跑时把它填进 resume 参数）——"

    /** 取字符串参数；缺字段 / 非字符串一律给空串（由调用方判空报错）。 */
    private fun str(obj: JsonObject, key: String): String =
        (obj[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    /**
     * 取正整数参数；缺字段 / 非数字 / ≤0 一律给 null（= 不续跑）。
     *
     * 模型有时把数字写成字符串（`"resume": "12"`），所以走 contentOrNull 再 toLongOrNull，
     * 两种写法都接受。0 和负数当无效值：会话 id 从 1 起，0 是 Room 自增未赋值的哨兵。
     */
    private fun positiveLong(obj: JsonObject, key: String): Long? =
        (obj[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.takeIf { it > 0 }
}
