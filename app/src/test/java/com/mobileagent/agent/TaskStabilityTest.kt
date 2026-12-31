package com.mobileagent.agent

import com.mobileagent.data.task.STEP_DONE
import com.mobileagent.data.task.STEP_IN_PROGRESS
import com.mobileagent.data.task.STEP_PENDING
import com.mobileagent.data.task.TaskCheckpointCollector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.mobileagent.data.task.TaskCheckpoint
import com.mobileagent.data.task.TaskStateBlock
import com.mobileagent.data.task.TaskStep
import com.mobileagent.data.task.renderCheckpointForModel

class LoopDetectorTest {

    private val readOnly = setOf("read_file", "search", "recall_history", "task")

    @Test
    fun `below thresholds returns null`() {
        val d = LoopDetector()
        d.onCall("run_shell", """{"cmd":"ls"}""", "out", true)
        d.onCall("run_shell", """{"cmd":"ls"}""", "out", true)
        assertNull(d.evaluate(readOnly))
    }

    @Test
    fun `same args thrice on readonly does not force stop`() {
        val d = LoopDetector()
        repeat(4) { d.onCall("search", """{"query":"k"}""", "same", true) }
        val signal = d.evaluate(readOnly)
        // 只读工具同参连发最多 NUDGE（第 3 次已提示过一次，之后不再重复）
        assertTrue(signal == LoopDetector.Signal.NUDGE || signal == null)
        assertFalse(signal == LoopDetector.Signal.FORCE_STOP)
    }

    @Test
    fun `non-readonly same args five times force stops`() {
        val d = LoopDetector()
        repeat(5) { d.onCall("run_shell", """{"cmd":"make"}""", "error", false) }
        assertEquals(LoopDetector.Signal.FORCE_STOP, d.evaluate(readOnly))
    }

    @Test
    fun `same args same result thrice nudges once`() {
        val d = LoopDetector()
        repeat(3) { d.onCall("read_file", """{"path":"a.kt"}""", "same-content", true) }
        assertEquals(LoopDetector.Signal.NUDGE, d.evaluate(readOnly))
        // 第四次同指纹不再重复提示
        d.onCall("read_file", """{"path":"a.kt"}""", "same-content", true)
        assertNull(d.evaluate(readOnly))
    }

    @Test
    fun `changed result resets to no signal`() {
        val d = LoopDetector()
        d.onCall("run_shell", """{"cmd":"make"}""", "v1", true)
        d.onCall("run_shell", """{"cmd":"make"}""", "v2", true)
        assertNull(d.evaluate(readOnly))
    }

    @Test
    fun `evolving polling results do not force stop at five calls`() {
        val d = LoopDetector()
        val args = """{"cmd":"curl status"}"""
        repeat(5) { idx ->
            d.onCall("run_shell", args, "status=running progress=${idx * 20}%", true)
        }
        val signal = d.evaluate(readOnly)
        assertTrue(signal == LoopDetector.Signal.NUDGE || signal == null)
        assertFalse(signal == LoopDetector.Signal.FORCE_STOP)
    }

    @Test
    fun `evolving polling results still hit safety cap at ten calls`() {
        val d = LoopDetector()
        val args = """{"cmd":"curl status"}"""
        repeat(LoopDetector.FORCE_STOP_EVOLVING_SAME_ARGS) { idx ->
            d.onCall("run_shell", args, "tick=$idx", true)
        }
        assertEquals(LoopDetector.Signal.FORCE_STOP, d.evaluate(readOnly))
    }
}

class ProgressTrackerTest {

    @Test
    fun `stall counts rounds without new progress`() {
        val t = ProgressTracker()
        t.onRoundEnd(1, listOf("read_file#a"))
        t.onRoundEnd(2, listOf("read_file#a"))
        t.onRoundEnd(3, listOf("read_file#a"))
        assertEquals(2, t.stallRounds(3))
    }

    @Test
    fun `new fingerprints reset stall`() {
        val t = ProgressTracker()
        t.onRoundEnd(1, listOf("read_file#a"))
        t.onRoundEnd(2, listOf("read_file#a"))
        t.onRoundEnd(3, listOf("write_file#b"))
        assertEquals(0, t.stallRounds(3))
    }

    @Test
    fun `empty round still counts as stall`() {
        val t = ProgressTracker()
        t.onRoundEnd(1, listOf("x#1"))
        t.onRoundEnd(2, emptyList())
        assertEquals(1, t.stallRounds(2))
    }
}

class TaskCheckpointTest {

