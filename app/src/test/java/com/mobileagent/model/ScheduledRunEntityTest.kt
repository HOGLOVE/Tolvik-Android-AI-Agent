package com.mobileagent.model

import org.junit.Assert.*
import org.junit.Test

/** WP-3.3 定时任务历史的纯函数测试（保留策略、实体默认值）。 */
class ScheduledRunEntityTest {

    @Test
    fun `retention start subtracts days`() {
        val now = 1_700_000_000_000L
        val day = 24L * 60 * 60 * 1000
        assertEquals(now - 30 * day, scheduledRunRetentionStart(now))
        assertEquals(now - 7 * day, scheduledRunRetentionStart(now, 7))
    }

    @Test
    fun `entity defaults are sane`() {
        val run = ScheduledRunEntity(
            taskId = 1, taskTitle = "t", type = "ai",
            startedAt = 100, finishedAt = 200, ok = true, result = "ok"
        )
        assertEquals(0L, run.id)
        assertEquals(0, run.attempt)
    }

    @Test
    fun `retention constants are bounded`() {
        assertTrue(SCHEDULED_RUN_MAX_ROWS > 0)
        assertTrue(SCHEDULED_RUN_RETENTION_DAYS > 0)
        // 双保险：条数上限不能大到让历史无限增长
        assertTrue(SCHEDULED_RUN_MAX_ROWS <= 5000)
    }
}
