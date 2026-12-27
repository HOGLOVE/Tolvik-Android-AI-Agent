package com.mobileagent.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.mobileagent.util.AppLog
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.UnrecoverableKeyException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Android Keystore 里的 API Key 加密密钥（别名 [ALIAS]）。
 *
 * 密钥永远不出 Keystore：这里只拿 [SecretKey] 句柄交给 [CryptoBox] 做加解密，
 * 明文密钥材料不会出现在进程内存里。
 *
 * 不参与 JVM 单测（AndroidKeyStore provider 在 JVM 上不存在）；
 * 加解密逻辑本身在 [CryptoBox]，那边有单测覆盖。
 */
object ApiKeyStore {

    /** Keystore 别名；改名等于让所有旧密文失效，慎动。 */
    const val ALIAS = "tolvik_api_key"

    private const val PROVIDER = "AndroidKeyStore"
    private const val KEY_SIZE_BITS = 256

    @Volatile
    private var cached: SecretKey? = null

    /**
     * 取（必要时生成）AES-256-GCM 密钥；Keystore 不可用时返回 null，不抛。
     *
     * 结果缓存：Keystore 每次 getEntry 都要过 binder，DataStore 每次读设置都会调到这里，
     * 不缓存会在滚动列表时反复跨进程。
     */
    fun key(): SecretKey? = cached ?: synchronized(this) {
        cached ?: load()?.also { cached = it }
    }

    /** 丢弃缓存（密钥被系统失效/测试用），下次 [key] 会重新读 Keystore。 */
    fun resetCache() {
        synchronized(this) { cached = null }
    }

    private fun load(): SecretKey? = runCatching {
        val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
        val existing = try {
            (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        } catch (e: android.security.keystore.KeyPermanentlyInvalidatedException) {
            AppLog.error("ApiKeyStore", "Keystore 密钥已永久失效，删除并重建别名", e)
            runCatching { keyStore.deleteEntry(ALIAS) }
            null
        } catch (e: UnrecoverableKeyException) {
            AppLog.error("ApiKeyStore", "Keystore 密钥条目无法恢复（UnrecoverableKeyException），拒绝破坏性删库", e)
            return@runCatching null
        } catch (e: KeyStoreException) {
            // 瞬态 Keystore 异常绝不删除已有别名，避免把所有已加密 API Key 永久变废。
            AppLog.error("ApiKeyStore", "读取 Keystore 密钥条目失败（瞬态异常），保留原别名", e)
            return@runCatching null
        }
        existing ?: generate()
    }.onFailure { e ->
        AppLog.error("ApiKeyStore", "加载 Android Keystore 失败：${e::class.simpleName}: ${e.message}", e)
    }.getOrNull()

    private fun generate(): SecretKey? = runCatching {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                // 不要求解锁/生物识别：后台任务、开机后定时任务也要能读 Key。
                .setUserAuthenticationRequired(false)
                // GCM 必须随机 IV：IV 由 Keystore 在 Cipher.init(ENCRYPT_MODE, key) 时生成，
                // CryptoBox 再从 cipher.iv 取出前置存储；调用方自己传 IV 会被拒绝。不要关掉这项。
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        generator.generateKey()
    }.onFailure { e ->
        AppLog.error("ApiKeyStore", "生成 Android Keystore 密钥失败：${e::class.simpleName}: ${e.message}", e)
    }.getOrNull()
}
