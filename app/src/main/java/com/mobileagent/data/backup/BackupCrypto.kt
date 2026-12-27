package com.mobileagent.data.backup

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 备份文件的**口令加密容器**（B1 / S1）。纯 Kotlin/JVM，只用 `javax.crypto`。
 *
 * 刻意不引用任何 `android.*`：本文件要能在 JVM 单测里直接跑。
 *
 * ## 为什么不用 [com.mobileagent.security.CryptoBox] 的密钥
 *
 * `CryptoBox` 的密钥来自 Android Keystore，**设备绑定、不可导出**。用它加密的备份
 * 换台设备就解不开，失去备份的意义。所以这里必须走「用户口令 → PBKDF2 派生密钥」。
 *
 * `CryptoBox` 的算法（AES/GCM/NoPadding、12B IV、128b tag）与这里一致，但它的输出格式
 * （`enc:` + Base64(IV‖ct)）适合小字符串、且不接受 AAD，不适合大文件与头部防篡改。
 * 因此本文件独立实现，**不改动 `CryptoBox`**，避免波及现有 API Key 存储路径。
 *
 * ## 文件格式（字节级，共 40 字节头 + 密文）
 *
 * ```
 * 偏移   长度   内容
 * 0      7      "TOLVIK0"          魔数（ASCII）
 * 7      1      '1'                容器格式版本
 * 8      4      iterations         PBKDF2 迭代次数，int32 大端
 * 12     16     salt               随机盐
 * 28     12     iv                 AES-GCM IV
 * 40     n      ciphertext         ciphertext ‖ GCM tag(16B)
 * ```
 *
 * **AAD = 偏移 0..39 的全部 40 字节**。头部任一字节被改（包括迭代次数、盐、IV、版本），
 * 解密时都会因认证失败而返回 null，不会解出半截或错乱的数据。
 *
 * 迭代次数写在文件头而不是写死在代码里：将来调高默认值不会导致旧文件解不开。
 *
 * ## 与 [BackupCodec.BACKUP_VERSION] 的关系
 *
 * 两者独立。`BACKUP_VERSION` 是**内容 schema 版本**（现在是 1），决定 `BackupPayload`
 * 的字段集合；本文件的格式版本是**容器版本**，只描述这 40 字节头怎么读。不要混用。
 */
object BackupCrypto {

    /** 魔数正文（7 字节 ASCII）。与版本字节拼起来是文件开头的 `TOLVIK01`。 */
    private const val MAGIC_TEXT = "TOLVIK0"

    /** 容器格式版本。升级格式时递增，并保留读旧版本的能力。 */
    const val FORMAT_VERSION = 1

    private val MAGIC = MAGIC_TEXT.toByteArray(Charsets.US_ASCII)
    private val VERSION_BYTE = ('0' + FORMAT_VERSION).code.toByte()

    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val KEY_BITS = 256
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val KDF = "PBKDF2WithHmacSHA256"

    /** 头部总长：魔数(7) + 版本(1) + 迭代次数(4) + 盐(16) + IV(12)。 */
    // 依赖 MAGIC.size，故不是 const val（const 要求编译期字面量）。
    val HEADER_BYTES: Int = MAGIC.size + 1 + 4 + SALT_BYTES + IV_BYTES

    /**
     * 默认 PBKDF2 迭代次数。
     *
     * 210_000 是 OWASP 对 PBKDF2-HMAC-SHA256 的建议量级。本容器 JDK 17 实测
     * 100k/210k/310k/600k 分别 24/54/79/147 ms，21 万次只花 54ms，对导出/导入无感。
     */
    const val DEFAULT_ITERATIONS = 210_000

    /**
     * 读取文件头时接受的迭代次数上限。
     *
     * 存在的理由：密钥派生发生在 GCM 认证**之前**，若攻击者把头部迭代次数改成
     * `Int.MAX_VALUE`，认证虽然终将失败，但派生过程会先把设备卡死（拒绝服务）。
     * 这里在派生之前就拒掉超范围的值。
     */
    const val MAX_ITERATIONS = 4_000_000

