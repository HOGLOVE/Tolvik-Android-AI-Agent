package com.mobileagent.model

import com.mobileagent.data.repo.MemoryRecallConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 检索模板的字符预算兼容性回归（1.23.99）。
 *
 * 背景：`budgetChars` 是新增字段，而模板以 JSON 存在 prefs 里。
 * 老用户升级后读到的是**不含该字段的旧 JSON**——如果新字段没带默认值，
 * kotlinx.serialization 会直接抛 MissingFieldException，`decodeRecallPresets`
 * 的 runCatching 兜底把整份模板吞成空列表，用户看到的是「模板全没了」。
 *
 * 这组用例锁的就是那条路径：缺字段必须回退默认值，不能整体丢失。
 */
class RecallPresetBudgetTest {

    /** 1.23.98 及更早版本写下的模板 JSON：只有 6 个字段，没有 budgetChars。 */
    private val legacyJson = """
        [{"id":"preset-1","name":"写代码","categoryOrder":["项目","事实"],
          "triggers":{"项目":["kotlin"]},"topK":6,"perCategoryQuota":2}]
    """.trimIndent()

    @Test
    fun `旧模板缺 budgetChars 时回退默认值而不是整份丢失`() {
        val presets = decodeRecallPresets(legacyJson)

        assertEquals("旧 JSON 必须能解出来，不能因缺字段退回空列表", 1, presets.size)
        assertEquals("写代码", presets[0].name)
        assertEquals("缺字段回退默认预算", MemoryRecallConfig.DEFAULT_BUDGET_CHARS, presets[0].budgetChars)
        // 其余字段照旧可读，证明不是「解出了个空壳」
        assertEquals(6, presets[0].topK)
        assertEquals(2, presets[0].perCategoryQuota)
        assertEquals(listOf("项目", "事实"), presets[0].categoryOrder)
    }

    @Test
    fun `新模板往返编码解码后预算不丢`() {
        val original = RecallPreset(
            id = "preset-1",
            name = "长会话",
            categoryOrder = listOf("偏好"),
            triggers = mapOf("偏好" to listOf("简洁")),
            topK = 12,
            perCategoryQuota = 4,
            budgetChars = 3200
        )

        val restored = decodeRecallPresets(encodeRecallPresets(listOf(original)))

        assertEquals(1, restored.size)
        assertEquals(original, restored[0])
        assertEquals(3200, restored[0].budgetChars)
    }

    @Test
    fun `编码时 budgetChars 显式写入 JSON`() {
        val json = encodeRecallPresets(
            listOf(RecallPreset(id = "preset-1", name = "x", budgetChars = 1600))
        )

        // WireJson.encoding 开了 encodeDefaults，所以等于默认值的字段也会落盘；
        // 这里断言的是「这个键确实存在」，否则下一版读回来只能靠默认值，用户改的值会静默丢失。
        assertTrue("预算必须真的写进 JSON，否则改过的值读不回来", json.contains("budgetChars"))
        assertTrue(json.contains("1600"))
    }

    @Test
    fun `空列表仍存空串`() {
        assertEquals("", encodeRecallPresets(emptyList()))
        assertTrue(decodeRecallPresets("").isEmpty())
    }

    @Test
    fun `坏 JSON 退回空列表不抛异常`() {
        assertTrue(decodeRecallPresets("{不是合法 JSON").isEmpty())
    }
}
