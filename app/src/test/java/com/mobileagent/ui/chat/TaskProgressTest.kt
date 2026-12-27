package com.mobileagent.ui.chat

import com.mobileagent.data.task.STEP_BLOCKED
import com.mobileagent.data.task.STEP_DONE
import com.mobileagent.data.task.STEP_FAILED
import com.mobileagent.data.task.STEP_IN_PROGRESS
import com.mobileagent.data.task.STEP_PENDING
import com.mobileagent.data.task.TaskStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TaskProgress] 的展示规则单测。
 *
 * 全部用确定的数据构造，不碰 DAO / Room / Compose——这些规则一旦跑偏，
 * 表现是「步骤条显示第 9/8 步」或「进度条永远停在第 1 步」，靠 UI 手测很难覆盖。
 */
class TaskProgressTest {

    private fun step(id: Int, status: String, desc: String = "step-$id") =
        TaskStep(id = id, desc = desc, status = status)

    private fun plan(vararg statuses: String): List<TaskStep> =
        statuses.mapIndexed { index, status -> step(index + 1, status) }

    // ---- 空列表 ----

    @Test
    fun emptyPlan_hasNeutralDefaults() {
        val steps = emptyList<TaskStep>()
        assertEquals(0, TaskProgress.focusIndex(steps))
        assertEquals(0, TaskProgress.currentOrdinal(steps))
        assertTrue(TaskProgress.window(steps).isEmpty())
        assertTrue(TaskProgress.isFinished(steps))
        assertEquals(0, TaskProgress.doneCount(steps))
    }

    // ---- 全 pending ----

    @Test
    fun allPending_startsAtFirstStepAndKeepsWindowBounded() {
        val steps = plan(*Array(10) { STEP_PENDING })
        assertEquals(0, TaskProgress.focusIndex(steps))
        assertEquals(1, TaskProgress.currentOrdinal(steps))
        assertFalse(TaskProgress.isFinished(steps))
        assertEquals(0, TaskProgress.doneCount(steps))
        val window = TaskProgress.window(steps)
        assertTrue("window 不能为空", window.isNotEmpty())
        assertTrue(
            "window 长度不能超过 VISIBLE_WINDOW，实际 ${window.size}",
            window.size <= TaskProgress.VISIBLE_WINDOW
        )
        assertEquals(1, window.first().id)
    }

    // ---- 中间第 3 步 in_progress ----

    @Test
    fun middleInProgress_focusesThatStep() {
        val steps = plan(STEP_DONE, STEP_DONE, STEP_IN_PROGRESS, STEP_PENDING, STEP_PENDING)
        assertEquals(2, TaskProgress.focusIndex(steps))
        assertEquals(3, TaskProgress.currentOrdinal(steps))
        assertEquals(2, TaskProgress.doneCount(steps))
        assertFalse(TaskProgress.isFinished(steps))
        val window = TaskProgress.window(steps)
        assertEquals("窗口首项应是当前进行中的那一步", 3, window.first().id)
        assertEquals(STEP_IN_PROGRESS, window.first().status)
    }

    @Test
    fun inProgressBeatsDoneCount_whenEarlierStepsSkipped() {
        // 第 1 步 done、第 2 步 failed（跳过）、第 3 步 in_progress：
        // 文案跟 in_progress 的真实位置走，而不是「已完成数 + 1」。
        val steps = plan(STEP_DONE, STEP_FAILED, STEP_IN_PROGRESS, STEP_PENDING)
        assertEquals(2, TaskProgress.focusIndex(steps))
        assertEquals(3, TaskProgress.currentOrdinal(steps))
        assertEquals(1, TaskProgress.doneCount(steps))
    }

    // ---- 全部 done ----

    @Test
    fun allDone_isFinishedAndOrdinalIsLastStep() {
        val steps = plan(STEP_DONE, STEP_DONE, STEP_DONE, STEP_DONE)
        assertTrue(TaskProgress.isFinished(steps))
        assertEquals(4, TaskProgress.doneCount(steps))
        assertEquals(steps.size, TaskProgress.currentOrdinal(steps))
        // 没有未完成步骤可列：窗口为空，focus 落在列表尾之后一位
        assertTrue(TaskProgress.window(steps).isEmpty())
        assertEquals(steps.size, TaskProgress.focusIndex(steps))
    }

