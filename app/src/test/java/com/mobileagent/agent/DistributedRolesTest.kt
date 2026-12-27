package com.mobileagent.agent

import com.mobileagent.model.SkillConfig
import com.mobileagent.model.SkillResource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分发层角色收集与三层合并的测试（1.23.105）。
 *
 * 这里锁的是「技能包里的角色定义怎么并进来」以及「合并后谁是赢家」。
 * 最容易出错、也最难在真机上发现的两点：
 * 1. 分发层角色绝不能被打上 USER 标记（否则会被设置页回写进 prefs，从此失联）；
 * 2. 用户层必须压过分发层（用户在界面上显式改的，不该被某个包顶掉）。
 */
class DistributedRolesTest {

    private fun agentMd(
        name: String,
        description: String = "",
        model: String = "",
        tools: List<String> = emptyList(),
        body: String = "你是 $name。"
    ): String = buildString {
        appendLine("---")
        appendLine("name: $name")
        if (description.isNotBlank()) appendLine("description: $description")
        if (model.isNotBlank()) appendLine("model: $model")
        if (tools.isNotEmpty()) {
            appendLine("tools:")
            tools.forEach { appendLine("  - $it") }
        }
        appendLine("---")
        append(body)
    }

    private fun skill(
        id: String,
        resources: List<SkillResource> = emptyList(),
        enabled: Boolean = true,
        name: String = id
    ) = SkillConfig(id = id, name = name, enabled = enabled, resources = resources)

    // ---------- 收集 ----------

    @Test
    fun `只收 agents 目录下的 md 资源`() {
        val s = skill(
            "pack",
            listOf(
                SkillResource("agents/reviewer.md", agentMd("审阅者")),
                SkillResource("scripts/run.sh", "echo hi"),
                SkillResource("SKILL.md", agentMd("不是角色"))
            )
        )
        val roles = DistributedRoles.collect(listOf(s))
        assertEquals(1, roles.size)
        assertEquals("审阅者", roles.first().id)
    }

    @Test
    fun `收集到的角色标记为分发层并带来源名`() {
        val s = skill("pack", listOf(SkillResource("agents/r.md", agentMd("r"))))
        val role = DistributedRoles.collect(listOf(s)).single()
        assertEquals(RoleOrigin.DISTRIBUTED, role.origin)
        // originId 存技能显示名（界面上「来自 X」用），不是内部 id。
        assertEquals("pack", role.originId)
        assertTrue("分发层角色不可直接编辑", !role.isEditable)
    }

    @Test
    fun `禁用的技能不贡献角色`() {
        val s = skill(
            "pack",
            listOf(SkillResource("agents/r.md", agentMd("r"))),
            enabled = false
        )
        assertTrue(DistributedRoles.collect(listOf(s)).isEmpty())
    }

    @Test
    fun `坏文件被跳过不影响其他角色`() {
        val s = skill(
            "pack",
            listOf(
                SkillResource("agents/bad.md", "这不是 frontmatter，也没有名字"),
                SkillResource("agents/good.md", agentMd("好的"))
            )
        )
        val roles = DistributedRoles.collect(listOf(s))
        assertEquals(1, roles.size)
        assertEquals("好的", roles.first().id)
    }

    @Test
    fun `同 id 冲突时保留先出现的那个`() {
        val a = skill("a", listOf(SkillResource("agents/r.md", agentMd("dup", body = "来自 A"))))
        val b = skill("b", listOf(SkillResource("agents/r.md", agentMd("dup", body = "来自 B"))))
        val roles = DistributedRoles.collect(listOf(a, b))
        assertEquals(1, roles.size)
        assertEquals("a", roles.first().originId)
        assertTrue(roles.first().systemPromptSuffix.contains("来自 A"))
    }

    @Test
    fun `来源记录技能显示名而非内部 id`() {
        val s = skill(
            id = "skill-abc123",
            name = "代码审阅包",
            resources = listOf(SkillResource("agents/r.md", agentMd("r")))
        )
        val role = DistributedRoles.collect(listOf(s)).single()
        assertEquals("代码审阅包", role.originId)
    }

    @Test
    fun `技能名为空时回退到 id`() {
        val s = skill(
            id = "skill-abc123",
            name = "",
            resources = listOf(SkillResource("agents/r.md", agentMd("r")))
        )
        assertEquals("skill-abc123", DistributedRoles.collect(listOf(s)).single().originId)
    }

    // ---------- 合并优先级 ----------

    @Test
    fun `用户层压过同名的分发层角色`() {
        val s = skill("pack", listOf(SkillResource("agents/r.md", agentMd("r", body = "来自包"))))
        val user = SubAgentRole(id = "r", name = "我的版本", origin = RoleOrigin.USER)
        val resolved = DistributedRoles.resolve(listOf(s), listOf(user))
        val effective = resolved.roles.single()
        assertEquals("我的版本", effective.name)
        assertEquals(RoleOrigin.USER, effective.origin)
        assertTrue("分发层被遮蔽", resolved.shadowedIds.contains("r"))
    }

    @Test
    fun `不同 id 时三层共存`() {
        val s = skill("pack", listOf(SkillResource("agents/from-pack.md", agentMd("from-pack"))))
        val user = SubAgentRole(id = "mine", origin = RoleOrigin.USER)
        val resolved = DistributedRoles.resolve(listOf(s), listOf(user))
        assertEquals(2, resolved.roles.size)
        assertTrue(resolved.shadowedIds.isEmpty())
    }

    @Test
    fun `没有技能时只剩用户层角色`() {
        val user = listOf(SubAgentRole(id = "mine"))
        val roles = DistributedRoles.effective(emptyList(), user)
        assertEquals(1, roles.size)
        assertEquals("mine", roles.single().id)
    }

    @Test
    fun `传进来的用户角色若被误标为分发层则不当作用户层`() {
        // 防御：有人把合并结果又喂回 effective，不该把它当成用户配置重复计入。
        val bogus = SubAgentRole(id = "x", origin = RoleOrigin.DISTRIBUTED)
        val roles = DistributedRoles.effective(emptyList(), listOf(bogus))
        assertTrue("非 USER 标记的不该进用户层", roles.isEmpty())
    }
}