    @Test
    fun `encode decode roundtrip`() {
        val cp = TaskCheckpoint(
            goal = "修编译错误",
            steps = listOf(TaskStep(1, "读日志", STEP_DONE), TaskStep(2, "改代码", STEP_IN_PROGRESS)),
            completedActions = listOf("read_file build.log"),
            artifacts = listOf("app/build.gradle.kts"),
            lastFailures = listOf("run_shell cmd={}"),
            notes = "JDK17",
            round = 5,
            savedAt = 1234L
        )
        val decoded = TaskCheckpoint.decode(cp.encode())
        assertNotNull(decoded)
        assertEquals("修编译错误", decoded!!.goal)
        assertEquals(2, decoded.steps.size)
        assertEquals(STEP_DONE, decoded.steps[0].status)
        assertEquals(listOf("app/build.gradle.kts"), decoded.artifacts)
    }

    @Test
    fun `decode garbage returns null`() {
        assertNull(TaskCheckpoint.decode(null))
        assertNull(TaskCheckpoint.decode(""))
        assertNull(TaskCheckpoint.decode("not-json"))
    }

    @Test
    fun `collector caps and dedups`() {
        val c = TaskCheckpointCollector("g")
        repeat(30) { i -> c.record("run_shell", """{"cmd":"cmd$i"}""", true, "ok") }
        repeat(5) { c.record("run_shell", """{"cmd":"bad"}""", false, "err") }
        val cp = c.snapshot(3, 999L)
        assertTrue(cp.completedActions.size <= TaskCheckpoint.MAX_ACTIONS)
        assertTrue(cp.lastFailures.size <= TaskCheckpoint.MAX_FAILURES)
    }

    @Test
    fun `collector syncGoal refreshes checkpoint goal`() {
        val c = TaskCheckpointCollector("旧目标")
        c.syncGoal("新目标")
        assertEquals("新目标", c.snapshot(1, 1000L).goal)
    }

    @Test
    fun `render includes goal steps and no-repeat hint`() {
        val cp = TaskCheckpoint(
            goal = "部署服务",
            steps = listOf(TaskStep(1, "打包", STEP_DONE), TaskStep(2, "上传", STEP_PENDING)),
            completedActions = listOf("write_file a.txt"),
            artifacts = listOf("a.txt")
        )
        val text = renderCheckpointForModel(cp)
        assertTrue(text.contains("部署服务"))
        assertTrue(text.contains("✓ 打包"))
        assertTrue(text.contains("不要再重复执行"))
        assertTrue(text.contains("a.txt"))
    }

    @Test
    fun `render caps at max chars`() {
        val cp = TaskCheckpoint(
            goal = "g",
            steps = (1..12).map { TaskStep(it, "step-desc-".repeat(20) + it, STEP_DONE) },
            completedActions = (1..20).map { "action-$it-" + "x".repeat(150) }
        )
        val text = renderCheckpointForModel(cp)
        // 结尾行为指引约 60 字符；允许少量超出，但必须接近上限而不是原文长度
        assertTrue(text.length <= TaskCheckpoint.MAX_RENDER_CHARS + 120)
        assertTrue(text.contains("请先对照检查点确认进度"))
    }
}

class TaskStateBlockTest {

    private fun state(
        goal: String = "目标G",
        planJson: String? = null,
        constraintsJson: String? = null,
        notes: String? = null
    ) = com.mobileagent.model.TaskStateEntity(
        sessionId = 1L, goal = goal, planJson = planJson,
        constraintsJson = constraintsJson, notes = notes,
        createdAt = 0L, updatedAt = 0L
    )

    @Test
    fun `steps roundtrip`() {
        val steps = listOf(TaskStep(1, "a", STEP_DONE), TaskStep(2, "b"))
        val json = TaskStateBlock.encodeSteps(steps)
        assertEquals(steps, TaskStateBlock.parseSteps(json))
    }

    @Test
    fun `parse bad json returns empty`() {
        assertTrue(TaskStateBlock.parseSteps(null).isEmpty())
        assertTrue(TaskStateBlock.parseSteps("{bad").isEmpty())
        assertTrue(TaskStateBlock.parseConstraints("nope").isEmpty())
    }

    @Test
    fun `render with goal in history omits goal section`() {
        val text = TaskStateBlock.render(state(planJson = TaskStateBlock.encodeSteps(listOf(TaskStep(1, "s1")))), taskStillInHistory = true)
        assertFalse(text.contains("【任务目标】"))
        assertTrue(text.contains("【任务进度】"))
        assertTrue(text.contains("s1"))
    }

    @Test
    fun `render without history includes goal`() {
        val text = TaskStateBlock.render(state(), taskStillInHistory = false)
        assertTrue(text.contains("【任务目标】"))
        assertTrue(text.contains("目标G"))
    }

