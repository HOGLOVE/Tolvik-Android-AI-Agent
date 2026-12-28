package com.mobileagent.ui.chat

import android.app.Application
import com.mobileagent.R
import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.mobileagent.agent.ATTACHMENT_WORKSPACE_DIR
import com.mobileagent.data.workspace.Workspace
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.model.Attachment
import com.mobileagent.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * 附件选择、校验与清理（第 4 阶段从 [ChatViewModel] 抽出的 ChatAttachmentManager）。
 *
 * 职责边界：把系统选择器返回的 Uri 复制进应用私有目录、按 MIME/扩展名判定类型、
 * 生成失败时的可见提示、删除待发送附件时异步删磁盘文件。
 * 不直接持有 ChatUiState：待发送列表与错误文案通过回调读写，保持与抽取前逐字一致的落点。
 */
internal class ChatAttachmentManager(
    private val app: Application,
    private val scope: CoroutineScope,
    private val workspaceProvider: WorkspaceProvider,
    /** 原子更新待发送附件列表。 */
    private val updatePending: ((List<Attachment>) -> List<Attachment>) -> Unit,
    /** 复制失败时把文件名清单交给 UI 生成「附件复制失败」提示。 */
    private val reportCopyFailed: (List<String>) -> Unit
) {
    fun addAttachments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            // DISPLAY_NAME 的解析是 ContentResolver.query 跨进程 IPC，必须留在 IO 段：
            // 在 viewModelScope.launch 的默认 Main 上下文里对每个失败附件查一次会卡 UI。
            val results = withContext(Dispatchers.IO) {
                uris.map { uri ->
                    val copied = copyAttachment(app, uri)
                    Triple(
                        uri,
                        copied,
                        if (copied.isFailure) queryName(app.contentResolver, uri) else null
                    )
                }
            }
            val added = results.mapNotNull { it.second.getOrNull() }
            // 复制失败必须让用户看见：静默丢附件时，用户会以为文件已随消息发出，
            // 而模型实际上什么都没收到。文件名用 DISPLAY_NAME 的原名，便于对上是哪个。
            val failed = results.filter { it.second.isFailure }
                .map { it.third ?: it.first.toString() }
            if (failed.isNotEmpty()) {
                failed.forEach { name ->
                    AppLog.info("chat", "附件复制失败：$name")
                }
                reportCopyFailed(failed)
            }
            if (added.isNotEmpty()) {
                updatePending { it + added }
            }
        }
    }

    fun removePendingAttachment(index: Int) {
        var removed: Attachment? = null
        updatePending { current ->
            if (index !in current.indices) return@updatePending current
            removed = current[index]
            current.toMutableList().apply { removeAt(index) }
        }
        val target = removed ?: return
        // 删文件是磁盘 IO：不能在主线程做（附件可能是几十 MB 的图片/音频）
        scope.launch(Dispatchers.IO) { runCatching { File(target.path).delete() } }
    }

    /**
     * 把超长用户文本落盘为应用私有目录中的文本文档附件（KIND_TEXT）。
     * 写盘失败返回 null，由调用方回退为原文本发送，绝不丢消息。
     */
    suspend fun createTextAttachment(content: String): Attachment? = withContext(Dispatchers.IO) {
        runCatching {
            val name = LongTextDocumentConverter.buildFileName(content, prefix = app.getString(R.string.chat_long_text_file_prefix))
            val mime = if (name.endsWith(".md")) "text/markdown" else "text/plain"
            val dir = File(app.filesDir, "attachments").apply { mkdirs() }
            val target = File(dir, "${UUID.randomUUID()}_$name")
            target.writeText(content, Charsets.UTF_8)
            Attachment(path = target.absolutePath, name = name, mime = mime, kind = Attachment.KIND_TEXT)
        }.onFailure {
            AppLog.info("chat", "长文本自动转文档写入失败：${it.message}")
        }.getOrNull()
    }

    /** 把选中的文件复制到应用私有目录，按 MIME/扩展名判定类型。 */
    private fun copyAttachment(app: Application, uri: Uri): Result<Attachment> = runCatching {
        val resolver = app.contentResolver
        val rawMime = resolver.getType(uri).orEmpty()
        val rawName = queryName(resolver, uri) ?: "attachment"
        val name = sanitizeAttachmentFileName(rawName)
        val (mime, kind) = classifyUserAttachment(rawMime, name)
        val dir = File(app.filesDir, "attachments").apply { mkdirs() }
        val target = File(dir, "${UUID.randomUUID()}_$name")
        val input = resolver.openInputStream(uri)
            ?: error("openInputStream returned null")
        try {
            input.use { source ->
                target.outputStream().use { output ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val n = source.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_ATTACHMENT_COPY_BYTES) {
                            error("附件超过单文件上限（${MAX_ATTACHMENT_COPY_BYTES / 1024 / 1024} MB）")
                        }
                        output.write(buf, 0, n)
                    }
                }
            }
        } catch (e: Throwable) {
            runCatching { target.delete() }
            throw e
        }
        Attachment(path = target.absolutePath, name = name, mime = mime, kind = kind)
    }

    private fun queryName(resolver: ContentResolver, uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) return@runCatching cursor.getString(index)
            }
        }
        uri.lastPathSegment
    }.getOrElse { uri.lastPathSegment }

    // 分类逻辑已抽为顶层纯函数 classifyUserAttachment，便于单测复用。

    /**
     * 把文本附件再复制一份到当前工作区 `.attachments/` 下。
     *
     * 为什么要多一份：filesDir 里的副本不在工作区，模型的 `read_file` 够不到；
     * 而注入给模型的正文有 60000 字符上限，超长原文只能靠工作区副本分段读全。
     * 文件名与 filesDir 副本完全一致（同一 UUID 前缀 + 原名），
     * 这样 AgentRunner 只需按文件名就能推出工作区路径，不必改附件 JSON 结构。
     *
     * 失败只记日志：这条链路是给模型的补充手段，不能拖垮发送本身。
     */
    suspend fun mirrorTextAttachmentsToWorkspace(
        attachments: List<Attachment>,
        workspaceOverride: Workspace? = null
    ) {
        val texts = attachments.filter { it.kind == Attachment.KIND_TEXT }
        if (texts.isEmpty()) return
        withContext(Dispatchers.IO) {
            val workspace = workspaceOverride ?: runCatching { workspaceProvider.current.value }.getOrNull()
                ?: return@withContext
            texts.forEach { attachment ->
                val source = File(attachment.path)
                val fileName = source.name
                if (!source.isFile || fileName.isBlank()) return@forEach
                if (source.length() > MAX_WORKSPACE_MIRROR_BYTES) {
                    AppLog.info("chat", "附件体积超过工作区镜像上限，跳过同步：$fileName (${source.length()} B)")
                    return@forEach
                }
                val target = "$ATTACHMENT_WORKSPACE_DIR/$fileName"
                com.mobileagent.util.runCatchingCancellable {
                    workspace.createDir(ATTACHMENT_WORKSPACE_DIR)
                    // 必须无条件覆盖写入：同名不同内容的文件（如更新后的日志）若跳过重写，
                    // 模型会按消息里的承诺读到过期副本（1.21.7 修复）。
                    workspace.writeBytes(target, source.readBytes())
                }.onFailure {
                    AppLog.info("chat", "附件工作区副本写入失败：$fileName ${it.message}")
                }
            }
        }
    }
}

