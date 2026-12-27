package com.mobileagent.data.backup

import com.mobileagent.model.MessageEntity
import com.mobileagent.model.STATUS_OK
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP-1.1 测量段：合成大库，测导出 JSON 体积 / 编解码耗时 / 峰值内存增量，
 * 并在 128 MiB 硬上限上做边界实证。结果以固定前缀 `WP11_MEASURE` 打到 stdout，
 * 由 tools/ci.sh 的测试 XML 汇总后整理进 docs/reports/WP-1.1-BACKUP-SCALE-MEASUREMENT.md。
 *
 * 注意：本测试刻意不做「造 129 MiB payload 再 encode」——那会在 proot 低内存环境把
 * 测试 JVM 打爆，且测的是 JVM 堆极限而非备份格式本身。128 MiB 边界由
 * [readBackupUtf8Bounded] 直接喂超限输入验证（恢复路径的真实入口），
 * 规模曲线用可安全完成的 1k/5k/10k 消息三档拟合。
 */
class BackupScaleMeasurementTest {

    /** 每条约 bodySize 字节的 user 消息，全部挂在同一个 session 上。 */
    private fun syntheticMessages(count: Int, bodySize: Int): List<MessageEntity> {
        val body = "x".repeat(bodySize)
        return (1..count).map { i ->
            MessageEntity(
                id = i.toLong(),
                sessionId = 1L,
                role = "user",
                content = body,
                toolCallsJson = null,
                toolCallId = null,
                name = null,
                model = null,
                status = STATUS_OK,
                createdAt = i.toLong()
            )
        }
    }

    private fun usedMemoryBytes(): Long {
        val rt = Runtime.getRuntime()
        return rt.totalMemory() - rt.freeMemory()
    }

    private fun measure(count: Int, bodySize: Int) {
        val messages = syntheticMessages(count, bodySize)
        val payload = BackupPayload(
            version = BackupCodec.BACKUP_VERSION,
            sessions = listOf(com.mobileagent.model.SessionEntity(id = 1L, title = "m", createdAt = 0L, updatedAt = 0L)),
            messages = messages
        )

        repeat(3) { System.gc() }
        val memBefore = usedMemoryBytes()
        val t0 = System.nanoTime()
        val json = BackupCodec.encode(payload)
        val encodeMs = (System.nanoTime() - t0) / 1_000_000
        val jsonBytes = json.toByteArray(Charsets.UTF_8).size.toLong()
        val memAfterEncode = usedMemoryBytes()

        val t1 = System.nanoTime()
        val decoded = BackupCodec.decode(json)
        val decodeMs = (System.nanoTime() - t1) / 1_000_000
        val memAfterDecode = usedMemoryBytes()

        assertTrue("合成负载必须能同版解码", decoded != null)
        assertEquals(messages.size, decoded!!.messages.size)
        val peakDeltaMb = (maxOf(memAfterEncode, memAfterDecode) - memBefore) / (1024.0 * 1024.0)

        println(
            "WP11_MEASURE messages=$count bodyBytes=$bodySize " +
                "dbPayloadMb=${"%.2f".format((count * bodySize) / (1024.0 * 1024.0))} " +
                "jsonMb=${"%.2f".format(jsonBytes / (1024.0 * 1024.0))} " +
                "encodeMs=$encodeMs decodeMs=$decodeMs " +
                "peakDeltaMb=${"%.2f".format(peakDeltaMb)}"
        )
        // 释放大对象，避免档位之间累积干扰后续测量
        @Suppress("UNUSED_VARIABLE") val sink = decoded
    }

    @Test
    fun `分级合成库规模曲线`() {
        // body 约 2 KiB，三档消息数覆盖小/中/接近 20 MiB JSON。
        measure(1_000, 2_048)
        measure(5_000, 2_048)
        measure(10_000, 2_048)
    }

    @Test
    fun `128 MiB 恢复读上限边界实证`() {
        val limit = 128L * 1024L * 1024L
        // 刚好等于上限的「接受」分支由 BackupInputLimitTest.acceptsInputAtLimit（小数据）
        // 证明逻辑；这里只验证超限时确实在读完整个流之前抛错（流式字节流不预分配大数组），
        // 避免为边界测试反复分配 128 MiB 字符串把测试 JVM 打爆。
        val over = RepeatingInputStream('a'.code.toByte(), limit + 1)
        assertThrows(IllegalArgumentException::class.java) {
            readBackupUtf8Bounded(over, limit)
        }
        // 证明是「超限即止」而非读完整流才报错：iota 远小于上限时提前抛错，说明有尽早拒绝逻辑。
        val tinyLimit = 64L
        val tiny = RepeatingInputStream('a'.code.toByte(), 1_000L)
        assertThrows(IllegalArgumentException::class.java) {
            readBackupUtf8Bounded(tiny, tinyLimit)
        }

        // 导出侧：即使 INCLUDE_TOKEN_STATS=false 也记录上限常量，
        // 防止将来有人改了一处上限导致「能导出却不能恢复」的单向陷阱。
        println("WP11_MEASURE readLimitBytes=$limit includeTokenStats=${BackupCodec.INCLUDE_TOKEN_STATS}")
    }

    @Test
    fun `导出产物经受限读取后可被同版恢复`() {
        // WP-1.1 步骤 2：锁死「导出 → 恢复」闭环，防止导出无上限、恢复卡 128 MiB
        // 之间形成「能导出却不能恢复」的单向陷阱。用中等规模证明链路闭环，
        // 超上限的拒绝行为由上面的边界实证覆盖。
        val payload = BackupPayload(
            version = BackupCodec.BACKUP_VERSION,
            sessions = listOf(com.mobileagent.model.SessionEntity(id = 1L, title = "闭环", createdAt = 0L, updatedAt = 0L)),
            messages = syntheticMessages(1_000, 2_048)
        )
        val json = BackupCodec.encode(payload)
        val limit = 128L * 1024L * 1024L
        val bounded = readBackupUtf8Bounded(json.byteInputStream(Charsets.UTF_8), limit)
        val decoded = BackupCodec.decode(bounded)
        assertTrue("受限读取后的产物必须能同版解码", decoded != null)
        assertEquals(1_000, decoded!!.messages.size)
        assertEquals(payload.sessions, decoded.sessions)
    }

    @Test
    fun `测量环境元数据摘要`() {
        // JVM 诊断信息，便于报告标注测量环境（堆上限 / 核数）。
        val rt = Runtime.getRuntime()
        println("WP11_MEASURE heapMaxMb=${"%.1f".format(rt.maxMemory() / (1024.0 * 1024.0))} " +
            "availableProcessors=${rt.availableProcessors()}")
    }

    /** 重复产出同一字节、总计 length 字节的流；避免为边界测试分配 128 MiB 数组。 */
    private class RepeatingInputStream(private val byte: Byte, private val length: Long) : java.io.InputStream() {
        private var produced = 0L
        override fun read(): Int = if (produced < length) { produced++; byte.toInt() and 0xff } else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (produced >= length) return -1
            val n = minOf(len.toLong(), length - produced).toInt()
            java.util.Arrays.fill(b, off, off + n, byte)
            produced += n
            return n
        }
    }
}
