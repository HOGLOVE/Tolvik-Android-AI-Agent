package com.mobileagent.data.linux

import java.io.File
import com.mobileagent.util.resolveInside
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Paths

/**
 * 最小 ustar 解压器：支持普通文件 / 目录 / 符号链接（Alpine rootfs 只有这几类），
 * 其余类型跳过。保留可执行位。
 *
 * 防的是「压缩包本身不可信」这一类问题（rootfs 可能来自用户导入/网络）：
 * - 路径逃逸：`../` 或绝对路径条目（[safeTarget]）
 * - 解压炸弹：单文件上限 + 整包累计上限（[MAX_ENTRY_BYTES] / [MAX_TOTAL_BYTES]）
 * - 符号链接逃逸：链接目标必须落在 [destDir] 内（[resolveLinkTarget]）
 * - 畸形 size 字段：不再静默当 0 处理，直接报错（否则后续解析会错位）
 */
object TarExtractor {

    fun extract(input: InputStream, destDir: File, maxEntries: Int = MAX_ENTRIES) {
        val header = ByteArray(512)
        var pendingLongName: String? = null
        var totalBytes = 0L
        var entryCount = 0

        while (readFully(input, header) == header.size) {
            if (header.all { it == 0.toByte() }) break
            entryCount++
            if (entryCount > maxEntries) {
                throw IOException("tar 条目数超过上限（$maxEntries）")
            }

            val rawName = str(header, 0, 100)
            if (rawName.isBlank()) break
            val size = parseOctalSize(str(header, 124, 12))
            val type = header[156].toInt().toChar()
            val linkName = str(header, 157, 100)
            val prefix = str(header, 345, 155)
            val mode = str(header, 100, 8).trim().toIntOrNull(8) ?: 0

            if (type == 'L') {
                // 长名条目声明超大 size 时不能直接分配内存（畸形/恶意 tar 可 OOM）
                pendingLongName = if (size in 0..MAX_LONG_NAME_BYTES) {
                    String(readData(input, size), Charsets.UTF_8).trimEnd('\u0000')
                } else {
                    skipData(input, size)
                    null
                }
                continue
            }
            if (type == 'x' || type == 'g') {
                skipData(input, size)
                continue
            }

            val name = (pendingLongName ?: rawName).also { pendingLongName = null }
            val full = if (prefix.isBlank()) name else "$prefix/$name"
            val target = safeTarget(destDir, full)
            if (target == null) {
                skipData(input, size)
                continue
            }

            when (type) {
                '5' -> {
                    target.mkdirs()
                    skipData(input, size)
                }

                '2' -> {
                    if (target == destDir.canonicalFile) {
                        skipData(input, size)
                        continue
                    }
                    // 绝对链接（如 /bin/sh -> /bin/busybox）需转为相对，否则在宿主/设备上会被解析到系统根而成为死链
                    // 先校验链接目标再删旧文件，避免非法/越界链接条目破坏已解压的同名文件
                    val link = resolveLinkTarget(destDir, target, linkName)
                    if (link == null) {
                        skipData(input, size)
                        continue
                    }
                    target.parentFile?.mkdirs()
                    runCatching { target.delete() }
                    runCatching { Files.createSymbolicLink(target.toPath(), Paths.get(link)) }
                    skipData(input, size)
                }

                '0', '\u0000' -> {
                    if (target == destDir.canonicalFile) {
                        skipData(input, size)
                        continue
                    }
                    // 单条目与整包都设上限：否则一个 10GB 的稀疏条目就能把存储塞满
                    if (size > MAX_ENTRY_BYTES) {
                        throw IOException("tar 条目过大（$size > $MAX_ENTRY_BYTES）: $full")
                    }
                    totalBytes += size
                    if (totalBytes > MAX_TOTAL_BYTES) {
                        throw IOException("tar 解压总量超过上限（$MAX_TOTAL_BYTES）: $full")
                    }
                    val rootPath = destDir.canonicalFile.toPath()
                    val lexical = runCatching { rootPath.resolve(full.trimStart('/')).normalize() }.getOrNull()
                    val writeTarget = if (
                        lexical != null &&
                        lexical.startsWith(rootPath) &&
                        lexical != rootPath &&
                        Files.isSymbolicLink(lexical)
                    ) {
                        Files.deleteIfExists(lexical)
                        safeTarget(destDir, full) ?: target
                    } else {
                        target
                    }
                    writeTarget.parentFile?.mkdirs()
                    writeTarget.outputStream().use { out -> copyLimited(input, out, size) }
                    if (mode and 0b001_000_000 != 0) writeTarget.setExecutable(true, true)
                }

                else -> skipData(input, size)
            }
        }
    }

    private fun str(buffer: ByteArray, offset: Int, length: Int): String =
        String(buffer, offset, length, Charsets.UTF_8).substringBefore('\u0000').trim()

