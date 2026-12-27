package com.mobileagent.agent.tools

import com.mobileagent.data.task.STEP_BLOCKED
import com.mobileagent.data.task.STEP_DONE
import com.mobileagent.data.task.STEP_FAILED
import com.mobileagent.data.task.STEP_IN_PROGRESS
import com.mobileagent.agent.AgentTool
import com.mobileagent.data.task.TaskStep
import com.mobileagent.data.task.TaskStateBlock
import com.mobileagent.model.ToolResult
import com.mobileagent.data.task.TaskStateBlock.encodeConstraints
import com.mobileagent.data.task.TaskStateBlock.encodeSteps
import com.mobileagent.data.task.TaskStateBlock.parseSteps
import com.mobileagent.data.db.TaskStateDao
import com.mobileagent.model.TaskStateEntity
import com.mobileagent.model.TASK_COMPLETED
import com.mobileagent.model.TASK_RUNNING
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import com.mobileagent.agent.currentRunScope
import com.mobileagent.agent.isContinuationPrompt
import com.mobileagent.agent.stringArg
import com.mobileagent.model.TASK_FAILED

/**
 * task：让模型显式维护任务状态（RC1/RC7：任务状态机 + 规划执行分离）。
 *
 * 复杂任务先 plan，每完成一步 step 标记；用户中途给的关键约束用 pin 钉进状态块。
 * 状态数据存 TaskStateEntity（消息流之外），裁剪/摘要碰不到 —— 这是「忘记目标/
 * 重复执行」的结构性解法。系统在任务开始/结束/中断时也会兜底维护，模型漏调不会
 * 让状态块消失（退化为增强版任务锚点）。
 */
