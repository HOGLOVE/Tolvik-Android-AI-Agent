package com.mobileagent.ui.chat

import com.mobileagent.data.task.STEP_DONE
import com.mobileagent.data.task.STEP_IN_PROGRESS
import com.mobileagent.data.task.STEP_PENDING
import com.mobileagent.data.task.TaskStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 通知正文拼装（1.21.8 / O3）。
 *
 * 只测纯函数 [ChatProgressNotifier.formatProgressBody]：真的去 notify 需要 Robolectric/真机，
 * 本版不引入。正文是最容易退化的一环（空工具名漏出「· 」、长工具名挤掉轮次），
 * 抽出来单测即可覆盖。
 *
 * 1.23.80 追加：进度分母改「步骤数」后，[ChatProgressNotifier.ProgressThrottle] 与
 * [TaskProgress.currentOrdinal] 的口径是新的退化高发点，同样只走纯逻辑断言。
 */
class ChatProgressNotifierTest {

    @Test
    fun `没有工具时只有轮次`() {
        assertEquals("第 2/8 轮", ChatProgressNotifier.formatProgressBody("第 2/8 轮", null))
    }

    @Test
    fun `有工具时轮次在前工具名在后`() {
        assertEquals(
            "第 2/8 轮 · read_file",
            ChatProgressNotifier.formatProgressBody("第 2/8 轮", "read_file")
        )
    }

    @Test
    fun `空串与纯空白的工具名不产生悬空分隔符`() {
        assertEquals("第 3/8 轮", ChatProgressNotifier.formatProgressBody("第 3/8 轮", ""))
        assertEquals("第 3/8 轮", ChatProgressNotifier.formatProgressBody("第 3/8 轮", "   "))
    }

    @Test
    fun `工具名两端空白被去掉`() {
        assertEquals(
            "第 1/4 轮 · search",
            ChatProgressNotifier.formatProgressBody("第 1/4 轮", "  search \n")
        )
    }

    @Test
    fun `恰好等于上限的工具名不截断`() {
        val name = "a".repeat(24)
        val body = ChatProgressNotifier.formatProgressBody("第 1/2 轮", name)
        assertEquals("第 1/2 轮 · $name", body)
        assertTrue(!body.contains("…"))
    }

    @Test
    fun `超过上限的工具名截断并加省略号`() {
        val name = "mcp__very_long_tool_name_here"
        assertEquals(true, name.length > 24)
        assertEquals(
            "第 1/2 轮 · ${name.take(24)}…",
            ChatProgressNotifier.formatProgressBody("第 1/2 轮", name)
        )
    }

    /** 回归：maxRounds = 0 是「不限轮」的合法取值，不能因此写出「第 1/0 轮」。 */
    @Test
    fun `轮次上限为不限时只算序号`() {
        assertEquals(
            ChatProgressNotifier.RoundLabelKind.UNBOUNDED,
            ChatProgressNotifier.roundLabelKind(round = 1, maxRounds = 0)
        )
        assertEquals(
            ChatProgressNotifier.RoundLabelKind.UNBOUNDED,
            ChatProgressNotifier.roundLabelKind(round = 3, maxRounds = -1)
        )
    }

    @Test
    fun `有上限时算完整分式`() {
        assertEquals(
            ChatProgressNotifier.RoundLabelKind.BOUNDED,
            ChatProgressNotifier.roundLabelKind(round = 2, maxRounds = 8)
        )
    }

    @Test
    fun `轮次未开始时不写轮次`() {
        assertEquals(
            ChatProgressNotifier.RoundLabelKind.NONE,
            ChatProgressNotifier.roundLabelKind(round = 0, maxRounds = 8)
        )
    }

    @Test
    fun `只有工具名时不留悬空分隔符`() {
        assertEquals("read_file", ChatProgressNotifier.formatProgressBody("", "read_file"))
        assertEquals("", ChatProgressNotifier.formatProgressBody("", null))
        assertEquals("", ChatProgressNotifier.formatProgressBody("   ", "  "))
    }

    // ------------------------------------------------------------ 节流（1.23.80 步骤进度）

