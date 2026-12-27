package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「只回写用户层」规则（1.23.106）。
 *
 * 背景：设置页拿到的是三层合并后的角色清单（用户 + 分发 + 内置），但 prefs 只能存用户层。
 * 若把合并结果整份回写，技能包带来的分发层角色会被固化进本地 JSON——源 `.md` 更新后
 * 本地仍是旧副本，两者失联，用户还会看到一条「删不掉、改不动」的幽灵角色。
 *
 * 这条规则原来内嵌在 `SubAgentRolesGroup` 的两个 `onSave` 调用点里，Composable 无法单测，
 * 现已提成纯函数 [userLayerOnly]，保存与删除两条路径共用。
 */
class SubAgentRoleUserLayerTest {

    private fun role(id: String, origin: RoleOrigin) = SubAgentRole(
        id = id,
        name = id,
        origin = origin,
        originId = if (origin == RoleOrigin.DISTRIBUTED) "skill-$id" else null
    )

    @Test
    fun `混合三层时只保留用户层`() {
        val all = listOf(
            role("user-a", RoleOrigin.USER),
            role("dist-b", RoleOrigin.DISTRIBUTED),
            role("builtin-c", RoleOrigin.BUILTIN),
            role("user-d", RoleOrigin.USER)
        )

        val saved = all.userLayerOnly()

        assertEquals(listOf("user-a", "user-d"), saved.map { it.id })
        assertTrue("结果里不允许出现分发层", saved.none { it.origin == RoleOrigin.DISTRIBUTED })
        assertTrue("结果里不允许出现内置层", saved.none { it.origin == RoleOrigin.BUILTIN })
    }

    @Test
    fun `全是用户层时原样返回且保持顺序`() {
        val all = listOf(
            role("z", RoleOrigin.USER),
            role("a", RoleOrigin.USER),
            role("m", RoleOrigin.USER)
        )

        assertEquals(listOf("z", "a", "m"), all.userLayerOnly().map { it.id })
    }

    @Test
    fun `只有分发层时结果为空`() {
        val all = listOf(
            role("dist-a", RoleOrigin.DISTRIBUTED),
            role("dist-b", RoleOrigin.DISTRIBUTED)
        )

        assertTrue("分发层角色不该进 prefs", all.userLayerOnly().isEmpty())
    }

    @Test
    fun `空清单返回空清单`() {
        assertTrue(emptyList<SubAgentRole>().userLayerOnly().isEmpty())
    }

    /**
     * 删除路径的实际用法：先按 id 剔除被删的那条，再筛用户层。
     * 顺序不能反——分发层角色本来就不在 prefs 里，先筛后剔虽然结果相同，
     * 但「先剔再筛」才能保证删除一条用户角色时不会顺手漏掉同名的分发层干扰项。
     */
    @Test
    fun `删除用户角色后回写内容不含分发层`() {
        val all = listOf(
            role("keep-me", RoleOrigin.USER),
            role("delete-me", RoleOrigin.USER),
            role("dist-x", RoleOrigin.DISTRIBUTED)
        )

        val saved = all.filterNot { it.id == "delete-me" }.userLayerOnly()

        assertEquals(listOf("keep-me"), saved.map { it.id })
    }

    /**
     * 防回归：用户层角色的 `isEditable` 必须为 true，否则设置页会把它当只读，
     * 用户改不了自己配的角色。
     */
    @Test
    fun `用户层角色可编辑而其余层不可编辑`() {
        assertTrue(role("u", RoleOrigin.USER).isEditable)
        assertTrue(!role("d", RoleOrigin.DISTRIBUTED).isEditable)
        assertTrue(!role("b", RoleOrigin.BUILTIN).isEditable)
    }
}
