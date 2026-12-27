package com.mobileagent.agent

import com.mobileagent.model.SkillConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 技能目录渲染的上限与格式测试。
 *
 * 这段文本是每个新会话固定付出的系统提示前缀，格式必须逐字稳定（否则缓存前缀失效），
 * 同时必须有上限（否则装几十个技能或某个超长 description 会把前缀撑爆）。
 */
class SkillCatalogTest {

    private fun skill(name: String, description: String, id: String = name) =
        SkillConfig(id = id, name = name, description = description)

    /** 按目标长度填充 description，用于构造接近真实的技能规模。 */
    private fun filler(length: Int): String = "技".repeat(length)

    /** 用例 1：没有任何启用技能时不注入任何内容（空串，连标题都不出）。 */
    @Test
    fun emptyListRendersEmptyString() {
        assertEquals("", SkillCatalog.render(emptyList()))
    }

    /** 用例 2：单条技能的输出与改动前逐字一致，保证现有提示前缀不失效。 */
    @Test
    fun singleSkillKeepsExactLegacyFormat() {
        val text = SkillCatalog.render(listOf(skill("name", "desc")))
        assertEquals("\n\n可用的技能包（需要时用 skill 工具加载正文）：\n- name：desc", text)
    }

    /** 用例 3：9 个内置技能规模的目录不应触发任何截断（总长 2066 字符、单行最长约 327）。 */
    @Test
    fun realisticBuiltinCatalogTriggersNoTruncation() {
        // 9 个内置技能的真实名字与实测 description 长度（tools/skills/*/SKILL.md），
        // 合计 2066 字符、最长单行约 326 字符（仍未到 400 的单行上限）。
        val names = listOf(
            "tolvik-p6-acceptance",
            "tolvik-backlog",
            "tolvik-workflow",
            "tolvik-release-gate",
            "tolvik-memory-sync",
            "tolvik-static-check",
            "tolvik-realdev-checklist",
            "tolvik-recycle-find",
            "tolvik-i18n-audit"
        )
        // 与上面的名字一一对应，是各技能 description 的实测字符数
        val descLengths = listOf(298, 297, 250, 215, 173, 165, 144, 143, 140)
        val skills = names.mapIndexed { index, base ->
            skill(base, filler(descLengths[index]), id = "skill-$index")
        }
        // 名字+描述本身 1990 字符；渲染成目录时每行还要加 "\n- " 与 "：" 共 4 字符（9 行 = 36），
        // 再加 HEADER，就是注入系统提示的 2066 字符。
        assertEquals("name+description 合计应与实测一致", 1990, skills.sumOf { it.name.length + it.description.length })
        assertEquals("最长 name 应与实测一致", 24, skills.maxOf { it.name.length })
        assertEquals("最长 description 应与实测一致", 298, skills.maxOf { it.description.length })

        val text = SkillCatalog.render(skills)
        assertFalse("不该出现单行截断标记", text.contains("…"))
        assertFalse("不该出现未列出提示", text.contains("未列出"))
        names.forEach { base ->
            assertTrue("缺少技能 $base", text.contains(base))
        }
        // 无截断时总长严格等于标题 + 各条原文，说明没有额外开销
        val expected = SkillCatalog.HEADER.length + skills.sumOf {
            "\n- ${it.name}：${it.description}".length
        }
        assertEquals(expected, text.length)
    }

    /** 用例 4：单条 description 5000 字符被截断到上限内、以省略号收尾，且不影响其它技能。 */
    @Test
    fun overlongDescriptionIsTruncatedAndOthersSurvive() {
        val long = skill("长描述技能", filler(5000), id = "long")
        val short = skill("短技能", "短描述", id = "short")
        val text = SkillCatalog.render(listOf(long, short))

        val lines = text.removePrefix(SkillCatalog.HEADER).split("\n").filter { it.isNotEmpty() }
        assertEquals("两条技能都应成行", 2, lines.size)
        val longLine = lines.first { it.contains("长描述技能") }
        assertTrue(
            "截断后长度 ${longLine.length} 应不超过 ${SkillCatalog.MAX_LINE_CHARS}",
            longLine.length <= SkillCatalog.MAX_LINE_CHARS
        )
        assertTrue("截断行应以省略号结尾", longLine.endsWith("…"))
        assertTrue("短技能应完整保留", text.contains("\n- 短技能：短描述"))
    }

    /** 用例 5：30 条各 300 字符时触发总量上限，超出部分折叠成一行提示。 */
    @Test
    fun totalBudgetStopsAppendingAndReportsRemaining() {
        val skills = (1..30).map { index ->
            skill("技能" + index.toString().padStart(2, '0'), filler(300), id = "skill-$index")
        }
        val text = SkillCatalog.render(skills)
        assertTrue(
            "结果长度 ${text.length} 应不超过上限加提示行余量",
            text.length <= SkillCatalog.MAX_TOTAL_CHARS + 200
        )
        assertTrue("应出现未列出提示", text.contains("未列出"))
        // 提示行要说明还剩多少条，剩余数量必须与实际折叠条数一致
        val listed = text.removePrefix(SkillCatalog.HEADER).split("\n")
            .count { it.startsWith("- ") && !it.startsWith("- …") }
        assertTrue("至少列出 1 条", listed >= 1)
        assertTrue("未列出的条数应为正", listed < skills.size)
        assertTrue("剩余数量应与折叠条数一致", text.contains("另有 ${skills.size - listed} 个技能未列出"))
    }

    /** 用例 6：渲染顺序与传入顺序一致。 */
    @Test
    fun orderIsPreserved() {
        val text = SkillCatalog.render(
            listOf(skill("a", "甲"), skill("b", "乙"), skill("c", "丙"))
        )
        val indexA = text.indexOf("\n- a：")
        val indexB = text.indexOf("\n- b：")
        val indexC = text.indexOf("\n- c：")
        assertTrue("a 应在 b 之前", indexA in 0 until indexB)
        assertTrue("b 应在 c 之前", indexB in 0 until indexC)
    }
}
