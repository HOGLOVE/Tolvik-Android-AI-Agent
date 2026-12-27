package com.mobileagent.agent

import com.mobileagent.data.task.TaskStateBlock
import com.mobileagent.model.AppSettings
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.STATUS_OK
import com.mobileagent.model.TASK_INTERRUPTED
import com.mobileagent.model.TASK_RUNNING
import com.mobileagent.model.TaskStateEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TaskStateBootstrap] 的独立回归网（1.23.50 从 `AgentRunner.run` 抽出时补）。
 *
 * 抽出前「算任务目标 → 找活跃任务或新开一档 → 没步骤就规划一次」这三步共用同一个
 * `taskState` 局部变量，只能靠 `run()` 的集成测试间接命中。这里直测五条口径：
 *
 * 1. 建档条件：闲聊不建、新任务建、`dao` 为 null 时一律不建；
 * 2. 复用与收档：目标相同或（用户说继续且旧任务有步骤）→ 复用；否则旧任务标 INTERRUPTED 再新建，
 *    否则同一会话里两条 RUNNING 任务会混流；
 * 3. 规划旁路：只在「有任务且没步骤」时触发，已有步骤不重规划；
 * 4. 失败安全：规划返回 null 绝不影响主流程，任务状态原样保留；
 * 5. 锚点：[Result.taskSeed] 无论是否建档都要返回——它还是循环内的兜底锚点。
 */
class TaskStateBootstrapTest {

    // ---- 夹具 ----

    /** 记录调用次数与入参的规划器；构造里的 clientFactory 一旦被调用即说明真发请求了。 */
    private class RecordingPlanner(private val steps: List<String>?) : TaskPlanner(
        clientFactory = { _, _, _, _ -> throw AssertionError("测试不应真发请求") }
    ) {
        var calls = 0
        var lastGoal: String? = null

        override suspend fun plan(userText: String, texts: AgentTexts, settings: AppSettings): List<String>? {
            calls++
            lastGoal = userText
            return steps
        }
    }

    private val texts = AgentTexts.Default
    private val settings = AppSettings()
    private val fixedClock: () -> Long = { 1_000L }

    private fun bootstrap(
        dao: com.mobileagent.data.db.TaskStateDao?,
        planner: TaskPlanner = RecordingPlanner(null)
    ) = TaskStateBootstrap(dao, planner, fixedClock)

    private fun userMessage(id: Long, text: String, sessionId: Long = 1L) = MessageEntity(
        id = id,
        sessionId = sessionId,
        role = ROLE_USER,
        content = text,
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = null,
        status = STATUS_OK,
        createdAt = 1L
    )

    private fun assistantMessage(id: Long, text: String, sessionId: Long = 1L) = MessageEntity(
        id = id,
        sessionId = sessionId,
        role = ROLE_ASSISTANT,
        content = text,
        toolCallsJson = null,
        toolCallId = null,
        name = null,
        model = null,
        status = STATUS_OK,
        createdAt = 1L
    )

    /** 一段必然触发建档的文本（shouldCreateTask 对长度 >= 50 直接放行）。 */
    private val longTask = "请把 app 模块里的 AgentRunner 按职责拆成多个文件，每组改完跑一次全量单测并提交"

    /** 一段必然不触发建档的闲聊（短且不含任何任务动词）。 */
    private val chitchat = "你好"

    // ---- 1. 建档条件 ----

    @Test
    fun `未启用任务状态层时不建档但仍给出锚点`() = runBlocking {
        val result = bootstrap(dao = null).bootstrap(longTask, listOf(userMessage(7, longTask)), 1L, settings, texts)

        assertNull("dao 为 null 表示不启用任务状态层，不得凭空造一条任务", result.taskState)
        assertEquals(
            "锚点是循环内的兜底，与建不建档无关；这里丢了会导致任务块没有目标",
            longTask,
            result.taskSeed
        )
    }

    @Test
    fun `闲聊不建档`() = runBlocking {
        val dao = GoldenTaskStateDao()
        val result = bootstrap(dao).bootstrap(chitchat, listOf(userMessage(7, chitchat)), 1L, settings, texts)

        assertNull("闲聊不建任务状态（允许误建，但不能把所有对话都变成任务）", result.taskState)
        assertTrue("闲聊不该在 tasks 表里留下任何行", dao.states.isEmpty())
    }

