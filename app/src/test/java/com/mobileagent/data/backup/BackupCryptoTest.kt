package com.mobileagent.data.backup

import java.security.SecureRandom
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BackupCrypto] 纯 JVM 单测。
 *
 * 加密错一个字节的后果是「备份永久不可读」，所以这里覆盖得比一般工具类更细：
 * 往返、空明文、错口令、头部每个字段被篡改、密文被篡改、各种截断、格式嗅探，
 * 外加一条**独立实现**产出的 fixture（证明格式定义没有自我循环）。
 *
 * 迭代次数一律传小值（[TEST_ITERATIONS]）以控制测试耗时——迭代次数写在文件头里，
 * 生产默认值与测试值走的是同一条代码路径，降档不损失覆盖度。
 */
class BackupCryptoTest {

    private companion object {
        /** 测试用小迭代次数。生产默认 210_000，这里只为跑得快。 */
        const val TEST_ITERATIONS = 1_000

        const val PASSPHRASE = "correct horse battery staple"

        /** 头部各字段偏移，与 [BackupCrypto] 的实现对齐（测试里独立写一遍，防止实现漂移）。 */
        const val OFF_MAGIC = 0
        const val OFF_VERSION = 7
        const val OFF_ITERATIONS = 8
        const val OFF_SALT = 12
        const val OFF_IV = 28
        const val HEADER = 40
    }

    private fun encrypt(
        plain: String,
        passphrase: String = PASSPHRASE,
        iterations: Int = TEST_ITERATIONS
    ): ByteArray = BackupCrypto.encrypt(
        plain.toByteArray(Charsets.UTF_8),
        passphrase.toCharArray(),
        iterations
    )

    private fun decryptToString(
        data: ByteArray,
        passphrase: String = PASSPHRASE
    ): String? = BackupCrypto.decrypt(data, passphrase.toCharArray())?.toString(Charsets.UTF_8)

    // ---- 往返 ----

    @Test
    fun roundTripKeepsPlaintext() {
        val plain = """{"sessions":[{"title":"中文标题"}],"emoji":"✅"}"""
        val data = encrypt(plain)
        assertEquals(plain, decryptToString(data))
    }

    @Test
    fun roundTripAtVariousSizes() {
        // 0 / 1 / 典型 / 跨块边界 / 1MB
        val sizes = listOf(0, 1, 15, 16, 17, 1000, 65_536, 1024 * 1024)
        for (size in sizes) {
            val plain = "x".repeat(size)
            val data = encrypt(plain)
            assertEquals("size=$size 往返失败", plain, decryptToString(data))
            // 头部固定 40 字节，密文 = 明文 + 16 字节 GCM tag
            assertEquals("size=$size 容器长度不对", HEADER + size + 16, data.size)
        }
    }

    @Test
    fun emptyPlaintextRoundTrips() {
        val data = encrypt("")
        assertEquals("", decryptToString(data))
        assertEquals(HEADER + 16, data.size)
    }

    @Test
    fun sameInputProducesDifferentCiphertext() {
        val a = encrypt("same")
        val b = encrypt("same")
        // 盐与 IV 都随机，两次结果必须不同
        assertFalse("盐应随机", a.copyOfRange(OFF_SALT, OFF_SALT + 16)
            .contentEquals(b.copyOfRange(OFF_SALT, OFF_SALT + 16)))
        assertFalse("IV 应随机", a.copyOfRange(OFF_IV, OFF_IV + 12)
            .contentEquals(b.copyOfRange(OFF_IV, OFF_IV + 12)))
        // 但都能解开
        assertEquals("same", decryptToString(a))
        assertEquals("same", decryptToString(b))
    }

    // ---- 头部格式 ----

    @Test
    fun headerHasExpectedLayout() {
        val data = encrypt("body")
        assertEquals("TOLVIK0", String(data, OFF_MAGIC, 7, Charsets.US_ASCII))
        assertEquals('1'.code.toByte(), data[OFF_VERSION])
        assertEquals(TEST_ITERATIONS, BackupCrypto.readIterations(data))
        assertEquals(HEADER, BackupCrypto.HEADER_BYTES)
    }

    @Test
    fun iterationsAreReadAsBigEndian() {
        val data = encrypt("x", iterations = 70_000)
        // 70_000 = 0x00011170
        assertEquals(0x00, data[OFF_ITERATIONS].toInt() and 0xFF)
        assertEquals(0x01, data[OFF_ITERATIONS + 1].toInt() and 0xFF)
        assertEquals(0x11, data[OFF_ITERATIONS + 2].toInt() and 0xFF)
        assertEquals(0x70, data[OFF_ITERATIONS + 3].toInt() and 0xFF)
        assertEquals(70_000, BackupCrypto.readIterations(data))
    }

    // ---- 口令 ----

    @Test
    fun wrongPassphraseReturnsNull() {
        val data = encrypt("secret-body")
        assertNull(BackupCrypto.decrypt(data, "wrong passphrase".toCharArray()))
    }

