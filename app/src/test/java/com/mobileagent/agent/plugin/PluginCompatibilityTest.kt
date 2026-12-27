package com.mobileagent.agent.plugin

import com.mobileagent.agent.ToolOutputMetadata
import com.mobileagent.agent.ToolOutputStrategy
import com.mobileagent.agent.parseToolOutputCapabilities
import com.mobileagent.agent.plugin.js.HostBridge
import com.mobileagent.agent.plugin.js.JsPluginTool
import com.mobileagent.agent.plugin.js.JsRuntime
import com.mobileagent.agent.renderToolResultEnvelope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path

/**
 * 旧插件兼容性验证（任务书 Batch 7）。
 *
 * 不止验证「项目能编译」：
 * - 源码级：只实现旧 [PluginTool] 四个成员的插件照常运行；
 * - 二进制级：用 javac 按**千问基线接口签名**编译一个旧 Java 插件，
 *   再放进以宿主类加载器为父的 URLClassLoader 里加载运行——
 *   接口若被不兼容修改，这里会直接抛 AbstractMethodError / NoSuchMethodError；
 * - 反射级：断言 PluginTool / PluginEntry / AgentTool 的声明方法集合与基线一致；
 * - 能力协商：可选接口缺失 / 非法 JSON / 抛异常一律安全默认；
 * - 回归：包装层不再把插件全文预截断到 8000 字。
 */
class PluginCompatibilityTest {

    // ---------- 源码级兼容 ----------

    /** 只实现旧契约四个成员、完全不知道能力协商存在的旧插件。 */
    private class LegacyKotlinPlugin : PluginTool {
        override val name = "legacy_echo"
        override val description = "旧版回显插件"
        override fun parametersJson() = """{"type":"object","properties":{"text":{"type":"string"}}}"""
        override fun invoke(argsJson: String): String = "legacy:$argsJson"
    }

    @Test
    fun `旧 Kotlin 插件不实现任何新接口即可运行且走安全默认`() = runBlocking {
        val wrapped = DynamicPluginTool("legacy", LegacyKotlinPlugin())
        assertEquals(ToolOutputMetadata.DEFAULT, wrapped.outputMetadata)
        val result = wrapped.invoke(JsonObject(emptyMap()))
        assertFalse(result.isError)
        assertTrue(result.text.startsWith("legacy:"))
    }

    // ---------- 二进制级兼容 ----------

    /**
     * 千问基线 PluginEntry.kt / PluginTool.kt 的 JVM 签名副本（Java 形式）。
     * Kotlin `val name: String` 编译为 `String getName()`，以此类推。
     * 旧插件当年就是对着这些签名编译的。
     */
    private val baselinePluginToolJava = """
        package com.mobileagent.agent.plugin;
        public interface PluginTool {
            String getName();
            String getDescription();
            String parametersJson();
            String invoke(String argsJson);
        }
    """.trimIndent()

    private val baselinePluginEntryJava = """
        package com.mobileagent.agent.plugin;
        public interface PluginEntry {
            java.util.List<PluginTool> tools();
        }
    """.trimIndent()

    private val oldPluginJava = """
        package oldplugin;
        import com.mobileagent.agent.plugin.PluginEntry;
        import com.mobileagent.agent.plugin.PluginTool;
        import java.util.Collections;
        import java.util.List;

        public class OldEntry implements PluginEntry {
            public List<PluginTool> tools() { return Collections.singletonList(new OldTool()); }
            public static class OldTool implements PluginTool {
                public String getName() { return "legacy_bin"; }
                public String getDescription() { return "按基线签名编译的旧二进制插件"; }
                public String parametersJson() { return "{\"type\":\"object\",\"properties\":{}}"; }
                public String invoke(String argsJson) { return "bin:" + argsJson; }
            }
        }
    """.trimIndent()

    private fun compileJava(sources: Map<String, String>, outDir: Path, classpath: List<Path>) {
        // 单测编译期对着 Android mockable jar（没有 javax.tools），运行期是真 JDK：
        // 用反射拿 javac，等价于 ToolProvider.getSystemJavaCompiler()。
        val compiler = runCatching {
            Class.forName("javax.tools.ToolProvider").getMethod("getSystemJavaCompiler").invoke(null)
        }.getOrNull()
        assumeNotNull("需要 JDK（含 javac）才能做二进制兼容验证", compiler)
        val srcDir = Files.createTempDirectory("plugin-src")
        val files = sources.map { (name, text) ->
            val f = srcDir.resolve(name)
            Files.createDirectories(f.parent)
            Files.write(f, text.toByteArray(Charsets.UTF_8))
            f.toFile()
        }
        Files.createDirectories(outDir)
        val args = mutableListOf("-d", outDir.toString())
        if (classpath.isNotEmpty()) {
            args += listOf("-classpath", classpath.joinToString(java.io.File.pathSeparator) { it.toString() })
        }
        args += files.map { it.absolutePath }
        val err = java.io.ByteArrayOutputStream()
        val run = Class.forName("javax.tools.Tool").getMethod(
            "run",
            java.io.InputStream::class.java, java.io.OutputStream::class.java,
            java.io.OutputStream::class.java, Array<String>::class.java
        )
        val code = run.invoke(compiler, *arrayOf<Any?>(null, null, err, args.toTypedArray())) as Int
        assertEquals("javac 失败: $err", 0, code)
    }

