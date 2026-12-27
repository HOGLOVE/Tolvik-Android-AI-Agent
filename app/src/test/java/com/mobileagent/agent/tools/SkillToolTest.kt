package com.mobileagent.agent.tools

import com.mobileagent.model.SkillConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SkillTool 的直接单测。
 *
 * 1.23.93 之前这个工具没有任何直接用例——list/load 分支、未知名字、禁用过滤、
 * 正文截断都只靠上层（TaskSkillPrompt / InstallSkill）间接覆盖，改坏了不会红。
 */
class SkillToolTest {

    private fun skill(
        id: String,
        name: String,
        description: String = "",
        content: String = "",
        enabled: Boolean = true
    ) = SkillConfig(id = id, name = name, description = description, content = content, enabled = enabled)

    private fun args(action: String, name: String? = null): JsonObject = buildJsonObject {
        put("action", JsonPrimitive(action))
        if (name != null) put("name", JsonPrimitive(name))
    }

    private fun invoke(skills: List<SkillConfig>, action: String, name: String? = null) =
        runBlocking { SkillTool { skills }.invoke(args(action, name)) }

    @Test
    fun `list 返回名称与描述`() {
        val result = invoke(
            listOf(
                skill("1", "天气助手", description = "查询天气"),
                skill("2", "笔记", description = "记点东西")
            ),
            action = "list"
        )
        assertFalse(result.isError)
        assertTrue(result.text.contains("天气助手：查询天气"))
        assertTrue(result.text.contains("笔记：记点东西"))
    }

    @Test
    fun `list 在无技能时给出占位文案`() {
        val result = invoke(emptyList(), action = "list")
        assertFalse(result.isError)
        assertTrue(result.text.contains("没有可用技能"))
    }

    /** 禁用的技能既不出现在 list 里，也不能被 load——enabled 过滤是唯一入口。 */
    @Test
    fun `禁用的技能不出现在 list 也不可 load`() {
        val skills = listOf(
            skill("1", "启用的", content = "正文A"),
            skill("2", "禁用的", content = "正文B", enabled = false)
        )
        val list = invoke(skills, action = "list")
        assertTrue(list.text.contains("启用的"))
        assertFalse("禁用技能不该出现在目录里", list.text.contains("禁用的"))

        val load = invoke(skills, action = "load", name = "禁用的")
        assertTrue("禁用技能不该被加载", load.isError)
    }

    @Test
    fun `load 返回正文原文`() {
        val result = invoke(listOf(skill("1", "s", content = "第一步\n第二步")), action = "load", name = "s")
        assertFalse(result.isError)
        assertEquals("第一步\n第二步", result.text)
        assertFalse(result.truncated)
    }

    /** 未知名字要报错并列出可用技能，避免模型在错的路径上反复重试。 */
    @Test
    fun `load 未知名字报错并列出可用技能`() {
        val result = invoke(listOf(skill("1", "存在的")), action = "load", name = "不存在的")
        assertTrue(result.isError)
        assertTrue(result.text.contains("没有名为「不存在的」的技能"))
        assertTrue("错误信息里要给出可用清单", result.text.contains("存在的"))
    }

    /** action 缺省时按 list 处理（requiredArgs 之外的宽松兜底）。 */
    @Test
    fun `action 缺省按 list 处理`() {
        val result = runBlocking { SkillTool { listOf(skill("1", "x", description = "d")) }.invoke(JsonObject(emptyMap())) }
        assertFalse(result.isError)
        assertTrue(result.text.contains("x：d"))
    }

    /** 超长正文必须截断，并且明确告知模型「这是半截」以及**本工具自己**的续读办法。 */
    @Test
    fun `超长正文被截断且标记 truncated`() {
        val huge = "A".repeat(SkillTool.MAX_BODY_CHARS + 5_000)
        val result = invoke(listOf(skill("1", "大技能", content = huge)), action = "load", name = "大技能")
        assertFalse(result.isError)
        assertTrue("应标记 truncated", result.truncated)
        assertTrue("正文部分应保留前 N 字符", result.text.startsWith("A".repeat(100)))
        assertTrue("要明说已截断", result.text.contains("技能正文已截断"))
        assertTrue("要给出 offset 续读办法", result.text.contains("offset="))
        // 技能是全局的、工作区可切换、UI 新建的技能在工作区里没有文件：
        // 指模型去 read_file 读 SKILL.md 是一条走不通的指引，不能回潮
        assertFalse(
            "截断提示不得指向 read_file（该文件可能不存在）",
            result.text.contains("read_file")
        )
        assertTrue(
            "返回长度应显著小于原文（含提示尾巴）",
            result.text.length < huge.length
        )
    }

