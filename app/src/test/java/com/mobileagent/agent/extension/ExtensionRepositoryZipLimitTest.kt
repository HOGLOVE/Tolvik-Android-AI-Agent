package com.mobileagent.agent.extension

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 插件包解压上限（zip 炸弹防护）单测。
 *
 * installPlugin 依赖 Context/Uri 无法在 JVM 侧直接跑，故对抽出的纯函数
 * [copyWithLimit] 做覆盖；同时用真实 zip 流验证「跨条目累计」的调用语义。
 */
class ExtensionRepositoryZipLimitTest {

    private val maxTotal = 64L * 1024 * 1024

    @Test
    fun copiesWholeStreamAndReturnsWrittenBytes() {
        val payload = ByteArray(100_000) { (it % 251).toByte() }
        val sink = ByteArrayOutputStream()

        val written = copyWithLimit(ByteArrayInputStream(payload), sink, maxTotal, maxTotal)

        assertEquals(payload.size.toLong(), written)
        assertEquals(payload.size, sink.size())
    }

    @Test
    fun exactLimitIsAllowed() {
        val payload = ByteArray(1024)
        val sink = ByteArrayOutputStream()

        val written = copyWithLimit(ByteArrayInputStream(payload), sink, 1024, maxTotal)

        assertEquals(1024L, written)
        assertEquals(1024, sink.size())
    }

    @Test
    fun oneByteOverLimitThrows() {
        val payload = ByteArray(1025)
        val sink = ByteArrayOutputStream()

        val e = assertThrows(IllegalStateException::class.java) {
            copyWithLimit(ByteArrayInputStream(payload), sink, 1024, maxTotal)
        }

        assertTrue(e.message!!.contains("超过上限"))
        // 超限的那一块不会被写出：已写字节数不超过 limit
        assertTrue("实际写入 ${sink.size()} 不应超过 limit", sink.size() <= 1024)
    }

    @Test
    fun nonPositiveLimitThrowsBeforeReadingAnyByte() {
        var read = false
        val input = object : InputStream() {
            override fun read(): Int {
                read = true
                return -1
            }
        }

        assertThrows(IllegalStateException::class.java) {
            copyWithLimit(input, ByteArrayOutputStream(), 0, maxTotal)
        }
        assertEquals("limit<=0 时不应读流", false, read)
    }

    @Test
    fun negativeLimitThrows() {
        assertThrows(IllegalStateException::class.java) {
            copyWithLimit(ByteArrayInputStream(ByteArray(8)), ByteArrayOutputStream(), -1, maxTotal)
        }
    }

    @Test
    fun cumulativeAcrossZipEntriesHitsTotalCap() {
        // 三个条目共 3000 字节，总上限设 2000：第三个条目必须被拦下
        val zipped = zipOf("a" to 1000, "b" to 1000, "c" to 1000)
        val limit = 2000L
        var totalBytes = 0L
        var entries = 0

        val e = assertThrows(IllegalStateException::class.java) {
            ZipInputStream(ByteArrayInputStream(zipped)).use { zip ->
                var entry: ZipEntry? = zip.nextEntry
                while (entry != null) {
                    entries++
                    val sink = ByteArrayOutputStream()
                    totalBytes += copyWithLimit(zip, sink, limit - totalBytes, limit)
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        }

        assertTrue(e.message!!.contains("超过上限"))
        assertEquals("应在前两个条目后、第三个条目处失败", 3, entries)
        assertTrue("累计写入不应超过 limit", totalBytes <= limit)
    }

    @Test
    fun zipBombWithLyingSizeStillCountsActualBytes() {
        // 声明 size 很小、实际内容很大：copyWithLimit 按实际读出字节累计，不看 entry.size
        val big = zipOf("bomb" to 500_000)
        val sink = ByteArrayOutputStream()
        var written = 0L

        assertThrows(IllegalStateException::class.java) {
            ZipInputStream(ByteArrayInputStream(big)).use { zip ->
                zip.nextEntry
                written = copyWithLimit(zip, sink, 1024, maxTotal)
            }
        }
        assertEquals("超限时不应返回写入量", 0L, written)
    }

    private fun zipOf(vararg entries: Pair<String, Int>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, size) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(ByteArray(size) { (it % 97).toByte() })
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
    @Test
    fun boundedZipEntryCountsBytesEvenWhenOnlyPrefixIsRetained() {
        val payload = ByteArray(4096) { (it % 251).toByte() }
        val result = readZipEntryBounded(ByteArrayInputStream(payload), keepBytes = 32, maxBytes = 4096)
        assertEquals(4096L, result.totalBytes)
        assertEquals(32, result.prefix.size)
        assertTrue(result.prefix.contentEquals(payload.copyOf(32)))
    }

    @Test
    fun boundedZipEntryRejectsOversizedSkippedPayload() {
        val payload = ByteArray(4097)
        val error = assertThrows(IllegalStateException::class.java) {
            readZipEntryBounded(ByteArrayInputStream(payload), keepBytes = 0, maxBytes = 4096)
        }
        assertTrue(error.message.orEmpty().contains("超过上限"))
    }

}