    @Test
    fun `按基线签名编译的旧 Java 二进制插件可在宿主接口上加载运行`() = runBlocking {
        val contractDir = Files.createTempDirectory("baseline-contract")
        val pluginDir = Files.createTempDirectory("old-plugin-bin")
        // 1) 先按基线签名编译契约副本（与宿主类完全隔离的目录）。
        compileJava(
            mapOf(
                "com/mobileagent/agent/plugin/PluginTool.java" to baselinePluginToolJava,
                "com/mobileagent/agent/plugin/PluginEntry.java" to baselinePluginEntryJava
            ),
            contractDir, emptyList()
        )
        // 2) 旧插件只对着基线契约编译，产物里不含任何宿主类。
        compileJava(mapOf("oldplugin/OldEntry.java" to oldPluginJava), pluginDir, listOf(contractDir))
        // 3) 加载时父加载器是宿主：PluginTool/PluginEntry 必须解析到宿主当前的 Kotlin 接口。
        //    子目录里只有插件自己的类——若宿主接口签名不兼容，链接/调用会立刻失败。
        val loader = URLClassLoader(arrayOf(pluginDir.toUri().toURL()), PluginTool::class.java.classLoader)
        val entry = loader.loadClass("oldplugin.OldEntry").getDeclaredConstructor().newInstance() as PluginEntry
        val tool = entry.tools().single()
        assertNotSame(
            "插件类必须来自独立二进制目录，接口必须来自宿主",
            PluginTool::class.java.classLoader, tool::class.java.classLoader
        )
        assertEquals(PluginTool::class.java.classLoader, tool::class.java.interfaces.single().classLoader)

        val wrapped = DynamicPluginTool("oldbin", tool)
        assertEquals(ToolOutputMetadata.DEFAULT, wrapped.outputMetadata)
        val result = wrapped.invoke(JsonObject(emptyMap()))
        assertFalse(result.isError)
        assertTrue("旧二进制插件调用失败: ${result.text}", result.text.startsWith("bin:"))
        loader.close()
    }

    // ---------- 反射级接口签名断言 ----------

    @Test
    fun `PluginTool 与 PluginEntry 的声明方法与千问基线完全一致`() {
        assertEquals(
            setOf("getName", "getDescription", "parametersJson", "invoke"),
            PluginTool::class.java.declaredMethods.map { it.name }.toSet()
        )
        assertEquals(
            setOf("tools"),
            PluginEntry::class.java.declaredMethods.map { it.name }.toSet()
        )
    }

    @Test
    fun `AgentTool 未新增抽象成员且默认成员集合与基线一致`() {
        // 基线 AgentTool.kt 与融合版逐字节一致（diff 为空）；这里再固化 JVM 方法集合，
        // 防止未来有人往接口里塞新的必须实现的方法。
        val declared = com.mobileagent.agent.AgentTool::class.java.declaredMethods
        assertEquals(
            setOf(
                "getName", "getDescription", "getSourceId", "isReadOnly", "getParallelSafe",
                "getOutputPolicy", "getOutputMetadata", "getTimeoutMs",
                "properties", "getRequiredArgs", "parametersSchema", "invoke", "preview",
                // 1.23.40：参数级确认钩子，均带默认实现（见下一条断言）
                "needsConfirmation", "getConfirmPerCall",
                // 1.23.44：输出信任等级，带默认实现（按 sourceId 判定），旧插件无需改动
                "getTrust"
            ),
            declared.map { it.name }.toSet()
        )
        // 真正的兼容契约：必须实现的成员一个都不能新增。
        // Kotlin 的接口默认实现在 JVM 上会生成 AgentTool$DefaultImpls 静态方法；
        // 因此「声明方法 − 默认实现方法」就是插件必须自己实现的集合。
        val defaults = Class.forName("com.mobileagent.agent.AgentTool\$DefaultImpls")
            .declaredMethods.map { it.name }
            .filterNot { it.startsWith("<") }
            .toSet()
        val mustImplement = declared.map { it.name }
            .filterNot { it.startsWith("<") }
            .toSet() - defaults
        assertEquals(
            "AgentTool 的必须实现成员必须保持这 4 个",
            setOf("getName", "getDescription", "properties", "invoke"),
            mustImplement
        )
        // 1.23.40 新增的两个钩子必须落在 DefaultImpls 里（有默认实现，旧插件无需改动）
        assertTrue("needsConfirmation 必须有默认实现", "needsConfirmation" in defaults)
        assertTrue("confirmPerCall 必须有默认实现", "getConfirmPerCall" in defaults)
        // 1.23.44：信任等级同样必须有默认实现，否则所有旧插件编译产物会 NoSuchMethodError
        assertTrue("trust 必须有默认实现", "getTrust" in defaults)
    }

