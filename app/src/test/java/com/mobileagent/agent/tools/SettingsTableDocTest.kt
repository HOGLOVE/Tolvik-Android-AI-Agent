package com.mobileagent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 设置分级表生成器（1.23.42）。
 *
 * 文档里的「77 键 = 44 AUTO + 11 CONFIRM + 22 PROPOSE」此前是手抄的，已经漂移过一次
 * （旧文档写 46/16/15）。这里让注册表直接产出 `docs/SETTINGS-TABLE.md`：
 * 数字只有一个来源，文档只做引用。
 *
 * 测试即生成器：跑一次单测就刷新文件；同时断言三个分级的计数之和等于总数，
 * 防止「新增键忘了分级」这类结构错误。文件写入失败不静默——CI 里会直接红。
 */
class SettingsTableDocTest {

    @Test
    fun `生成设置分级表并校验分级计数`() {
        val specs = SettingsKeys.all
        val byLevel = specs.groupingBy { it.level }.eachCount()
        val auto = byLevel[SettingsKeys.Level.AUTO] ?: 0
        val confirm = byLevel[SettingsKeys.Level.CONFIRM] ?: 0
        val propose = byLevel[SettingsKeys.Level.PROPOSE] ?: 0

        assertEquals("分级计数之和必须等于注册表总数", specs.size, auto + confirm + propose)
        assertTrue("注册表不应为空", specs.isNotEmpty())

        val rows = specs.joinToString("\n") { spec ->
            "| `%s` | %s | %s | %s | %s |".format(
                spec.key,
                spec.typeLabel.replace("|", "\\|"),
                spec.level.label,
                spec.group,
                spec.description.replace("|", "\\|")
            )
        }

        val doc = buildString {
            appendLine("# 设置分级表")
            appendLine()
            appendLine("> 自动生成，请勿手改。来源：`SettingsKeys.all`（单一事实源）。")
            appendLine("> 重新生成：`./gradlew :app:testDebugUnitTest --tests \"*SettingsTableDocTest\"`")
            appendLine()
            appendLine("共 **${specs.size}** 键：**$auto** AUTO / **$confirm** CONFIRM / **$propose** PROPOSE。")
            appendLine()
            appendLine("AUTO = 对话可直接改；CONFIRM = 先弹确认卡片；PROPOSE = 对话一律拒写，只能由用户在设置页改。")
            appendLine()
            appendLine("| 键 | 类型 | 分级 | 分组 | 说明 |")
            appendLine("|---|---|---|---|---|")
            appendLine(rows)
        }

        val docsDir = File("../docs")
        assertTrue("docs 目录不存在：${docsDir.absolutePath}", docsDir.isDirectory)
        val target = File(docsDir, "SETTINGS-TABLE.md")
        target.writeText(doc)

        assertTrue("生成文件为空", target.length() > 0)
    }
}
