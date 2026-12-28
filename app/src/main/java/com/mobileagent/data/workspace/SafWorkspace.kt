package com.mobileagent.data.workspace

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * 外部目录工作区，基于 SAF 的 DocumentFile。
 * SAF 本身无法越过授权目录，但仍逐段拒绝非法路径。
 */
class SafWorkspace(
    private val context: Context,
    private val rootUri: Uri
) : Workspace {

    /**
     * 反解出来的真实路径，null 表示该目录无法被文件系统直接访问。
     *
     * 只有内置外部存储 provider 能反解（见 [SafRealPath]）。结果缓存：
     * 终端、run_shell、图片附件每次执行都会问一次，而反解要发 IPC 查 documentId。
     * 用独立的 done 标志而不是 `cache != null`：null 本身是有效结果（云盘 / 第三方选择器），
     * 用 null 判断会每次都重算一遍 IPC。
     */
    override fun realPath(): String? {
        ensureResolved()
        return resolution.path
    }

    override fun realPathDiagnostic(): String? {
        ensureResolved()
        return diagnostic
    }

    private fun ensureResolved() {
        if (realPathResolved) return
        synchronized(resolveLock) {
            if (realPathResolved) return
            val computed = computeResolution()
            resolution = computed
            diagnostic = describe(computed)
            realPathResolved = true
        }
    }

    private val resolveLock = Any()
    @Volatile private var realPathResolved = false
    @Volatile private var resolution: SafRealPath.Resolution = SafRealPath.Resolution(null, null)
    @Volatile private var diagnostic: String? = null

    /** 反解时读到的 documentId 与失败原因，只查一次 IPC，供诊断文案复用。 */
    @Volatile private var resolvedDocumentId: String? = null

    /**
     * 反解并保留失败原因。`getTreeDocumentId` 在没有持久授权时会抛 SecurityException，
     * 这属于「反解不出」的一个具体原因，要单独记，不能和「格式不符」混为一谈。
     */
    private fun computeResolution(): SafRealPath.Resolution {
        val documentId = runCatching { DocumentsContract.getTreeDocumentId(rootUri) }
            .getOrElse { return SafRealPath.Resolution(null, SafRealPath.Failure.MALFORMED_DOCUMENT_ID) }
        resolvedDocumentId = documentId
        return SafRealPath.resolve(
            authority = rootUri.authority,
            documentId = documentId,
            storageRoot = runCatching {
                android.os.Environment.getExternalStorageDirectory()?.absolutePath
            }.getOrNull()
        )
    }

    /**
     * 把失败原因翻成一句能指导排查的中文，**不带宿主绝对路径与完整授权 URI**：
     * authority 与 documentId 本身不是秘密（它们就是用户选的目录），但要截断，
     * 避免异常长的第三方 documentId 把错误消息撑爆。
     */
    private fun describe(result: SafRealPath.Resolution): String? {
        if (result.ok) return null
        val detail = when (result.failure) {
            SafRealPath.Failure.UNSUPPORTED_PROVIDER ->
                "该目录由 ${authorityLabel()} 提供，只有 Android 内置外部存储的目录能映射到本机路径；" +
                    "云盘、下载管理器、第三方文件管理器选出的目录不行"
            SafRealPath.Failure.MALFORMED_DOCUMENT_ID ->
                "读不出目录标识（documentId）；可能是授权已失效，请在设置里重新选择一次该目录"
            SafRealPath.Failure.UNSAFE_VOLUME -> "目录所在的存储卷名不合法，已拒绝"
            SafRealPath.Failure.NO_STORAGE_ROOT ->
                "拿不到共享存储根路径，可能是没有存储权限或设备没有共享存储"
            SafRealPath.Failure.PATH_ESCAPES_ROOT -> "目录路径解析后跑出了存储卷范围，已拒绝"
            SafRealPath.Failure.NOT_READABLE ->
                "目录路径可以解析，但系统拒绝读取；Android/data、Android/obb 下的其它应用目录属于这种情况"
            null -> "未知原因"
        }
        // documentId 统一在句末附一次，不再往每个分支里重复插
        return "$detail [documentId=${documentIdLabel()}]"
    }

    private fun authorityLabel(): String = rootUri.authority?.take(120) ?: "(无 authority)"

    /** 复用反解阶段已读到的值，不再重发 IPC；授权失效导致读不出时如实说明。 */
    private fun documentIdLabel(): String {
        val id = resolvedDocumentId ?: return "(读不出)"
        return if (id.length <= 160) id else id.take(160) + "…"
    }

    override fun localPath(relativePath: String): String? {
        val base = realPath() ?: return null
        val segments = splitSafePath(relativePath).getOrNull() ?: return null
        if (segments.isEmpty()) return base
        val file = File(base, segments.joinToString("/"))
        // 段里已无 ..，但目录内可能有指向外部的软链；canonical 后仍须落在工作区根内
        val canonicalBase = runCatching { File(base).canonicalPath }.getOrNull() ?: return null
        val canonicalFile = runCatching { file.canonicalPath }.getOrNull() ?: return null
        val prefix = canonicalBase.trimEnd('/') + "/"
        return if (canonicalFile == canonicalBase || canonicalFile.startsWith(prefix)) canonicalFile else null
    }

    override val workspaceKey: String get() = rootUri.toString()

    override val displayName: String
        get() = runCatching { rootDocument()?.name }.getOrNull() ?: "外部目录"

    override val writable: Boolean
        get() = runCatching { rootDocument()?.canWrite() == true }.getOrDefault(false)

    private fun rootDocument(): DocumentFile? =
        DocumentFile.fromTreeUri(context, rootUri)

    /** 从 root 起逐段解析，返回 null 表示不存在。 */
    private fun resolve(segments: List<String>): DocumentFile? {
        var current = rootDocument() ?: return null
        for (segment in segments) {
            current = current.findFile(segment) ?: return null
        }
        return current
    }

    private fun resolveParent(segments: List<String>): Pair<DocumentFile, String>? {
        if (segments.isEmpty()) return null
        val parent = resolve(segments.dropLast(1)) ?: return null
        if (!parent.isDirectory) return null
        return parent to segments.last()
    }

    override fun list(relativePath: String): Result<List<Workspace.Entry>> = runCatching {
        val segments = splitSafePath(relativePath).getOrThrow()
        val dir = resolve(segments) ?: error("目录不存在: $relativePath")
        if (!dir.isDirectory) error("不是目录: $relativePath")

        val prefix = segments.joinToString("/")
        dir.listFiles()
            // DocumentFile.name 可空（权限失效 / 文档被移除时返回 null），
            // 之前用 filter { it.name != null } 后再 name!!，中间隔着一次排序，
            // 编译器无法证明非空，且 listFiles 重入也可能改变结果；这里一次取出绑定，去掉 !!。
            .mapNotNull { child -> child.name?.let { name -> name to child } }
            .sortedWith(compareBy({ !it.second.isDirectory }, { it.first.lowercase() }))
            .map { (name, child) ->
                Workspace.Entry(
                    path = if (prefix.isEmpty()) name else "$prefix/$name",
                    name = name,
                    isDirectory = child.isDirectory,
                    size = child.length()
                )
            }
    }

    override fun read(relativePath: String): Result<String> = runCatching {
        val segments = splitSafePath(relativePath).getOrThrow()
        if (segments.isEmpty()) error("不能读取工作区根目录")
        val file = resolve(segments) ?: error("文件不存在: $relativePath")
        if (file.isDirectory) error("不是文件: $relativePath")

        val limit = WorkspaceReadLimit.MAX_TEXT_BYTES
        checkReadSize(relativePath, file.length(), limit)?.let { error(it) }
        context.contentResolver.openInputStream(file.uri)?.use { input ->
            readUpTo(input, limit).toString(Charsets.UTF_8)
        } ?: error("无法打开文件: $relativePath")
    }

    override fun readTextSlice(
        relativePath: String,
        startLine: Int,
        endLine: Int?,
        maxChars: Int
    ): Result<Workspace.TextSlice> = runCatching {
        require(startLine >= 1) { "startLine 必须大于等于 1" }
        require(maxChars >= 0) { "maxChars 不能为负数" }
        val segments = splitSafePath(relativePath).getOrThrow()
        if (segments.isEmpty()) error("不能读取工作区根目录")
        val file = resolve(segments) ?: error("文件不存在: $relativePath")
        if (file.isDirectory) error("不是文件: $relativePath")
        checkReadSize(relativePath, file.length(), WorkspaceReadLimit.MAX_TEXT_BYTES)?.let { error(it) }
        var lineNo = 0
        var actualEnd = startLine - 1
        var selectedChars = 0
        var truncated = false
        var hasLine = false
        val out = StringBuilder(minOf(maxChars, 16_384))
        var collecting = true
        val rawInput = context.contentResolver.openInputStream(file.uri) ?: error("无法打开文件: $relativePath")
        rawInput.use { stream ->
            val capped = object : java.io.FilterInputStream(stream) {
                private var totalRead = 0L
                private fun checkCap(n: Int): Int {
                    if (n > 0) {
                        totalRead += n
                        if (totalRead > WorkspaceReadLimit.MAX_TEXT_BYTES) {
                            error("文件过大（超过文本读取上限 ${WorkspaceReadLimit.MAX_TEXT_BYTES} B）: $relativePath")
                        }
                    }
                    return n
                }
                override fun read(): Int {
                    val b = super.read()
                    if (b >= 0) checkCap(1)
                    return b
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int = checkCap(super.read(b, off, len))
            }
            capped.bufferedReader(Charsets.UTF_8).use { reader ->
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
        }
        Workspace.TextSlice(out.toString(), startLine, actualEnd.coerceAtLeast(startLine - 1), lineNo, truncated)
    }

    override fun readBytes(relativePath: String): Result<ByteArray> =
        readBytesCapped(relativePath, WorkspaceReadLimit.MAX_BINARY_BYTES)

    override fun readBytesCapped(relativePath: String, maxBytes: Long): Result<ByteArray> = runCatching {
        val segments = splitSafePath(relativePath).getOrThrow()
        if (segments.isEmpty()) error("不能读取工作区根目录")
        val file = resolve(segments) ?: error("文件不存在: $relativePath")
        if (file.isDirectory) error("不是文件: $relativePath")

        val effectiveMax = maxBytes.coerceIn(1L, WorkspaceReadLimit.MAX_BINARY_BYTES)
        checkReadSize(relativePath, file.length(), effectiveMax)?.let { error(it) }
        context.contentResolver.openInputStream(file.uri)?.use { input -> readUpTo(input, effectiveMax) }
            ?: error("无法打开文件: $relativePath")
    }

    override fun copyTo(relativePath: String, target: java.io.File, maxBytes: Long): Result<Long> = runCatching {
        val segments = splitSafePath(relativePath).getOrThrow()
        if (segments.isEmpty()) error("不能读取工作区根目录")
        val file = resolve(segments) ?: error("文件不存在: $relativePath")
        if (file.isDirectory) error("不是文件: $relativePath")

        val effectiveMax = maxBytes.coerceIn(1L, WorkspaceReadLimit.MAX_STREAM_COPY_BYTES)
        val fileSize = file.length()
        if (fileSize > 0L) {
            checkReadSize(relativePath, fileSize, effectiveMax)?.let { error(it) }
            checkTargetFreeSpace(target, fileSize)
        }
        context.contentResolver.openInputStream(file.uri)?.use { input ->
            copyStreamCapped(input, target, relativePath, effectiveMax)
        } ?: error("无法打开文件: $relativePath")
    }

    override fun write(relativePath: String, content: String): Result<Unit> = runCatching {
        val segments = splitSafePath(relativePath).getOrThrow()
        if (segments.isEmpty()) error("路径不能为空")

        val (parent, fileName) = resolveParent(segments)
            ?: error("父目录不存在: ${segments.dropLast(1).joinToString("/")}")

        if (!parent.canWrite()) error("目录不可写: ${parent.name}")

        val existing = parent.findFile(fileName)
        val target = if (existing != null && !existing.isDirectory) {
            existing
        } else {
            if (existing?.isDirectory == true) error("同名目录已存在: $fileName")
            parent.createFile(mimeTypeFor(fileName), fileName)
                ?: error("创建文件失败: $fileName")
        }

        context.contentResolver.openOutputStream(target.uri, "wt")?.use { output ->
            output.write(content.toByteArray(Charsets.UTF_8))
        } ?: error("无法写入文件: $relativePath")
    }

    override fun writeBytes(relativePath: String, bytes: ByteArray): Result<Unit> = runCatching {
        val segments = splitSafePath(relativePath).getOrThrow()
        if (segments.isEmpty()) error("路径不能为空")

        val (parent, fileName) = resolveParent(segments)
            ?: error("父目录不存在: ${segments.dropLast(1).joinToString("/")}")
        if (!parent.canWrite()) error("目录不可写: ${parent.name}")

        val existing = parent.findFile(fileName)
        val target = if (existing != null && !existing.isDirectory) {
            existing
        } else {
            if (existing?.isDirectory == true) error("同名目录已存在: $fileName")
            parent.createFile(mimeTypeFor(fileName), fileName)
                ?: error("创建文件失败: $fileName")
        }

        val resolver = context.contentResolver
        resolver.openOutputStream(target.uri, "wt")?.use { output ->
            output.write(bytes)
        } ?: error("无法写入文件: $relativePath")
    }

    override fun createDir(relativePath: String): Result<Unit> = runCatching {
        val segments = splitSafePath(relativePath).getOrThrow()
        if (segments.isEmpty()) error("路径不能为空")

        if (resolve(segments)?.isDirectory == true) return@runCatching

        val (parent, dirName) = resolveParent(segments)
            ?: error("父目录不存在: ${segments.dropLast(1).joinToString("/")}")

        parent.createDirectory(dirName) ?: error("创建目录失败: $dirName")
    }

    override fun delete(relativePath: String): Result<Unit> = runCatching {
        val segments = splitSafePath(relativePath).getOrThrow()
        if (segments.isEmpty()) error("不能删除工作区根目录")

        val target = resolve(segments) ?: error("不存在: $relativePath")
        if (!target.delete()) error("删除失败: $relativePath")
    }

    private fun mimeTypeFor(fileName: String): String {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".txt") || lower.endsWith(".md") -> "text/plain"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".kt") || lower.endsWith(".java") -> "text/plain"
            lower.endsWith(".html") -> "text/html"
            lower.endsWith(".xml") -> "text/xml"
            lower.endsWith(".csv") -> "text/csv"
            else -> "application/octet-stream"
        }
    }
}
