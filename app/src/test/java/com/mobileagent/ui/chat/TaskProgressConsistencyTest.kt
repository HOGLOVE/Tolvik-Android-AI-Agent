package com.mobileagent.ui.chat

import com.mobileagent.data.task.STEP_BLOCKED
import com.mobileagent.data.task.STEP_DONE
import com.mobileagent.data.task.STEP_FAILED
import com.mobileagent.data.task.STEP_IN_PROGRESS
import com.mobileagent.data.task.STEP_PENDING
import com.mobileagent.data.task.TaskStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「任务进度展示不完全 / 和实际对不上」的回归用例（1.23.93）。
 *
 * 用户报的两个症状各有确定成因，这里逐条钉住：
 *
 * 1. **展示不完全**：窗口只保留当前步往后 [TaskProgress.VISIBLE_WINDOW] 行，长计划里
 *    前面的步骤一行都不显示、后面也被截断，且界面不给任何计数提示。修法不是把窗口开到
 *    全部（那会把气泡撑长），而是把被折叠的数量报出来 → [TaskProgress.hiddenBefore] /
 *    [TaskProgress.hiddenAfter]。
 * 2. **和实际对不上**：`currentOrdinal` 旧实现在没有 in_progress 时用「已完成数 + 1」，
 *    而窗口按 `focusIndex`（首个非 done）定位。计划里一旦有 failed/blocked（不是 done），
 *    两个口径就会分叉，标题序号与下面列出的首行不是同一步。
 * 3. failed/blocked 在 UI 上与 pending 同形（同一个空圈图标），看不出断点。
 *    这里用 [TaskProgress.issueCount] 把它们单独计数。
 *
 * 纯 JVM，不碰 Compose / Room。
 */
class TaskProgressConsistencyTest {

    private fun step(id: Int, status: String, desc: String = "step-$id") =
        TaskStep(id = id, desc = desc, status = status)

    private fun plan(vararg statuses: String): List<TaskStep> =
        statuses.mapIndexed { index, status -> step(index + 1, status) }

    // ---- 症状 2：标题序号必须与窗口首行同源 ----

    @Test
    fun `有 failed 时标题序号仍与窗口首行一致`() {
        // 第 1 步 done、第 2 步 failed、第 3 步 pending。
        // 旧实现：doneCount=1 → currentOrdinal=2；focusIndex=1（第 2 步）→ 窗口首行是第 2 步。
        // 序号 2 与「第 2 步」字面对上了，但语义错位（说第 2 步、列的是 failed 的第 2 步），
        // 更糟的是下一种形状会直接差一位。
        val steps = plan(STEP_DONE, STEP_FAILED, STEP_PENDING)
        val focus = TaskProgress.focusIndex(steps)
        assertEquals("focus 应落在首个非 done 步骤（第 2 步，下标 1）", 1, focus)
        assertEquals(
            "currentOrdinal 必须等于 focusIndex + 1",
            focus + 1,
            TaskProgress.currentOrdinal(steps)
        )
    }

    @Test
    fun `多个 failed 也不会让序号漂移`() {
        // 1 done、2 failed、3 blocked、4 pending：doneCount=1，
        // 旧实现给出「第 2 步」——恰好等于 focus+1，属于巧合对上；
        // 一旦 done 变多（见下一条用例）旧口径就会差位，故这里统一锁同源关系。
        val steps = plan(STEP_DONE, STEP_FAILED, STEP_BLOCKED, STEP_PENDING)
        assertEquals(1, TaskProgress.doneCount(steps))
        assertEquals("failed + blocked 共 2 步", 2, TaskProgress.issueCount(steps))
        assertEquals(
            "序号与窗口首行同源",
            TaskProgress.focusIndex(steps) + 1,
            TaskProgress.currentOrdinal(steps)
        )
    }

    @Test
    fun `序号永不超过总数也不小于 1`() {
        val allDone = plan(STEP_DONE, STEP_DONE, STEP_DONE)
        assertEquals(3, TaskProgress.currentOrdinal(allDone))
        assertTrue(TaskProgress.currentOrdinal(allDone) <= allDone.size)

        val allPending = plan(STEP_PENDING, STEP_PENDING)
        assertEquals(1, TaskProgress.currentOrdinal(allPending))
        assertTrue(TaskProgress.currentOrdinal(allPending) >= 1)

        assertEquals(0, TaskProgress.currentOrdinal(emptyList()))
    }

    @Test
    fun `已完成数被 failed 打散时序号仍指向首个未完成步骤`() {
        // 1 done、2 done、3 failed、4 done、5 pending
        val steps = plan(STEP_DONE, STEP_DONE, STEP_FAILED, STEP_DONE, STEP_PENDING)
        assertEquals(3, TaskProgress.doneCount(steps))
        assertEquals(1, TaskProgress.issueCount(steps))
        val focus = TaskProgress.focusIndex(steps)
        assertEquals("首个非 done 是第 3 步", 2, focus)
        assertEquals(3, TaskProgress.currentOrdinal(steps))
        assertEquals(
            "窗口首行就是标题说的那一步",
            steps[focus].id,
            TaskProgress.window(steps).first().id
        )
    }

