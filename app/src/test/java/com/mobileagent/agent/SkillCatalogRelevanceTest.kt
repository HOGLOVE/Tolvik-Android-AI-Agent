package com.mobileagent.agent

import com.mobileagent.model.SkillConfig
import com.mobileagent.model.SkillResource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 技能目录的相关性筛选（1.23.97）。
 *
 * 与 [SkillCatalogTest] 的分工：那里锁「系统提示首段那份目录」的格式与上限（跨轮必须逐字稳定），
 * 这里锁「本轮相关技能」那一段的筛选行为——它是每轮变的，错了不会炸编译，只会让模型
 * 拿到不相关或空空的候选，所以边界要逐条钉住。
 */
class SkillCatalogRelevanceTest {

    private fun skill(
        name: String,
        description: String = "",
        id: String = name,
        resources: List<SkillResource> = emptyList()
    ) = SkillConfig(id = id, name = name, description = description, resources = resources)

    // ---- 基本筛选 ----

    @Test
    fun `空技能列表返回空`() {
        assertTrue(SkillCatalog.selectRelevant(emptyList(), "发布流程").isEmpty())
    }

    @Test
    fun `空白查询不筛也不注入`() {
        val skills = listOf(skill("tolvik-release-gate", "发包七步核对"))
        assertTrue("空白查询不该命中任何技能", SkillCatalog.selectRelevant(skills, "").isEmpty())
        assertTrue("纯空格同理", SkillCatalog.selectRelevant(skills, "   \n\t ").isEmpty())
    }

    @Test
    fun `名称命中的技能被选中`() {
        val skills = listOf(
            skill("tolvik-backlog", "待修条目捞取"),
            skill("dev-expert-pro", "编程专家")
        )
        val picked = SkillCatalog.selectRelevant(skills, "用 tolvik-backlog 拉一下待办")
        assertEquals(1, picked.size)
        assertEquals("tolvik-backlog", picked.first().name)
    }

    @Test
    fun `描述命中的技能被选中`() {
        val skills = listOf(
            skill("tolvik-release-gate", "发包前的七步只读核对"),
            skill("tolvik-i18n-audit", "翻译资源自查")
        )
        val picked = SkillCatalog.selectRelevant(skills, "帮我核对一下发包")
        assertEquals(1, picked.size)
        assertEquals("tolvik-release-gate", picked.first().name)
    }

    @Test
    fun `完全没有命中时返回空列表`() {
        val skills = listOf(skill("tolvik-backlog", "待修条目捞取"))
        // 「今天天气怎么样」与技能名/描述无任何字面交集：宁可不注入，也不给假信号
        assertTrue(SkillCatalog.selectRelevant(skills, "zzzzqqqq 完全无关的词").isEmpty())
    }

    // ---- 中文二元组 ----

    @Test
    fun `中文长句靠二元组命中`() {
        // 分词会把整句当一个词，只有 bigram 能让「技能」「列表」命中描述里的同名片段
        val skills = listOf(
            skill("skill-sorter", "技能列表的排序与搜索"),
            skill("unrelated", "数据库迁移")
        )
        val picked = SkillCatalog.selectRelevant(skills, "帮我把技能列表排一下序")
        assertEquals(1, picked.size)
        assertEquals("skill-sorter", picked.first().name)
    }

    @Test
    fun `英文单词不生成二元组噪音`() {
        // "sh" / "he" 这类碎片若参与打分，会把无关技能顶上来
        val skills = listOf(skill("shell-runner", "运行脚本"), skill("other", "别的"))
        val picked = SkillCatalog.selectRelevant(skills, "shell")
        assertEquals(1, picked.size)
        assertEquals("shell-runner", picked.first().name)
    }

    // ---- 排序与截断 ----

    @Test
    fun `名称命中排在描述命中之前`() {
        val nameHit = skill("tolvik-backlog", "无关描述")
        val descHit = skill("other-skill", "处理 tolvik-backlog 相关的事")
        val picked = SkillCatalog.selectRelevant(listOf(descHit, nameHit), "tolvik-backlog")
        assertEquals("名称命中应排第一", "tolvik-backlog", picked.first().name)
    }

    @Test
    fun `同分时保持传入顺序`() {
        val a = skill("skill-a", "关键词命中")
        val b = skill("skill-b", "关键词命中")
        val picked = SkillCatalog.selectRelevant(listOf(a, b), "关键词")
        assertEquals(listOf("skill-a", "skill-b"), picked.map { it.name })
    }