    // ---------- 能力协商 ----------

    private class CapablePlugin(private val json: String) : PluginTool, PluginToolOutputCapabilities {
        override val name = "capable"
        override val description = "声明输出能力的新插件"
        override fun parametersJson() = "{}"
        override fun invoke(argsJson: String) = "ok"
        override fun outputCapabilitiesJson() = json
    }

    private class ThrowingCapabilityPlugin : PluginTool, PluginToolOutputCapabilities {
        override val name = "throwing"
        override val description = "能力声明会抛异常的插件"
        override fun parametersJson() = "{}"
        override fun invoke(argsJson: String) = "ok"
        override fun outputCapabilitiesJson(): String = throw IllegalStateException("boom")
    }

    @Test
    fun `声明分页能力的插件元数据被如实解析`() {
        val wrapped = DynamicPluginTool(
            "cap",
            CapablePlugin("""{"resultType":"records","supportsPaging":true,"supportsOffset":true,"maxPageChars":8000,"suggestedStrategy":"PAGED"}""")
        )
        val meta = wrapped.outputMetadata
        assertEquals("records", meta.resultType)
        assertTrue(meta.supportsPaging)
        assertTrue(meta.supportsOffset)
        assertEquals(8000, meta.maxPageChars)
        assertEquals(ToolOutputStrategy.PAGED, meta.suggestedStrategy)
    }

    @Test
    fun `非法 JSON 与抛异常的能力声明都回落到安全默认`() {
        assertEquals(ToolOutputMetadata.DEFAULT, DynamicPluginTool("cap", CapablePlugin("not json")).outputMetadata)
        assertEquals(ToolOutputMetadata.DEFAULT, DynamicPluginTool("cap", CapablePlugin("")).outputMetadata)
        assertEquals(ToolOutputMetadata.DEFAULT, DynamicPluginTool("cap", CapablePlugin("[1,2]")).outputMetadata)
        assertEquals(ToolOutputMetadata.DEFAULT, DynamicPluginTool("cap", ThrowingCapabilityPlugin()).outputMetadata)
    }

    @Test
    fun `部分字段缺失按字段取默认且未知字段忽略`() {
        val meta = parseToolOutputCapabilities("""{"supportsPaging":true,"vendorSecret":"x","maxPageChars":"oops"}""")
        assertTrue(meta.supportsPaging)
        assertFalse(meta.supportsOffset)
        assertEquals(ToolOutputMetadata.DEFAULT.maxPageChars, meta.maxPageChars)
        assertEquals(ToolOutputMetadata.DEFAULT.resultType, meta.resultType)
        assertEquals(ToolOutputMetadata.DEFAULT.extras, meta.extras)
    }

    @Test
    fun `插件声明的离谱页大小被钳制`() {
        assertEquals(12_000, parseToolOutputCapabilities("""{"maxPageChars":99999999}""").maxPageChars)
        assertEquals(1, parseToolOutputCapabilities("""{"maxPageChars":0}""").maxPageChars)
        assertEquals(1, parseToolOutputCapabilities("""{"maxPageChars":-5}""").maxPageChars)
    }

    // ---------- 预截断缺陷回归 ----------

    @Test
    fun `两万字符插件结果不再被包装层预截断到八千`() = runBlocking {
        val payload = "x".repeat(20_000)
        val plugin = object : PluginTool {
            override val name = "big"
            override val description = "大结果插件"
            override fun parametersJson() = "{}"
            override fun invoke(argsJson: String) = payload
        }
        val result = DynamicPluginTool("big", plugin).invoke(JsonObject(emptyMap()))
        assertFalse(result.isError)
        assertEquals(20_000, result.text.length)
        assertEquals(payload, result.text)
    }

    @Test
    fun `无界返回仍被通用安全上限挡住`() = runBlocking {
        val plugin = object : PluginTool {
            override val name = "unbounded"
            override val description = "无界结果插件"
            override fun parametersJson() = "{}"
            override fun invoke(argsJson: String) = "y".repeat(PLUGIN_RESULT_SAFETY_CHARS + 100)
        }
        val result = DynamicPluginTool("unbounded", plugin).invoke(JsonObject(emptyMap()))
        assertEquals(PLUGIN_RESULT_SAFETY_CHARS, result.text.length)
        assertTrue("超限结果必须显式标记截断", result.truncated)
        assertTrue("必须附带截断说明，不得伪装完整", result.text.endsWith(PLUGIN_TRUNCATION_NOTICE))
    }

