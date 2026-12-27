package com.mobileagent.ui.chat

import com.mobileagent.data.task.STEP_DONE
import com.mobileagent.data.task.STEP_IN_PROGRESS
import com.mobileagent.data.task.STEP_PENDING
import com.mobileagent.data.task.TaskStep
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 任务进度条「收尾态」的回归用例（1.23.81）。
 *
 * 覆盖三个已经踩过坑的点：
 * 1. running 转 false 之后步骤条不能整块消失，要能画出终态（只剩标题行）；
 * 2. 任务转终态时 DAO 会再发一次 null，collect 里若照常 parseSteps(null) 会把刚跑完的
 *    步骤清空——用源码级断言当护栏，防止这条 return@collect 被顺手删掉；
 * 3. 通知里的进度分母必须等于步骤数（不是轮次数），换 round 值不应影响它。
 *
 * 纯 JVM，不引 Robolectric / Compose：这些规则都是纯逻辑，跑起来只要毫秒。
 */
class TaskProgressTerminalTest {

    private fun step(id: Int, status: String, desc: String = "step-$id") =
        TaskStep(id = id, desc = desc, status = status)

    @Test
    fun `isFinished 后仍需渲染终态`() {
        // 3 步全部 STEP_DONE：模拟任务正常跑完、running 已转 false 但快照仍在的时刻
        val steps = listOf(
            step(1, STEP_DONE),
            step(2, STEP_DONE),
            step(3, STEP_DONE)
        )

        // 已收尾：TaskProgressRow 走 finished 分支，标题换成「已完成」
        assertTrue(TaskProgress.isFinished(steps))
        // 序号停在总数（不会冒出「第 4/3 步」）
        assertEquals(3, TaskProgress.currentOrdinal(steps))
        // 窗口为空：收尾态只剩标题行，不再逐行列出步骤
        assertTrue(TaskProgress.window(steps).isEmpty())
    }

    @Test
    fun `planJson 发 null 不清空`() {
        // 任务转终态后 Flow 会再发一次 null，collect 必须直接 return，否则刚跑完的步骤被清空。
        // 这条规则藏在 ViewModel 的协程里，抽成可测函数成本高，故退化为源码级护栏断言。
        val relative = "app/src/main/java/com/mobileagent/ui/chat/ChatViewModel.kt"
        // Gradle 单测的 user.dir 是模块目录（/workspace/app），不是项目根：
        // 从 user.dir 开始逐级向上找，第一个命中的就是项目根，避免硬编码绝对路径。
        val source = generateSequence(File(System.getProperty("user.dir") ?: ".")) { it.parentFile }
            .map { File(it, relative) }
            .firstOrNull { it.exists() }
            ?: File(relative)

        assertTrue(
            "找不到 ChatViewModel.kt（user.dir=${System.getProperty("user.dir")}）：" +
                source.absolutePath,
            source.exists()
        )
        val text = source.readText()
        assertTrue(
            "ChatViewModel 的 taskStateJob 里缺少 `if (st == null) return@collect`，" +
                "planJson 发 null 时会清空刚跑完的步骤（R3 回归）",
            text.contains("if (st == null) return@collect")
        )
    }

    @Test
    fun `通知进度分母等于步骤数`() {
        // 1 done + 1 in_progress + 1 pending：通知应显示「第 2/3 步」这类文案
        val steps = listOf(
            step(1, STEP_DONE),
            step(2, STEP_IN_PROGRESS),
            step(3, STEP_PENDING)
        )

        assertEquals(3, steps.size)
        assertEquals(2, TaskProgress.currentOrdinal(steps))

        // 分母取步骤数（3），且轮次变化不改变进度口径
        val running = ChatProgressNotifier.showKey(1, steps, "running")
        val otherRound = ChatProgressNotifier.showKey(7, steps, "running")
        assertTrue("进度 key 应以「当前步/步骤数」开头：$running", running.startsWith("2/3|"))
        assertEquals(running, otherRound)
    }
}
