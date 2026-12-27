package com.mobileagent.data.workspace

import java.io.File

/**
 * 工作区读取的体积上限：AI 工具与 UI 编辑器都可能撞上超大文件，
 * 读进来再判断会把 OOM 前的那次分配直接做出来，所以在读之前先看长度。
 */
object WorkspaceReadLimit {
    /** 文本读取上限（8MB）：足够覆盖绝大多数可编辑文件，超出直接拒绝。 */
    const val MAX_TEXT_BYTES: Long = 8L * 1024 * 1024

    /** 二进制读取上限（16MB）：图片预览等场景原样返回。 */
    const val MAX_BINARY_BYTES: Long = 16L * 1024 * 1024

    /** 超限时的统一提示（不含具体数值，便于本地化前的占位）。 */
    fun tooLargeError(path: String, limit: Long): String =
        "文件过大，已拒绝读取：$path（上限 ${limit / 1024 / 1024}MB）"

    /** 判断 [size] 是否超出 [limit]。抽成纯函数便于单测。 */
    fun exceeds(size: Long, limit: Long): Boolean = size > limit
}

/** 把长度校验收敛成一处，返回 null 表示通过。 */
internal fun checkReadSize(path: String, size: Long, limit: Long): String? =
    if (WorkspaceReadLimit.exceeds(size, limit)) WorkspaceReadLimit.tooLargeError(path, limit) else null

/** 按块读满（或读到上限为止），避免单次 read 少读导致数据被截断。 */
internal fun readUpTo(input: java.io.InputStream, limit: Long): ByteArray {
    val buffer = java.io.ByteArrayOutputStream()
    val chunk = ByteArray(64 * 1024)
    var total = 0L
    while (total < limit) {
        val want = minOf(chunk.size.toLong(), limit - total).toInt()
        val read = input.read(chunk, 0, want)
        if (read < 0) break
        buffer.write(chunk, 0, read)
        total += read
    }
    return buffer.toByteArray()
}

/**
 * 读文本：先按长度拒绝，再按块读满。用 [readUpTo] 而不是 File.readText()，
 * 是因为超长文件一旦 readText 就会先做一次全量分配，等于把 OOM 那次分配做出来。
 */
internal fun readUpToText(file: File, limit: Long, path: String): String {
    checkReadSize(path, file.length(), limit)?.let { error(it) }
    return file.inputStream().use { readUpTo(it, limit).toString(Charsets.UTF_8) }
}
