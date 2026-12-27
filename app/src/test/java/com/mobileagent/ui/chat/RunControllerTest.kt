package com.mobileagent.ui.chat

import com.mobileagent.agent.ToolDecision
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 每会话运行占位的纯逻辑测试（1.21.50，问题 2）。
 *
 * 覆盖的是「两个会话能不能同时占位」「同会话是否互斥」「并发上限」「取消与释放」
 * 「待确认是否按会话归属」这几条口径，UI 行为本身不在这里验。
 */
class RunControllerTest {

    private fun pending(name: String = "write_file"): PendingConfirmation =
        PendingConfirmation(toolName = name, argsJson = "{}", respond = { ToolDecision.DENY })

    @Test
    fun `reserve 成功后该会话视为运行中`() {
        val runs = RunController(maxConcurrent = 3)
        assertTrue(runs.reserve(1L))
        assertTrue(runs.isRunning(1L))
        assertFalse(runs.isRunning(2L))
        assertFalse(runs.isRunning(null))
        assertEquals(1, runs.size)
        assertEquals(setOf(1L), runs.runningSessionIds())
    }

    @Test
    fun `同会话重复 reserve 返回 false`() {
        val runs = RunController(maxConcurrent = 3)
        assertTrue(runs.reserve(7L))
        assertFalse(runs.reserve(7L))
        assertEquals(1, runs.size)
    }

    @Test
    fun `不同会话可并行直到上限`() {
        val runs = RunController(maxConcurrent = 2)
        assertTrue(runs.reserve(1L))
        assertTrue(runs.reserve(2L))
        assertTrue(runs.atCapacity())
        // 第三个会话超出上限：调用方据此转排队
        assertFalse(runs.reserve(3L))
        assertFalse(runs.isRunning(3L))
        // 释放一个之后又能占位
        runs.release(1L)
        assertFalse(runs.atCapacity())
        assertTrue(runs.reserve(3L))
        assertEquals(setOf(2L, 3L), runs.runningSessionIds())
    }

    @Test
    fun `release 返回绑定的 job 并清掉占位`() {
        val runs = RunController()
        assertTrue(runs.reserve(5L))
        val job = Job()
        runs.attach(5L, job)
        assertSame(job, runs.release(5L))
        assertFalse(runs.isRunning(5L))
        assertNull(runs.release(5L))
    }

    @Test
    fun `cancel 取消该会话的 job 但不影响其它会话`() {
        val runs = RunController()
        val a = Job()
        val b = Job()
        runs.reserve(1L)
        runs.attach(1L, a)
        runs.reserve(2L)
        runs.attach(2L, b)

        assertTrue(runs.cancel(1L))
        assertTrue(a.isCancelled)
        assertFalse(b.isCancelled)
        // 占位仍由 runDispatch 的 finally 释放
        assertTrue(runs.isRunning(1L))
        // 预留后尚未 attach 的窗口也必须可取消，避免删除时任务稍后启动。
        assertTrue(runs.reserve(3L))
        assertTrue(runs.cancel(3L))
        val late = Job()
        runs.attach(3L, late)
        assertTrue(late.isCancelled)
        assertFalse(runs.isRunning(3L))
        assertFalse(runs.cancel(99L))
    }

    @Test
    fun `初始化阶段取消后 finally 释放占位并允许同会话续发`() = runTest {
        val runs = RunController()
        assertTrue(runs.reserve(42L))

        val started = CompletableDeferred<Unit>()
        val job = launch {
            try {
                // 模拟 runDispatch 在初始化阶段挂起（如同步文本附件、读取记忆配置）。
                started.complete(Unit)
                awaitCancellation()
            } finally {
                runs.release(42L)
            }
        }
        runs.attach(42L, job)
        started.await()

        assertTrue(runs.cancel(42L))
        job.join()
        assertFalse(runs.isRunning(42L))
        assertTrue(runs.reserve(42L))
    }

    @Test
    fun `cancelAll 取消全部运行`() {
        val runs = RunController()
        val a = Job()
        val b = Job()
        runs.reserve(1L)
        runs.attach(1L, a)
        runs.reserve(2L)
        runs.attach(2L, b)
        runs.reserve(3L) // 尚未 attach 的预留槽也应被撤销
        runs.cancelAll()
        assertTrue(a.isCancelled)
        assertTrue(b.isCancelled)
        val late = Job()
        runs.attach(3L, late)
        assertTrue(late.isCancelled)
        assertFalse(runs.isRunning(3L))
    }

    @Test
    fun `待确认按会话归属`() {
        val runs = RunController()
        val confirm = pending()
        runs.putPending(1L, confirm)
        val same = runs.pendingFor(1L)
        assertSame(confirm, same)
        assertNull(runs.pendingFor(2L))
        assertNull(runs.pendingFor(null))
        assertSame(confirm, runs.clearPending(1L))
        assertNull(runs.pendingFor(1L))
        assertNull(runs.clearPending(2L))
    }
}
