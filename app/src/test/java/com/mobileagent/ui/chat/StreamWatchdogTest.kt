package com.mobileagent.ui.chat

import kotlinx.coroutines.Job
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 僵死看门狗的纯判定（[isStale]）与 [RunController.activeJob] 的槽位生命周期。
 *
 * 看门狗只在「运行占位还在、最后一次事件时间戳超过窗口」时复位会话；
 * 边界必须严格大于，否则刚好 120 秒整的会话会被提前掐掉。
 */
class StreamWatchdogTest {

    @Test
    fun `超过空闲超时判定为僵死`() {
        assertTrue(
            isStale(
                lastEventAtMs = 1_000L,
                nowMs = 1_000L + WATCHDOG_IDLE_TIMEOUT_MS + 1L,
                timeoutMs = WATCHDOG_IDLE_TIMEOUT_MS
            )
        )
    }

    @Test
    fun `未超过空闲超时不判定为僵死`() {
        assertFalse(
            isStale(
                lastEventAtMs = 1_000L,
                nowMs = 1_000L + WATCHDOG_IDLE_TIMEOUT_MS - 1L,
                timeoutMs = WATCHDOG_IDLE_TIMEOUT_MS
            )
        )
    }

    @Test
    fun `正好等于超时边界不算僵死`() {
        assertFalse(
            isStale(
                lastEventAtMs = 1_000L,
                nowMs = 1_000L + WATCHDOG_IDLE_TIMEOUT_MS,
                timeoutMs = WATCHDOG_IDLE_TIMEOUT_MS
            )
        )
    }

    @Test
    fun `时钟回退不判定为僵死`() {
        assertFalse(isStale(lastEventAtMs = 5_000L, nowMs = 4_000L, timeoutMs = WATCHDOG_IDLE_TIMEOUT_MS))
    }

    @Test
    fun `activeJob 在 reserve 后为 null attach 后为 job release 后为 null`() {
        val runs = RunController()
        val job = Job()

        // 未占位：没有 job
        assertNull(runs.activeJob(1L))

        // reserve 但尚未 attach：槽位已占、job 为 null（自愈入口要识别这种孤儿态）
        assertTrue(runs.reserve(1L))
        assertTrue(runs.isRunning(1L))
        assertNull(runs.activeJob(1L))

        // attach 后拿到同一个 job
        runs.attach(1L, job)
        assertSame(job, runs.activeJob(1L))

        // release 后槽位与 job 都没了
        runs.release(1L)
        assertNull(runs.activeJob(1L))
        assertFalse(runs.isRunning(1L))
    }

    @Test
    fun `系统冻结恢复后巡检间隔异常拉长应触发宽限且正常周期不触发`() {
        assertFalse(shouldGrantFreezeGrace(prevTickAtMs = 0L, nowMs = 100_000L))
        assertFalse(shouldGrantFreezeGrace(prevTickAtMs = 10_000L, nowMs = 25_000L))
        assertFalse(shouldGrantFreezeGrace(prevTickAtMs = 10_000L, nowMs = 70_000L))
        assertTrue(shouldGrantFreezeGrace(prevTickAtMs = 10_000L, nowMs = 70_001L))
    }

    @Test
    fun `RunBridge_hasActiveRuns 随注册与注销同步切换`() {
        RunBridge.unregister()
        assertFalse(RunBridge.hasActiveRuns())
        RunBridge.register { }
        try {
            assertTrue(RunBridge.hasActiveRuns())
        } finally {
            RunBridge.unregister()
        }
        assertFalse(RunBridge.hasActiveRuns())
    }
}
