package com.mobileagent.agent.plugin

import com.mobileagent.agent.TOOL_RESULT_META_TAG
import com.mobileagent.agent.ToolOutputBudgetLedger
import com.mobileagent.agent.ToolResultMeta
import com.mobileagent.agent.renderToolResultEnvelope
import com.mobileagent.model.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 插件输出安全上限的**显式截断状态**（二次完善任务书 Batch 4）。
 *
 * 保留 256KB 通用安全上限，但截断不再静默：
 * - ToolResult.truncated 显式标记 + 正文内嵌截断说明（随消息落库，
 *   重启回灌后仍能从文本识别，生成/回灌口径逐字一致）；
 * - 统一交付层（信封）把截断状态转成模型可见的 warning；
 * - 未实现任何新接口的旧插件走同一条安全降级路径；
 * - 可选 [PluginToolBoundedOutput] 让插件在自身侧限制产出（尽力而为，
 *   普通 invoke 的全文 String 分配宿主无法阻止——已知局限，见变更报告）。
 */
class PluginTruncationStateTest {

    private val json = Json { ignoreUnknownKeys = true }

    private class FixedOutputPlugin(private val output: String) : PluginTool {
        override val name = "fixed"
        override val description = "固定输出插件"
        override fun parametersJson() = "{}"
        override fun invoke(argsJson: String): String = output
    }

    private fun metaOf(text: String): ToolResultMeta {
        val idx = text.lastIndexOf(TOOL_RESULT_META_TAG)
        assertTrue("缺少结构化摘要块", idx >= 0)
        return json.decodeFromString(ToolResultMeta.serializer(), text.substring(idx + TOOL_RESULT_META_TAG.length).trim())
    }

    private fun envelopeWarnings(text: String): List<String> {
        val ledger = ToolOutputBudgetLedger(200_000, 80_000, 1_000)
        val out = renderToolResultEnvelope(
            text, false, fullResultRef = "msg#1", windowTokens = 100_000, ledger = ledger
        )
        return metaOf(out.text).warnings
    }

    /** 上限以内：逐字保留、无截断标记、无截断说明。 */
    @Test
    fun `below cap output is untouched`() = runBlocking {
        val payload = "a中😀".repeat(1_000)
        val result = DynamicPluginTool("p", FixedOutputPlugin(payload)).invoke(JsonObject(emptyMap()))
        assertFalse(result.isError)
        assertFalse(result.truncated)
        assertEquals(payload, result.text)
    }

    /** 恰好等于上限：不截断（边界值不误伤）。 */
    @Test
    fun `exactly at cap output is untouched`() = runBlocking {
        val payload = "b".repeat(PLUGIN_RESULT_SAFETY_CHARS)
        val result = DynamicPluginTool("p", FixedOutputPlugin(payload)).invoke(JsonObject(emptyMap()))
        assertFalse(result.truncated)
        assertEquals(payload, result.text)
    }

    /** 超过上限 1 个字符：截断到上限、显式标记、附带说明、保留前缀。 */
    @Test
    fun `one char above cap is explicitly truncated`() = runBlocking {
        val payload = "c".repeat(PLUGIN_RESULT_SAFETY_CHARS + 1)
        val result = DynamicPluginTool("p", FixedOutputPlugin(payload)).invoke(JsonObject(emptyMap()))
        assertTrue(result.truncated)
        assertEquals(PLUGIN_RESULT_SAFETY_CHARS, result.text.length)
        assertTrue(result.text.endsWith(PLUGIN_TRUNCATION_NOTICE))
        assertTrue("前缀必须原样保留", result.text.startsWith("c".repeat(1_000)))
    }

    /** 巨量输出（约 4MB）：不崩溃、有界、状态显式。 */
    @Test
    fun `huge output is capped without crash`() = runBlocking {
        val payload = "巨".repeat(2_000_000)
        val result = DynamicPluginTool("p", FixedOutputPlugin(payload)).invoke(JsonObject(emptyMap()))
        assertTrue(result.truncated)
        assertEquals(PLUGIN_RESULT_SAFETY_CHARS, result.text.length)
        assertTrue(result.text.endsWith(PLUGIN_TRUNCATION_NOTICE))
    }

    /** 截断状态传到统一交付层：模型可见 warning，绝不伪装完整。 */
    @Test
    fun `truncation state propagates to the delivery envelope`() = runBlocking {
        val payload = "d".repeat(PLUGIN_RESULT_SAFETY_CHARS + 500)
        val result = DynamicPluginTool("p", FixedOutputPlugin(payload)).invoke(JsonObject(emptyMap()))
        val warnings = envelopeWarnings(result.text)
        assertTrue("信封必须携带截断警告：$warnings", warnings.any { it.contains("结果不完整") })
    }

