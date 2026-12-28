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

    /** 流式拷贝上限（256MB）：用于大视频/文件分享与会话附件导出，磁盘流式复制不占堆内存。 */
    const val MAX_STREAM_COPY_BYTES: Long = 256L * 1024 * 1024

    /** 流式拷贝时在目标分区保留的最小安全余量（32MB），防止大文件写满存储。 */
    internal const val MIN_FREE_SPACE_BUFFER_BYTES: Long = 32L * 1024 * 1024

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

/** 校验目标分区是否有足够可用空间承载流式复制（保留安全余量，避免大视频写满存储）。 */
internal fun checkTargetFreeSpace(target: File, expectedBytes: Long) {
    if (expectedBytes <= 0L) return
    val probeDir = target.parentFile?.apply { if (!exists()) mkdirs() } ?: target
    val usable = runCatching { probeDir.usableSpace }.getOrDefault(0L)
    if (usable > 0L && usable < expectedBytes + WorkspaceReadLimit.MIN_FREE_SPACE_BUFFER_BYTES) {
        val needMb = (expectedBytes + 1024L * 1024L - 1L) / (1024L * 1024L)
        val availMb = usable / (1024L * 1024L)
        error("可用存储空间不足（需要约 ${needMb}MB，当前剩余 ${availMb}MB）")
    }
}

/**
 * 带字节上限的流式拷贝：64KB 缓冲直写磁盘，不把大文件载入堆内存；
 * 一旦流实际长度超过 [limit] 或中途异常，立即删除不完整的 [target] 文件。
 */
internal fun copyStreamCapped(
    input: java.io.InputStream,
    target: File,
    path: String,
    limit: Long
): Long {
    val effectiveLimit = limit.coerceAtLeast(1L)
    target.parentFile?.let { parent ->
        if (!parent.exists() && !parent.mkdirs()) {
            error("创建目标目录失败: ${parent.name}")
        }
    }
    val chunk = ByteArray(64 * 1024)
    var total = 0L
    try {
        target.outputStream().use { output ->
            while (true) {
                val read = input.read(chunk)
                if (read < 0) break
                total += read
                if (total > effectiveLimit) {
                    error(WorkspaceReadLimit.tooLargeError(path, effectiveLimit))
                }
                output.write(chunk, 0, read)
            }
            output.flush()
        }
        return total
    } catch (e: Throwable) {
        runCatching { if (target.exists()) target.delete() }
        throw e
    }
}
