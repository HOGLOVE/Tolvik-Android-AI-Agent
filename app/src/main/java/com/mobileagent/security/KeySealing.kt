package com.mobileagent.security

/**
 * 保存 API Key 时「要不要重新加密」的判定（纯函数，可 JVM 单测）。
 *
 * 每次保存供应商配置都会遍历所有供应商。Key 没变的那些没必要重新做 Keystore 加密
 * （每次都是跨进程调用，且每次产出不同的密文，白白改写存储）：已有密文解出来等于新明文，就沿用旧密文。
 * Keystore 暂时不可用导致「旧密文解不出 + UI 提供空值」时，必须保留旧密文；其余变化再重新加密。
 */
internal object KeySealing {

    fun seal(
        plain: String,
        existingCipher: String?,
        decrypt: (String) -> String,
        encrypt: (String) -> String
    ): String {
        if (existingCipher != null && CryptoBox.isEncrypted(existingCipher)) {
            val previousPlain = decrypt(existingCipher)
            // readApiKey 在 Keystore 不可用/密文无法解密时返回空串。此时 UI 的空值只是
            // “当前不可读取”，不是用户明确清空；保留原密文，避免任意一次整表保存永久抹掉凭证。
            if (plain.isEmpty() && previousPlain.isEmpty()) return existingCipher
            if (plain.isNotEmpty() && previousPlain == plain) return existingCipher
        }
        return encrypt(plain)
    }
}
