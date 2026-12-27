package com.mobileagent.agent

import com.mobileagent.agent.plugin.DynamicPluginTool
import com.mobileagent.agent.plugin.PluginTool
import com.mobileagent.agent.plugin.PluginToolOutputCapabilities
import com.mobileagent.agent.plugin.js.HostBridge
import com.mobileagent.agent.plugin.js.JsPluginTool
import com.mobileagent.agent.plugin.js.JsRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 通用性与架构审计的回归守卫（任务书 Batch 8 + 测试类别：策略选择）。
 *
 * 策略只能由「能力元数据 + 结果大小 + 错误标志 + 剩余预算 + 可读性」决定，
 * 不允许按工具名 / 模型家族 / 插件专有字段分支。
 */
class ToolOutputGeneralityTest {

    // ---------- 策略选择矩阵（行为级） ----------

    private fun decide(
        strategy: ToolOutputStrategy = ToolOutputStrategy.AUTO,
        paging: Boolean = false,
        total: Int = 10_000,
        // 显式小额度：表达的是「结果超出内联额度」这件事本身，而不是某个默认常量的数值
        cap: Int = 3_000,
        hasRef: Boolean = true,
        failure: Boolean = false,
        rereadable: Boolean = true
    ) = decideToolOutputStrategy(
        policy = ToolOutputPolicy(strategy = strategy),
        metadata = ToolOutputMetadata(
            supportsPaging = paging,
            supportsOffset = paging,
            rereadableByRef = rereadable
        ),
        totalChars = total, capChars = cap, hasRef = hasRef, failure = failure
    )

    @Test
    fun `策略矩阵只随能力大小错误与额度变化`() {
        // AUTO：放得下 → FULL
        assertEquals(ToolOutputStrategy.FULL, decide(total = 1000))
        // AUTO：放不下、无引用 → TRUNCATE
        assertEquals(ToolOutputStrategy.TRUNCATE, decide(hasRef = false))
        // AUTO：放不下、有引用、额度够一页 → PAGED（1.23.86：落库后可凭 ref 续读，不依赖分页标签）
        assertEquals(ToolOutputStrategy.PAGED, decide())
        // AUTO：声明分页且一页放得下 → PAGED
        assertEquals(ToolOutputStrategy.PAGED, decide(paging = true))
        // AUTO：额度极小 → 仅摘要
        assertEquals(ToolOutputStrategy.SUMMARY, decide(cap = 300))
        // 失败结果在极小额度下也绝不降级为仅摘要
        assertEquals(ToolOutputStrategy.SUMMARY_WITH_REFERENCE, decide(cap = 300, failure = true))
        // 显式 FULL 放不下 → 有引用降级摘要+引用，无引用截断
        assertEquals(ToolOutputStrategy.SUMMARY_WITH_REFERENCE, decide(strategy = ToolOutputStrategy.FULL))
        assertEquals(ToolOutputStrategy.TRUNCATE, decide(strategy = ToolOutputStrategy.FULL, hasRef = false))
        // 显式 PAGED 但一页放不下有效正文 → 不得选 PAGED
        assertEquals(ToolOutputStrategy.SUMMARY, decide(strategy = ToolOutputStrategy.PAGED, paging = true, cap = 100))
        // 显式 SUMMARY 遇到失败 → 错因必须可见
        assertEquals(ToolOutputStrategy.SUMMARY_WITH_REFERENCE, decide(strategy = ToolOutputStrategy.SUMMARY, failure = true))
        // 显式 PAGED 是工具作者的明确声明（基线语义）：宿主可对落库全文按页续读；
        // 但没有引用时仍必须截断，不得假装能续读
        assertEquals(ToolOutputStrategy.TRUNCATE, decide(strategy = ToolOutputStrategy.PAGED, hasRef = false))
        // 声明「宿主无法按引用续读」且不声明分页能力 → 只能摘要 + 引用
        assertEquals(ToolOutputStrategy.SUMMARY_WITH_REFERENCE, decide(rereadable = false))
    }

