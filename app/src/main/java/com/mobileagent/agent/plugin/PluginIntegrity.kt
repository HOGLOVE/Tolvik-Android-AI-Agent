package com.mobileagent.agent.plugin

import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest

/**
 * 动态插件 `classes.dex` 的 SHA-256 完整性校验。
 *
 * 背景：动态插件是宿主动态加载并执行的 dex，安装后插件目录仍在应用私有存储里可写
 * （插件自身、备份恢复、其他有写权限的进程都可能改动它）。安装时记一份哈希，
 * 加载前比对，dex 被替换就能在**执行前**拦下来。
 *
 * 记录文件与 dex 同目录，名字是 `classes.dex` + [PLUGIN_DEX_RECORD_SUFFIX]，
 * 内容为单行小写十六进制摘要。纯 JVM 实现（只依赖 java.io / java.security），
 * 便于 JVM 单测覆盖。
 */
object PluginIntegrity {

    /** 校验记录文件的后缀：`classes.dex` → `classes.dex.sha256`。 */
    const val PLUGIN_DEX_RECORD_SUFFIX = ".sha256"

    private const val BUFFER_SIZE = 32 * 1024
    private const val SHA256_HEX_LENGTH = 64

    /**
     * 计算 [file] 的 SHA-256，返回小写十六进制（64 字符）。
     *
     * 流式读取：插件 dex 可能有几 MB，整块 readBytes 会白占内存。
     * 文件不存在或不可读时抛 [FileNotFoundException]（调用方需自己决定是拒绝加载还是降级）。
     */
    fun sha256(file: File): String {
        if (!file.isFile) throw FileNotFoundException("文件不存在: ${file.absolutePath}")
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    /** [dex] 对应的校验记录文件（同目录，`classes.dex.sha256`）。 */
    fun recordFileFor(dex: File): File = File(dex.parentFile, dex.name + PLUGIN_DEX_RECORD_SUFFIX)

    /**
     * 读取记录文件里的摘要；文件不存在或内容为空时返回 null。
     *
     * 内容不做格式修正（原样 trim 返回）：内容损坏时应在 [verify] 里判为不一致，
     * 而不是当成「没有记录」被重新信任。
     */
    fun readRecord(recordFile: File): String? = runCatching {
        if (recordFile.isFile && recordFile.length() <= 1024L) recordFile.readText().trim() else null
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    /**
     * 校验 [dex] 与 [recordFile] 记录是否一致。
     *
     * - [VerifyResult.Verified]：一致；
     * - [VerifyResult.Mismatch]：记录存在但（格式不合法或）与当前文件不符，调用方应拒绝加载；
     * - [VerifyResult.NoRecord]：没有记录文件，调用方**不得静默补记后放行**——
     *   加载器应拒载，仓库层应降权；记录只能由宿主在安装时现算，或用户显式信任时重建。
     */
    fun verify(dex: File, recordFile: File): VerifyResult {
        val recorded = readRecord(recordFile) ?: return VerifyResult.NoRecord
        val actual = sha256(dex)
        val matched = recorded.length == SHA256_HEX_LENGTH && recorded.lowercase() == actual
        return if (matched) VerifyResult.Verified else VerifyResult.Mismatch(recorded, actual)
    }

    /** 同 [verify]，记录文件按 [recordFileFor] 推导。 */
    fun verify(dex: File): VerifyResult = verify(dex, recordFileFor(dex))

    /**
     * 计算并把 [dex] 的摘要写入 [recordFile]（单行文本），返回写入的摘要。
     *
     * 覆盖写：重装/迁移场景直接以当前文件为准重建记录。
     */
    fun writeRecord(dex: File, recordFile: File): String {
        val hash = sha256(dex)
        recordFile.parentFile?.mkdirs()
        recordFile.writeText(hash + "\n")
        return hash
    }
}

/** 校验结果三态。 */
sealed interface VerifyResult {
    /** 摘要与记录一致。 */
    data object Verified : VerifyResult

    /** 记录存在但与当前 dex 不符（或被篡改/截断）。 */
    data class Mismatch(val recorded: String, val actual: String) : VerifyResult

    /** 没有记录文件：多为校验功能上线前装好的旧插件，或安装时记录未写入。 */
    data object NoRecord : VerifyResult
}

private fun ByteArray.toHex(): String {
    val digits = "0123456789abcdef"
    val out = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xFF
        out.append(digits[v ushr 4]).append(digits[v and 0x0F])
    }
    return out.toString()
}
