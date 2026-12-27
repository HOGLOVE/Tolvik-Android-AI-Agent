package com.mobileagent.security

import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CryptoBox] 纯 JVM 单测（不碰 AndroidKeystore，key 由 KeyGenerator 现场生成）。
 */
class CryptoBoxTest {

    private fun newKey(bits: Int = 256): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(bits) }.generateKey()

    @Test
    fun roundTripKeepsPlaintext() {
        val key = newKey()
        val plain = "sk-proj-1234567890abcdef-中文-!@#\$%^&*()"
        val token = CryptoBox.encrypt(plain, key)
        assertEquals(plain, CryptoBox.decrypt(token, key))
    }

    @Test
    fun samePlaintextProducesDifferentCiphertext() {
        val key = newKey()
        val plain = "sk-abc"
        val first = CryptoBox.encrypt(plain, key)
        val second = CryptoBox.encrypt(plain, key)
        assertNotEquals("随机 IV 应让两次密文不同", first, second)
        // 但都能解回同一个明文
        assertEquals(plain, CryptoBox.decrypt(first, key))
        assertEquals(plain, CryptoBox.decrypt(second, key))
    }

    @Test
    fun tamperedCiphertextReturnsNull() {
        val key = newKey()
        val token = CryptoBox.encrypt("sk-tamper", key)
        val body = Base64.getDecoder().decode(token.removePrefix(CryptoBox.PREFIX))
        // 翻掉最后一个字节（落在 GCM tag 里），校验必须失败
        body[body.size - 1] = (body[body.size - 1].toInt() xor 0x01).toByte()
        val tampered = CryptoBox.PREFIX + Base64.getEncoder().encodeToString(body)
        assertNull(CryptoBox.decrypt(tampered, key))
    }

    @Test
    fun wrongKeyReturnsNull() {
        val token = CryptoBox.encrypt("sk-wrong-key", newKey())
        assertNull(CryptoBox.decrypt(token, newKey()))
    }

    @Test
    fun isEncryptedDetectsPrefixOnly() {
        val key = newKey()
        assertTrue(CryptoBox.isEncrypted(CryptoBox.encrypt("x", key)))
        assertFalse(CryptoBox.isEncrypted("sk-plaintext"))
        assertFalse(CryptoBox.isEncrypted(""))
        // 前缀出现在中间不算
        assertFalse(CryptoBox.isEncrypted("sk-enc:abc"))
    }

    @Test
    fun emptyStringRoundTrip() {
        val key = newKey()
        val token = CryptoBox.encrypt("", key)
        assertTrue(CryptoBox.isEncrypted(token))
        assertEquals("", CryptoBox.decrypt(token, key))
    }

    @Test
    fun garbageInputReturnsNullInsteadOfThrowing() {
        val key = newKey()
        assertNull(CryptoBox.decrypt("not-encrypted", key))
        assertNull(CryptoBox.decrypt(CryptoBox.PREFIX, key))
        assertNull(CryptoBox.decrypt(CryptoBox.PREFIX + "!!!not-base64!!!", key))
        // 只有 IV、没有密文体
        assertNull(CryptoBox.decrypt(CryptoBox.PREFIX + Base64.getEncoder().encodeToString(ByteArray(12)), key))
    }
    @Test
    fun encryptOrThrowRejectsPlaintextFallbackWhenKeyUnavailable() {
        val error = runCatching { CryptoBox.encryptOrThrow("sk-never-store-plain", null) }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertFalse(error?.message.orEmpty().contains("sk-never-store-plain"))
    }

    @Test
    fun encryptOrThrowReturnsCiphertextWhenKeyAvailable() {
        val key = newKey()
        val encrypted = CryptoBox.encryptOrThrow("sk-secret", key)
        assertTrue(CryptoBox.isEncrypted(encrypted))
        assertEquals("sk-secret", CryptoBox.decrypt(encrypted, key))
    }

    // ---- 1.22.7：IV 改由 Provider 生成后的回归（见 Tolvik-1_22_7-AES-GCM-IV-Bug-Handover） ----

    private fun rawOf(token: String): ByteArray =
        Base64.getDecoder().decode(token.removePrefix(CryptoBox.PREFIX))

    @Test
    fun encryptGeneratesDifferentIvEveryTime() {
        val key = newKey()
        val iv1 = rawOf(CryptoBox.encrypt("same-plain", key)).copyOfRange(0, 12)
        val iv2 = rawOf(CryptoBox.encrypt("same-plain", key)).copyOfRange(0, 12)
        assertFalse("两次加密的 IV 必须不同", iv1.contentEquals(iv2))
    }

    @Test
    fun storageFormatIsIvThenCiphertextThenTag() {
        val key = newKey()
        val plain = "test-key"
        val token = CryptoBox.encrypt(plain, key)
        assertTrue(token.startsWith("enc:"))
        // IV(12) + 明文密文(同长) + GCM tag(16)
        assertEquals(12 + plain.toByteArray(Charsets.UTF_8).size + 16, rawOf(token).size)
    }

    @Test
    fun emptyPlaintextStillHasIvAndTag() {
        val raw = rawOf(CryptoBox.encrypt("", newKey()))
        assertEquals(12 + 16, raw.size)
    }

    @Test
    fun tamperedIvReturnsNull() {
        val key = newKey()
        val raw = rawOf(CryptoBox.encrypt("sk-iv-tamper", key))
        raw[0] = (raw[0].toInt() xor 0x01).toByte()
        assertNull(CryptoBox.decrypt(CryptoBox.PREFIX + Base64.getEncoder().encodeToString(raw), key))
    }

    @Test
    fun tamperedCiphertextBodyReturnsNull() {
        val key = newKey()
        val raw = rawOf(CryptoBox.encrypt("sk-body-tamper-0123456789", key))
        raw[14] = (raw[14].toInt() xor 0x01).toByte() // 落在密文体里（IV 之后）
        assertNull(CryptoBox.decrypt(CryptoBox.PREFIX + Base64.getEncoder().encodeToString(raw), key))
    }

    /**
     * 旧格式兼容：这条密文由**独立实现**（Python cryptography 的 AESGCM）生成，
     * 密钥 = 0..31，IV = 0..11，明文 = "sk-legacy-fixture-中文"。
     * 证明解密逻辑与历史存储格式 `IV ‖ ciphertext ‖ tag` 一致，不依赖本项目的加密实现。
     */
    @Test
    fun decryptsLegacyFixtureProducedByIndependentImplementation() {
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val fixture = "enc:AAECAwQFBgcICQoLNGn7d6CCo3j0bPHiyZ0NH+b7Y4xdncn7oLKlV17K3yYsSNDRTU7nCQ=="
        assertEquals("sk-legacy-fixture-中文", CryptoBox.decrypt(fixture, key))
    }

    @Test
    fun encryptOrThrowKeepsEmptyAndAlreadyEncryptedValues() {
        assertEquals("", CryptoBox.encryptOrThrow("", null))
        val key = newKey()
        val once = CryptoBox.encryptOrThrow("sk-once", key)
        // 已加密的值不重复加密，原样返回（即使此时拿不到 key）
        assertEquals(once, CryptoBox.encryptOrThrow(once, key))
        assertEquals(once, CryptoBox.encryptOrThrow(once, null))
    }
}