    @Test
    fun `插件抛异常转为错误结果而不是崩溃`() = runBlocking {
        val plugin = object : PluginTool {
            override val name = "broken"
            override val description = "会抛异常的插件"
            override fun parametersJson() = "{}"
            override fun invoke(argsJson: String): String = throw IllegalArgumentException("参数不对")
        }
        val result = DynamicPluginTool("broken", plugin).invoke(JsonObject(emptyMap()))
        assertTrue(result.isError)
        assertTrue(result.text.contains("参数不对"))
    }

    // ---------- 不支持分页时的策略降级 ----------

    @Test
    fun `旧插件大结果可按引用分页交付而不可续读时降级为摘要加引用`() {
        val fullText = "记录行\n".repeat(12_000) // ~48k 字符，远超 24k 默认交付上限
        val legacyMeta = DynamicPluginTool("legacy", LegacyKotlinPlugin()).outputMetadata
        val legacy = renderToolResultEnvelope(
            fullText, isError = false, metadata = legacyMeta, fullResultRef = "msg#7", windowTokens = 128_000
        )
        // 1.23.86：旧插件不声明任何分页能力，但宿主落库后仍能按 full_result_ref 续读
        // （rereadableByRef 默认 true），所以交付的是 PAGED，而不是只能看摘要。
        assertEquals(ToolOutputStrategy.PAGED, legacy.strategy)
        assertTrue(legacy.text.contains("msg#7"))
        assertEquals("2000", legacy.meta!!.extensions["resume_offset"])

        // 只有明确声明「宿主无法按引用续读」的插件才降级为摘要 + 引用。
        val notRereadable = renderToolResultEnvelope(
            fullText, isError = false, metadata = legacyMeta.copy(rereadableByRef = false),
            fullResultRef = "msg#7", windowTokens = 128_000
        )
        assertEquals(ToolOutputStrategy.SUMMARY_WITH_REFERENCE, notRereadable.strategy)
        assertTrue(notRereadable.text.contains("msg#7"))
        assertTrue("不得伪装完整", notRereadable.meta!!.hasMore)

        val capableMeta = CapablePlugin("""{"supportsPaging":true,"supportsOffset":true}""").let {
            DynamicPluginTool("cap", it).outputMetadata
        }
        val paged = renderToolResultEnvelope(
            fullText, isError = false, metadata = capableMeta, fullResultRef = "msg#7", windowTokens = 128_000
        )
        assertEquals(ToolOutputStrategy.PAGED, paged.strategy)
    }

    // ---------- JS 插件能力协商 ----------

    private class MinimalBridge : HostBridge {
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

    private fun jsTool(script: String) =
        JsRuntime.tools(JsRuntime.load(script, MinimalBridge())!!).single()

    @Test
    fun `JS 插件声明 output 能力时被解析`() {
        val tool = jsTool(
            """
            function tools() {
              return [{
                name: "paged_js", description: "分页 JS 工具",
                parameters: { type: "object", properties: {} },
                output: { resultType: "records", supportsPaging: true, supportsOffset: true, maxPageChars: 4000 },
                invoke: function (args) { return "ok"; }
              }];
            }
            """.trimIndent()
        )
        val meta = JsPluginTool("js", tool).outputMetadata
        assertEquals("records", meta.resultType)
        assertTrue(meta.supportsPaging)
        assertEquals(4000, meta.maxPageChars)
    }

    @Test
    fun `旧 JS 插件不写 output 字段行为不变`() {
        val tool = jsTool(
            """
            function tools() {
              return [{
                name: "old_js", description: "旧 JS 工具",
                parameters: { type: "object", properties: {} },
                invoke: function (args) { return "ok"; }
              }];
            }
            """.trimIndent()
        )
        assertEquals("", tool.outputCapabilitiesJson)
        assertEquals(ToolOutputMetadata.DEFAULT, JsPluginTool("js", tool).outputMetadata)
    }

    @Test
    fun `JS output 字段非对象时按未声明处理`() {
        val tool = jsTool(
            """
            function tools() {
              return [{
                name: "bad_output", description: "output 写错的 JS 工具",
                parameters: { type: "object", properties: {} },
                output: "supportsPaging",
                invoke: function (args) { return "ok"; }
              }];
            }
            """.trimIndent()
        )
        assertEquals(ToolOutputMetadata.DEFAULT, JsPluginTool("js", tool).outputMetadata)
    }
}