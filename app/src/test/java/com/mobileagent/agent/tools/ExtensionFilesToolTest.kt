package com.mobileagent.agent.tools

import com.mobileagent.agent.ToolReadOnlyPolicy
import com.mobileagent.agent.ToolTrust
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.PluginManifest
import com.mobileagent.model.SkillConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * ExtensionFilesTool 的直接单测：列插件/技能、列目录、读文件、越界拒绝、截断续读。
 *
 * 这个工具是「应用私有目录里的插件包/技能资源」唯一入口——宿主之前没有任何工具
 * 能读 filesDir/plugins、filesDir/skills（proot 也只绑定 /workspace 与 /sdcard）。
 */
class ExtensionFilesToolTest {

    private lateinit var filesDir: File

    @Before fun setUp() {
        filesDir = Files.createTempDirectory("ext-files-tool-test").toFile()
        // 插件 demo：plugin.json + main.js + 子目录
        val pluginDir = File(filesDir, "plugins/demo").apply { mkdirs() }
        File(pluginDir, "plugin.json").writeText("""{"id":"demo","name":"示例插件"}""")
        File(pluginDir, "main.js").writeText("console.log('hi')")
        File(pluginDir, "lib").mkdirs()
        File(pluginDir, "lib/util.js").writeText("module.exports = {}")
        // 技能：资源目录按 sanitizeSkillDirName 消毒
        val skillDir = File(filesDir, "skills/天气助手").apply { mkdirs() }
        File(skillDir, "scripts").mkdirs()
        File(skillDir, "scripts/run.sh").writeText("echo ok")
        // 目录之外的敏感文件：越界读必须失败
        File(filesDir, "secret.txt").writeText("top secret")
    }

    @After fun tearDown() {
        filesDir.deleteRecursively()
    }

    private fun plugin(id: String = "demo", name: String = "示例插件") = InstalledPlugin(
        manifest = PluginManifest(id = id, name = name, version = "1.2.3"),
        dir = File(filesDir, "plugins/$id").absolutePath
    )

    private fun skill(name: String = "天气助手") = SkillConfig(id = "s1", name = name)

    private fun tool(
        plugins: List<InstalledPlugin> = listOf(plugin()),
        skills: List<SkillConfig> = listOf(skill())
    ) = ExtensionFilesTool(filesDir, { plugins }, { skills })

    private fun args(vararg pairs: Pair<String, String>): JsonObject = buildJsonObject {
        pairs.forEach { (k, v) -> put(k, JsonPrimitive(v)) }
    }

    private fun invoke(t: ExtensionFilesTool = tool(), a: JsonObject) = runBlocking { t.invoke(a) }

    // ---------------------------------------------------------------- list

    @Test fun `list 列出已安装插件与技能`() {
        val r = invoke(a = args("action" to "list"))
        assertFalse(r.isError)
        assertTrue(r.text.contains("demo"))
        assertTrue(r.text.contains("示例插件"))
        assertTrue(r.text.contains("1.2.3"))
        assertTrue(r.text.contains("天气助手"))
    }

    @Test fun `list 在无扩展时给出占位文案`() {
        // 用一个全新空目录：setUp 建了 plugins/demo 与 skills/天气助手，不能拿它验「无扩展」
        val emptyDir = Files.createTempDirectory("ext-files-empty").toFile()
        try {
            val r = invoke(
                ExtensionFilesTool(emptyDir, { emptyList() }, { emptyList() }),
                args("action" to "list")
            )
            assertFalse(r.isError)
            assertTrue(r.text.contains("没有已安装插件"))
            assertTrue(r.text.contains("没有已安装技能"))
        } finally {
            emptyDir.deleteRecursively()
        }
    }

    @Test fun `list 也列出磁盘上有目录但不在清单里的扩展`() {
        val r = invoke(tool(plugins = emptyList(), skills = emptyList()), args("action" to "list"))
        assertFalse(r.isError)
        assertTrue(r.text.contains("demo"))
        assertTrue(r.text.contains("仅磁盘残留"))
    }

    // --------------------------------------------------------------- files

