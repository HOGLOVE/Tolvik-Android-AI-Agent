package com.mobileagent.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 标签闲置回收判定（1.21.29，P5）的纯 JVM 用例。
 *
 * 回收错了的代价很大（用户正在看的页面被销毁），所以三个条件缺一不可：
 * 没在途操作、确实动过（lastTouchMs > 0）、闲置时长已达阈值。
 */
class BrowserIdleRecycleTest {

    private val timeout = 10 * 60_000L

    @Test
    fun notRecycledWhileBusy() {
        assertFalse(BrowserEngine.shouldRecycleIdle(nowMs = 10_000_000L, lastTouchMs = 1L, busy = true, timeoutMs = timeout))
    }

    @Test
    fun notRecycledWhenNeverTouched() {
        // lastTouchMs = 0 表示从没动过（例如启动后还没打开过页面），不该触发回收
        assertFalse(BrowserEngine.shouldRecycleIdle(nowMs = 10_000_000L, lastTouchMs = 0L, busy = false, timeoutMs = timeout))
    }

    @Test
    fun notRecycledBeforeThreshold() {
        assertFalse(
            BrowserEngine.shouldRecycleIdle(
                nowMs = 100_000L + timeout - 1,
                lastTouchMs = 100_000L,
                busy = false,
                timeoutMs = timeout
            )
        )
    }

    @Test
    fun recycledExactlyAtThreshold() {
        assertTrue(
            BrowserEngine.shouldRecycleIdle(
                nowMs = 100_000L + timeout,
                lastTouchMs = 100_000L,
                busy = false,
                timeoutMs = timeout
            )
        )
    }

    @Test
    fun recycledWhenIdleFarPastThreshold() {
        assertTrue(
            BrowserEngine.shouldRecycleIdle(
                nowMs = 10_000_000L,
                lastTouchMs = 1_000L,
                busy = false,
                timeoutMs = timeout
            )
        )
    }
}
