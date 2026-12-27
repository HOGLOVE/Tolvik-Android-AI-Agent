package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-8（1.21.41）：首轮注入记忆从进程级单槽改 per-session 映射。 */
class RunMemorySlotsTest {

    @Test
    fun `两个会话互不覆盖`() {
        val slots = RunMemorySlots()
        slots.put(1L, listOf("会话一的记忆"))
        slots.put(2L, listOf("会话二的记忆"))

        // 这是本次改造的核心：旧实现是单槽，put(2) 会把 1 冲掉
        assertEquals(listOf("会话一的记忆"), slots.get(1L))
        assertEquals(listOf("会话二的记忆"), slots.get(2L))
        assertNotEquals(slots.get(1L), slots.get(2L))
    }

    @Test
    fun `同一会话重复写入取最新`() {
        val slots = RunMemorySlots()
        slots.put(7L, listOf("旧"))
        slots.put(7L, listOf("新"))
        assertEquals(listOf("新"), slots.get(7L))
        assertEquals(1, slots.size())
    }

    @Test
    fun `未知会话返回空表`() {
        val slots = RunMemorySlots()
        slots.put(1L, listOf("a"))
        assertTrue(slots.get(99L).isEmpty())
    }

    @Test
    fun `非正会话 id 不占槽也不返回内容`() {
        val slots = RunMemorySlots()
        slots.put(0L, listOf("a"))
        slots.put(-1L, listOf("b"))
        assertEquals(0, slots.size())
        assertTrue(slots.get(0L).isEmpty())
    }

    @Test
    fun `超过上限时淘汰最旧会话`() {
        val slots = RunMemorySlots(maxSessions = 2)
        slots.put(1L, listOf("一"))
        slots.put(2L, listOf("二"))
        slots.put(3L, listOf("三"))

        assertEquals(2, slots.size())
        // 1 是最旧的，被淘汰；2/3 保留
        assertTrue(slots.get(1L).isEmpty())
        assertEquals(listOf("二"), slots.get(2L))
        assertEquals(listOf("三"), slots.get(3L))
    }

    @Test
    fun `重写已有会话会刷新其新旧顺序`() {
        val slots = RunMemorySlots(maxSessions = 2)
        slots.put(1L, listOf("一"))
        slots.put(2L, listOf("二"))
        slots.put(1L, listOf("一改"))   // 1 刷新为最新，2 变成最旧
        slots.put(3L, listOf("三"))

        assertEquals(listOf("一改"), slots.get(1L))
        assertTrue("2 应被淘汰", slots.get(2L).isEmpty())
        assertEquals(listOf("三"), slots.get(3L))
    }
}