    @Test fun `files 递归列出插件目录`() {
        val r = invoke(a = args("action" to "files", "target" to "demo"))
        assertFalse(r.isError)
        assertTrue(r.text.contains("plugin.json"))
        assertTrue(r.text.contains("main.js"))
        assertTrue(r.text.contains("lib/"))
        assertTrue(r.text.contains("lib/util.js"))
    }

    @Test fun `files 列出技能资源目录`() {
        val r = invoke(a = args("action" to "files", "target" to "天气助手"))
        assertFalse(r.isError)
        assertTrue(r.text.contains("scripts/run.sh"))
    }

    @Test fun `files 未知目标报错`() {
        val r = invoke(a = args("action" to "files", "target" to "不存在的插件"))
        assertTrue(r.isError)
        assertTrue(r.text.contains("没有找到"))
    }

    @Test fun `files 缺 target 报错`() {
        val r = invoke(a = args("action" to "files"))
        assertTrue(r.isError)
    }

    // ---------------------------------------------------------------- read

    @Test fun `read 读出插件文件全文`() {
        val r = invoke(a = args("action" to "read", "target" to "demo", "path" to "plugin.json"))
        assertFalse(r.isError)
        assertEquals("""{"id":"demo","name":"示例插件"}""", r.text)
    }

    @Test fun `read 读出技能脚本`() {
        val r = invoke(a = args("action" to "read", "target" to "天气助手", "path" to "scripts/run.sh"))
        assertFalse(r.isError)
        assertEquals("echo ok", r.text)
    }

    @Test fun `read 拒绝越界路径`() {
        val r = invoke(a = args("action" to "read", "target" to "demo", "path" to "../secret.txt"))
        assertTrue(r.isError)
        assertFalse(r.text.contains("top secret"))
    }

    @Test fun `read 拒绝绝对路径`() {
        val r = invoke(
            a = args("action" to "read", "target" to "demo", "path" to File(filesDir, "secret.txt").absolutePath)
        )
        assertTrue(r.isError)
    }

    @Test fun `read 文件不存在报错`() {
        val r = invoke(a = args("action" to "read", "target" to "demo", "path" to "nope.txt"))
        assertTrue(r.isError)
        assertTrue(r.text.contains("不存在"))
    }

    @Test fun `read 目录提示改用 files`() {
        val r = invoke(a = args("action" to "read", "target" to "demo", "path" to "lib"))
        assertTrue(r.isError)
        assertTrue(r.text.contains("是目录"))
    }

    @Test fun `read 二进制文件报错`() {
        File(filesDir, "plugins/demo/bin.dat").writeBytes(byteArrayOf(1, 0, 2, 0))
        val r = invoke(a = args("action" to "read", "target" to "demo", "path" to "bin.dat"))
        assertTrue(r.isError)
        assertTrue(r.text.contains("二进制"))
    }

    @Test fun `read 超长文件截断并给出 offset 续读`() {
        val total = ExtensionFilesTool.MAX_CHARS + 100
        File(filesDir, "plugins/demo/big.txt").writeText("a".repeat(total))
        val first = invoke(a = args("action" to "read", "target" to "demo", "path" to "big.txt"))
        assertFalse(first.isError)
        assertTrue(first.truncated)
        assertTrue(first.text.contains("offset=${ExtensionFilesTool.MAX_CHARS}"))
        val second = invoke(
            a = args(
                "action" to "read", "target" to "demo", "path" to "big.txt",
                "offset" to ExtensionFilesTool.MAX_CHARS.toString()
            )
        )
        assertFalse(second.isError)
        assertFalse(second.truncated)
        assertTrue(second.text.contains("a".repeat(100)))
    }

    @Test fun `read offset 超出文件长度报错`() {
        val r = invoke(
            a = args(
                "action" to "read", "target" to "demo", "path" to "main.js",
                "offset" to "9999"
            )
        )
        assertTrue(r.isError)
        assertTrue(r.text.contains("offset"))
    }

    // ------------------------------------------------------------ 元信息

    @Test fun `工具名与只读标记符合约定`() {
        val t = tool()
        assertEquals("extension_files", t.name)
        assertTrue(t.isReadOnly)
        assertTrue(t.parallelSafe)
        assertEquals(ToolTrust.UNTRUSTED, t.trust)
        assertTrue("extension_files" in ToolReadOnlyPolicy.READ_ONLY_TOOLS)
    }
}