    /**
     * 解析 tar 头里的八进制 size 字段。
     *
     * 之前是 `toLongOrNull(8) ?: 0L`：畸形字段被当成 0，于是后续字节全被当新头部解析，
     * 结果是「解出来一堆垃圾但不报错」——比直接失败更难排查。空字段仍视为 0（合法）。
     */
    private fun parseOctalSize(raw: String): Long {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return 0L
        // 部分 tar 用 GNU base-256 编码（首字节高位为 1），这里不支持，明确报错而不是误读
        val value = trimmed.toLongOrNull(8)
            ?: throw IOException("tar 头部 size 字段不合法: '$trimmed'")
        if (value < 0) throw IOException("tar 头部 size 字段为负: $value")
        return value
    }

    /** 解析解压目标并拒绝越出 [destDir] 的条目名（tar 里可能出现 `../` 或绝对路径）。 */
    private fun safeTarget(destDir: File, full: String): File? = resolveInside(destDir, full)

    /**
     * 把符号链接目标规整成「不会逃出 [destDir]」的相对路径；逃逸则返回 null（调用方跳过该条目）。
     *
     * 绝对目标原本会被转成相对（rootfs 里 `/bin/sh -> /bin/busybox` 是常见写法），
     * 但 `../../etc/passwd`、`/../../etc/passwd` 这类同样会被「相对化」成指向 destDir 外的路径，
     * 于是必须在转换后重新校验落点。
     */
    private fun resolveLinkTarget(destDir: File, target: File, linkName: String): String? {
        if (linkName.isBlank()) return null
        val resolved: File = if (linkName.startsWith("/")) {
            safeTarget(destDir, linkName.removePrefix("/")) ?: return null
        } else {
            val parent = target.parentFile ?: return null
            runCatching { File(parent, linkName).canonicalFile }.getOrNull() ?: return null
        }
        val root = runCatching { destDir.canonicalPath }.getOrNull() ?: return null
        if (resolved.path != root && !resolved.path.startsWith(root + File.separator)) return null
        // 仍然尽量写成相对形式：绝对路径在设备上会被解析到系统根而变成死链
        val link = runCatching {
            target.parentFile?.toPath()?.relativize(resolved.toPath())?.toString()
        }.getOrNull() ?: return null
        return link.ifBlank { null }
    }

    /** 读满 [buffer]；返回实际读到的字节数，短于 size 即视为截断。 */
    private fun readFully(input: InputStream, buffer: ByteArray): Int {
        var read = 0
        while (read < buffer.size) {
            val n = input.read(buffer, read, buffer.size - read)
            if (n < 0) break
            read += n
        }
        return read
    }

    private fun readData(input: InputStream, size: Long): ByteArray {
        val data = ByteArray(size.toInt())
        val read = readFully(input, data)
        // 需要真正取用的内容（长名）读不满就是截断，不能拿脏数据去拼条目名
        if (read.toLong() != size) throw IOException("tar 条目数据被截断（读到的 $read / 声明 $size）")
        skipPadding(input, size)
        return data
    }

    private fun copyLimited(input: InputStream, output: OutputStream, size: Long) {
        var remaining = size
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            // 文件内容被截断绝不能静默写半个文件：残缺的二进制跑起来才最难排查
            if (n < 0) throw IOException("tar 文件内容被截断（还差 $remaining 字节）")
            output.write(buffer, 0, n)
            remaining -= n
        }
        skipPadding(input, size)
    }

    /**
     * 丢弃一个条目的数据（未知类型 / 被拒绝的路径 / 超限长名）。
     * 容忍 EOF：反正字节不要了，畸形 tar 走到这里不该让整个安装失败；
     * 需要真正落盘/取用的内容走 [readData] 与 [copyLimited]，那边会严格校验。
     */
    private fun skipData(input: InputStream, size: Long) {
        var remaining = size
        val buffer = ByteArray(8 * 1024)
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n < 0) break
            remaining -= n
        }
        skipPadding(input, size)
    }

    /** tar 每条记录按 512 字节对齐。单次 read 可能少读，必须循环消费完 padding。 */
    private fun skipPadding(input: InputStream, size: Long) {
        var remaining = ((512 - size % 512) % 512).toInt()
        if (remaining == 0) return
        val buffer = ByteArray(64)
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (n < 0) break
            remaining -= n
        }
    }

    private const val MAX_LONG_NAME_BYTES = 64 * 1024

    /** 单条目上限 512MB，整包上限 2GB：Alpine rootfs 实测 ~5MB，留足余量。 */
    internal const val MAX_ENTRIES = 100_000
    internal const val MAX_ENTRY_BYTES = 512L * 1024 * 1024
    internal const val MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024
}