    // ---- 症状 1：折叠掉的步骤必须报数 ----

    @Test
    fun `长计划折叠掉的前置步骤数可被算出`() {
        // 8 步全 pending：focus=0，窗口取 1..4，后面 5..8 被藏起来
        val steps = plan(*Array(8) { STEP_PENDING })
        val visible = TaskProgress.window(steps)
        assertEquals(TaskProgress.VISIBLE_WINDOW, visible.size)
        assertEquals("前面没有折叠", 0, TaskProgress.hiddenBefore(steps, visible))
        assertEquals("后面还有 4 步没显示", 4, TaskProgress.hiddenAfter(steps, visible))
    }

    @Test
    fun `当前步在中段时前后折叠数都算得对`() {
        // 12 步：前 6 步 done，第 7 步 in_progress，后 5 步 pending
        val steps = (1..12).map { index ->
            step(
                index,
                when {
                    index < 7 -> STEP_DONE
                    index == 7 -> STEP_IN_PROGRESS
                    else -> STEP_PENDING
                }
            )
        }
        val visible = TaskProgress.window(steps)
        assertEquals("窗口首行是第 7 步", 7, visible.first().id)
        assertEquals("窗口向后开满 VISIBLE_WINDOW：7,8,9,10", 4, visible.size)
        assertEquals("前面折叠了 6 步", 6, TaskProgress.hiddenBefore(steps, visible))
        assertEquals("已完成 6 步", 6, TaskProgress.doneCount(steps))
        assertEquals("窗口到第 10 步为止，其后还有第 11、12 两步", 2, TaskProgress.hiddenAfter(steps, visible))
        // 三部分加起来必须等于总数——这正是用户判断「显示全不全」的依据
        assertEquals(
            steps.size,
            TaskProgress.hiddenBefore(steps, visible) + visible.size +
                TaskProgress.hiddenAfter(steps, visible)
        )
    }

    @Test
    fun `窗口内滤掉 done 后折叠计数仍守恒`() {
        // 窗口里夹 done（局部回写会产生这种形状）：第 8 步 done 会被滤掉，
        // 但它仍属于「窗口范围内」，不该被 hiddenAfter 重复计入。
        val steps = (1..12).map { index ->
            step(
                index,
                when {
                    index < 7 -> STEP_DONE
                    index == 7 -> STEP_IN_PROGRESS
                    index == 8 -> STEP_DONE
                    else -> STEP_PENDING
                }
            )
        }
        val visible = TaskProgress.window(steps)
        assertEquals(listOf(7, 9, 10), visible.map { it.id })
        val before = TaskProgress.hiddenBefore(steps, visible)
        val after = TaskProgress.hiddenAfter(steps, visible)
        assertEquals(6, before)
        assertEquals("末行是第 10 步，其后还有第 11、12 两步", 2, after)
        // 注意守恒的例外：第 8 步 done 被窗口滤掉，它既不在 visible 也不在前后折叠里，
        // 而由标题旁的「已完成 N 步」代表——这正是滤掉它的目的（不重复展示）。
        assertEquals(11, before + visible.size + after)
    }

    @Test
    fun `全部收尾时不给折叠提示`() {
        val steps = plan(STEP_DONE, STEP_DONE, STEP_DONE, STEP_DONE, STEP_DONE)
        val visible = TaskProgress.window(steps)
        assertTrue("收尾态窗口为空", visible.isEmpty())
        assertEquals("收尾态不该冒出折叠计数", 0, TaskProgress.hiddenBefore(steps, visible))
        assertEquals("收尾态不该冒出折叠计数", 0, TaskProgress.hiddenAfter(steps, visible))
    }

    @Test
    fun `空列表的折叠计数为 0`() {
        val empty = emptyList<TaskStep>()
        assertEquals(0, TaskProgress.hiddenBefore(empty))
        assertEquals(0, TaskProgress.hiddenAfter(empty))
        assertEquals(0, TaskProgress.issueCount(empty))
    }

    @Test
    fun `短计划不产生任何折叠提示`() {
        val steps = plan(STEP_IN_PROGRESS, STEP_PENDING, STEP_PENDING)
        val visible = TaskProgress.window(steps)
        assertEquals(3, visible.size)
        assertEquals(0, TaskProgress.hiddenBefore(steps, visible))
        assertEquals(0, TaskProgress.hiddenAfter(steps, visible))
    }

    // ---- 症状 3：failed / blocked 单独计数 ----

    @Test
    fun `failed 与 blocked 计入 issueCount 但不计入 doneCount`() {
        val steps = plan(STEP_DONE, STEP_FAILED, STEP_BLOCKED, STEP_PENDING)
        assertEquals(1, TaskProgress.doneCount(steps))
        assertEquals(2, TaskProgress.issueCount(steps))
    }

    @Test
    fun `全部成功时 issueCount 为 0`() {
        val steps = plan(STEP_DONE, STEP_DONE, STEP_IN_PROGRESS)
        assertEquals(0, TaskProgress.issueCount(steps))
    }
}
