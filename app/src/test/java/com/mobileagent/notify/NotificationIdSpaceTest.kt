package com.mobileagent.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 通知 / PendingIntent 的 id 空间隔离（1.21.47 / D2）。
 *
 * 为什么值得单测：这两条约束都是「撞了才出事、没撞就一切正常」的隐性契约，
 * 且原缺陷的两个面（通知覆盖、点击跳错）在真机上不会报错、只会静默表现成奇怪行为。
 * 纯数值映射能测，就把它们钉在这里，别再靠真机碰运气。
 */
class NotificationIdSpaceTest {

    @Test
    fun `两类通知的 tag 不同`() {
        // 系统唯一键是 (tag, id)：tag 相同才可能互相覆盖，而 channel 不参与唯一键计算
        assertNotEquals(NotificationIdSpace.CHAT_TAG, NotificationIdSpace.TASK_TAG)
    }

    @Test
    fun `任务 requestCode 落在独立高位区间`() {
        // 聊天侧固定 3146；任务侧 or 上 bit30 后必 ≥ 0x4000_0000
        val code = NotificationIdSpace.taskRequestCode(1L)
        assertTrue("应 ≥ 0x4000_0000，实际 $code", code >= 0x4000_0000)
        assertTrue("应为正数", code > 0)
    }

    @Test
    fun `任务 requestCode 与聊天 requestCode 不相交`() {
        // 逐个覆盖关键点位：聊天 id 本身(3146)、3146±1、以及会与聊天 id 撞车的那几个任务 id
        val chat = NotificationIdSpace.CHAT_REQUEST_CODE
        for (taskId in listOf(1L, 2L, 3145L, 3146L, 3147L, 65535L, 1_000_000L)) {
            val code = NotificationIdSpace.taskRequestCode(taskId)
            assertNotEquals("task.id=$taskId 与聊天 requestCode 撞车", chat, code)
        }
    }

    @Test
    fun `任务 requestCode 对自身 id 保持单调可区分`() {
        // 隔离不能把不同任务映射成同一个值，否则任务之间又会互相顶掉
        val seen = mutableSetOf<Int>()
        for (taskId in 1L..200L) {
            val code = NotificationIdSpace.taskRequestCode(taskId)
            assertTrue("task.id=$taskId 映射重复", seen.add(code))
        }
    }

    @Test
    fun `聊天 requestCode 就是聊天通知 id`() {
        assertEquals(NotificationIdSpace.CHAT_ID, NotificationIdSpace.CHAT_REQUEST_CODE)
    }
}