    // ---- failed / blocked ----

    @Test
    fun failedAndBlocked_notCountedAsDoneButStillUnfinished() {
        val steps = plan(STEP_DONE, STEP_FAILED, STEP_BLOCKED, STEP_PENDING)
        assertEquals("failed/blocked 不能算进 doneCount", 1, TaskProgress.doneCount(steps))
        assertFalse("还有没跑完的步骤，不算收尾", TaskProgress.isFinished(steps))
        // 焦点落在首个非 done 的步骤（第 2 步 failed）
        assertEquals(1, TaskProgress.focusIndex(steps))
        assertEquals(2, TaskProgress.currentOrdinal(steps))
        val window = TaskProgress.window(steps)
        assertEquals(2, window.first().id)
        assertEquals(STEP_FAILED, window.first().status)
    }

    @Test
    fun onlyFailedAndBlocked_isNotFinished() {
        val steps = plan(STEP_FAILED, STEP_BLOCKED)
        assertEquals(0, TaskProgress.doneCount(steps))
        assertFalse(TaskProgress.isFinished(steps))
        assertEquals(1, TaskProgress.currentOrdinal(steps))
    }

    // ---- window 边界 ----

    @Test
    fun longPlan_windowDoesNotOverflowTail() {
        val steps = (1..15).map { index ->
            step(index, if (index < 15) STEP_DONE else STEP_IN_PROGRESS)
        }
        assertEquals(14, TaskProgress.focusIndex(steps))
        assertEquals(15, TaskProgress.currentOrdinal(steps))
        val window = TaskProgress.window(steps)
        assertEquals("末尾只剩一步，窗口不该越界", 1, window.size)
        assertEquals(15, window.last().id)
        assertTrue(window.size <= steps.size)
    }

    @Test
    fun longPlan_midWindowIsCappedAtVisibleWindow() {
        val steps = (1..15).map { index ->
            step(index, if (index < 5) STEP_DONE else STEP_PENDING)
        }
        val window = TaskProgress.window(steps)
        assertEquals(TaskProgress.VISIBLE_WINDOW, window.size)
        assertEquals(5, window.first().id)
        assertEquals(8, window.last().id)
    }

    @Test
    fun windowSkipsDoneStepsInsideSlice() {
        // focus 之后夹了一个 done（局部回写会导致这种形状）：不进窗口，避免与计数重复
        val steps = plan(STEP_IN_PROGRESS, STEP_DONE, STEP_PENDING)
        val window = TaskProgress.window(steps)
        assertEquals(2, window.size)
        assertEquals(listOf(1, 3), window.map { it.id })
    }

    @Test
    fun shortPlan_windowStartsAtInProgressStep() {
        // 焦点按 in_progress 定位（哪怕前面还有 pending）：窗口从当前步往后开，不往回取
        val steps = plan(STEP_PENDING, STEP_IN_PROGRESS)
        val window = TaskProgress.window(steps)
        assertEquals(1, window.size)
        assertEquals(2, window.first().id)
        assertEquals(STEP_IN_PROGRESS, window.first().status)
        assertEquals(2, TaskProgress.currentOrdinal(steps))
    }

    @Test
    fun singlePendingStep_windowHoldsIt() {
        val steps = listOf(step(1, STEP_PENDING))
        assertEquals(1, TaskProgress.currentOrdinal(steps))
        assertEquals(1, TaskProgress.window(steps).size)
        assertFalse(TaskProgress.isFinished(steps))
    }

    // ---- 状态判定不依赖 id 顺序以外的信息 ----

    @Test
    fun unknownStatus_treatedAsUnfinishedAndShown() {
        val steps = listOf(step(1, STEP_DONE), step(2, "queued"), step(3, STEP_PENDING))
        assertEquals(1, TaskProgress.doneCount(steps))
        assertFalse(TaskProgress.isFinished(steps))
        assertEquals(2, TaskProgress.currentOrdinal(steps))
        assertEquals(listOf(2, 3), TaskProgress.window(steps).map { it.id })
    }
}
