package com.mobileagent.data.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files

class TarExtractorTest {

    @Test
    fun extractsFileDirectoryAndSymlink() {
        val tar = ByteArrayInput()
            .entry("d/", type = '5', mode = 0b111_101_101)
            .entry("d/f.txt", content = "hello".toByteArray(), type = '0', mode = 0b110_100_100)
            .entry("d/link", type = '2', mode = 0b111_111_111, link = "f.txt")
            .entry("d/abs", type = '2', mode = 0b111_111_111, link = "/d/f.txt")
            .entry("d/run.sh", content = "echo hi".toByteArray(), type = '0', mode = 0b111_101_101)
            .build()

        val dest = Files.createTempDirectory("tar-test").toFile()
        ByteArrayInputStream(tar).use { TarExtractor.extract(it, dest) }

        assertEquals("hello", File(dest, "d/f.txt").readText())
        assertTrue(File(dest, "d/run.sh").canExecute())
        assertTrue(Files.isSymbolicLink(File(dest, "d/link").toPath()))
        assertEquals("f.txt", Files.readSymbolicLink(File(dest, "d/link").toPath()).toString())
        // 绝对链接被相对化，且能正确解析
        assertEquals("f.txt", Files.readSymbolicLink(File(dest, "d/abs").toPath()).toString())
        assertEquals("hello", File(dest, "d/abs").readText())
    }

    /** 越出目标目录的条目名必须被拒绝（tar 里可能出现 `../` 或绝对路径）。 */
    @Test
    fun rejectsEntriesEscapingDestination() {
        val tar = ByteArrayInput()
            .entry("../evil.txt", content = "pwn".toByteArray(), type = '0')
            .entry("ok.txt", content = "safe".toByteArray(), type = '0')
            .build()

        val parent = Files.createTempDirectory("tar-escape").toFile()
        val dest = File(parent, "rootfs").apply { mkdirs() }
        ByteArrayInputStream(tar).use { TarExtractor.extract(it, dest) }

        assertTrue(!File(parent, "evil.txt").exists())
        assertEquals("safe", File(dest, "ok.txt").readText())
    }

    /** 注入流短读时也必须把 padding 消费完，否则后续条目错位。 */
    @Test
    fun consumesPaddingEvenWhenStreamShortReads() {
        val tar = ByteArrayInput()
            .entry("a.txt", content = "abc".toByteArray(), type = '0')
            .entry("b.txt", content = "ok".toByteArray(), type = '0')
            .build()

        val dest = Files.createTempDirectory("tar-choppy").toFile()
        ChoppyInputStream(ByteArrayInputStream(tar), chunk = 7).use { input ->
            TarExtractor.extract(input, dest)
        }

        assertEquals("abc", File(dest, "a.txt").readText())
        assertEquals("ok", File(dest, "b.txt").readText())
    }

    /** 声明超大 size 的长名条目不能直接分配内存（int 溢出/OOM），应跳过。 */
    @Test
    fun skipsOversizedLongNameEntryInsteadOfAllocating() {
        val tar = ByteArrayInput()
            .entry("a.txt", content = "a".toByteArray(), type = '0')
            .headerOnly(name = "././@LongLink", type = 'L', size = 2_147_483_648L)
            .build()

        val dest = Files.createTempDirectory("tar-longname").toFile()
        ByteArrayInputStream(tar).use { TarExtractor.extract(it, dest) }

        assertEquals("a", File(dest, "a.txt").readText())
    }

    /** 正常长度的 L 条目要把长名应用到下一条目。 */
    @Test
    fun appliesLongNameToFollowingEntry() {
        val longName = "./x/" + "y".repeat(200) + ".txt"
        val tar = ByteArrayInput()
            .entry("././@LongLink", content = (longName + "\u0000").toByteArray(), type = 'L')
            .entry("short-name.txt", content = "x".toByteArray(), type = '0')
            .build()

        val dest = Files.createTempDirectory("tar-longname-ok").toFile()
        ByteArrayInputStream(tar).use { TarExtractor.extract(it, dest) }

        assertEquals("x", File(dest, longName).readText())
        assertFalse(File(dest, "short-name.txt").exists())
    }

    /** pax 扩展头（x/g）不进文件系统，后面的条目照常解压。 */
    @Test
    fun skipsPaxExtendedHeaderEntries() {
        val tar = ByteArrayInput()
            .entry("PaxHeaders/a.txt", content = "path=whatever".toByteArray(), type = 'x')
            .entry("a.txt", content = "ok".toByteArray(), type = '0')
            .build()

        val dest = Files.createTempDirectory("tar-pax").toFile()
        ByteArrayInputStream(tar).use { TarExtractor.extract(it, dest) }

        assertEquals("ok", File(dest, "a.txt").readText())
        assertFalse(File(dest, "PaxHeaders").exists())
    }

    /**
     * 声明了 size 却没给够数据（下载中断/写入掉电）必须报错。
     * 修复前 readFully 返回「读到了就成功」，会把上一条目的残留字节当成本条内容，
     * 解出一个看似成功的残缺 rootfs。
     */
    @Test
    fun throwsWhenFileContentIsTruncated() {
        val tar = ByteArrayInput()
            .entry("full.txt", content = "ok".toByteArray(), type = '0')
            .headerOnly(name = "half.bin", type = '0', size = 512)
            .write(ByteArray(64)) // 只给了 64 字节，且后面什么都没有（连结束标记都没有）
            .build()
            // build() 固定补 1024 字节结束标记，这里把它砍掉，模拟真的被切断的流
            .let { it.copyOfRange(0, it.size - 1024) }

        val dest = Files.createTempDirectory("tar-truncated").toFile()
        val error = runCatching {
            ByteArrayInputStream(tar).use { TarExtractor.extract(it, dest) }
        }.exceptionOrNull()

        assertTrue("截断的 tar 必须抛异常，实际：$error", error is java.io.IOException)
        // 先到的完整条目不受影响
        assertEquals("ok", File(dest, "full.txt").readText())
        // 残缺文件要么没落地，要么也只是那 64 字节——绝不能是声明里的 512
        val half = File(dest, "half.bin")
        assertTrue("残缺文件不该有 512 字节", !half.isFile || half.length() == 64L)
    }

