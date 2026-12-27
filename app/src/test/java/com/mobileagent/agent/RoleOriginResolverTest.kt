package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 三层来源合并（1.23.105）：优先级 USER > DISTRIBUTED > BUILTIN，同 id 高层遮蔽低层。
 */
class RoleOriginResolverTest {

    private fun role(
        id: String,
        origin: RoleOrigin,
        name: String = id,
        suffix: String = ""
    ) = SubAgentRole(
        id = id,
        name = name,
        systemPromptSuffix = suffix,
        origin = origin
    )

    @Test
    fun userShadowsDistributedShadowsBuiltin() {
        val builtin = listOf(role("review", RoleOrigin.BUILTIN, suffix = "builtin"))
        val distributed = listOf(role("review", RoleOrigin.DISTRIBUTED, suffix = "distributed"))
        val user = listOf(role("review", RoleOrigin.USER, suffix = "user"))

        val resolved = RoleOriginResolver.resolve(builtin, distributed, user)

        assertEquals(1, resolved.roles.size)
        // 高层胜出：留下的是用户层那份，且提示词后缀确实来自用户层
        assertEquals(RoleOrigin.USER, resolved.roles.single().origin)
        assertEquals("user", resolved.roles.single().systemPromptSuffix)
        // 两个低层同 id 都被遮蔽
        assertEquals(setOf("review"), resolved.shadowedIds)
    }

    @Test
    fun outputOrderIsUserThenDistributedThenBuiltin() {
        val builtin = listOf(role("b1", RoleOrigin.BUILTIN), role("b2", RoleOrigin.BUILTIN))
        val distributed = listOf(role("d1", RoleOrigin.DISTRIBUTED))
        val user = listOf(role("u1", RoleOrigin.USER), role("u2", RoleOrigin.USER))

        val resolved = RoleOriginResolver.resolve(builtin, distributed, user)

        // 层间顺序固定，层内保持入参顺序
        assertEquals(listOf("u1", "u2", "d1", "b1", "b2"), resolved.roles.map { it.id })
        assertTrue(resolved.shadowedIds.isEmpty())
    }

    @Test
    fun sameNameDifferentIdIsNotShadowed() {
        // 「同名冲突」：name 相同但 id 不同，不是遮蔽关系，两条都要留（否则用户配的两个
        // 「代码审阅」会被悄悄吞掉一个）
        val builtin = listOf(role("builtin-review", RoleOrigin.BUILTIN, name = "代码审阅"))
        val user = listOf(role("my-review", RoleOrigin.USER, name = "代码审阅"))

        val resolved = RoleOriginResolver.resolve(builtin, emptyList(), user)

        assertEquals(2, resolved.roles.size)
        assertEquals(listOf("my-review", "builtin-review"), resolved.roles.map { it.id })
        assertTrue(resolved.shadowedIds.isEmpty())
    }

    @Test
    fun emptySourcesReturnEmpty() {
        val resolved = RoleOriginResolver.resolve(emptyList(), emptyList(), emptyList())

        assertTrue(resolved.roles.isEmpty())
        assertTrue(resolved.shadowedIds.isEmpty())
    }

    @Test
    fun blankIdRolesAreDroppedAndNotReportedAsShadowed() {
        val builtin = listOf(role("", RoleOrigin.BUILTIN), role("  ", RoleOrigin.BUILTIN))
        val distributed = listOf(role("", RoleOrigin.DISTRIBUTED))
        val user = listOf(role("ok", RoleOrigin.USER), role("", RoleOrigin.USER))

        val resolved = RoleOriginResolver.resolve(builtin, distributed, user)

        // 空 id 不可寻址，直接丢；也不进 shadowedIds（那不是「被覆盖」，是脏数据）
        assertEquals(listOf("ok"), resolved.roles.map { it.id })
        assertTrue(resolved.shadowedIds.isEmpty())
    }

    @Test
    fun duplicateIdWithinSameLayerKeepsFirst() {
        // 同层重复 id：保留先到的，保证 byIdOrNull 命中结果稳定
        val user = listOf(
            role("dup", RoleOrigin.USER, suffix = "first"),
            role("dup", RoleOrigin.USER, suffix = "second")
        )

        val resolved = RoleOriginResolver.resolve(emptyList(), emptyList(), user)

        assertEquals(1, resolved.roles.size)
        assertEquals("first", resolved.roles.single().systemPromptSuffix)
        assertEquals(setOf("dup"), resolved.shadowedIds)
    }

    @Test
    fun partialOverlapOnlyShadowsMatchingIds() {
        val builtin = listOf(role("a", RoleOrigin.BUILTIN), role("b", RoleOrigin.BUILTIN))
        val user = listOf(role("b", RoleOrigin.USER), role("c", RoleOrigin.USER))

        val resolved = RoleOriginResolver.resolve(builtin, emptyList(), user)

        assertEquals(listOf("b", "c", "a"), resolved.roles.map { it.id })
        assertEquals(setOf("b"), resolved.shadowedIds)
    }

    @Test
    fun parsedMarkdownRoleLosesToUserLayer() {
        // 跨模块契约：parseAgentMarkdown 产出的 DISTRIBUTED 角色，遇到同 id 用户角色要让位
        val distributed = listOfNotNull(
            parseAgentMarkdown(
                """
                ---
                name: review
                description: 只读审阅
                ---
                你是一名审阅者
                """.trimIndent()
            )
        )
        val user = listOf(role("review", RoleOrigin.USER, suffix = "mine"))

        assertEquals(RoleOrigin.DISTRIBUTED, distributed.single().origin)
        val resolved = RoleOriginResolver.resolve(emptyList(), distributed, user)

        assertEquals(1, resolved.roles.size)
        assertEquals(RoleOrigin.USER, resolved.roles.single().origin)
        assertEquals(setOf("review"), resolved.shadowedIds)
    }

    @Test
    fun resolvedRolesAreAllUsable() {
        val resolved = RoleOriginResolver.resolve(
            listOf(role("a", RoleOrigin.BUILTIN), role("", RoleOrigin.BUILTIN)),
            listOf(role("b", RoleOrigin.DISTRIBUTED)),
            listOf(role("c", RoleOrigin.USER))
        )

        assertTrue(resolved.roles.all { it.isUsable })
        assertNotNull(resolved.roles.firstOrNull { it.id == "c" })
        // 用户层可编辑，其余层不可（这是设置页决定是否显示「编辑」按钮的依据）
        assertTrue(resolved.roles.first { it.id == "c" }.isEditable)
        assertFalse(resolved.roles.first { it.id == "a" }.isEditable)
        assertNull(resolved.roles.first { it.id == "c" }.originId)
    }
}