    /** 用 offset 接着读剩余正文：截断之后必须真的读得到后文。 */
    @Test
    fun `offset 续读能取到剩余正文`() {
        val huge = "A".repeat(SkillTool.MAX_BODY_CHARS) + "TAIL_ONLY_HERE"
        val first = invoke(listOf(skill("1", "大技能", content = huge)), action = "load", name = "大技能")
        assertTrue(first.truncated)

        val second = runBlocking {
            SkillTool { listOf(skill("1", "大技能", content = huge)) }.invoke(
                buildJsonObject {
                    put("action", JsonPrimitive("load"))
                    put("name", JsonPrimitive("大技能"))
                    put("offset", JsonPrimitive(SkillTool.MAX_BODY_CHARS))
                }
            )
        }
        assertFalse(second.isError)
        assertFalse("已到末尾，不应再标截断", second.truncated)
        assertTrue("续读要说明从第几字符起", second.text.startsWith("（接上：从第"))
        assertTrue("剩余正文必须拿得到", second.text.contains("TAIL_ONLY_HERE"))
    }

    /** offset 传负数按 0 处理，不能崩也不能返回空。 */
    @Test
    fun `offset 负数按 0 处理`() {
        val content = "C".repeat(50)
        val result = runBlocking {
            SkillTool { listOf(skill("1", "负偏移", content = content)) }.invoke(
                buildJsonObject {
                    put("action", JsonPrimitive("load"))
                    put("name", JsonPrimitive("负偏移"))
                    put("offset", JsonPrimitive(-100))
                }
            )
        }
        assertFalse(result.isError)
        assertEquals(content, result.text)
    }

    /** offset 超出正文长度时明确报错，而不是返回空串让模型以为读到了空内容。 */
    @Test
    fun `offset 超出正文长度报错`() {
        val result = runBlocking {
            SkillTool { listOf(skill("1", "短技能", content = "abc")) }.invoke(
                buildJsonObject {
                    put("action", JsonPrimitive("load"))
                    put("name", JsonPrimitive("短技能"))
                    put("offset", JsonPrimitive(999))
                }
            )
        }
        assertTrue(result.isError)
        assertTrue(result.text.contains("offset 超出技能正文长度"))
    }

    /** 边界：正好等于上限时不截断，避免 off-by-one 把正常技能切成半截。 */
    @Test
    fun `正文正好等于上限时不截断`() {
        val exact = "B".repeat(SkillTool.MAX_BODY_CHARS)
        val result = invoke(listOf(skill("1", "边界", content = exact)), action = "load", name = "边界")
        assertFalse(result.truncated)
        assertEquals(exact, result.text)
    }

    /** 工具声明为只读，且登记在 FORCE_STOP 豁免名单里（见 ToolReadOnlyPolicyTest）。 */
    @Test
    fun `工具声明为只读`() {
        val tool = SkillTool { emptyList() }
        assertTrue(tool.isReadOnly)
        assertEquals("skill", tool.name)
    }

    @Test
    fun `info 支持按 id 或 name 定位并包含已停用技能`() = runBlocking {
        val tool = SkillTool {
            listOf(skill("skill-42", "隐藏技能", description = "描述", content = "正文", enabled = false))
        }
        val byId = tool.invoke(
            buildJsonObject {
                put("action", JsonPrimitive("info"))
                put("id", JsonPrimitive("skill-42"))
            }
        )
        assertFalse(byId.isError)
        assertTrue(byId.text.contains("隐藏技能"))
        assertTrue(byId.text.contains("已停用"))
    }
}
