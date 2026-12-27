package com.mobileagent.agent.extension

import com.mobileagent.agent.DistributedRoles
import com.mobileagent.agent.pluginToolName
import com.mobileagent.agent.pluginToolPrefix
import com.mobileagent.agent.tools.buildSkillPackageFromBytes
import com.mobileagent.agent.tools.normalizeSkillResources
import com.mobileagent.agent.tools.syncSkillResourcesOnDisk
import com.mobileagent.agent.tools.validateSkillResources
import com.mobileagent.model.InstalledPlugin
import com.mobileagent.model.PLUGIN_DECLARATIVE
import com.mobileagent.model.PLUGIN_DYNAMIC
import com.mobileagent.model.PLUGIN_JS
import com.mobileagent.model.PluginManifest
import com.mobileagent.model.PluginToolSpec
import com.mobileagent.model.SkillConfig
import com.mobileagent.model.SkillOrigin
import com.mobileagent.model.SkillResource
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class ExtensionManagementLogicTest {

    @Test
    fun `filterEnabledPluginPrompts 仅注入已启用且声明式或已信任插件的提示词`() {
        val plugins = listOf(
            InstalledPlugin(
                manifest = PluginManifest(id = "decl", name = "Decl", kind = PLUGIN_DECLARATIVE, prompt = "P-DECL"),
                enabled = true,
                trusted = false
            ),
            InstalledPlugin(
                manifest = PluginManifest(id = "js-untrusted", name = "JS-U", kind = PLUGIN_JS, prompt = "P-JS-U"),
                enabled = true,
                trusted = false
            ),
            InstalledPlugin(
                manifest = PluginManifest(id = "js-trusted", name = "JS-T", kind = PLUGIN_JS, prompt = "P-JS-T"),
                enabled = true,
                trusted = true
            ),
            InstalledPlugin(
                manifest = PluginManifest(id = "dyn-disabled", name = "Dyn-D", kind = PLUGIN_DYNAMIC, prompt = "P-DYN-D"),
                enabled = false,
                trusted = true
            )
        )
        val prompts = filterEnabledPluginPrompts(plugins)
        assertEquals(listOf("P-DECL", "P-JS-T"), prompts)
    }

    @Test
    fun `collectPluginToolNamesToClean 覆盖静态声明与运行态缓存及残留前缀工具名`() {
        val plugin = InstalledPlugin(
            manifest = PluginManifest(
                id = "demo",
                name = "Demo",
                kind = PLUGIN_DECLARATIVE,
                toolPrefix = "my_demo",
                tools = listOf(PluginToolSpec(name = "ping", url = "https://example.com"))
            )
        )
        val expectedCurrent = pluginToolName("demo", "ping", "my_demo")
        val expectedLegacy = pluginToolName("demo", "ping")
        val runtimeExtra = pluginToolPrefix("demo", "my_demo") + "extra"
        val legacyOrphan = pluginToolPrefix("demo") + "old"
        val names = collectPluginToolNamesToClean(
            plugin = plugin,
            loadedToolNames = setOf(runtimeExtra),
            enabledTools = setOf(legacyOrphan, "other_tool")
        )
        assertTrue(names.contains(expectedCurrent))
        assertTrue(names.contains(expectedLegacy))
        assertTrue(names.contains(runtimeExtra))
        assertTrue(names.contains(legacyOrphan))
        assertFalse(names.contains("other_tool"))
    }

    @Test
    fun `uniqueCopySkillName 冲突时自动递增编号`() {
        val existing = listOf(
            SkillConfig(id = "1", name = "代码审查"),
            SkillConfig(id = "2", name = "代码审查 (副本)"),
            SkillConfig(id = "3", name = "代码审查 (副本 2)")
        )
        assertEquals("代码审查 (副本 3)", uniqueCopySkillName(existing, "代码审查"))
        assertEquals("新技能 (副本)", uniqueCopySkillName(existing, "新技能"))
    }

    @Test
    fun `isSkillDirShared 正确判断磁盘目录是否被其他技能共用`() {
        val s1 = SkillConfig(id = "1", name = "alpha", resourceDirName = "alpha")
        val s2 = SkillConfig(id = "2", name = "beta", resourceDirName = "alpha")
        val s3 = SkillConfig(id = "3", name = "gamma", resourceDirName = "gamma")
        assertTrue(isSkillDirShared(listOf(s2, s3), s1.effectiveResourceDirName()))
        assertFalse(isSkillDirShared(listOf(s1, s2), s3.effectiveResourceDirName()))
    }

    @Test
    fun `isPluginSensitiveFile 拦截凭证与校验文件但放行源码与清单`() {
        assertTrue(isPluginSensitiveFile("kv.secure"))
        assertTrue(isPluginSensitiveFile("sub/kv.secure"))
        assertTrue(isPluginSensitiveFile("classes.dex.sha256"))
        assertFalse(isPluginSensitiveFile("manifest.json"))
        assertFalse(isPluginSensitiveFile("index.js"))
        assertFalse(isPluginSensitiveFile("README.md"))
    }

    @Test
    fun `validateSkillResources 校验路径穿越与重复并规范化斜杠`() {
        assertNull(validateSkillResources(listOf(SkillResource("scripts/check.sh", "echo ok"))))
        assertNotNull(validateSkillResources(listOf(SkillResource("../evil.sh", "rm -rf /"))))
        assertNotNull(validateSkillResources(listOf(SkillResource("/etc/passwd", "x"))))
        assertNotNull(
            validateSkillResources(
                listOf(
                    SkillResource("scripts/a.sh", "1"),
                    SkillResource("scripts\\a.sh", "2")
                )
            )
        )
        val normalized = normalizeSkillResources(listOf(SkillResource("scripts\\a.sh", "echo 1")))
        assertEquals("scripts/a.sh", normalized.single().path)
    }

    @Test
    fun `syncSkillResourcesOnDisk 同步新增修改并清理已移除脚本`() {
        val filesDir = Files.createTempDirectory("skill-sync-test").toFile()
        try {
            syncSkillResourcesOnDisk(
                filesDir = filesDir,
                dirName = "demo",
                resources = listOf(
                    SkillResource("scripts/a.sh", "echo a"),
                    SkillResource("scripts/b.sh", "echo b")
                )
            )
            assertTrue(File(filesDir, "skills/demo/scripts/a.sh").isFile)
            assertTrue(File(filesDir, "skills/demo/scripts/b.sh").isFile)

            syncSkillResourcesOnDisk(
                filesDir = filesDir,
                dirName = "demo",
                resources = listOf(SkillResource("scripts/a.sh", "echo a2"))
            )
            assertEquals("echo a2", File(filesDir, "skills/demo/scripts/a.sh").readText())
            assertFalse("已移除的附属脚本应从磁盘清理", File(filesDir, "skills/demo/scripts/b.sh").exists())

            syncSkillResourcesOnDisk(filesDir = filesDir, dirName = "demo", resources = emptyList())
            assertFalse("清空附属文件后目录应删除", File(filesDir, "skills/demo").exists())
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun `ZIP 导入技能包保留 resources 与 origin 且可立即发现分发角色`() {
        val filesDir = Files.createTempDirectory("skill-zip-test").toFile()
        try {
            val baos = ByteArrayOutputStream()
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("demo/SKILL.md"))
                zos.write("---\nname: demo-pack\ndescription: 示例包\n---\n按步骤执行。".toByteArray())
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("demo/scripts/lint.sh"))
                zos.write("#!/bin/sh\necho lint".toByteArray())
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("demo/agents/reviewer.md"))
                zos.write("---\nname: reviewer\ndescription: 代码审查员\n---\n请严格审查代码。".toByteArray())
                zos.closeEntry()
            }

            val skill = buildSkillPackageFromBytes(baos.toByteArray(), "demo.zip", filesDir)
            assertNotNull(skill)
            skill!!
            assertEquals("demo-pack", skill.name)
            assertEquals(SkillOrigin.IMPORTED, skill.origin)
            assertEquals("demo.zip", skill.sourceLabel)
            assertEquals(2, skill.resources.size)
            assertTrue(skill.resources.any { it.path == "scripts/lint.sh" })
            assertTrue(skill.resources.any { it.path == "agents/reviewer.md" })

            val roles = DistributedRoles.collect(listOf(skill))
            assertEquals(1, roles.size)
            assertEquals("reviewer", roles.single().name)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun `strings_ext 中英资源键集与占位符完全一致`() {
        fun resFile(relative: String): File {
            val candidates = listOf(File("src/main/res/$relative"), File("app/src/main/res/$relative"))
            return candidates.first { it.isFile }
        }
        fun parseStrings(file: File): Map<String, String> {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("string")
            val out = linkedMapOf<String, String>()
            for (i in 0 until nodes.length) {
                val e = nodes.item(i) as Element
                out[e.getAttribute("name")] = e.textContent
            }
            return out
        }
        fun placeholders(s: String): List<String> =
            Regex("%(\\d+)\\$([sd])").findAll(s).map { it.value }.toList()

        val zh = parseStrings(resFile("values/strings_ext.xml"))
        val en = parseStrings(resFile("values-en/strings_ext.xml"))
        assertEquals("中英 strings_ext.xml 键集应一致", zh.keys, en.keys)
        zh.keys.forEach { key ->
            assertEquals("$key 占位符不一致", placeholders(zh.getValue(key)), placeholders(en.getValue(key)))
            val enText = en.getValue(key)
            assertTrue("$key 英文文案残留中文: $enText", enText.none { it.code in 0x4E00..0x9FFF })
        }
    }

    @Test
    fun `isBinaryPluginFile 识别二进制文件扩展名`() {
        assertTrue(isBinaryPluginFile("classes.dex"))
        assertTrue(isBinaryPluginFile("assets/icon.PNG"))
        assertFalse(isBinaryPluginFile("index.js"))
        assertFalse(isBinaryPluginFile("plugin.json"))
    }

    @Test
    fun `validateDeclarativeTools 拦截空名重名非法方法与非法Schema`() {
        assertNull(
            validateDeclarativeTools(
                listOf(PluginToolSpec(name = "fetch", method = "GET", parametersJson = """{"type":"object"}"""))
            )
        )
        assertNotNull(validateDeclarativeTools(listOf(PluginToolSpec(name = "  "))))
        assertNotNull(
            validateDeclarativeTools(
                listOf(PluginToolSpec(name = "dup"), PluginToolSpec(name = "dup"))
            )
        )
        assertNotNull(validateDeclarativeTools(listOf(PluginToolSpec(name = "x", method = "TRACE"))))
        assertNotNull(validateDeclarativeTools(listOf(PluginToolSpec(name = "x", parametersJson = "[1,2]"))))
    }

    @Test
    fun `allocateUniqueSkillDirName 在消毒名碰撞时附加 ID 后缀避免互删`() {
        val existing = listOf(SkillConfig(id = "id-a", name = "demo/a", resourceDirName = com.mobileagent.model.sanitizeSkillDirName("demo/a")))
        val collidedBase = com.mobileagent.model.sanitizeSkillDirName("demo?a")
        assertEquals(existing.single().resourceDirName, collidedBase)
        val dir = allocateUniqueSkillDirName(existing, "demo?a", "abcd1234-5678")
        assertEquals("${collidedBase}_abcd1234", dir)
        assertEquals("fresh", allocateUniqueSkillDirName(existing, "fresh", "efgh5678"))
    }

    @Test
    fun `stripResourceIndex 与 appendResourceIndex 幂等刷新不重复堆叠`() {
        val base = "# 技能正文\n\n请执行脚本。"
        val v1 = com.mobileagent.agent.tools.appendResourceIndex(base, mapOf("a.sh" to "/data/skills/demo/a.sh"))
        assertTrue(v1.contains("a.sh"))
        val v2 = com.mobileagent.agent.tools.appendResourceIndex(v1, mapOf("b.sh" to "/data/skills/demo/b.sh"))
        assertFalse("旧脚本索引应被替换", v2.contains("a.sh"))
        assertTrue(v2.contains("b.sh"))
        val cleared = com.mobileagent.agent.tools.appendResourceIndex(v2, emptyMap())
        assertEquals(base, cleared)
    }

    @Test
    fun `ToolSchemaGroups 对插件与技能管理意图激活 archive_ext 懒加载组`() {
        val queries = listOf(
            "查看插件列表",
            "停用插件 weather",
            "启用技能 git-check",
            "list plugins",
            "edit skill demo"
        )
        queries.forEach { q ->
            val groups = com.mobileagent.agent.ToolSchemaGroups.activeLazyGroupsFrom(emptyList(), listOf(q))
            assertTrue("意图未命中 GROUP_ARCHIVE_EXT: $q", com.mobileagent.agent.ToolSchemaGroups.GROUP_ARCHIVE_EXT in groups)
        }
    }

    @Test
    fun `buildSkillPackageFromBytes 拒绝覆盖同名只读技能`() {
        val filesDir = Files.createTempDirectory("skill-ro-import").toFile()
        try {
            val md = "---\nname: locked\ndescription: d\n---\n新正文".toByteArray()
            val existing = listOf(SkillConfig(id = "ro-1", name = "locked", content = "旧正文", origin = SkillOrigin.BUNDLED))
            assertNull(buildSkillPackageFromBytes(md, "SKILL.md", filesDir, existing))
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun `buildSkillPackageFromBytesChecked 对同名只读技能返回明确错误信息`() {
        val filesDir = Files.createTempDirectory("skill-ro-checked").toFile()
        try {
            val md = "---\nname: locked\ndescription: d\n---\n新正文".toByteArray()
            val existing = listOf(SkillConfig(id = "ro-1", name = "locked", content = "旧正文", origin = SkillOrigin.BUNDLED))
            val err = com.mobileagent.agent.tools.buildSkillPackageFromBytesChecked(md, "SKILL.md", filesDir, existing).exceptionOrNull()
            assertNotNull(err)
            assertTrue(err!!.message.orEmpty().contains("只读"))
        } finally {
            filesDir.deleteRecursively()
        }
    }
}
