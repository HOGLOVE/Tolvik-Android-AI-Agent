package com.mobileagent.agent

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * 备份排除规则回归守卫（1.24.1）。
 *
 * 背景：系统云备份会把 filesDir 下没被排除的目录整体上传。Room 与 DataStore
 * 早前已整块排除，但 filesDir 里的工作区文件、快照、附件、日志、Linux rootfs
 * 一直漏着——都是用户正文/附件级隐私。
 *
 * 直接解析两份 XML 断言排除清单，避免以后改文案/加目录把已有排除项删掉，
 * 或新增 filesDir 子目录后忘了补规则（新增目录时把名字加进 EXPECTED_FILES）。
 */
class BackupRulesExclusionTest {

    private val resDir = File("src/main/res/xml").also {
        assertTrue("找不到 res/xml 目录: ${it.absolutePath}", it.isDirectory)
    }

    /** filesDir 下必须被排除的目录（相对 filesDir，带尾斜杠）。新增子目录时同步补进来。 */
    private val expectedFileDirs = listOf(
        "datastore/settings.preferences_pb",
        "datastore/extensions.preferences_pb",
        "plugins/",
        "workspace/",
        "workspaces/",
        "workspace-snapshots/",
        "attachments/",
        "avatars/",
        "logs/",
        "linux/",
        "skills/"
    )

    private fun excludes(fileName: String, section: String? = null): Set<Pair<String, String>> {
        val file = File(resDir, fileName).also {
            assertTrue("找不到资源文件: ${it.absolutePath}", it.isFile)
        }
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val root: Element = if (section == null) {
            doc.documentElement
        } else {
            val nodes = doc.getElementsByTagName(section)
            assertTrue("$fileName 缺少 <$section> 段", nodes.length > 0)
            nodes.item(0) as Element
        }
        val out = mutableSetOf<Pair<String, String>>()
        val excludes = root.getElementsByTagName("exclude")
        for (i in 0 until excludes.length) {
            val e = excludes.item(i) as Element
            out += (e.getAttribute("domain") to e.getAttribute("path"))
        }
        return out
    }

    private fun assertHasAll(name: String, actual: Set<Pair<String, String>>) {
        assertTrue("$name 必须整库排除 database", ("database" to ".") in actual)
        assertTrue("$name 必须排除 SharedPreferences（含 model_capabilities 指纹）", ("sharedpref" to ".") in actual)
        expectedFileDirs.forEach { path ->
            assertTrue("$name 缺少文件排除项: file | $path\n当前清单: $actual", ("file" to path) in actual)
        }
    }

    @Test
    fun `backup_rules 覆盖全部 filesDir 隐私目录`() {
        assertHasAll("backup_rules.xml", excludes("backup_rules.xml"))
    }

    @Test
    fun `data_extraction_rules 的 cloud-backup 覆盖全部 filesDir 隐私目录`() {
        assertHasAll("data_extraction_rules.xml cloud-backup", excludes("data_extraction_rules.xml", "cloud-backup"))
    }

    @Test
    fun `data_extraction_rules 的 device-transfer 覆盖全部 filesDir 隐私目录`() {
        assertHasAll("data_extraction_rules.xml device-transfer", excludes("data_extraction_rules.xml", "device-transfer"))
    }

    @Test
    fun `两份 XML 排除的 file 目录条目一致`() {
        val backup = excludes("backup_rules.xml").filter { it.first == "file" }.toSet()
        val cloud = excludes("data_extraction_rules.xml", "cloud-backup").filter { it.first == "file" }.toSet()
        val transfer = excludes("data_extraction_rules.xml", "device-transfer").filter { it.first == "file" }.toSet()
        assertEquals("backup_rules 与 cloud-backup 的文件排除项应一致", backup, cloud)
        assertEquals("cloud-backup 与 device-transfer 的文件排除项应一致", cloud, transfer)
        assertTrue("排除项不应为空", backup.isNotEmpty())
    }
}
