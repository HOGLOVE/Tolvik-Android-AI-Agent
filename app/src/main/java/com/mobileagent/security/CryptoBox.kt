package com.mobileagent.security

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-GCM 加解密（纯 Kotlin/JVM，只用 javax.crypto）。
 *
 * 刻意不引用任何 `android.*` 类：本文件要能在 JVM 单测里直接跑（见 CryptoBoxTest），
 * 一旦掺入 `android.util.Base64` 之类就会 NoClassDefFoundError。
 * 密钥由调用方提供（Android 侧见 [ApiKeyStore]），这里只负责算法与存储格式。
 *
 * 存储格式：`enc:` + Base64(IV(12B) ‖ ciphertext ‖ GCM tag(16B))。
 * 每次加密都用新的随机 IV，因此同一明文两次加密结果不同。
 *
 * **IV 必须由 Provider 生成，调用方不能传。** Android Keystore 的 AES 密钥开了
 * `setRandomizedEncryptionRequired(true)`（见 [ApiKeyStore]，这是对的，别关），此时
 * `Cipher.init(ENCRYPT_MODE, key, GCMParameterSpec(...))` 会抛
 * `InvalidAlgorithmParameterException: Caller-provided IV not permitted`。
 * 所以加密时只传 key，再从 `cipher.iv` 取出 IV 前置存储；解密仍按前 12 字节取 IV，
 * 存储格式与历史版本完全一致。
 */
object CryptoBox {

    /** 密文标记前缀。只有带该前缀的值才走解密路径，其余按旧明文兼容处理。 */
    const val PREFIX = "enc:"

    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    /** 是否为 [encrypt] 产出的密文（仅看前缀，不校验内容）。 */
    fun isEncrypted(token: String): Boolean = token.startsWith(PREFIX)

    /**
     * 加密并返回带前缀的可存储字符串。
     *
     * 密钥非法/算法不可用时会抛异常（不吞掉），由调用方决定降级策略。
     */
    fun encrypt(plain: String, key: SecretKey): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // 关键：不传 GCMParameterSpec。Keystore 密钥要求随机 IV 时，IV 只能由 Provider 生成。
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
            ?: throw IllegalStateException("AES-GCM provider did not generate an IV")
        require(iv.size == IV_BYTES) { "Unexpected AES-GCM IV length: ${iv.size}" }
        val sealed = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val out = ByteArray(iv.size + sealed.size)
        iv.copyInto(out, 0)
        sealed.copyInto(out, iv.size)
        return PREFIX + Base64.getEncoder().encodeToString(out)
    }

    /** Fail-closed 存储入口：Keystore 不可用时绝不把 API Key 原文作为“降级方案”返回。 */
    fun encryptOrThrow(plain: String, key: SecretKey?): String {
        if (plain.isEmpty() || isEncrypted(plain)) return plain
        val availableKey = key ?: throw IllegalStateException("Android Keystore 不可用，拒绝明文保存 API Key")
        return encrypt(plain, availableKey)
    }

    /**
     * 解密；任何失败（无前缀、Base64 坏、密文被篡改、key 不对、算法不可用）都返回 null，不抛。
     */
    fun decrypt(token: String, key: SecretKey): String? {
        if (!isEncrypted(token)) return null
        return try {
            val raw = Base64.getDecoder().decode(token.substring(PREFIX.length))
            if (raw.size < IV_BYTES + TAG_BITS / 8) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, raw, 0, IV_BYTES))
            String(cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}
