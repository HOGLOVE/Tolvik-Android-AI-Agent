package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 技能包 zip 读取与解析（1.23.96：zip 内 SKILL.md 导入 + 脚本资源导入）。 */
class SkillZipTest {

    // ---- 测试用 zip 构造 ----

    private fun zipOf(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun skillMd(name: String, body: String = "做法说明") = """
        ---
        name: $name
        description: 测试技能
        ---
        $body
    """.trimIndent()

    // ---- readSkillZip ----

    @Test
    fun `reads entries into map`() {
        val bytes = zipOf("SKILL.md" to skillMd("demo"), "run.sh" to "echo hi")
        val entries = readSkillZip(bytes)
        assertNotNull(entries)
        assertEquals(setOf("SKILL.md", "run.sh"), entries!!.keys)
        assertTrue(entries["run.sh"]!!.toString(Charsets.UTF_8).contains("echo hi"))
    }

    @Test
    fun `rejects empty bytes`() {
        assertNull(readSkillZip(ByteArray(0)))
    }

    @Test
    fun `rejects non-zip garbage`() {
        assertNull(readSkillZip("这不是 zip".toByteArray()))
    }

    @Test
    fun `rejects path escape with dot dot`() {
        // zip slip：条目名带 .. 必须整包拒绝，而不是悄悄跳过
        val bytes = zipOf("SKILL.md" to skillMd("demo"), "../../evil.sh" to "rm -rf /")
        assertNull(readSkillZip(bytes))
    }

    @Test
    fun `rejects absolute path`() {
        val bytes = zipOf("SKILL.md" to skillMd("demo"), "/etc/passwd" to "x")
        assertNull(readSkillZip(bytes))
    }

    @Test
    fun `skips directory entries`() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("sub/"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("SKILL.md"))
            zip.write(skillMd("demo").toByteArray())
            zip.closeEntry()
        }
        val entries = readSkillZip(out.toByteArray())
        assertNotNull(entries)
        assertEquals(setOf("SKILL.md"), entries!!.keys)
    }

    @Test
    fun `safe entry name rules`() {
        assertTrue(isSafeZipEntryName("a/b.sh"))
        assertTrue(isSafeZipEntryName("SKILL.md"))
        assertFalse(isSafeZipEntryName(""))
        assertFalse(isSafeZipEntryName("/abs"))
        assertFalse(isSafeZipEntryName("../up"))
        assertFalse(isSafeZipEntryName("a/../../b"))
        assertFalse(isSafeZipEntryName("C:/win"))
    }

    // ---- parseSkillPackage ----

    @Test
    fun `parses root skill md with sibling script`() {
        val entries = mapOf(
            "SKILL.md" to skillMd("demo").toByteArray(),
            "backlog.sh" to "#!/bin/sh\necho ok".toByteArray()
        )
        val pkg = parseSkillPackage(entries)
        assertNotNull(pkg)
        assertEquals("demo", pkg!!.skill.name)
        assertEquals(1, pkg.resources.size)
        assertEquals("backlog.sh", pkg.resources[0].path)
        assertTrue(pkg.resources[0].content.contains("echo ok"))
    }

    @Test
    fun `parses nested skill md preferring shallowest`() {
        // 常见打包方式：整个目录被包一层
        val entries = mapOf(
            "myskill/SKILL.md" to skillMd("nested").toByteArray(),
            "myskill/run.sh" to "echo nested".toByteArray()
        )
        val pkg = parseSkillPackage(entries)
        assertNotNull(pkg)
        assertEquals("nested", pkg!!.skill.name)
        // 资源路径应剥掉目录前缀，只留包内相对路径
        assertEquals(listOf("run.sh"), pkg.resources.map { it.path })
    }

    @Test
    fun `picks shallowest when multiple skill md exist`() {
        val entries = mapOf(
            "deep/a/SKILL.md" to skillMd("deep").toByteArray(),
            "SKILL.md" to skillMd("root").toByteArray()
        )
        assertEquals("root", parseSkillPackage(entries)!!.skill.name)
    }

    @Test
    fun `resources only from same directory as skill md`() {
        // 别的技能的脚本不能混进来
        val entries = mapOf(
            "one/SKILL.md" to skillMd("one").toByteArray(),
            "one/a.sh" to "echo one".toByteArray(),
            "two/b.sh" to "echo two".toByteArray()
        )
        val pkg = parseSkillPackage(entries)!!
        assertEquals(listOf("a.sh"), pkg.resources.map { it.path })
    }

    @Test
    fun `excludes skill md itself from resources`() {
        val entries = mapOf("SKILL.md" to skillMd("demo").toByteArray())
        val pkg = parseSkillPackage(entries)!!
        assertTrue(pkg.resources.isEmpty())
    }

    @Test
    fun `excludes unknown extensions`() {
        val entries = mapOf(
            "SKILL.md" to skillMd("demo").toByteArray(),
            "logo.png" to byteArrayOf(1, 2, 3),
            "data.bin" to byteArrayOf(4, 5)
        )
        val pkg = parseSkillPackage(entries)!!
        assertTrue(pkg.resources.isEmpty())
    }

    @Test
    fun `excludes macosx junk`() {
        val entries = mapOf(
            "SKILL.md" to skillMd("demo").toByteArray(),
            "__MACOSX/._SKILL.md" to byteArrayOf(0)
        )
        assertTrue(parseSkillPackage(entries)!!.resources.isEmpty())
    }

    @Test
    fun `returns null when skill md missing`() {
        assertNull(parseSkillPackage(mapOf("readme.txt" to "x".toByteArray())))
    }

    @Test
    fun `returns null when skill md blank`() {
        assertNull(parseSkillPackage(mapOf("SKILL.md" to "   \n  ".toByteArray())))
    }

    @Test
    fun `resources are sorted by path`() {
        val entries = mapOf(
            "SKILL.md" to skillMd("demo").toByteArray(),
            "z.sh" to "z".toByteArray(),
            "a.sh" to "a".toByteArray(),
            "m.sh" to "m".toByteArray()
        )
        assertEquals(listOf("a.sh", "m.sh", "z.sh"), parseSkillPackage(entries)!!.resources.map { it.path })
    }

    @Test
    fun `resource extension helper`() {
        assertEquals("sh", resourceExtension("a/b.sh"))
        assertEquals("sh", resourceExtension("A.SH"))
        assertEquals("", resourceExtension("noext"))
        assertEquals("", resourceExtension("trailing."))
        assertEquals("", resourceExtension(".hidden"))
    }

    // ---- 目录名消毒 ----

    @Test
    fun `sanitize strips path separators and traversal`() {
        // 技能名来自不可信 frontmatter，绝不能拼出 ../ 写穿私有目录。
        // 注意 "/" 被替换成 "_" 后首字符是 '_'，末尾的 trim('.',' ') 只削点与空格。
        assertEquals("_.._evil", sanitizeSkillDirName("../../evil"))
        assertFalse(sanitizeSkillDirName("a/b").contains('/'))
        // "///" 全部被替换成 "_"，非空所以不回退到 "skill"——只要求结果里不含路径分隔符
        assertEquals("___", sanitizeSkillDirName("///"))
        assertEquals("skill", sanitizeSkillDirName(".."))
        assertEquals("skill", sanitizeSkillDirName(""))
    }

    @Test
    fun `sanitize keeps safe characters`() {
        assertEquals("tolvik-backlog", sanitizeSkillDirName("tolvik-backlog"))
        assertEquals("v1.2_name", sanitizeSkillDirName("v1.2_name"))
        assertEquals("天气助手", sanitizeSkillDirName("天气助手"))
    }
}
