package com.mobileagent.agent.plugin

import com.mobileagent.model.PLUGIN_DECLARATIVE
import com.mobileagent.model.PLUGIN_DYNAMIC
import com.mobileagent.model.PLUGIN_JS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 动态插件 dex 校验记录「缺失不再静默补记」后的配套判定：
 *
 * - [verifyDexRecord]：只对动态插件且 dex 存在时返回校验结果；
 * - [shouldDemoteTrust]：NoRecord / Mismatch 都要把已信任插件回退为未信任；
 * - 加载期源码守卫：`verifyDexIntegrity` 的 NoRecord 分支不得再调用 `writeRecord`。
 */
class PluginDexRecordDemoteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun pluginDir(content: String?): File = tmp.newFolder("plugin-${System.nanoTime()}").apply {
        if (content != null) File(this, "classes.dex").writeText(content)
    }

    @Test
    fun `动态插件有记录且一致时为 Verified`() {
        val dir = pluginDir("dex-v1")
        val dex = File(dir, "classes.dex")
        PluginIntegrity.writeRecord(dex, PluginIntegrity.recordFileFor(dex))

        assertEquals(VerifyResult.Verified, verifyDexRecord(PLUGIN_DYNAMIC, dir.absolutePath))
    }

    @Test
    fun `动态插件无记录时为 NoRecord`() {
        val dir = pluginDir("dex-v1")

        assertEquals(VerifyResult.NoRecord, verifyDexRecord(PLUGIN_DYNAMIC, dir.absolutePath))
    }

    @Test
    fun `动态插件记录不符时为 Mismatch`() {
        val dir = pluginDir("dex-v1")
        val dex = File(dir, "classes.dex")
        PluginIntegrity.writeRecord(dex, PluginIntegrity.recordFileFor(dex))
        dex.writeText("dex-tampered")

        assertTrue(verifyDexRecord(PLUGIN_DYNAMIC, dir.absolutePath) is VerifyResult.Mismatch)
    }

    @Test
    fun `非动态插件不参与 dex 校验`() {
        val dir = pluginDir("not-a-dex")

        assertNull(verifyDexRecord(PLUGIN_JS, dir.absolutePath))
        assertNull(verifyDexRecord(PLUGIN_DECLARATIVE, dir.absolutePath))
        assertNull("空目录串视为无插件目录", verifyDexRecord(PLUGIN_DYNAMIC, ""))
    }

    @Test
    fun `动态插件目录缺少 classes_dex 时不判无效`() {
        val dir = pluginDir(null)

        assertNull(verifyDexRecord(PLUGIN_DYNAMIC, dir.absolutePath))
    }

    @Test
    fun `NoRecord 与 Mismatch 都触发降级，Verified 不降级`() {
        assertTrue(shouldDemoteTrust(VerifyResult.NoRecord))
        assertTrue(shouldDemoteTrust(VerifyResult.Mismatch("a".repeat(64), "b".repeat(64))))
        assertFalse(shouldDemoteTrust(VerifyResult.Verified))
    }

    /** 加载期不得再「无记录 → 写记录 → 放行」：源码守卫防回退。 */
    @Test
    fun `verifyDexIntegrity 的 NoRecord 分支不再调用 writeRecord`() {
        val source = sourceOf("app/src/main/java/com/mobileagent/agent/plugin/PluginLoader.kt")
        val fn = source.substringAfter("private fun verifyDexIntegrity", "")
            .substringBefore("\n    }")
        assertTrue("未找到 verifyDexIntegrity 实现", fn.isNotEmpty())
        assertFalse("NoRecord 分支不得再写记录: $fn", fn.contains("writeRecord"))
        assertTrue("NoRecord 应显式报错拒绝加载", fn.contains("NoRecord"))
    }

    private fun sourceOf(relative: String): String {
        // 单测工作目录是 app/（见 SettingsTabStateTest 等），也兼容在仓库根运行的情况。
        val inApp = relative.removePrefix("app/")
        val candidates = listOf(File(inApp), File(relative), File("../$relative"), File("/workspace/$relative"))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到源码文件 $relative（工作目录 ${File(".").absolutePath}）")
    }
}