    @Test
    fun `新任务建档并回填自增 id 与种子消息`() = runBlocking {
        val dao = GoldenTaskStateDao()
        val history = listOf(userMessage(3, "上一轮"), assistantMessage(4, "好的"), userMessage(7, longTask))
        val result = bootstrap(dao).bootstrap(longTask, history, 1L, settings, texts)

        val state = result.taskState
        assertNotNull("长任务必须建档", state)
        assertEquals("新建任务一律从 RUNNING 起", TASK_RUNNING, state!!.status)
        assertEquals("任务目标就是锚点文本", result.taskSeed, state.goal)
        assertEquals("种子消息要指向本轮 user 消息，恢复会话时据此定位任务起点", 7L, state.seedMessageId)
        assertTrue("insert 必须回填 id，否则循环内 update checkpoint 会写丢", state.id != 0L)
        assertEquals(1, dao.states.size)
        assertEquals("时间戳必须来自注入的 clock，不能读系统时间（单测与回放要可复现）", 1_000L, state.createdAt)
        assertEquals(1_000L, state.updatedAt)
    }

    // ---- 2. 复用与收档 ----

    @Test
    fun `已有带步骤的活跃任务时复用不新建`() = runBlocking {
        val dao = GoldenTaskStateDao()
        val existing = TaskStateEntity(
            id = 42L,
            sessionId = 1L,
            goal = "旧目标",
            status = TASK_RUNNING,
            planJson = TaskStateBlock.encodeSteps(
                listOf(com.mobileagent.data.task.TaskStep(id = 1, desc = "第一步"))
            ),
            createdAt = 1L,
            updatedAt = 1L
        )
        dao.states.add(existing)

        // 1.24.6 收紧延续判定：带步骤的旧任务只在用户明确说「继续」这类续接指令时才复用；
        // 仅「有步骤」不再足以继承（新意图会接上旧计划，见下一条用例）。
        val result = bootstrap(dao).bootstrap("继续", listOf(userMessage(7, "继续")), 1L, settings, texts)

        assertEquals("已有步骤且用户说继续，必须复用", 42L, result.taskState?.id)
        assertEquals("复用不得产生新行", 1, dao.states.size)
        assertEquals(
            "复用路径不得把正在跑的任务标成 INTERRUPTED",
            TASK_RUNNING,
            dao.states.single().status
        )
    }

    @Test
    fun `目标相同的活跃任务复用不新建`() = runBlocking {
        val dao = GoldenTaskStateDao()
        val expectedSeed = taskSeedOf(longTask, null)
        dao.states.add(
            TaskStateEntity(
                id = 43L,
                sessionId = 1L,
                goal = expectedSeed,
                status = TASK_RUNNING,
                planJson = null,
                createdAt = 1L,
                updatedAt = 1L
            )
        )

        val result = bootstrap(dao).bootstrap(longTask, listOf(userMessage(7, longTask)), 1L, settings, texts)

        assertEquals("目标与本轮一致视为同一次任务的续跑，复用", 43L, result.taskState?.id)
        assertEquals(1, dao.states.size)
    }

    @Test
    fun `目标不同的活跃任务先收档再新建`() = runBlocking {
        val dao = GoldenTaskStateDao()
        dao.states.add(
            TaskStateEntity(
                id = 44L,
                sessionId = 1L,
                goal = "完全不同的旧任务目标，与本次意图无关",
                status = TASK_RUNNING,
                planJson = null,
                createdAt = 1L,
                updatedAt = 1L
            )
        )

        val result = bootstrap(dao).bootstrap(longTask, listOf(userMessage(7, longTask)), 1L, settings, texts)

        assertEquals("旧任务必须收档，否则同会话两条 RUNNING 会让状态块混流", 2, dao.states.size)
        val old = dao.states.first { it.id == 44L }
        assertEquals("旧任务收档成 INTERRUPTED，不是 COMPLETED（没做完）", TASK_INTERRUPTED, old.status)
        assertEquals("收档也要刷 updatedAt", 1_000L, old.updatedAt)
        val fresh = dao.states.first { it.id != 44L }
        assertEquals(TASK_RUNNING, fresh.status)
        assertEquals(result.taskSeed, fresh.goal)
        assertEquals("返回值必须是新建的那条", fresh.id, result.taskState?.id)
    }