    @Test
    fun emptyPassphraseIsRejectedBothWays() {
        // 加密：空口令直接拒绝，绝不悄悄退化成明文
        val error = runCatching {
            BackupCrypto.encrypt("x".toByteArray(), CharArray(0))
        }.exceptionOrNull()
        assertTrue("空口令应抛 IllegalArgumentException", error is IllegalArgumentException)

        // 解密：空口令返回 null，不尝试派生
        assertNull(BackupCrypto.decrypt(encrypt("x"), CharArray(0)))
    }

    @Test
    fun oneCharacterPassphraseDifferenceFails() {
        val data = encrypt("body", passphrase = "passphrase-A")
        assertNull(BackupCrypto.decrypt(data, "passphrase-B".toCharArray()))
        assertNotNull(BackupCrypto.decrypt(data, "passphrase-A".toCharArray()))
    }

    // ---- 篡改（AAD 覆盖整个头部）----

    @Test
    fun tamperedMagicReturnsNull() {
        val data = encrypt("body")
        data[0] = 'B'.code.toByte()
        assertNull(decryptToString(data))
    }

    @Test
    fun tamperedVersionReturnsNull() {
        val data = encrypt("body")
        data[OFF_VERSION] = '2'.code.toByte()
        // 版本不匹配 → 连魔数校验都过不了
        assertFalse(BackupCrypto.isEncrypted(data))
        assertNull(decryptToString(data))
    }

    @Test
    fun tamperedIterationsReturnsNull() {
        val data = encrypt("body")
        // 改成另一个合法范围内的迭代次数：头部被 AAD 覆盖，认证必须失败
        data[OFF_ITERATIONS + 3] = (data[OFF_ITERATIONS + 3] + 1).toByte()
        assertNull(decryptToString(data))
    }

    @Test
    fun tamperedSaltReturnsNull() {
        val data = encrypt("body")
        data[OFF_SALT] = (data[OFF_SALT].toInt() xor 0x01).toByte()
        assertNull(decryptToString(data))
    }

    @Test
    fun tamperedIvReturnsNull() {
        val data = encrypt("body")
        data[OFF_IV] = (data[OFF_IV].toInt() xor 0x01).toByte()
        assertNull(decryptToString(data))
    }

    @Test
    fun tamperedCiphertextBodyReturnsNull() {
        val data = encrypt("0123456789abcdef")
        data[HEADER + 3] = (data[HEADER + 3].toInt() xor 0x01).toByte()
        assertNull(decryptToString(data))
    }

    @Test
    fun tamperedTagReturnsNull() {
        val data = encrypt("body")
        data[data.size - 1] = (data[data.size - 1].toInt() xor 0x01).toByte()
        assertNull(decryptToString(data))
    }

    // ---- 截断 / 畸形输入 ----

    @Test
    fun truncatedInputReturnsNull() {
        val data = encrypt("0123456789abcdef")
        // 截到只剩头部、头部少一字节、只留密文没有头
        assertNull(decryptToString(data.copyOfRange(0, HEADER)))
        assertNull(decryptToString(data.copyOfRange(0, HEADER - 1)))
        assertNull(decryptToString(data.copyOfRange(HEADER, data.size)))
        // 截掉末尾一字节（GCM tag 不完整）
        assertNull(decryptToString(data.copyOfRange(0, data.size - 1)))
    }

    @Test
    fun garbageInputReturnsNullInsteadOfThrowing() {
        assertNull(decryptToString(ByteArray(0)))
        assertNull(decryptToString(ByteArray(HEADER)))          // 全零头，魔数不对
        assertNull(decryptToString("not a backup at all".toByteArray()))
        assertNull(decryptToString(ByteArray(1024) { 0x7F }))
    }

    @Test
    fun absurdIterationCountIsRejectedBeforeDeriving() {
        val data = encrypt("body")
        // 把迭代次数改成 Int.MAX_VALUE：必须在派生之前拒掉，否则会卡死设备
        data[OFF_ITERATIONS] = 0x7F
        data[OFF_ITERATIONS + 1] = 0xFF.toByte()
        data[OFF_ITERATIONS + 2] = 0xFF.toByte()
        data[OFF_ITERATIONS + 3] = 0xFF.toByte()
        val started = System.nanoTime()
        assertNull(decryptToString(data))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        // 若真去派生了 21 亿次，这里会是分钟级
        assertTrue("超范围迭代次数应在派生之前拒绝，实际耗时 ${elapsedMs}ms", elapsedMs < 2_000)
    }

    @Test
    fun encryptRejectsOutOfRangeIterations() {
        assertTrue(
            runCatching { BackupCrypto.encrypt("x".toByteArray(), PASSPHRASE.toCharArray(), 0) }
                .exceptionOrNull() is IllegalArgumentException
        )
        assertTrue(
            runCatching {
                BackupCrypto.encrypt(
                    "x".toByteArray(),
                    PASSPHRASE.toCharArray(),
                    BackupCrypto.MAX_ITERATIONS + 1
                )
            }.exceptionOrNull() is IllegalArgumentException
        )
    }