class TaskTool(
    private val dao: TaskStateDao,
    /** 当前会话 id 提供方（AgentRunner 运行中的会话；由 ServiceLocator 用可变槽注入）。 */
    private val sessionIdProvider: suspend () -> Long = { 0L },
    /**
     * regoal 的「每 run 最多 1 次」限额读取方（1.21.40）。
     *
     * TaskTool 是进程级单例（在 ServiceLocator.builtinTools 里建一次），实例字段跨 run 累积，
     * 所以限额状态放在**每次 run 的作用域**里（[com.mobileagent.agent.RunScope]，经协程上下文传入）。
     * 1.21.50 前是 ServiceLocator 的进程级单槽，并发会话会互相覆盖/串号。
     */
    private val regoalUsedProvider: suspend () -> Boolean = { false },
    /** regoal 成功改目标后标记已用（写在当前 run 的 RunScope 上）。 */
    private val markRegoalUsed: suspend () -> Unit = {}
) : AgentTool {

    override val name = "task"
    override val description =
        "维护当前任务的目标与进度（任务状态机）。复杂任务先用 plan 列出步骤；" +
            "每完成或改变一个步骤用 step 标记；用户给出硬性要求时用 pin 记下；" +
            "用户中途要求改变本任务目标时用 regoal（每次运行最多一次）；" +
            "全部完成用 complete、确认走不下去用 fail 结束。这些信息每轮都会回到你的上下文。"

    override val requiredArgs = listOf("action")

    override fun properties(): JsonObject = buildJsonObject {
        putJsonObject("action") {
            put("type", "string")
            put("description", "plan / step / pin / note / regoal / complete / fail")
        }
        putJsonObject("steps") {
            put("type", "array")
            put("description", "plan：步骤描述列表（string[]），全量覆盖旧计划")
        }
        putJsonObject("goal") {
            put("type", "string")
            put("description", "plan：可选，当前任务目标摘要（重规划时同步刷新旧目标）")
        }
        putJsonObject("step_id") {
            put("type", "integer")
            put("description", "step：要标记的步骤 id（从 1 开始）")
        }
        putJsonObject("status") {
            put("type", "string")
            put("description", "step：in_progress / done / failed / blocked")
        }
        putJsonObject("content") {
            put("type", "string")
            put("description", "pin：约束内容（≤300字）；note：备注（覆盖式）；" +
                "regoal：新目标正文；complete/fail：收尾摘要")
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult {
        val action = args.stringArg("action")
        val sessionId = sessionIdProvider()
        val state = dao.activeBySession(sessionId)
        if (action != "plan" && state == null) {
            return ToolResult.error("当前没有进行中的任务状态（模型未开始过 plan，系统也未建档）")
        }
        val now = System.currentTimeMillis()
        return when (action) {
            "plan" -> {
                val steps = (args["steps"] as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
                    ?.filter { it.isNotBlank() }
                    ?.take(MAX_STEPS)
                    ?.mapIndexed { index, desc -> TaskStep(id = index + 1, desc = desc.trim()) }
                    ?: return ToolResult.error("steps 必须是字符串数组")
                if (steps.isEmpty()) return ToolResult.error("steps 不能为空")
                val explicitGoal = args.stringArg("goal").trim().takeIf { it.isNotEmpty() }
                val runUserText = currentRunScope()?.currentUserText?.trim()?.takeIf { it.isNotEmpty() }
                val resolvedGoal = when {
                    explicitGoal != null -> explicitGoal
                    state == null && runUserText != null -> runUserText
                    state != null && runUserText != null &&
                        !isContinuationPrompt(runUserText) &&
                        runUserText != state.goal.trim() -> runUserText
                    else -> state?.goal ?: "(模型未记录目标，待补)"
                }
                val target = state ?: TaskStateEntity(
                    sessionId = sessionId,
                    goal = resolvedGoal,
                    status = TASK_RUNNING,
                    createdAt = now,
                    updatedAt = now
                )
                val updated = target.copy(
                    goal = resolvedGoal,
                    planJson = encodeSteps(steps),
                    updatedAt = now
                )
                if (state == null) dao.insert(updated) else dao.update(updated)
                ToolResult.ok("已记录 ${steps.size} 个步骤：\n" +
                    steps.joinToString("\n") { "${it.id}. ${it.desc}" })
            }
            "step" -> {
                val stepId = (args["step_id"] as? JsonPrimitive)?.intOrNull
                    ?: return ToolResult.error("step_id 必须是整数")
                val status = args.stringArg("status", STEP_DONE)
                if (status !in setOf(STEP_IN_PROGRESS, STEP_DONE, STEP_FAILED, STEP_BLOCKED)) {
                    return ToolResult.error("status 只能是 in_progress/done/failed/blocked")
                }
                val steps = parseSteps(state!!.planJson).toMutableList()
                val target = steps.firstOrNull { it.id == stepId }
                    ?: return ToolResult.error(
                        // 文案要能指导下一步动作（1.23.38）：原句只说「未找到步骤 4（现有 0 个）」，
                        // 模型既不知道「为什么是 0」，也不知道该怎么办，只能继续猜 1/2/3。
                        // 0 个的成因是自动拆步骤失败被静默跳过（TaskPlanner 不影响主流程），
                        // 属于「有任务、无计划」的合法中间状态——此时该提示先 plan。
                        if (steps.isEmpty()) {
                            "当前任务还没有步骤计划（0 个）。请先调用 task(action=plan, steps=[\"…\",\"…\"]) 建立计划，再用 step 标记进度。"
                        } else {
                            "未找到步骤 $stepId（现有 ${steps.size} 个：${steps.joinToString("、") { it.id.toString() }}）。请使用上述已有步骤 id。"
                        }
                    )
                steps[steps.indexOf(target)] = target.copy(
                    status = status,
                    note = args.stringArg("content").take(80)
                )
                dao.update(state.copy(planJson = encodeSteps(steps), updatedAt = now))
                ToolResult.ok("步骤 $stepId 已标记为 $status")
            }
            "pin" -> {
                val content = args.stringArg("content").trim()
                if (content.isEmpty()) return ToolResult.error("content 不能为空")
                if (content.length > 300) return ToolResult.error("约束过长（${content.length} > 300 字符），请精简")
                val existing = TaskStateBlock.parseConstraints(state!!.constraintsJson)
                if (existing.size >= TaskStateBlock.MAX_CONSTRAINTS) {
                    return ToolResult.error("约束已满 ${TaskStateBlock.MAX_CONSTRAINTS} 条，请先与用户确认是否移除旧约束")
                }
                if (existing.any { it == content }) return ToolResult.ok("该约束已存在")
                dao.update(state.copy(
                    constraintsJson = encodeConstraints(existing + content),
                    updatedAt = now
                ))
                ToolResult.ok("已钉住约束：$content")
            }
            "regoal" -> {
                // P2-5（1.21.40）：用户中途改需求时显式改目标。
                // 限额每 run 一次：目标被反复改写等于模型自己在漂移，是 P0 想堵的「忘目标」的另一种形态。
                if (regoalUsedProvider()) {
                    return ToolResult.error(
                        "本次运行已改过一次任务目标（每 run 最多 1 次）。" +
                            "若用户又改了需求，请用 pin 记录该约束，或直接说明需要重新发起任务"
                    )
                }
                val raw = args.stringArg("content").trim()
                if (raw.isEmpty()) return ToolResult.error("content 不能为空（regoal 需要新目标正文）")
                val body = raw.removePrefix(TaskStateBlock.REGOAL_PREFIX).trim()
                if (body.isEmpty()) return ToolResult.error("新目标正文为空")
                if (body.length > MAX_GOAL_CHARS) {
                    return ToolResult.error("新目标过长（${body.length} > $MAX_GOAL_CHARS 字符），请精简")
                }
                val newGoal = TaskStateBlock.REGOAL_PREFIX + body
                dao.update(state!!.copy(goal = newGoal, updatedAt = now))
                markRegoalUsed()
                ToolResult.ok(
                    "任务目标已更新为：$body\n" +
                        "（旧目标的进度/步骤仍保留；若步骤表已不适用，请用 plan 全量覆盖）"
                )
            }
            "note" -> {
                dao.update(state!!.copy(notes = args.stringArg("content").take(500), updatedAt = now))
                ToolResult.ok("备注已更新")
            }
            "complete" -> {
                val summary = args.stringArg("content").ifBlank { "任务完成" }
                dao.update(state!!.copy(status = TASK_COMPLETED, updatedAt = now, notes = summary.take(500)))
                ToolResult.ok("任务已标记完成")
            }
            "fail" -> {
                val summary = args.stringArg("content").ifBlank { "任务失败" }
                dao.update(state!!.copy(status = TASK_FAILED, updatedAt = now, notes = summary.take(500)))
                ToolResult.ok("任务已标记失败：$summary")
            }
            else -> ToolResult.error("未知 action: $action")
        }
    }

    private companion object {
        /** 单个任务的步骤上限（防巨型计划）。 */
        const val MAX_STEPS = 12

        /** regoal 新目标正文上限（与 TaskStateBlock 的目标展示上限对齐）。 */
        const val MAX_GOAL_CHARS = 2_000
    }
}
