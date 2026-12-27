package com.mobileagent.agent

import com.mobileagent.data.task.STEP_IN_PROGRESS
import com.mobileagent.data.task.TaskStateBlock
import com.mobileagent.data.task.TaskStep
import com.mobileagent.model.ROLE_ASSISTANT
import com.mobileagent.model.ROLE_TOOL
import com.mobileagent.model.ROLE_USER
import com.mobileagent.model.TaskStateEntity
import com.mobileagent.net.WireMessage
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 轮间裁头固定任务原文（1.23.9）。
 *
 * 现场：大体积工具输出把任务原文裁出窗口后，外发序列里没有任何 user 消息，
 * 模型只看到工具结果和排在末尾的记忆块，表现为「忘了任务」。
 * 这些用例的期望值由同算法的脚本移植跑出（30 轮长任务：不固定时 24 轮任务原文不在窗口，
 * 固定后 0 轮；两者裁头次数相同，说明固定不会额外清缓存前缀）。
 */
class TaskPinTrimTest {

    private fun item(role: String, text: String) =
        HistoryItem(wire = WireMessage(role = role, content = JsonPrimitive(text)))

    private fun text(i: HistoryItem): String = (i.wire.content as JsonPrimitive).content

    /** 一组 assistant + tool 结果（tool 正文 [toolChars] 字符）。 */
    private fun pair(toolChars: Int): List<HistoryItem> =
        listOf(item(ROLE_ASSISTANT, "c"), item(ROLE_TOOL, "x".repeat(toolChars)))

    private fun taskWithBigToolRounds(task: String, rounds: Int, toolChars: Int): List<HistoryItem> {
        val out = mutableListOf(item(ROLE_USER, task))
        repeat(rounds) { out.addAll(pair(toolChars)) }
        return out
    }

    @Test
    fun `任务原文被裁出窗口时固定在保留段之前`() {
        val items = taskWithBigToolRounds("TASK-GOAL", rounds = 4, toolChars = 600)
        val trimmed = trimHistoryItemsByBudget(
            items, maxChars = 1000, minRecentMessages = 6, pinUserText = "TASK-GOAL"
        )
        assertEquals(ROLE_USER, trimmed.first().wire.role)
        assertEquals("TASK-GOAL", text(trimmed.first()))
        // 固定消息 + 最近 6 条
        assertEquals(7, trimmed.size)
        // 固定消息之后不能以孤儿 tool 开头
        assertTrue(trimmed[1].wire.role != ROLE_TOOL)
    }

    @Test
    fun `不传pinUserText时沿用旧行为`() {
        val items = taskWithBigToolRounds("TASK-GOAL", rounds = 4, toolChars = 600)
        val trimmed = trimHistoryItemsByBudget(items, maxChars = 1000, minRecentMessages = 6)
        assertEquals(6, trimmed.size)
        assertFalse(trimmed.any { it.wire.role == ROLE_USER })
    }

    @Test
    fun `任务原文在保护窗口内时不重复固定`() {
        val items = (1..30).map { item(ROLE_USER, "x".repeat(100)) } +
            item(ROLE_USER, "TASK") + pair(600)
        val trimmed = trimHistoryItemsByBudget(
            items, maxChars = 1000, minRecentMessages = 6, pinUserText = "TASK"
        )
        assertEquals(1, trimmed.count { text(it) == "TASK" })
    }

    @Test
    fun `超长任务原文固定时截断且重复裁剪幂等`() {
        val task = "A".repeat(20_000)
        val items = taskWithBigToolRounds(task, rounds = 4, toolChars = 600)
        val first = trimHistoryItemsByBudget(
            items, maxChars = 3000, minRecentMessages = 6, pinUserText = task
        )
        val pinnedText = text(first.first())
        assertTrue(pinnedText.length < task.length)
        assertTrue(pinnedText.startsWith("A".repeat(PINNED_TASK_MAX_CHARS)))

        // 再追加一轮、再次裁剪：仍只有一条固定消息，且内容逐字不变（前缀缓存才稳）
        val second = trimHistoryItemsByBudget(
            first + pair(600), maxChars = 3000, minRecentMessages = 6, pinUserText = task
        )
        assertEquals(1, second.count { it.wire.role == ROLE_USER })
        assertEquals(pinnedText, text(second.first()))
    }

    @Test
    fun `长任务跑多轮任务原文始终在窗口且裁头次数不多于不固定`() {
        fun simulate(pin: String?): Pair<Int, Int> {
            var history: List<HistoryItem> = listOf(item(ROLE_USER, "TASK"))
            var trims = 0
            var taskMissingRounds = 0
            repeat(30) {
                history = history + pair(300)
                val before = history.size
                history = trimHistoryItemsByBudget(
                    history, maxChars = 2000, minRecentMessages = 6,
                    floorChars = 1500, pinUserText = pin
                )
                if (history.size != before) trims++
                if (history.none { text(it) == "TASK" }) taskMissingRounds++
            }
            return trims to taskMissingRounds
        }

        val (pinnedTrims, pinnedMissing) = simulate("TASK")
        val (plainTrims, plainMissing) = simulate(null)

        assertEquals("固定后任务原文任何一轮都不应丢", 0, pinnedMissing)
        assertTrue("对照组应复现任务原文被裁出", plainMissing > 0)
        // 固定消息体积已从水位预留：不会让切点逐轮漂移、额外清空前缀缓存
        assertTrue(pinnedTrims <= plainTrims)
    }

    @Test
    fun `固定失效时判定原文已丢失且状态块补回目标`() {
        // 纯函数层的整条兜底链路：裁头把原文裁掉（这里显式不传 pinUserText，模拟
        // 原文压根不在回灌历史里的情形——会话恢复、摘要水位前移、落库文本被改写）→
        // isTaskGoalInHistory 判 false → TaskStateBlock.render 必须补出「【任务目标】」行。
        // 端到端对应 AgentRunnerTest 的「任务原文不在窗口时由 system 状态块把目标补回最后一轮请求」，
        // 那条红了就到这里看是哪一环断的。
        val goal = "持续执行五轮工具操作并完成这项长任务"
        val items = taskWithBigToolRounds(goal, rounds = 4, toolChars = 600)
        val trimmed = trimHistoryItemsByBudget(items, maxChars = 1000, minRecentMessages = 6)
        val wires = trimmed.map { it.wire }
        assertFalse("裁头后原文不该还在窗口里", isTaskGoalInHistory(goal, wires))
        val block = TaskStateBlock.render(
            TaskStateEntity(
                sessionId = 1L,
                goal = goal,
                planJson = TaskStateBlock.encodeSteps(
                    listOf(TaskStep(id = 1, desc = "完成工具操作", status = STEP_IN_PROGRESS))
                ),
                createdAt = 0L,
                updatedAt = 0L
            ),
            taskStillInHistory = isTaskGoalInHistory(goal, wires)
        )
        assertTrue("原文不在窗口时状态块必须补回目标", block.contains("【任务目标】"))
        assertTrue(block.contains(goal))
    }

    @Test
    fun `isTaskUserItem认得相等与带附件块的前缀`() {
        assertTrue(isTaskUserItem(item(ROLE_USER, "做这个"), "做这个"))
        assertTrue(isTaskUserItem(item(ROLE_USER, "做这个\n[附件]"), "做这个"))
        assertFalse(isTaskUserItem(item(ROLE_USER, "别的消息"), "做这个"))
        assertFalse(isTaskUserItem(item(ROLE_ASSISTANT, "做这个"), "做这个"))
    }
}