    /** 符号链接目标逃出目标目录时必须被跳过（`../../etc/passwd` 这类写法）。 */
    @Test
    fun rejectsSymlinkTargetEscapingDestination() {
        val tar = ByteArrayInput()
            .entry("d/evil", type = '2', mode = 0b111_111_111, link = "../../etc/passwd")
            .entry("d/evilAbs", type = '2', mode = 0b111_111_111, link = "/../etc/passwd")
            .entry("d/ok", type = '2', mode = 0b111_111_111, link = "inner.txt")
            .build()

        val parent = Files.createTempDirectory("tar-link-escape").toFile()
        val dest = File(parent, "rootfs").apply { mkdirs() }
        ByteArrayInputStream(tar).use { TarExtractor.extract(it, dest) }

        assertFalse("逃逸链接不该被创建", Files.isSymbolicLink(File(dest, "d/evil").toPath()))
        assertFalse("绝对形式逃逸链接不该被创建", Files.isSymbolicLink(File(dest, "d/evilAbs").toPath()))
        assertTrue("目录内链接应正常创建", Files.isSymbolicLink(File(dest, "d/ok").toPath()))
    }

    /** 单条目超过上限要报错，而不是闷头往磁盘写。 */
    @Test
    fun throwsWhenEntryExceedsSingleEntryLimit() {
        val tar = ByteArrayInput()
            .headerOnly(name = "huge.bin", type = '0', size = TarExtractor.MAX_ENTRY_BYTES + 1)
            .build()

        val dest = Files.createTempDirectory("tar-huge").toFile()
        val error = runCatching {
            ByteArrayInputStream(tar).use { TarExtractor.extract(it, dest) }
        }.exceptionOrNull()

        assertTrue("超限条目必须抛 IOException，实际：$error", error is java.io.IOException)
        assertFalse(File(dest, "huge.bin").exists())
    }

    /** 畸形 size 字段不再静默当 0（那会把后续字节当新头部解析，解出垃圾却不报错）。 */
    @Test
    fun throwsWhenSizeFieldIsMalformed() {
        val tar = ByteArrayInput()
            .headerOnly(name = "bad.bin", type = '0', size = 0)
            .build()
            // size 字段位于偏移 124，长度 12；写入非八进制内容
        "not-octal!!".toByteArray().copyInto(tar, 124)

        val dest = Files.createTempDirectory("tar-badsize").toFile()
        val error = runCatching {
            ByteArrayInputStream(tar).use { TarExtractor.extract(it, dest) }
        }.exceptionOrNull()

        assertTrue("畸形 size 必须抛 IOException，实际：$error", error is java.io.IOException)
    }

    /** 每次最多读 [chunk] 字节的输入流，模拟解压/网络流的短读。 */
    private class ChoppyInputStream(
        private val delegate: InputStream,
        private val chunk: Int
    ) : InputStream() {
        override fun read(): Int = delegate.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            return delegate.read(b, off, minOf(len, chunk))
        }
    }

    /** 极简 tar 构造器（仅用于测试）。 */
    private class ByteArrayInput {
        private val out = java.io.ByteArrayOutputStream()

        fun entry(name: String, type: Char, mode: Int = 0b110_100_100, content: ByteArray = ByteArray(0), link: String = ""): ByteArrayInput {
            out.write(header(name, type, content.size.toLong(), mode, link))
            if (content.isNotEmpty()) {
                out.write(content)
                val pad = (512 - content.size % 512) % 512
                if (pad > 0) out.write(ByteArray(pad))
            }
            return this
        }

        /** 只写头部、声明 size 但不写数据：构造「声明与实际不符」的畸形条目。 */
        fun headerOnly(name: String, type: Char, size: Long, mode: Int = 0b110_100_100, link: String = ""): ByteArrayInput {
            out.write(header(name, type, size, mode, link))
            return this
        }

        /** 直接塞原始字节：构造「声明了 size 却没给够」的截断条目。 */
        fun write(bytes: ByteArray): ByteArrayInput {
            out.write(bytes)
            return this
        }

        private fun header(name: String, type: Char, size: Long, mode: Int, link: String): ByteArray {
            val header = ByteArray(512)
            fun put(s: String, off: Int, len: Int) {
                val bytes = s.toByteArray()
                System.arraycopy(bytes, 0, header, off, minOf(bytes.size, len))
            }
            put(name, 0, 100)
            put(mode.toString(8).padStart(7, '0'), 100, 8)
            put("0000000", 108, 8)
            put(size.toString(8).padStart(11, '0'), 124, 12)
            put("00000000000", 136, 12)
            header[156] = type.code.toByte()
            if (link.isNotEmpty()) put(link, 157, 100)
            put("ustar", 257, 5)
            put("00", 263, 2)
            for (i in 148..155) header[i] = ' '.code.toByte()
            var sum = 0
            header.forEach { sum += (it.toInt() and 0xFF) }
            put(sum.toString(8).padStart(6, '0'), 148, 6)
            header[154] = 0
            header[155] = ' '.code.toByte()
            return header
        }

        fun build(): ByteArray = out.toByteArray() + ByteArray(1024)
    }
}