    /**
     * 加密路径建议的明文上限。
     *
     * 现有明文路径的上限是 128MB（`MAX_BACKUP_BYTES`），且已全量读进 `String`；
     * 加密路径会再多一份 `ByteArray`，峰值约 2.5×。32MB 明文 × 2.5 ≈ 80MB 峰值，
     * 在低端机上已经偏危险，因此加密路径单独压到 32MB 并给出明确报错。
     * 本常量只供调用方判断，本对象不自行拒绝——S1 保持纯粹的算法职责。
     */
    const val MAX_ENCRYPTED_BYTES = 32 * 1024 * 1024

    /** 文件格式判定结果。 */
    enum class Format {
        /** 明文 JSON 备份（旧版本导出的，或用户主动选了不加密）。 */
        PLAIN,

        /** 本容器产出的加密备份。 */
        ENCRYPTED,

        /** 两者都不像：既不是 JSON 对象，也没有正确的魔数。 */
        UNKNOWN
    }

    /**
     * 按内容嗅探格式。**纯函数**，不读盘、不派生密钥，因此可以在弹口令框之前调用。
     *
     * 判定顺序：先看是不是 JSON 对象（跳过 UTF-8 BOM 与前导空白后以 `{` 开头），
     * 再看魔数。两者互斥（魔数首字节是 `A`），顺序不影响结果，但先判 JSON 更符合
     * 「绝大多数文件是明文」的实际情况。
     */
    fun detect(data: ByteArray): Format {
        if (looksLikeJsonObject(data)) return Format.PLAIN
        if (hasValidMagic(data)) return Format.ENCRYPTED
        return Format.UNKNOWN
    }

    /** 是否为加密备份（含魔数与版本校验）。 */
    fun isEncrypted(data: ByteArray): Boolean = hasValidMagic(data)

    private fun looksLikeJsonObject(data: ByteArray): Boolean {
        var i = 0
        // UTF-8 BOM：某些编辑器另存后会带上，不该因此判成 UNKNOWN。
        if (data.size >= 3 &&
            data[0] == 0xEF.toByte() &&
            data[1] == 0xBB.toByte() &&
            data[2] == 0xBF.toByte()
        ) {
            i = 3
        }
        while (i < data.size && data[i].isJsonWhitespace()) i++
        return i < data.size && data[i] == '{'.code.toByte()
    }

    private fun Byte.isJsonWhitespace(): Boolean =
        this == ' '.code.toByte() ||
            this == '\t'.code.toByte() ||
            this == '\n'.code.toByte() ||
            this == '\r'.code.toByte()

    private fun hasValidMagic(data: ByteArray): Boolean {
        if (data.size < HEADER_BYTES) return false
        for (i in MAGIC.indices) {
            if (data[i] != MAGIC[i]) return false
        }
        return data[MAGIC.size] == VERSION_BYTE
    }

    /**
     * 加密 [plain] 并返回完整容器字节（头 + 密文）。
     *
     * @param passphrase 用户口令。空口令没有意义，直接拒绝——**不要**悄悄退化成明文，
     *   调用方若想导出明文，应当根本不调用本方法。
     * @param iterations 派生迭代次数，默认 [DEFAULT_ITERATIONS]；测试可传小值加速。
     * @param random 随机源，测试可注入固定种子以复现；生产不传。
     */
    fun encrypt(
        plain: ByteArray,
        passphrase: CharArray,
        iterations: Int = DEFAULT_ITERATIONS,
        random: SecureRandom = SecureRandom()
    ): ByteArray {
        require(passphrase.isNotEmpty()) { "口令不能为空：明文导出请走不加密路径" }
        require(iterations in 1..MAX_ITERATIONS) {
            "迭代次数必须在 1..$MAX_ITERATIONS 之间，实际 $iterations"
        }

        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val header = buildHeader(iterations, salt, iv)

        val key = deriveKey(passphrase, salt, iterations)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // 这里的密钥来自 PBKDF2、不是 Keystore，所以可以显式指定 IV。
        // （CryptoBox 里不能传 IV，那是因为 Keystore 密钥开了随机 IV 强制；场景不同。）
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(header)
        val sealed = cipher.doFinal(plain)

        return ByteArray(header.size + sealed.size).also { out ->
            header.copyInto(out, 0)
            sealed.copyInto(out, header.size)
        }
    }

