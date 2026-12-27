package com.mobileagent.agent.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 动态插件 dex 的 SHA-256 校验：摘要稳定性、单字节改动可检测、三态链路
 * （NoRecord → writeRecord → Verified → 改文件 → Mismatch）。
 *
 * 注意：这里的 writeRecord 只是原语层链路验证；加载策略已不允许「NoRecord 就补记放行」，
 * 见 PluginDexRecordDemoteTest。
 */
class PluginIntegrityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun writeDex(name: String = "classes.dex", content: String): File =
        tmp.newFile(name).apply { writeText(content) }

    /** 记录文件必须落在 dex 同目录，名字是 classes.dex.sha256。 */
    @Test
    fun `记录文件与 dex 同目录且带 sha256 后缀`() {
        val dex = writeDex(content = "dex")
        val record = PluginIntegrity.recordFileFor(dex)
        assertEquals("classes.dex.sha256", record.name)
        assertEquals(dex.parentFile, record.parentFile)
    }

    @Test
    fun `sha256 稳定且为小写十六进制`() {
        val dex = writeDex(content = "hello-dex")
        val first = PluginIntegrity.sha256(dex)
        val second = PluginIntegrity.sha256(dex)

        assertEquals("同一文件两次摘要必须相同", first, second)
        assertEquals("SHA-256 十六进制长度固定 64", 64, first.length)
        assertTrue("只允许小写十六进制字符: $first", first.all { it in '0'..'9' || it in 'a'..'f' })
    }

    /** 用标准测试向量对齐实现（sha256("abc")），防止「稳定但算错」。 */
    @Test
    fun `sha256 与标准测试向量一致`() {
        val dex = writeDex(content = "abc")
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            PluginIntegrity.sha256(dex)
        )
    }

    @Test
    fun `改一个字节摘要就变`() {
        val dex = writeDex(content = "dex-v1")
        val before = PluginIntegrity.sha256(dex)

        val bytes = dex.readBytes()
        bytes[0] = (bytes[0].toInt() xor 0x01).toByte()
        dex.writeBytes(bytes)

        val after = PluginIntegrity.sha256(dex)
        assertNotEquals("单字节改动必须改变摘要", before, after)
    }

    @Test
    fun `verify 三态链路`() {
        val dex = writeDex(content = "dex-original")
        val record = PluginIntegrity.recordFileFor(dex)

        // ① 没有记录文件
        assertEquals(VerifyResult.NoRecord, PluginIntegrity.verify(dex, record))

        // ② 写记录：返回摘要，文件为单行文本
        val written = PluginIntegrity.writeRecord(dex, record)
        assertEquals(written, PluginIntegrity.sha256(dex))
        assertEquals(1, record.readLines().size)
        assertEquals(written, record.readText().trim())

        // ③ 记录与文件一致
        assertEquals(VerifyResult.Verified, PluginIntegrity.verify(dex, record))
        assertEquals(VerifyResult.Verified, PluginIntegrity.verify(dex))

        // ④ 改文件 → 不一致，且两个摘要都带出来
        val bytes = dex.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        dex.writeBytes(bytes)

        val mismatch = PluginIntegrity.verify(dex, record)
        assertTrue("改文件后应为 Mismatch，实际 $mismatch", mismatch is VerifyResult.Mismatch)
        mismatch as VerifyResult.Mismatch
        assertEquals(written, mismatch.recorded)
        assertEquals(PluginIntegrity.sha256(dex), mismatch.actual)
        assertNotEquals(mismatch.recorded, mismatch.actual)

        // ⑤ 重新记录后恢复为一致（重装/迁移路径）
        val rewritten = PluginIntegrity.writeRecord(dex, record)
        assertEquals(mismatch.actual, rewritten)
        assertEquals(VerifyResult.Verified, PluginIntegrity.verify(dex, record))
    }

    /** 记录内容损坏（被截断/手改）不能当成「无记录」被重新信任。 */
    @Test
    fun `记录内容非法判为不一致`() {
        val dex = writeDex(content = "dex")
        val record = PluginIntegrity.recordFileFor(dex)
        record.writeText("deadbeef\n")

        val result = PluginIntegrity.verify(dex, record)
        assertTrue("非法记录应为 Mismatch，实际 $result", result is VerifyResult.Mismatch)
        assertEquals("deadbeef", (result as VerifyResult.Mismatch).recorded)
    }

    @Test
    fun `文件不存在时抛错而不是返回空摘要`() {
        val missing = File(tmp.root, "not-there.dex")
        val error = runCatching { PluginIntegrity.sha256(missing) }.exceptionOrNull()
        assertTrue("应抛 FileNotFoundException，实际 $error", error is java.io.FileNotFoundException)
    }
}
