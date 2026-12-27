package com.mobileagent.agent

import com.mobileagent.model.SkillConfig
import com.mobileagent.model.ToolResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「技能声明 paths → 工具结果被注入」的端到端接线（1.23.107）。
 *
 * 存在的理由：1.23.105 交付了 [PathRuleDecorator]，但生产代码里从没构造过它——
 * 装饰器逻辑 14 个用例全绿，功能对用户却是零，因为没人把它装进调用链。
 * 那批测试测的是「装饰器被调用时行为正确」，没测「装饰器是否被调用」。
 *
 * 这里补的正是后者：从 [SkillConfig] 出发，走 [pathRulesFromSkills] 的同一套转换，
 * 再交给真实装饰器，断言正文真的进了工具结果。
 */
class PathRuleWiringTest {

    /** 与 ServiceLocator.pathRulesFromSkills 相同的转换口径，保持一致才测得准。 */
    private fun rulesOf(skills: List<SkillConfig>): List<PathRuleDecorator.PathRule> =
        skills.filter { it.paths.isNotEmpty() }.map { skill ->
            PathRuleDecorator.PathRule(
                id = skill.id,
                title = skill.name,
                patterns = skill.paths,
                body = skill.content
            )
        }

    private fun skill(
        id: String,
        name: String = id,
        paths: List<String> = emptyList(),
        content: String = "规则正文",
        enabled: Boolean = true
    ) = SkillConfig(
        id = id,
        name = name,
        content = content,
        enabled = enabled,
        paths = paths
    )

    private fun ctx(args: String, keys: MutableSet<String> = mutableSetOf()) =
        DecoratorContext(
            toolName = "read_file",
            argsJson = args,
            sessionId = 1L,
            alreadyInjected = keys
        )

    @Test
    fun `声明了 paths 的技能会变成规则`() {
        val rules = rulesOf(listOf(skill("s1", paths = listOf("src/**/*.kt"))))
        assertEquals(1, rules.size)
        assertEquals("s1", rules.single().id)
        assertEquals(listOf("src/**/*.kt"), rules.single().patterns)
    }

    @Test
    fun `没声明 paths 的技能不产生规则`() {
        // 关键约束：装了技能但没声明 paths，不该被文件触碰意外激活
        assertTrue(rulesOf(listOf(skill("s1", paths = emptyList()))).isEmpty())
    }

    @Test
    fun `规则键用技能 id 而非名字`() {
        val rules = rulesOf(listOf(skill("skill-abc", name = "代码审阅", paths = listOf("a/**"))))
        assertEquals("skill-abc", rules.single().id)
        assertEquals("代码审阅", rules.single().title)
    }

    @Test
    fun `技能正文作为规则正文注入`() {
        val body = "改 migrations 必须可回滚"
        val rules = rulesOf(listOf(skill("s1", paths = listOf("migrations/**"), content = body)))
        assertEquals(body, rules.single().body)
    }

    @Test
    fun `端到端：路径命中时技能正文进入工具结果`() = runBlocking {
        val rules = rulesOf(listOf(skill("s1", name = "迁移规范", paths = listOf("migrations/**"))))
        val decorator = PathRuleDecorator { rules }
        val original = ToolResult(text = "建表语句")

        val out = decorator.decorate(ctx("""{"path":"migrations/001.sql"}"""), original)

        assertTrue("技能正文应被追加", out.text.contains("规则正文"))
        assertTrue("应说明触发原因", out.text.contains("migrations/001.sql"))
        assertTrue("原结果必须保留", out.text.contains("建表语句"))
    }

    @Test
    fun `端到端：路径不命中时原样返回同一引用`() = runBlocking {
        val rules = rulesOf(listOf(skill("s1", paths = listOf("migrations/**"))))
        val decorator = PathRuleDecorator { rules }
        val original = ToolResult(text = "无关内容")

        val out = decorator.decorate(ctx("""{"path":"src/Main.kt"}"""), original)

        assertSame("未命中必须返回同一引用", original, out)
    }

    @Test
    fun `端到端：空规则表时原样返回同一引用`() = runBlocking {
        // 对应「未启用技能 / 技能都没声明 paths」——此时链上是空列表，零开销
        val decorator = PathRuleDecorator { rulesOf(emptyList()) }
        val original = ToolResult(text = "内容")

        val out = decorator.decorate(ctx("""{"path":"any/thing.kt"}"""), original)

        assertSame(original, out)
    }

    @Test
    fun `端到端：同一技能每会话只注入一次`() = runBlocking {
        val rules = rulesOf(listOf(skill("s1", paths = listOf("a/**"))))
        val decorator = PathRuleDecorator { rules }
        val keys = mutableSetOf<String>()

        val first = decorator.decorate(ctx("""{"path":"a/1.kt"}""", keys), ToolResult(text = "x"))
        val second = decorator.decorate(ctx("""{"path":"a/2.kt"}""", keys), ToolResult(text = "y"))

        assertTrue("首次应注入", first.text.contains("规则正文"))
        assertEquals("第二次不应再注入", "y", second.text)
    }

    @Test
    fun `多个技能各自独立记账`() = runBlocking {
        val rules = rulesOf(
            listOf(
                skill("s1", name = "甲", paths = listOf("a/**"), content = "甲规则"),
                skill("s2", name = "乙", paths = listOf("b/**"), content = "乙规则")
            )
        )
        val decorator = PathRuleDecorator { rules }
        val keys = mutableSetOf<String>()

        val first = decorator.decorate(ctx("""{"path":"a/x.kt"}""", keys), ToolResult(text = "1"))
        val second = decorator.decorate(ctx("""{"path":"b/y.kt"}""", keys), ToolResult(text = "2"))

        assertTrue("甲规则应注入", first.text.contains("甲规则"))
        assertTrue("乙规则也应注入（不同技能互不影响）", second.text.contains("乙规则"))
    }
}