    /**
     * 解密。**fail-closed**：格式不对、口令错、头部或密文被篡改、截断，一律返回 null。
     *
     * 不抛异常是刻意的：调用方（`BackupManager.restore`）拿 null 就走「口令错误或文件已损坏」
     * 分支直接 return，**绝不进入清表流程**。这是本项最关键的约束——解密必须排在
     * `RestorePipeline` 之前，失败即止，现有数据不受影响。
     */
    fun decrypt(data: ByteArray, passphrase: CharArray): ByteArray? {
        if (passphrase.isEmpty()) return null
        if (!hasValidMagic(data)) return null
        if (data.size < HEADER_BYTES + TAG_BITS / 8) return null

        return runCatching {
            val iterations = readIterations(data)
            if (iterations !in 1..MAX_ITERATIONS) return null
            val salt = data.copyOfRange(OFFSET_SALT, OFFSET_SALT + SALT_BYTES)
            val iv = data.copyOfRange(OFFSET_IV, OFFSET_IV + IV_BYTES)
            // AAD 用文件里的原始头部字节（而不是重建一份），这样任何字节被改动都会被 GCM 抓到。
            val aad = data.copyOfRange(0, HEADER_BYTES)

            val key = deriveKey(passphrase, salt, iterations)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(aad)
            cipher.doFinal(data, HEADER_BYTES, data.size - HEADER_BYTES)
        }.getOrNull()
    }

    /** 读文件头里的迭代次数（int32 大端）。调用前须已通过 [hasValidMagic] 与长度校验。 */
    fun readIterations(data: ByteArray): Int {
        require(data.size >= HEADER_BYTES) { "文件短于头部长度，无法读取迭代次数" }
        return ((data[OFFSET_ITERATIONS].toInt() and 0xFF) shl 24) or
            ((data[OFFSET_ITERATIONS + 1].toInt() and 0xFF) shl 16) or
            ((data[OFFSET_ITERATIONS + 2].toInt() and 0xFF) shl 8) or
            (data[OFFSET_ITERATIONS + 3].toInt() and 0xFF)
    }

    private fun buildHeader(iterations: Int, salt: ByteArray, iv: ByteArray): ByteArray {
        val header = ByteArray(HEADER_BYTES)
        MAGIC.copyInto(header, OFFSET_MAGIC)
        header[OFFSET_VERSION] = VERSION_BYTE
        header[OFFSET_ITERATIONS] = (iterations ushr 24).toByte()
        header[OFFSET_ITERATIONS + 1] = (iterations ushr 16).toByte()
        header[OFFSET_ITERATIONS + 2] = (iterations ushr 8).toByte()
        header[OFFSET_ITERATIONS + 3] = iterations.toByte()
        salt.copyInto(header, OFFSET_SALT)
        iv.copyInto(header, OFFSET_IV)
        return header
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, iterations, KEY_BITS)
        var rawKey: ByteArray? = null
        return try {
            val factory = SecretKeyFactory.getInstance(KDF)
            rawKey = factory.generateSecret(spec).encoded
            // SecretKeySpec 会复制入参字节（构造后不再引用 rawKey），因此可以在 finally 安全清零。
            SecretKeySpec(rawKey, "AES")
        } finally {
            spec.clearPassword()
            // 派生出的原始密钥字节是敏感材料：用完立即清零，缩短其在堆内存中的存活窗口
            // （否则直到 GC 前都可能残留在内存快照/交换区里）。
            rawKey?.fill(0)
        }
    }

    private val OFFSET_MAGIC = 0
    private val OFFSET_VERSION = MAGIC.size
    private val OFFSET_ITERATIONS = OFFSET_VERSION + 1
    private val OFFSET_SALT = OFFSET_ITERATIONS + 4
    private val OFFSET_IV = OFFSET_SALT + SALT_BYTES
}