/** 工作区附件镜像单文件上限（8 MB），防止超大长文本粘贴在 readBytes 时触发 OOM。 */
private const val MAX_WORKSPACE_MIRROR_BYTES = 8L * 1024L * 1024L
private const val MAX_ATTACHMENT_COPY_BYTES = 64L * 1024L * 1024L

internal fun sanitizeAttachmentFileName(raw: String): String {
    val base = raw.substringAfterLast('/').substringAfterLast('\\')
        .replace("..", "_")
        .replace(Regex("[\u0000-\u001f]"), "")
        .trim()
    return base.ifBlank { "attachment" }.take(120)
}

private val TEXT_ATTACHMENT_EXTS = setOf(
    "txt", "md", "markdown", "json", "csv", "log", "xml", "yml", "yaml",
    "kt", "kts", "java", "js", "ts", "py", "c", "cpp", "h", "rs", "go", "sh", "html", "css"
)

private val VIDEO_EXT_MIME = mapOf(
    "mp4" to "video/mp4",
    "m4v" to "video/mp4",
    "webm" to "video/webm",
    "mov" to "video/quicktime",
    "mkv" to "video/x-matroska",
    "avi" to "video/x-msvideo",
    "3gp" to "video/3gpp"
)

private val IMAGE_EXT_MIME = mapOf(
    "png" to "image/png",
    "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg",
    "gif" to "image/gif",
    "webp" to "image/webp",
    "bmp" to "image/bmp"
)

/**
 * 结合 ContentResolver MIME 与扩展名归类用户选取的附件：
 * 解决部分文件管理器选 MP4/图片时返回空或 application/octet-stream 导致无法走视频播放器的问题。
 */
internal fun classifyUserAttachment(rawMime: String, fileName: String): Pair<String, String> {
    val trimmedMime = rawMime.trim().lowercase(java.util.Locale.ROOT)
    val ext = fileName.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
    val effectiveMime = if (trimmedMime.isBlank() || trimmedMime == "application/octet-stream") {
        VIDEO_EXT_MIME[ext] ?: IMAGE_EXT_MIME[ext] ?: trimmedMime
    } else {
        trimmedMime
    }
    val kind = when {
        effectiveMime.startsWith("video/") || ext in VIDEO_EXT_MIME -> Attachment.KIND_VIDEO
        effectiveMime.startsWith("image/") || ext in IMAGE_EXT_MIME -> Attachment.KIND_IMAGE
        effectiveMime.startsWith("text/") || ext in TEXT_ATTACHMENT_EXTS -> Attachment.KIND_TEXT
        else -> Attachment.KIND_OTHER
    }
    return effectiveMime to kind
}