    @Test
    fun `topK 生效且默认不超过五条`() {
        val skills = (1..10).map { skill("skill-$it", "共同关键词") }
        assertEquals(SkillCatalog.DEFAULT_RELEVANT_TOP_K, SkillCatalog.selectRelevant(skills, "共同关键词").size)
        assertEquals(2, SkillCatalog.selectRelevant(skills, "共同关键词", topK = 2).size)
    }

    @Test
    fun `topK 非正数时回退默认值`() {
        val skills = (1..8).map { skill("skill-$it", "共同关键词") }
        assertEquals(
            SkillCatalog.DEFAULT_RELEVANT_TOP_K,
            SkillCatalog.selectRelevant(skills, "共同关键词", topK = 0).size
        )
    }

    // ---- 资源名命中 ----

    @Test
    fun `资源文件名也算命中依据`() {
        val skills = listOf(
            skill("gate", "核对单", resources = listOf(SkillResource("scripts/gate.sh", "echo hi"))),
            skill("other", "别的")
        )
        val picked = SkillCatalog.selectRelevant(skills, "跑一下 gate.sh")
        assertTrue("应命中带该脚本的技能", picked.any { it.name == "gate" })
    }

    // ---- 渲染 ----

    @Test
    fun `renderRelevant 空列表返回空串`() {
        assertEquals("", SkillCatalog.renderRelevant(emptyList()))
    }

    @Test
    fun `renderRelevant 逐字格式稳定`() {
        val text = SkillCatalog.renderRelevant(listOf(skill("name", "desc")))
        assertEquals(
            "\n\n与本轮请求可能相关的技能（需要时用 skill 工具加载正文）：\n- name：desc",
            text
        )
    }

    @Test
    fun `renderRelevant 不带未列出提示`() {
        // 系统提示那份目录已完整列过一遍，再说「还有 N 个」只会让模型重复去 list
        val skills = (1..12).map { skill("技能" + it.toString().padStart(2, '0'), "描".repeat(300)) }
        val text = SkillCatalog.renderRelevant(skills)
        assertFalse("不该出现未列出提示", text.contains("未列出"))
    }

    @Test
    fun `renderRelevant 受自身预算约束`() {
        // 12 条各 300 字符远超 2000，必须截断到预算内
        val skills = (1..12).map { skill("技能" + it.toString().padStart(2, '0'), "描".repeat(300)) }
        val text = SkillCatalog.renderRelevant(skills)
        assertTrue(
            "长度 ${text.length} 应不超过 ${SkillCatalog.MAX_RELEVANT_CHARS}",
            text.length <= SkillCatalog.MAX_RELEVANT_CHARS
        )
    }

    @Test
    fun `renderRelevant 单条超长时先按单行上限截断仍能成行`() {
        // 单行上限 400 远小于整段预算 2000，所以「一条都放不进预算」实际不可达：
        // 超长技能会先被 buildLine 截到 400 字符，仍能进预算。这里锁住这条链路。
        val huge = skill("huge", "描".repeat(SkillCatalog.MAX_RELEVANT_CHARS + 500))
        val text = SkillCatalog.renderRelevant(listOf(huge))
        assertTrue("截断后应仍能成行", text.contains("\n- huge："))
        assertTrue(
            "长度 ${text.length} 应不超过 ${SkillCatalog.MAX_RELEVANT_CHARS}",
            text.length <= SkillCatalog.MAX_RELEVANT_CHARS
        )
    }

    @Test
    fun `renderRelevant 单行超长时截断但不超单行上限`() {
        val long = skill("长描述", "描".repeat(5000))
        val text = SkillCatalog.renderRelevant(listOf(long))
        val line = text.removePrefix(SkillCatalog.RELEVANT_HEADER).trim()
        assertTrue("单行 ${line.length} 不应超过 ${SkillCatalog.MAX_LINE_CHARS}", line.length <= SkillCatalog.MAX_LINE_CHARS)
        assertTrue("截断行应以省略号结尾", line.endsWith("…"))
    }

    // ---- 与系统提示那份目录的隔离 ----

    @Test
    fun `render 不受相关性影响始终全量稳定输出`() {
        // 同一组技能、任何查询下，render 的结果必须一模一样（前缀缓存的前提）
        val skills = listOf(skill("a", "甲"), skill("b", "乙"), skill("c", "丙"))
        val first = SkillCatalog.render(skills)
        val second = SkillCatalog.render(skills)
        assertEquals("render 必须是纯函数", first, second)
        skills.forEach { assertTrue("render 必须列出全部技能", first.contains(it.name)) }
    }
}
