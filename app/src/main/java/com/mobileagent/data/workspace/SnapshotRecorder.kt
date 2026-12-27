package com.mobileagent.data.workspace

import com.mobileagent.model.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 把「写盘前快照」接到工具上（1.19.3）。
 *
 * 三个写工具（write_file / edit_file / delete_file）在真正写盘前读一次旧内容、
 * 写完把 (before, after) 记进 [WorkspaceSnapshots]。抽成这层而不是各工具里各写一遍：
 * 快照口径必须一致，否则回滚会漏掉某一条路径的改动。
 */
class SnapshotRecorder(private val snapshots: WorkspaceSnapshots) {

    /**
     * 执行一次写操作并记录快照。
     *
     * [write] 返回工具的 [ToolResult]；只有成功时才落快照。
     *
     * 旧内容分三态（1.23.13）：
     * - 文本可如实读出 → 记 before；
     * - 确实不存在 → before=null，回滚语义是删除该文件（改动是新建出来的），符合用户直觉；
     * - 存在但**无法如实保存**（超过读取上限，或不是合法 UTF-8 的二进制）→ **不落快照**，
     *   并在结果末尾提示「不可回滚」。
     *
     * 之前把「读失败」和「不存在」压成同一个 null：覆盖一个超限文件后，回滚会把新写的文件当成
     * 「新建出来的」删掉；覆盖二进制文件则被有损解码成乱码，回滚时把乱码写回去。
     */
    suspend fun recordWrite(
        workspace: Workspace,
        path: String,
        toolName: String,
        write: suspend () -> ToolResult
    ): ToolResult {
        val state = withContext(Dispatchers.IO) { readBefore(workspace, path) }
        val result = write()
        // ToolResult 的成功标志字段是 isError（不是 ok）
        if (result.isError) return result
        if (state is BeforeState.Unrestorable) {
            return result.copy(text = result.text + UNRESTORABLE_NOTE)
        }
        val before = (state as? BeforeState.Text)?.content
        val after = withContext(Dispatchers.IO) { workspace.read(path).getOrNull() }
        snapshots.record(
            workspaceName = workspace.displayName,
            workspaceKey = workspace.workspaceKey,
            path = path,
            before = before,
            after = after,
            toolName = toolName
        )
        return result
    }

    private sealed interface BeforeState {
        /** 确实不存在。 */
        object Missing : BeforeState

        /** 能如实读出的文本。 */
        class Text(val content: String) : BeforeState

        /** 存在，但无法如实保存成快照。 */
        object Unrestorable : BeforeState
    }

    private fun readBefore(workspace: Workspace, path: String): BeforeState {
        val text = workspace.read(path).getOrNull()
        if (text != null) {
            // 工作区读文本是有损 UTF-8 解码：二进制 / 非 UTF-8 文件「读得出来」但已面目全非，
            // 回滚写回只会把乱码盖上去。含 U+FFFD 时才值得再核对一次原始字节（合法文本几乎不含）。
            return if (text.contains('\uFFFD') && !roundTripsAsUtf8(workspace, path, text)) {
                BeforeState.Unrestorable
            } else {
                BeforeState.Text(text)
            }
        }
        return if (existsInWorkspace(workspace, path)) BeforeState.Unrestorable else BeforeState.Missing
    }

    private fun roundTripsAsUtf8(workspace: Workspace, path: String, text: String): Boolean {
        val expected = text.toByteArray(Charsets.UTF_8)
        val bytes = workspace.readBytesCapped(path, expected.size.toLong()).getOrNull() ?: return false
        return bytes.contentEquals(expected)
    }

    /**
     * 读失败后区分「不存在」与「存在但读不了」：在父目录的 list 里找同名条目。
     * 只在读失败的分支才走到，内置与外部（SAF）工作区都实现了 [Workspace.list]。
     * 列不出父目录时保守按「存在」处理——代价只是这次没有快照，好过落一条「之前不存在」的错误快照。
     */
    private fun existsInWorkspace(workspace: Workspace, path: String): Boolean {
        val parts = path.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty()) return true
        val parent = parts.dropLast(1).joinToString("/")
        val entries = workspace.list(parent).getOrNull() ?: return true
        return entries.any { it.name == parts.last() }
    }

    /**
     * 回滚一条快照：把文件恢复成改动前的内容。
     *
     * 三条分支：
     * - before == null（改之前不存在）→ 删掉文件（改动是新建出来的）；
     * - after == null（改动是删除）→ 重建原内容；
     * - 其余 → 覆盖回原内容。
     */
    suspend fun rollback(workspace: Workspace, entry: WorkspaceSnapshots.Entry): Result<Unit> {
        val mismatched = if (entry.workspaceKey.isNotBlank() && workspace.workspaceKey.isNotBlank()) {
            workspace.workspaceKey != entry.workspaceKey
        } else {
            entry.workspaceName.isNotBlank() && workspace.displayName != entry.workspaceName
        }
        if (mismatched) {
            return Result.failure(
                IllegalStateException("当前工作区（${workspace.displayName}）与快照所属工作区（${entry.workspaceName}）不一致，已取消回滚")
            )
        }
        val result = withContext(Dispatchers.IO) {
            runCatching {
                if (entry.before == null) {
                    workspace.delete(entry.path).getOrThrow()
                } else {
                    workspace.write(entry.path, entry.before).getOrThrow()
                }
            }
        }
        result.onSuccess { snapshots.drop(entry.id) }
        return result
    }

    /** 未使用参数占位：避免 IDE 报未用（保持后续扩展一致）。 */
    @Suppress("unused")
    private fun placeholder() = Unit

    /** 快照目录（App 私有）。不属于工作区，AI 的 list_files 看不到它。 */    companion object {
        fun dirOf(filesDir: File): File = File(filesDir, "workspace-snapshots")

        /** 无法如实保存快照时追加到工具结果末尾（模型与用户都能看到）。 */
        const val UNRESTORABLE_NOTE =
            "\n（注意：该文件的原内容无法如实保存为快照——文件过大或不是 UTF-8 文本——本次改动不可回滚。）"
    }
}