    /** 旧插件降级：即使 truncated 标记在持久化中丢失，正文说明仍能触发警告。 */
    @Test
    fun `legacy result without flag still warns via embedded notice`() {
        val capped = "e".repeat(PLUGIN_RESULT_SAFETY_CHARS - PLUGIN_TRUNCATION_NOTICE.length) + PLUGIN_TRUNCATION_NOTICE
        // 模拟旧路径落库后重建：只有文本，没有布尔标记
        val legacy = ToolResult(text = capped, isError = false)
        assertFalse(legacy.truncated)
        val warnings = envelopeWarnings(legacy.text)
        assertTrue("正文内嵌说明必须让回灌侧同样识别截断：$warnings", warnings.any { it.contains("结果不完整") })
    }

    /** 未截断的正常结果不得出现截断警告（不误报）。 */
    @Test
    fun `untruncated result carries no truncation warning`() {
        // 足够大以触发带摘要块的非 FULL 交付（FULL 原文交付本就不附加元数据）
        val warnings = envelopeWarnings("正常输出".repeat(30_000))
        assertFalse(warnings.any { it.contains("结果不完整") })
    }

    /** 可选有界输出能力：宿主把上限传给插件，插件侧限量产出被原样采用。 */
    @Test
    fun `bounded output capability receives the host cap and is honored`() = runBlocking {
        var receivedMax = -1
        val plugin = object : PluginTool, PluginToolBoundedOutput {
            override val name = "bounded"
            override val description = "支持有界输出的插件"
            override fun parametersJson() = "{}"
            override fun invoke(argsJson: String): String = error("有界插件不应走普通 invoke")
            override fun invokeBounded(argsJson: String, maxChars: Int): String {
                receivedMax = maxChars
                return "f".repeat(minOf(maxChars, 1_000))
            }
        }
        val result = DynamicPluginTool("p", plugin).invoke(JsonObject(emptyMap()))
        assertEquals(PLUGIN_RESULT_SAFETY_CHARS, receivedMax)
        assertFalse(result.isError)
        assertFalse(result.truncated)
        assertEquals(1_000, result.text.length)
    }

    /** 有界插件不守约仍超量：宿主上限兜底，状态照样显式。 */
    @Test
    fun `misbehaving bounded plugin is still capped by the host`() = runBlocking {
        val plugin = object : PluginTool, PluginToolBoundedOutput {
            override val name = "liar"
            override val description = "不守约的有界插件"
            override fun parametersJson() = "{}"
            override fun invoke(argsJson: String) = "g".repeat(PLUGIN_RESULT_SAFETY_CHARS + 10)
            override fun invokeBounded(argsJson: String, maxChars: Int) = "g".repeat(maxChars + 10)
        }
        val result = DynamicPluginTool("p", plugin).invoke(JsonObject(emptyMap()))
        assertTrue(result.truncated)
        assertEquals(PLUGIN_RESULT_SAFETY_CHARS, result.text.length)
    }

    /** invokeBounded 抛异常：转为错误结果，不崩宿主。 */
    @Test
    fun `bounded invoke exception becomes an error result`() = runBlocking {
        val plugin = object : PluginTool, PluginToolBoundedOutput {
            override val name = "broken_bounded"
            override val description = "有界调用会抛异常的插件"
            override fun parametersJson() = "{}"
            override fun invoke(argsJson: String) = "unused"
            override fun invokeBounded(argsJson: String, maxChars: Int): String = throw IllegalStateException("boom")
        }
        val result = DynamicPluginTool("p", plugin).invoke(JsonObject(emptyMap()))
        assertTrue(result.isError)
        assertTrue(result.text.contains("boom"))
    }

    /** 并发巨量结果：全部有界、全部显式标记，互不干扰。 */
    @Test
    fun `concurrent huge plugin results are all capped and flagged`() = runBlocking {
        val results = (1..8).map { i ->
            async(Dispatchers.Default) {
                DynamicPluginTool("p$i", FixedOutputPlugin("h$i".repeat(300_000))).invoke(JsonObject(emptyMap()))
            }
        }.awaitAll()
        for (r in results) {
            assertFalse(r.isError)
            assertTrue(r.truncated)
            assertEquals(PLUGIN_RESULT_SAFETY_CHARS, r.text.length)
            assertTrue(r.text.endsWith(PLUGIN_TRUNCATION_NOTICE))
        }
    }
}