package com.mobileagent.agent.tools

import com.mobileagent.data.workspace.Workspace
import com.mobileagent.data.workspace.WorkspaceReadLimit
import com.mobileagent.data.workspace.checkReadSize
import java.io.File
import java.util.UUID

/** 流式解析后的会话附件信息（绝对路径 + 文件字节数）。 */
internal data class ResolvedChatAttachment(
    val path: String,
    val sizeBytes: Long
)

/**
 * 为生图 / 生视频产物解析可供聊天气泡直接渲染与 FileProvider 分享的本地文件路径。
 *
 * - 当工作区为应用内部目录（`filesDir/workspace`、`filesDir/workspaces`、`filesDir/attachments`）
 *   且文件可读时，直接复用工作区原文件，不额外复制；
 * - 当工作区为 SAF 外部目录（`localPath == null` 或位于外部存储，Android Scoped Storage
 *   无法直读且不在 FileProvider / 附件白名单内）时，将字节同步写入 `filesDir/attachments/`
 *   作为会话预览副本，生命周期由 `AttachmentCleaner` 按消息引用自动回收。
 */
internal fun resolveChatMediaAttachmentPath(
    workspace: Workspace,
    relativePath: String,
    bytes: ByteArray,
    attachmentsDir: File?
): String? {
    val local = workspace.localPath(relativePath)
    if (attachmentsDir == null) return local

    val filesRoot = runCatching { attachmentsDir.parentFile?.canonicalFile }.getOrNull()
    if (!local.isNullOrBlank() && filesRoot != null) {
        val allowedRoots = listOf(
            File(filesRoot, "attachments"),
            File(filesRoot, "workspace"),
            File(filesRoot, "workspaces")
        ).mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
        val target = runCatching { File(local).canonicalFile }.getOrNull()
        val inAllowedInternalRoot = target != null && target.isFile && allowedRoots.any { root ->
            val prefix = root.path.trimEnd(File.separatorChar) + File.separatorChar
            target.path == root.path || target.path.startsWith(prefix)
        }
        if (inAllowedInternalRoot) {
            return target!!.absolutePath
        }
    }

    return runCatching {
        if (!attachmentsDir.exists()) attachmentsDir.mkdirs()
        val rawName = relativePath.substringAfterLast('/').substringAfterLast('\\')
            .ifBlank { "media.bin" }
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val copy = File(attachmentsDir, "${UUID.randomUUID()}_$rawName")
        copy.writeBytes(bytes)
        copy.absolutePath
    }.getOrNull() ?: local
}

/**
 * 为工作区已有文件（视频/图片/文档等）流式解析可供聊天气泡展示与播放的本地文件路径：
 * - 若工作区位于应用内部允许目录（`filesDir/workspace`、`filesDir/workspaces`、`filesDir/attachments`）
 *   且文件存在可读，则零拷贝直接返回原路径；
 * - 若为 SAF 外部目录或外部路径，则通过 [Workspace.copyTo] 流式复制到 `filesDir/attachments/`，
 *   避免大视频读入堆内存引发 OOM，生命周期由 `AttachmentCleaner` 自动回收。
 */
internal fun resolveChatMediaAttachmentFile(
    workspace: Workspace,
    relativePath: String,
    attachmentsDir: File?,
    maxBytes: Long = WorkspaceReadLimit.MAX_STREAM_COPY_BYTES
): Result<ResolvedChatAttachment> {
    val effectiveMax = maxBytes.coerceIn(1L, WorkspaceReadLimit.MAX_STREAM_COPY_BYTES)
    val local = workspace.localPath(relativePath)
    val filesRoot = runCatching { attachmentsDir?.parentFile?.canonicalFile }.getOrNull()
    if (!local.isNullOrBlank()) {
        val target = runCatching { File(local).canonicalFile }.getOrNull()
        if (target != null && target.isFile) {
            val inAllowedInternalRoot = filesRoot == null || listOf(
                File(filesRoot, "attachments"),
                File(filesRoot, "workspace"),
                File(filesRoot, "workspaces")
            ).mapNotNull { runCatching { it.canonicalFile }.getOrNull() }.any { root ->
                val prefix = root.path.trimEnd(File.separatorChar) + File.separatorChar
                target.path == root.path || target.path.startsWith(prefix)
            }
            if (inAllowedInternalRoot) {
            val size = target.length()
            checkReadSize(relativePath, size, effectiveMax)?.let { return Result.failure(IllegalStateException(it)) }
                return Result.success(ResolvedChatAttachment(target.absolutePath, size))
            }
        }
    }

    val dir = attachmentsDir
        ?: return Result.failure(IllegalStateException("附件目录不可用，无法导出工作区文件：$relativePath"))
    if (!dir.exists() && !dir.mkdirs()) {
        return Result.failure(IllegalStateException("创建附件目录失败"))
    }
    val rawName = relativePath.substringAfterLast('/').substringAfterLast('\\')
        .ifBlank { "attachment.bin" }
        .replace(Regex("[^A-Za-z0-9._-]"), "_")
    val copy = File(dir, "${UUID.randomUUID()}_$rawName")
    return workspace.copyTo(relativePath, copy, effectiveMax).map { copiedBytes ->
        ResolvedChatAttachment(copy.absolutePath, copiedBytes)
    }.onFailure {
        runCatching { if (copy.exists()) copy.delete() }
    }
}