    @Test
    fun `同一能力 JSON 经 Java 插件与 JS 插件包装得到完全一致的元数据`() {
        val json = """{"resultType":"records","supportsPaging":true,"supportsOffset":true,"maxPageChars":6000,"suggestedStrategy":"PAGED"}"""
        val javaPlugin = object : PluginTool, PluginToolOutputCapabilities {
            override val name = "same"
            override val description = "d"
            override fun parametersJson() = "{}"
            override fun invoke(argsJson: String) = "ok"
            override fun outputCapabilitiesJson() = json
        }
        val javaMeta = DynamicPluginTool("p", javaPlugin).outputMetadata

        val bridge = object : HostBridge {
            override fun log(message: String) {}
            override fun kvGet(key: String): String? = null
            override fun kvSet(key: String, value: String) {}
            override fun kvDel(key: String) {}
            override fun workspaceList(path: String) = ""
            override fun workspaceRead(path: String) = ""
            override fun workspaceWrite(path: String, content: String) = ""
            override fun http(method: String, url: String, headers: String, body: String) = ""
            override fun github(pathOrUrl: String, method: String, headersJson: String, body: String) = ""
        }
        val script = """
            function tools() {
              return [{
                name: "same", description: "d",
                parameters: { type: "object", properties: {} },
                output: $json,
                invoke: function (args) { return "ok"; }
              }];
            }
        """.trimIndent()
        val jsMeta = JsPluginTool("p", JsRuntime.tools(JsRuntime.load(script, bridge)!!).single()).outputMetadata
        assertEquals(javaMeta, jsMeta)
    }

    @Test
    fun `未知扩展字段不改变策略决策`() {
        val plain = ToolOutputMetadata(supportsPaging = true)
        val withVendorExtras = plain.copy(extras = mapOf("vendorFlag" to "1", "pluginPrivate" to "x"))
        for (cap in listOf(100, 300, 600, 12_000)) {
            for (failure in listOf(false, true)) {
                assertEquals(
                    decideToolOutputStrategy(ToolOutputPolicy.DEFAULT, plain, 50_000, cap, true, failure),
                    decideToolOutputStrategy(ToolOutputPolicy.DEFAULT, withVendorExtras, 50_000, cap, true, failure)
                )
            }
        }
    }

    // ---------- 源码级审计守卫（静态检查，不能替代行为测试） ----------

    private val toolOutputLayerFiles = listOf(
        "ToolOutputPolicy.kt", "ToolOutputBudget.kt", "ToolResultEnvelope.kt",
        "ToolOutputCapabilities.kt", "ToolResultReader.kt", "ToolHistoryReplay.kt",
        "ToolInlineBudget.kt", "WireMessageFactory.kt",
        "plugin/DynamicPluginTool.kt", "plugin/PluginOutputCapabilities.kt", "plugin/js/JsPluginTool.kt"
    )

    @Test
    fun `工具输出层没有模型家族或工具名分支`() {
        val base = File("src/main/java/com/mobileagent/agent")
        assertTrue("找不到源码目录: ${base.absolutePath}", base.isDirectory)
        val nameBranch = Regex("""(toolName|name)\s*==\s*"""")
        val whenName = Regex("""when\s*\(\s*(toolName|name)\s*\)""")
        // 只审计代码，不审计注释：WireMessageFactory 里有一条解释思考回传协议的历史注释
        // 提到 DeepSeek/Kimi（基线原有、与工具输出决策无关），不属于特判分支。
        val blockComments = Regex("""/\*[\s\S]*?\*/""")
        val lineComments = Regex("""//[^\n]*""")
        for (rel in toolOutputLayerFiles) {
            val file = base.resolve(rel)
            assertTrue("缺少文件: $rel", file.isFile)
            val code = file.readText().replace(blockComments, "").replace(lineComments, "")
            assertFalse("$rel 出现 DeepSeek 特判", code.contains("DeepSeek", ignoreCase = true))
            assertFalse("$rel 出现 Flash 特判", code.contains("Flash"))
            assertFalse("$rel 按工具名做相等分支", nameBranch.containsMatchIn(code))
            assertFalse("$rel 按工具名 when 分支", whenName.containsMatchIn(code))
        }
    }
}