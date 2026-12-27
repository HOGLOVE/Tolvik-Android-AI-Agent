package com.mobileagent.agent.tools

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.SubAgentRole
import com.mobileagent.agent.SubAgentRunner
import com.mobileagent.agent.TEAM_PREFLIGHT_REJECT_PREFIX
import com.mobileagent.agent.TeamMemberSpec
import com.mobileagent.agent.TeamPolicy
import com.mobileagent.agent.ToolOutputClipMode
import com.mobileagent.agent.ToolOutputPolicy
import com.mobileagent.agent.byIdOrNull
import com.mobileagent.agent.decodeSubAgentRoles
import com.mobileagent.agent.unknownRoleMessage
import com.mobileagent.model.AppSettings
import com.mobileagent.model.ToolResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 派一个「团队」并行做多件相互独立的事，返回汇总结论 + 每成员一行。
 *
 * 与多次调 [SpawnAgentTool] 的差别：团队有共享背景、独立并发闸门与统一软预算，
 * 而且主会话只拿摘要——成员全文留在各自的卡片里，不带进主会话上下文。
 */
class RunTeamTool(
    private val runner: SubAgentRunner,
    private val settingsProvider: suspend () -> AppSettings,
    /** 入参是本轮团队检索词（title + shared_context + 各成员 task），不是「最新会话」的最后一句。 */
    private val memoriesProvider: suspend (String) -> List<String>,
    /** 角色表来源（prefs）；为空时 run_team 仍可用，只是成员不能指定角色。 */
    private val rolesProvider: suspend () -> List<SubAgentRole> = { emptyList() },
    /** properties() 里给模型看的角色清单（读缓存设置，见 [SpawnAgentTool] 同名参数）。 */
    private val availableRolesText: () -> String = { "" },
    /** 已安装技能名：识别「把技能名填进 role」的手滑。 */
    private val skillNamesProvider: suspend () -> List<String> = { emptyList() }
) : AgentTool {

    override val name = "run_team"
    override val description =
        "派一个团队并行完成多件相互独立的事，返回各成员的完整结论、关键执行步骤与会话 id（成员不能再派子代理）。" +
            "结果默认包含充分依据，可直接综合采用；仅对缺失或失败成员再补充查证，或用成员会话 id 通过 spawn_agent(resume) 追问细节。" +
            "适合「同时查三件事」「分工写几段」这类可并行的活；串行有依赖的活请直接用工具自己一步步做。"

    override val requiredArgs = listOf("members")

    override val parallelSafe = true

    // 团队返回包含各成员的完整结论、执行步骤与续跑会话 id：
    // 放宽历史回放内联上限并保留头尾，防止多轮后被压成过短摘要迫使主会话重复查证。
    override val outputPolicy: ToolOutputPolicy = ToolOutputPolicy(
        maxInlineChars = 12_000,
        deliveryMaxInlineChars = ToolOutputPolicy.DEFAULT_DELIVERY_INLINE_CHARS,
        clipMode = ToolOutputClipMode.HEAD_TAIL
    )

    // 自行管理时限：团队成员各跑完整多轮循环，外层固定刀会把长团队砍成超时。
    override val timeoutMs: Long? get() = null

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("title") {
            put("type", "string")
            put("description", "这次团队任务的一句话标题，会显示在团队卡片上")
        }
        putJsonObject("shared_context") {
            put("type", "string")
            put("description", "所有成员共享的背景（目标、约定、已确认结论）；可留空")
        }
        putJsonObject("budget_tokens") {
            put("type", "integer")
            put("description", "团队总 token 预算，不填 = 跟随设置页的团队预算（默认 0 = 不限）；0 = 不限。1.23.34 起为硬限制：耗尽后成员停止继续请求并保留已有结果")
        }
        putJsonObject("subtask_max_tool_calls") {
            put("type", "integer")
            put("description", "每个成员的工具调用次数预算（1.23.34）；0 = 不限。到顶后成员会先收尾出结论")
        }
        putJsonObject("subtask_output_tokens") {
            put("type", "integer")
            put("description", "每个成员的输出 token 预算（1.23.34）；0 = 按团队预算自动派生，团队不限时不限")
        }
        putJsonObject("members") {
            put("type", "array")
            put("description", "成员列表，最多 ${TeamPolicy.MAX_MEMBERS} 个")
            putJsonObject("items") {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("task") {
                        put("type", "string")
                        put("description", "该成员要完成的自包含任务")
                    }
                    putJsonObject("role") {
                        put("type", "string")
                        put("description", "可选角色 id；不填则用默认行为。当前可用角色：${availableRolesText()}")
                    }
                    putJsonObject("priority") {
                        put("type", "integer")
                        put("description", "可选任务优先级（1.23.34）；0 = 默认，越大分到的预算份额越多，不影响执行顺序")
                    }
                }
                putJsonArray("required") { add(kotlinx.serialization.json.JsonPrimitive("task")) }
            }
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult {
        val members = parseMembers(args["members"] as? JsonArray)
        if (members.isEmpty()) return ToolResult.error("members 不能为空")
        if (members.size > TeamPolicy.MAX_MEMBERS) {
            return ToolResult.error(
                "成员最多 ${TeamPolicy.MAX_MEMBERS} 个，当前 ${members.size} 个；" +
                    "请合并成更少的成员，或分两批派。"
            )
        }
        val title = args.str("title")
        val shared = args.str("shared_context")
        // 不填就交给 SubAgentRunner 的 budgetProvider（设置页的值），这里传 0 表示「未指定」
        val budget = args.str("budget_tokens").toIntOrNull() ?: 0
        val subtaskMaxToolCalls = args.str("subtask_max_tool_calls").toIntOrNull() ?: 0
        val subtaskOutputTokens = args.str("subtask_output_tokens").toIntOrNull() ?: 0
        val roles = rolesProvider()
        // 未知角色在真跑之前就挡掉：否则成员白跑一轮才发现角色名写错了
        members.firstOrNull { it.role != null && roles.byIdOrNull(it.role) == null }?.let { bad ->
            return ToolResult.error(
                unknownRoleMessage(bad.role.orEmpty(), roles, skillNamesProvider())
            )
        }
        val text = runner.runTeam(
            title = title,
            sharedContext = shared,
            members = members,
            settings = settingsProvider(),
            memories = memoriesProvider(teamRecallQuery(title, shared, members)),
            roles = roles,
            budgetTokens = budget,
            subtaskMaxToolCalls = subtaskMaxToolCalls,
            subtaskOutputTokens = subtaskOutputTokens
        )
        // 派发前预检拒绝（1.23.39）：预算连一轮都撑不起时一个成员都不启动，
        // 必须以工具错误返回，而不是「成功但什么都没做」——后者会让主代理继续等/重派。
        if (text.startsWith(TEAM_PREFLIGHT_REJECT_PREFIX)) {
            return ToolResult.error(text.removePrefix(TEAM_PREFLIGHT_REJECT_PREFIX).trim())
        }
        return ToolResult.ok(text)
    }

    /**
     * 解析成员数组。缺 `task` 的条目直接跳过（空任务跑一轮只会烧 token 拿回废话），
     * 但**条目不合法要在上层报错**——所以全部不合法时返回空列表，由 invoke 给错误。
     */
    private fun parseMembers(raw: JsonArray?): List<TeamMemberSpec> {
        if (raw == null) return emptyList()
        return raw.mapNotNull { element ->
            val obj = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
            val task = obj.str("task").trim()
            if (task.isEmpty()) return@mapNotNull null
            TeamMemberSpec(
                role = obj.str("role").trim().takeIf { it.isNotEmpty() },
                task = task,
                priority = obj.str("priority").toIntOrNull()?.coerceAtLeast(0) ?: 0
            )
        }
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()

    /**
     * 团队检索词：标题 + 共享背景 + 各成员任务拼成一段。
     *
     * 不能回退到「最近更新会话的最后一句 user 文本」——定时任务/多会话并发时
     * 那个会话未必是发起团队的本会话，检索词会错位。
     */
    private fun teamRecallQuery(
        title: String,
        shared: String,
        members: List<TeamMemberSpec>
    ): String = buildString {
        append(title)
        if (shared.isNotBlank()) append(' ').append(shared)
        members.forEach { m -> if (m.task.isNotBlank()) append(' ').append(m.task) }
    }.trim()
}
