package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 角色提示（1.21.23）：工具描述里列出可用角色，角色填错时区分「技能名」与「真不认识」。
 */
class SubAgentRolePromptTest {

    private fun role(id: String, name: String = "") = SubAgentRole(id = id, name = name)

    @Test
    fun rendersNameAndId() {
        val text = renderAvailableRoles(listOf(role("fast", "快速"), role("deep")))
        assertEquals("快速(fast)、deep", text)
    }

    @Test
    fun rendersFallbackWhenEmpty() {
        assertTrue(renderAvailableRoles(emptyList()).contains("没有配置角色"))
        // 空白 id 不算角色
        assertTrue(renderAvailableRoles(listOf(role("  "))).contains("没有配置角色"))
    }

    @Test
    fun rendersTruncatedWhenTooMany() {
        val many = (1..10).map { role("r$it") }
        val text = renderAvailableRoles(many)
        assertTrue(text.contains("等 10 个"))
    }

    @Test
    fun skillNameHintedAsSkill() {
        val msg = unknownRoleMessage("pdf", listOf(role("fast")), listOf("pdf", "deep-research-pro"))
        assertTrue(msg.contains("是技能不是角色"))
        assertTrue(msg.contains("skill 工具"))
        assertTrue(msg.contains("fast"))
    }

    @Test
    fun unknownRoleListsAvailable() {
        val msg = unknownRoleMessage("nope", listOf(role("fast", "快速")), emptyList())
        assertTrue(msg.startsWith("未知角色：nope"))
        assertTrue(msg.contains("快速(fast)"))
    }
}
