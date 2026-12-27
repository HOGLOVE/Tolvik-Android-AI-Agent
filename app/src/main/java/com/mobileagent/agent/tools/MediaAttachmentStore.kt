package com.mobileagent.agent.tools

import com.mobileagent.data.workspace.Workspace
import java.io.File
import java.util.UUID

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
