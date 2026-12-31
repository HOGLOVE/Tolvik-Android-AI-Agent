package com.mobileagent

import com.mobileagent.agent.tools.readSafeZipEntries
import com.mobileagent.agent.tools.sanitizeZipEntryPath
import com.mobileagent.model.isSafeZipEntryName
import com.mobileagent.model.readSkillZip
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 审计第 33 轮（深度审计 R1–R3）回归测试：
 * - SkillZip.isSafeZipEntryName / readSkillZip 拒绝 NUL 与 ASCII 控制字符，且目录条目计入总字节上限
 * - PluginTools.sanitizeZipEntryPath / readSafeZipEntries 拒绝控制字符，且目录/被过滤条目计入总字节上限
 * - ServiceLocator.init / backfillSessionPersona 与 MobileAgentApp.onCreate 使用 runCatchingCancellable
 * - 浮点格式化显式指定 Locale.US，避免德/法等逗号小数 Locale 下格式错乱
 * - BudgetSettingsScreen.formatCostInput 使用 Long 避免超大整数值截断
 */
class AuditRound33RegressionTest {

    private fun readSource(relativePath: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$relativePath"),
            File("app/src/main/java/com/mobileagent/$relativePath")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Cannot locate source file: $relativePath (cwd=${File(".").absolutePath})")
        return file.readText()
    }

    private fun buildZip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun skillZipRejectsNullByteAndControlChars() {
        assertFalse(isSafeZipEntryName("skill\u0000/SKILL.md"))
        assertFalse(isSafeZipEntryName("skill/SKILL\n.md"))
        assertFalse(isSafeZipEntryName("skill/SKILL\r.md"))
        assertFalse(isSafeZipEntryName("skill/\tfile.sh"))
        assertFalse(isSafeZipEntryName("skill/file\u007F.sh"))
        assertTrue(isSafeZipEntryName("my-skill/SKILL.md"))
        assertTrue(isSafeZipEntryName("技能包/scripts/run.sh"))

        val badZip = buildZip("skill/bad\u0000.sh" to "echo hi".toByteArray())
        assertNull("Zip containing NUL in entry name must be rejected", readSkillZip(badZip))

        val controlZip = buildZip("skill/line\nbreak.sh" to "echo hi".toByteArray())
        assertNull("Zip containing newline in entry name must be rejected", readSkillZip(controlZip))

        val goodZip = buildZip("skill/SKILL.md" to "# Skill".toByteArray())
        assertNotNull("Valid skill zip should parse", readSkillZip(goodZip))
    }

    @Test
    fun pluginToolsZipGuardRejectsControlCharsAndUnboundedDirectoryOrSkippedPayloads() {
        assertNull(sanitizeZipEntryPath("dir\u0000/file.txt"))
        assertNull(sanitizeZipEntryPath("dir/file\n.txt"))
        assertNull(sanitizeZipEntryPath("dir/file\r.txt"))
        assertNull(sanitizeZipEntryPath("dir/file\u007F.txt"))
        assertNotNull(sanitizeZipEntryPath("dir/file.txt"))

        val dirBombZip = buildZip(
            "evil_dir/" to ByteArray(4096) { 'A'.code.toByte() },
            "ok.txt" to "hi".toByteArray()
        )
        val dirRes = readSafeZipEntries(dirBombZip, maxFiles = 10, maxTotalBytes = 1024L)
        assertTrue("Directory entry payload exceeding maxTotalBytes must fail", dirRes.isFailure)

        val skippedBombZip = buildZip(
            "ignored.bin" to ByteArray(4096) { 'B'.code.toByte() },
            "keep.txt" to "hi".toByteArray()
        )
        val skippedRes = readSafeZipEntries(
            skippedBombZip,
            maxFiles = 10,
            maxTotalBytes = 1024L,
            include = { it == "keep.txt" }
        )
        assertTrue("Skipped entry payload exceeding maxTotalBytes must fail", skippedRes.isFailure)
    }

    @Test
    fun serviceLocatorAndAppStartupUseRunCatchingCancellable() {
        val slSrc = readSource("ServiceLocator.kt")
        val initToCompanion = slSrc.substringAfter("init {").substringBefore("companion object")
        assertFalse(
            "ServiceLocator init & backfillSessionPersona must not use bare runCatching",
            Regex("""\brunCatching\s*\{""").containsMatchIn(initToCompanion)
        )
        assertTrue(initToCompanion.contains("runCatchingCancellable"))

        val appSrc = readSource("MobileAgentApp.kt")
        assertTrue(
            "MobileAgentApp TokenStatsRetention.prune must use runCatchingCancellable",
            appSrc.contains("runCatchingCancellable { TokenStatsRetention.prune(")
        )
    }

    @Test
    fun floatFormattingUsesLocaleUsAndSafeIntegerConversion() {
        val targets = listOf(
            "agent/RoundBudgetGate.kt",
            "ui/settings/SettingsScreen.kt",
            "ui/settings/screens/AiAssistantCards.kt",
            "ui/settings/screens/AiAssistantDetailSections.kt",
            "ui/settings/screens/LinuxScreen.kt"
        )
        val bareFloatFormat = Regex("""%\.\d+f"\.format\(""")
        for (path in targets) {
            val src = readSource(path)
            assertFalse("$path must not use default-locale %.Xf.format()", bareFloatFormat.containsMatchIn(src))
        }

        val budgetSrc = readSource("ui/settings/BudgetSettingsScreen.kt")
        val formatFn = budgetSrc.substringAfter("private fun formatCostInput").substringBefore("private fun costUsageText")
        assertTrue("formatCostInput should use toLong() with Long.MAX_VALUE guard", formatFn.contains("value.toLong().toString()"))
        assertFalse("formatCostInput must not truncate via toInt()", formatFn.contains("value.toInt()"))
    }
}