    /**
     * 同 key 连发第二次必须被吞：通知内容只由 key 决定，key 相同就是一条像素级相同的通知。
     */
    @Test
    fun `同 key 连发第二次被拒`() {
        val throttle = ChatProgressNotifier.ProgressThrottle(minIntervalMs = 300L)
        assertTrue(throttle.allow("2/3|running", 0L))
        assertFalse(throttle.allow("2/3|running", 1_000L))
    }

    /** 间隔足够：换了 key 且已过窗口，应该放行。 */
    @Test
    fun `不同 key 间隔足够时放行`() {
        val throttle = ChatProgressNotifier.ProgressThrottle(minIntervalMs = 300L)
        assertTrue(throttle.allow("1/3|running", 0L))
        assertTrue(throttle.allow("2/3|running", 300L))
    }

    /**
     * 间隔不足：被拒时**不**更新 last，否则连发的中间态会不断把窗口往后推，
     * 最后一条反而更晚出——这里断言 lastAllowedAt 没被推进。
     */
    @Test
    fun `不同 key 间隔不足时被拒且不推进窗口`() {
        val throttle = ChatProgressNotifier.ProgressThrottle(minIntervalMs = 300L)
        assertTrue(throttle.allow("1/3|running", 0L))
        assertFalse(throttle.allow("2/3|running", 100L))
        assertEquals(0L, throttle.lastAllowedAt)
        // 窗口从上次「放行」起算，而不是从被拒那次：299ms 仍不够
        assertFalse(throttle.allow("2/3|running", 299L))
        assertTrue(throttle.allow("2/3|running", 300L))
    }

    /** reset() 后同一个 key 也要能再次放行（会话切换后重新计数）。 */
    @Test
    fun `reset 后可再次放行`() {
        val throttle = ChatProgressNotifier.ProgressThrottle(minIntervalMs = 300L)
        assertTrue(throttle.allow("2/3|running", 0L))
        assertFalse(throttle.allow("2/3|running", 1_000L))
        throttle.reset()
        assertTrue(throttle.allow("2/3|running", 1_001L))
    }

    // ------------------------------------------------------------ 步骤分母

    private fun step(id: Int, status: String) = TaskStep(id = id, desc = "步骤 $id", status = status)

    /**
     * 分母是步骤数而不是轮次：3 步（1 done + 1 in_progress + 1 pending）时分子取 in_progress 的位置 = 2。
     * 换 round 数字不影响这两个值——这正是本次改动要保证的口径。
     */
    @Test
    fun `步骤进度的分母是步骤数不随轮次变化`() {
        val steps = listOf(
            step(1, STEP_DONE),
            step(2, STEP_IN_PROGRESS),
            step(3, STEP_PENDING)
        )
        assertEquals(3, steps.size)
        assertEquals(2, TaskProgress.currentOrdinal(steps))

        // 同一份步骤，round 从 1 换到 7（含跨过常见上限）都不该改变分子分母
        listOf(1, 2, 7, 20).forEach { round ->
            assertEquals(3, steps.size)
            assertEquals(2, TaskProgress.currentOrdinal(steps))
            // key 只由步骤与状态拼成，轮次根本不参与——从侧面锁住「分母不跟轮次走」
            assertEquals("2/3|running", ChatProgressNotifier.showKey(round, steps, "running"))
        }
    }

    /** 终态打满：全 done 时 currentOrdinal == size，结束摘要的进度条才画得满。 */
    @Test
    fun `全 done 时 currentOrdinal 等于步骤总数`() {
        val steps = listOf(
            step(1, STEP_DONE),
            step(2, STEP_DONE),
            step(3, STEP_DONE)
        )
        assertEquals(steps.size, TaskProgress.currentOrdinal(steps))
    }

    /** 步骤与轮次两条 key 空间不重叠，避免「步骤清空退回轮次」被当成无变化吞掉。 */
    @Test
    fun `步骤 key 与轮次 key 不会相同`() {
        val steps = listOf(step(1, STEP_IN_PROGRESS), step(2, STEP_PENDING))
        val stepKey = ChatProgressNotifier.showKey(round = 1, steps = steps, status = "running")
        val roundKey = ChatProgressNotifier.showKey(round = 1, steps = emptyList(), status = "running")
        assertNotEquals(stepKey, roundKey)
        assertTrue(roundKey.startsWith("round:"))
    }
}