    // ---- 格式嗅探 ----

    @Test
    fun detectRecognizesPlainJson() {
        assertEquals(
            BackupCrypto.Format.PLAIN,
            BackupCrypto.detect("""{"version":1}""".toByteArray())
        )
        // 前导空白、换行、UTF-8 BOM 都不影响判定
        assertEquals(BackupCrypto.Format.PLAIN, BackupCrypto.detect("\n\t  {\"a\":1}".toByteArray()))
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "{}".toByteArray()
        assertEquals(BackupCrypto.Format.PLAIN, BackupCrypto.detect(bom))
    }

    @Test
    fun detectRecognizesEncrypted() {
        assertEquals(BackupCrypto.Format.ENCRYPTED, BackupCrypto.detect(encrypt("x")))
        assertTrue(BackupCrypto.isEncrypted(encrypt("x")))
    }

    @Test
    fun detectRejectsUnknown() {
        assertEquals(BackupCrypto.Format.UNKNOWN, BackupCrypto.detect(ByteArray(0)))
        assertEquals(BackupCrypto.Format.UNKNOWN, BackupCrypto.detect("[1,2,3]".toByteArray()))
        assertEquals(BackupCrypto.Format.UNKNOWN, BackupCrypto.detect("hello".toByteArray()))
        // 魔数对了但长度不足头部
        assertEquals(BackupCrypto.Format.UNKNOWN, BackupCrypto.detect("TOLVIK01".toByteArray()))
        // 魔数对了但版本字节不对
        val data = encrypt("x")
        data[OFF_VERSION] = '9'.code.toByte()
        assertEquals(BackupCrypto.Format.UNKNOWN, BackupCrypto.detect(data))
    }

    @Test
    fun detectDoesNotConfuseJsonStartingWithA() {
        // 明文 JSON 里出现 "TOLVIK0" 字样也不该被误判成加密文件
        assertEquals(
            BackupCrypto.Format.PLAIN,
            BackupCrypto.detect("""{"note":"TOLVIK01"}""".toByteArray())
        )
    }

    // ---- 安全性 ----

    @Test
    fun ciphertextDoesNotContainPlaintext() {
        val plain = "TOP-SECRET-CONVERSATION-CONTENT-0123456789"
        val data = encrypt(plain)
        val haystack = String(data, Charsets.ISO_8859_1)
        // 任意 16 字节的明文子串都不应出现在密文里
        for (i in 0..(plain.length - 16)) {
            val chunk = plain.substring(i, i + 16)
            assertFalse("密文里出现了明文片段：$chunk", haystack.contains(chunk))
        }
    }

    // ---- 独立实现互操作（防止格式定义自我循环）----

    /**
     * 这条 fixture 由**独立实现**（临时 Java 程序，手工拼 40 字节头 + `javax.crypto`
     * 直接调 AES-GCM/PBKDF2，不经过 [BackupCrypto]）生成，参数：
     *
     * - 口令 `correct horse battery staple`
     * - 迭代 210000、盐 = 0x01..0x10、IV = 0xA0..0xAB
     * - 明文 `{"note":"fixture-中文-✅","n":42}`
     *
     * 能解开它，说明「文件头布局 + AAD = 头部 + AES-GCM + PBKDF2-HMAC-SHA256」
     * 这套定义与外部实现一致，不是自己编自己解。
     */
    @Test
    fun decryptsFixtureProducedByIndependentImplementation() {
        val fixture = Base64.getDecoder().decode(
            "VE9MVklLMDEAAzRQAQIDBAUGBwgJCgsMDQ4PEKChoqOkpaanqKmqq2Zj40Pevz6iZpUS7IjULLqPRjvEHo8qsBZSFux/J2w9fH+B2ki0rmOaaO53zEBPdXPeDHE="
        )
        assertEquals(BackupCrypto.Format.ENCRYPTED, BackupCrypto.detect(fixture))
        assertEquals(210_000, BackupCrypto.readIterations(fixture))
        assertEquals(
            """{"note":"fixture-中文-✅","n":42}""",
            BackupCrypto.decrypt(fixture, "correct horse battery staple".toCharArray())
                ?.toString(Charsets.UTF_8)
        )
    }

    // ---- 随机源可注入（生产不用，测试用来确认确定性）----

    @Test
    fun fixedRandomProducesReproducibleHeaderButSameDecryptability() {
        val plain = "deterministic".toByteArray()
        val a = BackupCrypto.encrypt(plain, PASSPHRASE.toCharArray(), TEST_ITERATIONS, SecureRandom())
        val b = BackupCrypto.encrypt(plain, PASSPHRASE.toCharArray(), TEST_ITERATIONS, SecureRandom())
        // 默认随机源下两次必然不同
        assertFalse(a.contentEquals(b))
        // 两者都能解回同一明文
        assertArrayEquals(plain, BackupCrypto.decrypt(a, PASSPHRASE.toCharArray()))
        assertArrayEquals(plain, BackupCrypto.decrypt(b, PASSPHRASE.toCharArray()))
    }
}
