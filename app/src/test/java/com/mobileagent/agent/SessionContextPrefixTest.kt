package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionContextPrefixTest {

    @Test
    fun `首轮冻结基线，后续轮次只输出新增差量`() {
        val prefix = SessionContextPrefix()
        val r1 = prefix.resolve(
            sessionId = 1L,
            memories = listOf("喜欢简洁", "用中文"),
            skillRelevantText = "skill-A"
        )
        assertEquals(listOf("喜欢简洁", "用中文"), r1.baseMemories)
        assertEquals(emptyList<String>(), r1.deltaMemories)
        assertEquals("skill-A", r1.baseSkillText)
        assertNull(r1.deltaSkillText)

        val r2 = prefix.resolve(
            sessionId = 1L,
            memories = listOf("用中文", "项目是 Android"),
            skillRelevantText = "skill-B"
        )
        assertEquals(listOf("喜欢简洁", "用中文"), r2.baseMemories)
        assertEquals(listOf("项目是 Android"), r2.deltaMemories)
        assertEquals("skill-A", r2.baseSkillText)
        assertEquals("skill-B", r2.deltaSkillText)
    }

    @Test
    fun `clear 会重置指定会话的冻结基线`() {
        val prefix = SessionContextPrefix()
        prefix.resolve(1L, listOf("A"), "S1")
        prefix.clear(1L)
        val r = prefix.resolve(1L, listOf("B"), "S2")
        assertEquals(listOf("B"), r.baseMemories)
        assertEquals(emptyList<String>(), r.deltaMemories)
        assertEquals("S2", r.baseSkillText)
        assertNull(r.deltaSkillText)
    }
}