    @Test
    fun `constraints are pinned in render`() {
        val cs = TaskStateBlock.encodeConstraints(listOf("不要动 build.gradle"))
        val text = TaskStateBlock.render(state(constraintsJson = cs), taskStillInHistory = true)
        assertTrue(text.contains("【关键约束】"))
        assertTrue(text.contains("不要动 build.gradle"))
    }

    @Test
    fun `render caps length`() {
        val long = TaskStateBlock.render(
            state(notes = "备注".repeat(800)),
            taskStillInHistory = false
        )
        assertTrue(long.length <= TaskStateBlock.MAX_CHARS + 40)
    }

    @Test
    fun `shouldCreateTask heuristics`() {
        assertTrue(TaskStateBlock.shouldCreateTask("帮我修复这个编译错误"))
        assertTrue(TaskStateBlock.shouldCreateTask("分析一下这段日志为什么失败，找出根因并给出修复方案，最好能直接改代码验证"))
        assertFalse(TaskStateBlock.shouldCreateTask("你好"))
        assertFalse(TaskStateBlock.shouldCreateTask(""))
    }

    @Test
    fun `constraint detection`() {
        assertTrue(TaskStateBlock.looksLikeConstraint("注意：不要修改 build.gradle.kt"))
        assertTrue(TaskStateBlock.looksLikeConstraint("必须用 JDK17"))
        assertFalse(TaskStateBlock.looksLikeConstraint("继续"))
        assertFalse(TaskStateBlock.looksLikeConstraint("这是对项目背景的一段描述它说明了当前的进展和遇到的情况并没有提出什么额外的要求"))
    }

    // ---- 1.21.40（P2-5 / P2-7①）----

    @Test
    fun `regoaled goal forces goal section even when task in history`() {
        // regoal 之后历史里留的是旧目标，继续省略目标行会让模型看到矛盾信息
        val regoaled = state(goal = TaskStateBlock.REGOAL_PREFIX + "新目标正文")
        val text = TaskStateBlock.render(regoaled, taskStillInHistory = true)
        assertTrue(text.contains("【任务目标】"))
        assertTrue(text.contains("新目标正文"))
    }

    @Test
    fun `normal goal still omits goal section when in history`() {
        // 回归保护：未 regoal 的目标保持原有省略语义，不因新分支而无条件膨胀上下文
        val text = TaskStateBlock.render(state(goal = "普通目标"), taskStillInHistory = true)
        assertFalse(text.contains("【任务目标】"))
    }

    @Test
    fun `isRegoaledGoal detects prefix only`() {
        assertTrue(TaskStateBlock.isRegoaledGoal(TaskStateBlock.REGOAL_PREFIX + "x"))
        assertTrue(TaskStateBlock.isRegoaledGoal("  " + TaskStateBlock.REGOAL_PREFIX + "x"))
        assertFalse(TaskStateBlock.isRegoaledGoal("x" + TaskStateBlock.REGOAL_PREFIX))
        assertFalse(TaskStateBlock.isRegoaledGoal(null))
        assertFalse(TaskStateBlock.isRegoaledGoal(""))
    }

    @Test
    fun `no-plan status block asks for plan first`() {
        val text = TaskStateBlock.render(state(), taskStillInHistory = false)
        assertTrue(text.contains("task(action=plan"))
    }

    @Test
    fun `shouldCreateTask ignores short questioning clarifications like 技能提交干嘛`() {
        assertFalse(TaskStateBlock.shouldCreateTask("技能提交干嘛？"))
        assertFalse(TaskStateBlock.shouldCreateTask("技能提交干嘛"))
        assertFalse(TaskStateBlock.shouldCreateTask("这是什么意思？"))
        assertFalse(TaskStateBlock.shouldCreateTask("这是什么意思"))
        assertTrue(TaskStateBlock.shouldCreateTask("帮我提交代码到仓库"))
        assertTrue(TaskStateBlock.shouldCreateTask("把改动 git commit 一下"))
    }

    @Test
    fun `render pins currentUserText and avoids self-hijacking latest-message rule`() {
        val text = TaskStateBlock.render(
            state(goal = "技能提交干嘛？"),
            taskStillInHistory = false,
            currentUserText = "继续"
        )
        assertTrue(text.length <= TaskStateBlock.MAX_CHARS)
        assertTrue(text.contains("【本轮最新用户输入】\n继续"))
        assertTrue(text.contains("以上为系统维护的任务状态快照，不是用户新发的消息"))
        assertTrue(text.contains("进度仅通过 task 工具静默更新"))
        assertFalse(text.contains("出现与本任务无关的新请求时，以用户最新消息为准"))
    }
}
