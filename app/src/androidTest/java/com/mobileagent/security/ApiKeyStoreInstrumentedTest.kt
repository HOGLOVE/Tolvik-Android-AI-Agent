package com.mobileagent.security

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Base64

/**
 * Android Keystore 真机/模拟器仪器测试。
 *
 * JVM 单测用软件密钥，**无法**复现 Keystore 的 `randomizedEncryptionRequired` 限制——
 * 「Caller-provided IV not permitted」只会在真的 AndroidKeyStore 密钥上出现，所以必须在设备上跑：
 * `./gradlew :app:connectedDebugAndroidTest --tests com.mobileagent.security.ApiKeyStoreInstrumentedTest`
 */
@RunWith(AndroidJUnit4::class)
class ApiKeyStoreInstrumentedTest {

    private fun ivOf(token: String): ByteArray =
        Base64.getDecoder().decode(token.removePrefix(CryptoBox.PREFIX)).copyOfRange(0, 12)

    @Test
    fun encryptWithRealKeystoreKeyDoesNotThrowAndRoundTrips() {
        val key = ApiKeyStore.key()
        assertNotNull("设备上拿不到 Keystore 密钥", key)
        // 修复前这里会抛 InvalidAlgorithmParameterException: Caller-provided IV not permitted
        val token = CryptoBox.encrypt("test-key", key!!)
        assertEquals("test-key", CryptoBox.decrypt(token, key))
    }

    @Test
    fun twoEncryptionsUseDifferentIvs() {
        val key = ApiKeyStore.key()!!
        val a = CryptoBox.encrypt("same-plain", key)
        val b = CryptoBox.encrypt("same-plain", key)
        assertFalse("IV 必须每次不同", ivOf(a).contentEquals(ivOf(b)))
    }

    @Test
    fun ciphertextStillDecryptsAfterKeyReload() {
        val token = CryptoBox.encrypt("persisted-key", ApiKeyStore.key()!!)
        // 丢掉进程内缓存，重新从 Keystore 取同一个别名的密钥
        ApiKeyStore.resetCache()
        val reloaded = ApiKeyStore.key()
        assertNotNull(reloaded)
        assertEquals("persisted-key", CryptoBox.decrypt(token, reloaded!!))
    }

    @Test
    fun encryptOrThrowWorksWithRealKeystoreKey() {
        val stored = CryptoBox.encryptOrThrow("sk-from-settings-store", ApiKeyStore.key())
        assertEquals("sk-from-settings-store", CryptoBox.decrypt(stored, ApiKeyStore.key()!!))
    }
}
