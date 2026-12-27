package com.mobileagent.agent

import com.mobileagent.agent.sidecar.SidecarKind
import com.mobileagent.agent.sidecar.isSidecarEnabled
import com.mobileagent.data.db.TaskStateDao
import com.mobileagent.data.task.TaskStateBlock
import com.mobileagent.data.task.TaskStep
import com.mobileagent.model.AppSettings
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.TASK_INTERRUPTED
import com.mobileagent.model.TASK_RUNNING
import com.mobileagent.model.TaskStateEntity
import com.mobileagent.util.AppLog

/**
 * 本次 run 的任务建档（1.23.50 从 [AgentRunner.run] 抽出）。
 *
 * `run()` 原本在循环外连着做三件事：算出任务目标（`taskSeed`）→ 找活跃任务或新开一档
 * → 没有步骤时让 [TaskPlanner] 拆一次步骤。三件事共用同一个 `taskState` 局部变量，
 * 且都只发生一次，与循环内的「写 checkpoint / 标状态」没有关系，因此整体搬到这里。
 *
 * 职责边界：只做建档与规划，不渲染状态块、不写 checkpoint——那是循环内每轮的事。
 * 失败口径与原实现一致：[TaskPlanner.plan] 内部已兜底返回 null，规划失败绝不影响主流程。
 */
internal class TaskStateBootstrap(
    /** null = 不启用任务状态层（子代理/单测默认关），与原 `taskStateDaoOrNull` 同义。 */
    private val dao: TaskStateDao?,
    /** 任务规划旁路（P2-7②）：替模型把任务拆成步骤写进 `planJson`。 */
    private val planner: TaskPlanner,
    private val clock: () -> Long
) {

    /**
     * 建档结果，调用方只读。
     *
     * [taskSeed] 无论是否建档都返回：它还是循环内 [taskAnchorText] 的兜底锚点。
     * [taskState] 为 null = 本会话没有可用的任务状态（未启用 DAO 或无需建档）。
     */
    data class Result(
        val taskSeed: String,
        val taskState: TaskStateEntity?
    )

    /**
     * 建一次档。
     *
     * @param userText 本轮用户消息原文。
     * @param allHistory 本会话已落库的历史（含本轮 user 消息），用于取上一条 assistant 正文
     *   与 seed 消息 id。
     * @param sessionId 会话 id。
     * @param settings 取模型与连接参数，供规划旁路使用。
     * @param texts 提示词注入源（文案不硬编码在本类）。
     */
    suspend fun bootstrap(
        userText: String,
        allHistory: List<MessageEntity>,
        sessionId: Long,
        settings: AppSettings,
        texts: AgentTexts
    ): Result {
        val priorAssistantTask = allHistory.lastOrNull {
            it.role == ROLE_ASSISTANT && it.content.isNotBlank()
        }?.content
        val taskSeed = taskSeedOf(userText, priorAssistantTask)
        // 局部化：类属性无法智能转换，判定「启用任务状态层」需要非空类型的稳定引用。
        val taskStateDao = dao
        var taskState: TaskStateEntity? = if (taskStateDao != null &&
            TaskStateBlock.shouldCreateTask(userText)
        ) {
            // 延续会话里的活跃任务 vs 新任务：上一条 user 消息与本次不同且无 task(plan) 跟随时新档
            val existing = taskStateDao.activeBySession(sessionId)
            // 延续判定收紧（1.24.6）：原判据是「有步骤 || 目标一致」，与 goal 无关——
            // 上一次 run 若没正常收尾，旧的调查计划仍挂 RUNNING，新意图的一轮会直接继承它。
            // 现在只认「目标一致」或「用户明确说继续且旧任务确有步骤」。
            existing?.takeIf { old ->
                old.goal == taskSeed ||
                    (isContinuationPrompt(userText) && TaskStateBlock.parseSteps(old.planJson).isNotEmpty())
            }
                ?: run {
                    // 上一条任务若还挂着 RUNNING 但本条是新意图，先收档避免多任务混流。
                    // 字段级定向 UPDATE（1.24.6）：原 old.copy(...) 整行覆盖会用 bootstrap 读到的
                    // 旧快照把模型轮内写进库的 planJson/notes/checkpointJson 打回原样。
                    if (existing != null) {
                        taskStateDao.finishAllRunning(sessionId, TASK_INTERRUPTED, clock())
                    }
                    val created = TaskStateEntity(
                        sessionId = sessionId,
                        goal = taskSeed,
                        status = TASK_RUNNING,
                        seedMessageId = allHistory.lastOrNull { it.role == ROLE_USER }?.id,
                        createdAt = clock(),
                        updatedAt = clock()
                    )
                    created.copy(id = taskStateDao.insert(created))
                }
        } else {
            taskStateDao?.activeBySession(sessionId)
        }
        // 任务规划旁路（P2-7②）：建档后替模型把任务拆成步骤，写进 planJson。
        // 失败静默（planner 内部已兜底返回 null），绝不影响主流程；已有步骤的任务不重规划。
        val plannerTarget = taskState
        if (plannerTarget != null && TaskStateBlock.parseSteps(plannerTarget.planJson).isEmpty()) {
            // 开关接线（P2 第 2 步）：规划旁路被关闭时不调模型，已建档与既有 planJson 原样保留。
            if (!settings.isSidecarEnabled(SidecarKind.PLAN)) {
                AppLog.info(
                    "planner",
                    "skip=sidecar-disabled reason=plan-switch-off session=$sessionId"
                )
            } else {
                val planned = planner.plan(taskSeed, texts, settings)
                if (!planned.isNullOrEmpty()) {
                    val plannedSteps = planned.take(TaskPlanner.MAX_STEPS)
                        .mapIndexed { index, desc -> TaskStep(id = index + 1, desc = desc.trim()) }
                    val updated = plannerTarget.copy(
                        planJson = TaskStateBlock.encodeSteps(plannedSteps),
                        updatedAt = clock()
                    )
                    taskStateDao?.update(updated)
                    taskState = updated
                }
            }
        }
        return Result(taskSeed = taskSeed, taskState = taskState)
    }
}