    // ---- 3. 规划旁路 ----

    @Test
    fun `建档后无步骤时触发一次规划并写回 planJson`() = runBlocking {
        val dao = GoldenTaskStateDao()
        val planner = RecordingPlanner(listOf("  第一步  ", "第二步"))
        val result = bootstrap(dao, planner).bootstrap(longTask, listOf(userMessage(7, longTask)), 1L, settings, texts)

        assertEquals("新建且无步骤时必须规划一次", 1, planner.calls)
        assertEquals("规划入参就是任务目标", result.taskSeed, planner.lastGoal)
        val steps = TaskStateBlock.parseSteps(result.taskState?.planJson)
        assertEquals("规划出的步骤要写进 planJson", 2, steps.size)
        assertEquals("步骤描述要 trim（模型常带首尾空格）", "第一步", steps[0].desc)
        assertEquals("步骤 id 从 1 连续递增", 1, steps[0].id)
        assertEquals(2, steps[1].id)
        assertEquals("写回也要刷 updatedAt", 1_000L, dao.states.single().updatedAt)
    }

    @Test
    fun `已有步骤的任务不重新规划`() = runBlocking {
        val dao = GoldenTaskStateDao()
        dao.states.add(
            TaskStateEntity(
                id = 45L,
                sessionId = 1L,
                // 1.24.6 收紧延续判定后，复用只认「目标一致」或「用户说继续且旧任务有步骤」；
                // 这里要测的是「已复用的任务不再重规划」，所以目标必须与本轮一致。
                goal = longTask,
                status = TASK_RUNNING,
                planJson = TaskStateBlock.encodeSteps(
                    listOf(com.mobileagent.data.task.TaskStep(id = 1, desc = "已有步骤"))
                ),
                createdAt = 1L,
                updatedAt = 1L
            )
        )
        val planner = RecordingPlanner(listOf("新步骤"))

        bootstrap(dao, planner).bootstrap(longTask, listOf(userMessage(7, longTask)), 1L, settings, texts)

        assertEquals("已有步骤还重规划会覆盖用户/模型已经确认的计划", 0, planner.calls)
    }

    @Test
    fun `规划结果超过上限时只采纳前十二条`() = runBlocking {
        val dao = GoldenTaskStateDao()
        val tooMany = (1..20).map { "步骤 $it" }
        val result = bootstrap(dao, RecordingPlanner(tooMany))
            .bootstrap(longTask, listOf(userMessage(7, longTask)), 1L, settings, texts)

        val steps = TaskStateBlock.parseSteps(result.taskState?.planJson)
        assertEquals(
            "必须钳到 TaskPlanner.MAX_STEPS，否则巨型计划会吃满状态块预算",
            TaskPlanner.MAX_STEPS,
            steps.size
        )
        assertEquals("截断后 id 仍从 1 连续递增", TaskPlanner.MAX_STEPS, steps.last().id)
        assertEquals("保留的是前 N 条", "步骤 1", steps.first().desc)
    }

    // ---- 4. 失败安全 ----

    @Test
    fun `规划失败不影响建档`() = runBlocking {
        val dao = GoldenTaskStateDao()
        val planner = RecordingPlanner(null)

        val result = bootstrap(dao, planner).bootstrap(longTask, listOf(userMessage(7, longTask)), 1L, settings, texts)

        assertEquals("规划确实被尝试过", 1, planner.calls)
        assertNotNull("规划失败不能把任务也丢了", result.taskState)
        assertNull("没规划出来就保持 planJson 为空", result.taskState?.planJson)
        assertEquals("任务行必须已落库", 1, dao.states.size)
        assertEquals(TASK_RUNNING, dao.states.single().status)
    }

    // ---- 5. 锚点的续接语义 ----

    @Test
    fun `短续接指令把上文结论并入锚点`() = runBlocking {
        val dao = GoldenTaskStateDao()
        val priorConclusion = "已经拆到第三步，下一步该给 ContextAssembly 补测试。"
        val history = listOf(userMessage(3, "开始吧"), assistantMessage(4, priorConclusion), userMessage(7, "继续"))

        val result = bootstrap(dao).bootstrap("继续", history, 1L, settings, texts)

        assertTrue(
            "「继续」本身零信息，锚点必须带上文结论，否则模型读完仍不知道要做什么：${result.taskSeed}",
            result.taskSeed.contains("上文已确定的做法")
        )
        assertTrue(
            "上文结论的正文要进锚点",
            result.taskSeed.contains(priorConclusion)
        )
        assertTrue("本轮指令也要在锚点里", result.taskSeed.contains("继续"))
    }

