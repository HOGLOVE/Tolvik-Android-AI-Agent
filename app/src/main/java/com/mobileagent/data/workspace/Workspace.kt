package com.mobileagent.data.workspace

/**
 * 工作区存储抽象。内置私有目录基于 File，外部目录基于 SAF，
 * 工具层与 UI 只依赖本接口，不关心底层是哪种。
 */
interface Workspace {

    /** 用于界面展示的位置名称。 */
    val displayName: String

    /** 工作区唯一标识（本地根路径或 SAF URI），用于跨工作区快照回滚防撞名。 */
    val workspaceKey: String get() = localPath("") ?: displayName

    /** 是否支持写入（SAF 选到只读目录时为 false）。 */
    val writable: Boolean

    fun list(relativePath: String): Result<List<Entry>>

    fun read(relativePath: String): Result<String>

    /**
     * 按行读取文本片段。实现应优先使用流式 I/O，避免把整个大文件载入内存。
     * 行号从 1 开始且包含端点；maxChars 是本次返回内容的字符上限。
     */
    fun readTextSlice(
        relativePath: String,
        startLine: Int = 1,
        endLine: Int? = null,
        maxChars: Int = 16_000
    ): Result<TextSlice> = read(relativePath).map { text ->
        val lines = text.split('\n')
        val from = startLine.coerceAtLeast(1)
        val to = (endLine ?: lines.size).coerceAtMost(lines.size)
        val selected = if (from <= to) lines.subList(from - 1, to).joinToString("\n") else ""
        val content = selected.take(maxChars.coerceAtLeast(0))
        val actualEnd = if (content.length < selected.length) {
            from + content.count { it == '\n' }
        } else to
        TextSlice(content, from, actualEnd, lines.size, content.length < selected.length)
    }

    /** 读取二进制文件（图片预览等）。 */
    fun readBytes(relativePath: String): Result<ByteArray>

    /** 带显式字节上限读取二进制文件：优先在流式读取前拦截超大文件，避免 SAF 工作区 OOM。 */
    fun readBytesCapped(relativePath: String, maxBytes: Long): Result<ByteArray> =
        readBytes(relativePath).mapCatching { bytes ->
            if (bytes.size.toLong() > maxBytes) {
                error("文件超过读取上限（${maxBytes / 1024 / 1024} MB）")
            }
            bytes
        }

    /**
     * 将工作区文件流式拷贝到目标本地文件 [target]，返回实际写入的字节数。
     * 用于大视频/文件分享与会话附件导出：不受 16MB 堆内存 [WorkspaceReadLimit.MAX_BINARY_BYTES]
     * 限制，默认上限 [WorkspaceReadLimit.MAX_STREAM_COPY_BYTES]（256MB）。
     */
    fun copyTo(
        relativePath: String,
        target: java.io.File,
        maxBytes: Long = WorkspaceReadLimit.MAX_STREAM_COPY_BYTES
    ): Result<Long> = readBytesCapped(relativePath, maxBytes).mapCatching { bytes ->
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
        bytes.size.toLong()
    }

    fun write(relativePath: String, content: String): Result<Unit>

    /** 写入二进制文件（图片、音频等）。 */
    fun writeBytes(relativePath: String, bytes: ByteArray): Result<Unit>

    /** 本地文件系统绝对路径；基于 SAF 的外部目录无法给出时返回 null。 */
    fun localPath(relativePath: String): String? = null

    /**
     * 工作区根在本地文件系统上的绝对路径；无法给出时返回 null。
     *
     * 内置与本地工作区总有值。SAF 外部目录只有「Android 内置外部存储 provider + 可读目录」
     * 能反解出路径（见 [SafRealPath]），云盘 / 第三方选择器一律 null。
     *
     * 用途是给需要真实路径的宿主能力（proot 挂载、终端、图片附件）判断「这个工作区能不能
     * 被文件系统直接访问」，**不参与 SAF 自身的读写**——SAF 的增删改查仍走 DocumentFile，
     * 授权目录之外依然进不去。
     */
    fun realPath(): String? = null

    /**
     * [realPath] 返回 null 时的可诊断说明；null 表示「无需解释」（内置工作区总有路径）。
     *
     * 只用于**错误文案**，不参与任何判定：能反解就反解，说明文字不改变行为。
     * 存在的理由是 SAF 反解有三处只能真机验证（`getTreeDocumentId` 的真实返回格式、
     * 反解路径在 app 进程内的可读性、切换工作区后终端重建），失败时若只有「不支持」
     * 三个字，真机上无法判断该改哪一处。
     *
     * 实现方**不得**把宿主绝对路径或授权 URI 原样写进返回值，避免错误消息泄露目录结构。
     */
    fun realPathDiagnostic(): String? = null

    fun createDir(relativePath: String): Result<Unit>

    fun delete(relativePath: String): Result<Unit>

    data class TextSlice(
        val content: String,
        val startLine: Int,
        val endLine: Int,
        val totalLines: Int,
        val truncated: Boolean
    )

    data class Entry(
        val path: String,
        val name: String,
        val isDirectory: Boolean,
        val size: Long
    )
}

/**
 * 工作区对应到容器的 `/workspace` 该挂哪个宿主目录；取不到真实路径时用 [fallback]。
 *
 * 单独放成扩展而不是塞进 [WorkspaceProvider]：它只依赖 [Workspace] 接口，
 * 可以脱离 Android Context 单测（`ServiceLocator` 构造需要 Context，测不了）。
 */
fun Workspace.directoryOr(fallback: java.io.File): java.io.File {
    val real = realPath()
    return if (real.isNullOrBlank()) fallback else java.io.File(real)
}

/** 把路径按 / 切分，拒绝空段与上跳段。SAF 与内置实现共用。 */
internal fun splitSafePath(relativePath: String): Result<List<String>> {
    val trimmed = relativePath.trim().trim('/')
    if (trimmed.isEmpty()) return Result.success(emptyList())

    val segments = trimmed.split('/')
    if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
        return Result.failure(SecurityException("路径含非法段: $relativePath"))
    }
    return Result.success(segments)
}
