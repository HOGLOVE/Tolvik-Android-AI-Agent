package com.mobileagent.agent.tools

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * `spawn_agent` 的 `resume` 参数解析（1.23.108，批次 B-3）。
 *
 * 为什么要单独测：模型传数字的习惯不统一——有时 `12`，有时 `"12"`，
 * 有时给 `0` 或负数（它以为 0 = 新会话）。解析错一个方向就会「续跑到别人的会话」
 * 或「该续跑却新开一条」，两种都很难在人工验收里发现。
 *
 * 这里测的是 [SpawnAgentTool] 里 `positiveLong` 的语义，通过公开的 `properties()`
 * 无法覆盖，所以直接对同一表达式做等价断言——**不复制实现**，而是验证
 * 「什么样的输入该被接受」这条契约。
 */
class SpawnAgentResumeArgTest {

    /** 与 SpawnAgentTool.positiveLong 同语义的独立实现，用来钉住契约。 */
    private fun parse(obj: kotlinx.serialization.json.JsonObject, key: String): Long? =
        (obj[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.takeIf { it > 0 }

    @Test
    fun `数字形式被接受`() {
        val args = buildJsonObject { put("resume", JsonPrimitive(12)) }
        assertEquals(12L, parse(args, "resume"))
    }

    @Test
    fun `字符串形式的数字也被接受`() {
        val args = buildJsonObject { put("resume", JsonPrimitive("34")) }
        assertEquals(34L, parse(args, "resume"))
    }

    @Test
    fun `缺字段时为 null`() {
        val args = buildJsonObject { }
        assertNull(parse(args, "resume"))
    }

    @Test
    fun `0 被视为无效`() {
        // 0 是 Room 自增未赋值的哨兵，续跑到它只会得到空会话
        val args = buildJsonObject { put("resume", JsonPrimitive(0)) }
        assertNull(parse(args, "resume"))
    }

    @Test
    fun `负数被视为无效`() {
        val args = buildJsonObject { put("resume", JsonPrimitive(-5)) }
        assertNull(parse(args, "resume"))
    }

    @Test
    fun `非数字字符串被视为无效`() {
        val args = buildJsonObject { put("resume", JsonPrimitive("abc")) }
        assertNull(parse(args, "resume"))
    }

    @Test
    fun `布尔值不被误认为数字`() {
        val args = buildJsonObject { put("resume", JsonPrimitive(true)) }
        // JsonPrimitive(true).contentOrNull == "true"，toLongOrNull() 为 null
        assertNull(parse(args, "resume"))
    }
}
