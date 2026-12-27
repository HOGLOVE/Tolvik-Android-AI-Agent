package com.mobileagent.agent.plugin

import com.mobileagent.agent.ToolOutputMetadata
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path

/**
 * **旧 Kotlin 二进制插件**兼容性（二次完善任务书 Batch 8：
 * 「不能只验证旧 Java 二进制，还要验证旧 Kotlin 二进制」）。
 *
 * 做法与 PluginCompatibilityTest 的 Java 二进制路径同构：
 * 1) 用 kotlin-compiler-embeddable（仅测试依赖）按**千问基线接口签名**编译契约副本；
 * 2) 旧 Kotlin 插件只对着基线契约编译，产物不含任何宿主类；
 * 3) 放进以宿主类加载器为父的 URLClassLoader 加载运行——宿主接口若被
 *    不兼容修改（新增抽象成员、改签名、改构造），链接/调用立刻失败。
 */
class PluginKotlinBinaryCompatTest {

    private val baselineContractKotlin = """
        package com.mobileagent.agent.plugin
        interface PluginTool {
            val name: String
            val description: String
            fun parametersJson(): String
            fun invoke(argsJson: String): String
        }
        interface PluginEntry {
            fun tools(): List<PluginTool>
        }
    """.trimIndent()

    private val oldPluginKotlin = """
        package oldkplugin
        import com.mobileagent.agent.plugin.PluginEntry
        import com.mobileagent.agent.plugin.PluginTool

        class OldKEntry : PluginEntry {
            override fun tools(): List<PluginTool> = listOf(OldKTool())
        }

        class OldKTool : PluginTool {
            override val name = "legacy_kbin"
            override val description = "按基线签名编译的旧 Kotlin 二进制插件"
            override fun parametersJson() = "{\"type\":\"object\",\"properties\":{}}"
            override fun invoke(argsJson: String) = "kbin:" + argsJson
        }
    """.trimIndent()

    private fun compileKotlin(sources: Map<String, String>, outDir: Path, classpath: List<Path>) {
        val srcDir = Files.createTempDirectory("kplugin-src")
        val files = sources.map { (name, text) ->
            val f = srcDir.resolve(name)
            Files.createDirectories(f.parent)
            Files.write(f, text.toByteArray(Charsets.UTF_8))
            f.toString()
        }
        Files.createDirectories(outDir)
        val stdlib = Path.of(checkNotNull(kotlin.Unit::class.java.protectionDomain?.codeSource?.location).toURI())
        val args = mutableListOf(
            "-no-stdlib", "-nowarn",
            "-classpath", (classpath + listOf(stdlib)).joinToString(java.io.File.pathSeparator),
            "-d", outDir.toString()
        )
        args += files
        val code = K2JVMCompiler().exec(System.err, *args.toTypedArray())
        assertEquals("Kotlin 编译失败: $code", ExitCode.OK, code)
    }

    @Test
    fun `按基线签名编译的旧 Kotlin 二进制插件可在宿主接口上加载运行`() = runBlocking {
        val contractDir = Files.createTempDirectory("baseline-kcontract")
        val pluginDir = Files.createTempDirectory("old-kplugin-bin")
        compileKotlin(
            mapOf("com/mobileagent/agent/plugin/Contract.kt" to baselineContractKotlin),
            contractDir, emptyList()
        )
        compileKotlin(mapOf("oldkplugin/OldKEntry.kt" to oldPluginKotlin), pluginDir, listOf(contractDir))
        val loader = URLClassLoader(arrayOf(pluginDir.toUri().toURL()), PluginTool::class.java.classLoader)
        val entry = loader.loadClass("oldkplugin.OldKEntry").getDeclaredConstructor().newInstance() as PluginEntry
        val tool = entry.tools().single()
        assertNotSame(
            "插件类必须来自独立二进制目录，接口必须来自宿主",
            PluginTool::class.java.classLoader, tool::class.java.classLoader
        )
        assertEquals(PluginTool::class.java.classLoader, tool::class.java.interfaces.single().classLoader)

        val wrapped = DynamicPluginTool("oldkbin", tool)
        assertEquals("旧二进制插件无能力声明必须走安全默认", ToolOutputMetadata.DEFAULT, wrapped.outputMetadata)
        val result = wrapped.invoke(JsonObject(emptyMap()))
        assertFalse("旧 Kotlin 二进制插件调用失败: ${result.text}", result.isError)
        assertTrue(result.text.startsWith("kbin:"))
        assertFalse(result.truncated)
        loader.close()
    }

    /** 新旧插件走完全相同的宿主包装路径：无按插件名/类型的特权分支。 */
    @Test
    fun `old and new plugins share one unified host wrapper path`() = runBlocking {
        val legacy = object : PluginTool {
            override val name = "old_unified"
            override val description = "旧插件"
            override fun parametersJson() = "{}"
            override fun invoke(argsJson: String) = "same-shape"
        }
        val modern = object : PluginTool, PluginToolBoundedOutput {
            override val name = "new_unified"
            override val description = "新插件"
            override fun parametersJson() = "{}"
            override fun invoke(argsJson: String) = "same-shape"
            override fun invokeBounded(argsJson: String, maxChars: Int) = "same-shape"
        }
        val a = DynamicPluginTool("x", legacy).invoke(JsonObject(emptyMap()))
        val b = DynamicPluginTool("x", modern).invoke(JsonObject(emptyMap()))
        assertEquals("同等输出必须得到同等交付", a.text, b.text)
        assertEquals(a.isError, b.isError)
        assertEquals(a.truncated, b.truncated)
    }
}