    @Test
    fun `没有上文结论时锚点就是用户原文`() = runBlocking {
        val dao = GoldenTaskStateDao()
        val history = listOf(userMessage(7, "继续"))

        val result = bootstrap(dao).bootstrap("继续", history, 1L, settings, texts)

        assertEquals(
            "没有 assistant 正文可回溯时不得凭空拼前缀",
            "继续",
            result.taskSeed
        )
    }

    // ---- 6. 规划旁路的开关（P2 第 2 步）----

    @Test
    fun `规划开关关闭时建档后不规划也不写 planJson`() = runBlocking {
        val dao = GoldenTaskStateDao()
        val planner = RecordingPlanner(listOf("第一步", "第二步"))
        val offSettings = settings.copy(sidecarEnabled = mapOf("plan" to false))

        val result = bootstrap(dao, planner)
            .bootstrap(longTask, listOf(userMessage(7, longTask)), 1L, offSettings, texts)

        assertEquals(
            "规划旁路被关掉时一次都不该调模型（每次调用都是一次真实计费请求）",
            0,
            planner.calls
        )
        assertNotNull("关规划只该省下规划这次调用，建档本身不受影响", result.taskState)
        assertNull("关规划时 planJson 必须保持为空，不得留半截计划", result.taskState?.planJson)
        assertEquals("任务行仍要落库，后续轮次靠它续接", 1, dao.states.size)
        assertEquals(TASK_RUNNING, dao.states.single().status)
    }

    // ---- 7. 延续判定收紧（1.24.6）----

    /**
     * 情况一回归：旧任务仍挂 RUNNING 且带步骤，但本轮是**新意图**（不是「继续」这类续接指令）
     * ⇒ 不得继承旧计划，必须收档旧行再新建。
     *
     * 原判据是「有步骤 || 目标一致」，与 goal 无关，于是上一次 run 没正常收尾时，
     * 新意图的一轮会直接继承旧的调查计划，任务进度表反复显示旧步骤。
     */
    @Test
    fun `新意图不继承带步骤的旧活跃任务`() = runBlocking {
        val dao = GoldenTaskStateDao()
        dao.states.add(
            TaskStateEntity(
                id = 45L,
                sessionId = 1L,
                goal = "上一次没做完的调查任务",
                status = TASK_RUNNING,
                planJson = TaskStateBlock.encodeSteps(
                    listOf(com.mobileagent.data.task.TaskStep(id = 1, desc = "旧的调查步骤"))
                ),
                createdAt = 1L,
                updatedAt = 1L
            )
        )

        val result = bootstrap(dao).bootstrap(longTask, listOf(userMessage(7, longTask)), 1L, settings, texts)

        assertEquals("新意图必须新建任务，不得继承旧计划", 2, dao.states.size)
        assertEquals("旧任务要收档", TASK_INTERRUPTED, dao.states.first { it.id == 45L }.status)
        assertTrue("返回值必须是新建的那条", result.taskState?.id != 45L)
        assertEquals(TASK_RUNNING, result.taskState?.status)
    }

    /** 同一旧任务在用户明确说「继续」时仍须复用（收紧不得把正常续接一起关掉）。 */
    @Test
    fun `续接指令仍复用带步骤的旧活跃任务`() = runBlocking {
        val dao = GoldenTaskStateDao()
        dao.states.add(
            TaskStateEntity(
                id = 46L,
                sessionId = 1L,
                goal = "上一次没做完的调查任务",
                status = TASK_RUNNING,
                planJson = TaskStateBlock.encodeSteps(
                    listOf(com.mobileagent.data.task.TaskStep(id = 1, desc = "旧的调查步骤"))
                ),
                createdAt = 1L,
                updatedAt = 1L
            )
        )

        val result = bootstrap(dao).bootstrap("继续", listOf(userMessage(7, "继续")), 1L, settings, texts)

        assertEquals("续接必须复用原任务", 46L, result.taskState?.id)
        assertEquals("复用不得产生新行", 1, dao.states.size)
    }
}
