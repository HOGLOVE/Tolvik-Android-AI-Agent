package com.mobileagent.data.workspace

import com.mobileagent.util.PathGuard
import com.mobileagent.util.deleteTreeNoFollow
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * App 私有目录工作区（内置目录为 filesDir/workspace；本地工作区也用它，只是根与显示名不同）。
 */
class InternalWorkspace(
    private val root: File,
    override val displayName: String = "内置目录",
    /** 文本读取上限；默认取全局值，测试可压小以便在临时目录里造超限文件。 */
    private val textLimit: Long = WorkspaceReadLimit.MAX_TEXT_BYTES
) : Workspace {

    private val guard = PathGuard(root)

    init {
        if (!root.exists()) root.mkdirs()
    }

    override val workspaceKey: String get() = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)

    override val writable: Boolean = true

    fun rootPath(): String = root.absolutePath

    override fun realPath(): String? = runCatching { root.canonicalPath }.getOrNull()

    override fun list(relativePath: String): Result<List<Workspace.Entry>> = runCatching {
        val dir = guard.resolve(relativePath.ifBlank { "." })
        if (!dir.isDirectory) error("不是目录: $relativePath")

        dir.listFiles()
            ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            ?.map {
                Workspace.Entry(
                    path = guard.relativeTo(it),
                    name = it.name,
                    isDirectory = it.isDirectory,
                    size = it.length()
                )
            }
            ?: emptyList()
    }

    override fun read(relativePath: String): Result<String> = runCatching {
        val file = guard.resolve(relativePath)
        if (!file.isFile) error("不是文件: $relativePath")
        readUpToText(file, textLimit, relativePath)
    }

    override fun readTextSlice(
        relativePath: String,
        startLine: Int,
        endLine: Int?,
        maxChars: Int
    ): Result<Workspace.TextSlice> = runCatching {
        val file = guard.resolve(relativePath)
        if (!file.isFile) error("不是文件: $relativePath")
        checkReadSize(relativePath, file.length(), textLimit)?.let { error(it) }
        require(startLine >= 1) { "startLine 必须大于等于 1" }
        require(maxChars >= 0) { "maxChars 不能为负数" }
        var lineNo = 0
        var selectedChars = 0
        var actualEnd = startLine - 1
        var truncated = false
        var hasLine = false
        val out = StringBuilder(minOf(maxChars, 16_384))
        var collecting = true
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                lineNo++
                if (!collecting || lineNo < startLine) continue
                if (endLine != null && lineNo > endLine) {
                    collecting = false
                    continue
                }
                val extra = line.length + if (hasLine) 1 else 0
                if (selectedChars + extra > maxChars) {
                    val remaining = (maxChars - selectedChars - if (hasLine) 1 else 0).coerceAtLeast(0)
                    var includedCurrentLine = false
                    if (hasLine && selectedChars < maxChars) {
                        out.append('\n')
                        includedCurrentLine = true
                    }
                    if (remaining > 0) {
                        out.append(line.take(remaining))
                        includedCurrentLine = true
                    }
                    actualEnd = if (includedCurrentLine) lineNo else lineNo - 1
                    truncated = true
                    collecting = false
                    continue
                }
                if (hasLine) out.append('\n')
                out.append(line)
                selectedChars += extra
                hasLine = true
                actualEnd = lineNo
            }
        }
        Workspace.TextSlice(out.toString(), startLine, actualEnd.coerceAtLeast(startLine - 1), lineNo, truncated)
    }

    override fun readBytes(relativePath: String): Result<ByteArray> =
        readBytesCapped(relativePath, WorkspaceReadLimit.MAX_BINARY_BYTES)

    override fun readBytesCapped(relativePath: String, maxBytes: Long): Result<ByteArray> = runCatching {
        val file = guard.resolve(relativePath)
        if (!file.isFile) error("不是文件: $relativePath")
        val effectiveMax = maxBytes.coerceIn(1L, WorkspaceReadLimit.MAX_BINARY_BYTES)
        checkReadSize(relativePath, file.length(), effectiveMax)?.let { error(it) }
        file.inputStream().use { input -> readUpTo(input, effectiveMax) }
    }

    override fun copyTo(relativePath: String, target: File, maxBytes: Long): Result<Long> = runCatching {
        val file = guard.resolve(relativePath)
        if (!file.isFile) error("不是文件: $relativePath")
        val effectiveMax = maxBytes.coerceIn(1L, WorkspaceReadLimit.MAX_STREAM_COPY_BYTES)
        val fileSize = file.length()
        checkReadSize(relativePath, fileSize, effectiveMax)?.let { error(it) }
        checkTargetFreeSpace(target, fileSize)
        file.inputStream().use { input ->
            copyStreamCapped(input, target, relativePath, effectiveMax)
        }
    }

    override fun write(relativePath: String, content: String): Result<Unit> =
        writeBytes(relativePath, content.toByteArray(Charsets.UTF_8))

    override fun writeBytes(relativePath: String, bytes: ByteArray): Result<Unit> = runCatching {
        val file = guard.resolve(relativePath)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, ".${file.name}.tmp.${java.util.UUID.randomUUID().toString().take(8)}")
        try {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    override fun localPath(relativePath: String): String? =
        runCatching { guard.resolve(relativePath).absolutePath }.getOrNull()

    override fun createDir(relativePath: String): Result<Unit> = runCatching {
        val dir = guard.resolve(relativePath)
        if (!dir.isDirectory && !dir.mkdirs()) error("创建目录失败: $relativePath")
    }

    override fun delete(relativePath: String): Result<Unit> = runCatching {
        val target = guard.resolveNoFollowLeaf(relativePath)
        // 悬空符号链接：File.exists() 会跟随链接而返回 false（链接目标已失效），但链接本身是真实可删的实体
        if (!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) error("不存在: $relativePath")
        // 不跟随符号链接：目录里嵌着指向工作区外的链接时，deleteRecursively 会穿过链接删外部文件
        if (!deleteTreeNoFollow(target)) error("删除失败: $relativePath")
    }
}
