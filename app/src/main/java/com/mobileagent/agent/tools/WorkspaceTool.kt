package com.mobileagent.agent.tools

import com.mobileagent.agent.currentForRun
import com.mobileagent.agent.currentRunScope
import com.mobileagent.agent.currentRunWorkspace

import com.mobileagent.agent.AgentTool
import com.mobileagent.agent.stringArg
import com.mobileagent.data.prefs.*
import com.mobileagent.data.workspace.WorkspaceProvider
import com.mobileagent.data.workspace.WorkspaceSnapshots
import com.mobileagent.model.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 让 AI 管理文件工作区（1.23.40）。
 *
 * 能力边界：
 * - 本地工作区（App 私有目录）可完整 CRUD + 切换——目录由宿主创建，不需要系统授权；
 * - SAF 工作区**不能由对话新增**：必须用户在系统文件选择器里授权一个目录，
 *   模型无法伪造这个授权，强行写 URI 只会得到一个永远打不开的条目。因此新增 SAF 工作区
 *   只返回「去设置页选择目录」的指引；已授权条目的移除与切换仍可对话完成。
 */
class WorkspaceTool(
    private val provider: WorkspaceProvider,
    private val settingsStore: SettingsStore,
    /** 确认卡文案；默认中文兜底，应用内装配传 [AndroidPreviewStrings]。 */
    private val strings: PreviewStrings = DefaultPreviewStrings,
    /** 写盘快照库（可选；未注入时 snapshots/rollback 返回提示）。 */
    private val snapshots: WorkspaceSnapshots? = null
) : AgentTool {

    override val name = "workspace"
    override val description =
        "管理文件工作区：list 列出、local_create 新建本地工作区、local_rename 改名、" +
            "local_delete 删除（含文件，不可恢复，需确认）、local_orphans 列出孤儿目录（目录还在但已不在列表里的残留）、" +
            "local_purge 删除孤儿目录（需确认）、switch 切换当前工作区、" +
            "saf_remove 移除已授权的 SAF 工作区、snapshots 列出写盘快照、rollback 回滚指定快照（需确认）。" +
            "新增 SAF 工作区必须用户在设置页选择目录授权，工具不能代办。"

    override val requiredArgs = listOf("action")

    override val confirmPerCall: Boolean get() = true

    override fun properties(): JsonObject = kotlinx.serialization.json.buildJsonObject {
        putJsonObject("action") {
            put("type", "string")
            put("description", "list / local_create / local_rename / local_delete / local_orphans / local_purge / switch / saf_remove / snapshots / rollback")
        }
        putJsonObject("name") {
            put("type", "string")
            put("description", "local_create：新工作区名字；local_rename：新名字")
        }
        putJsonObject("id") {
            put("type", "string")
            put("description", "local_rename / local_delete / switch（本地）：本地工作区 id")
        }
        putJsonObject("uri") {
            put("type", "string")
            put("description", "switch（SAF）/ saf_remove：工作区 URI")
        }
        putJsonObject("dir") {
            put("type", "string")
            put("description", "local_purge：孤儿目录名（先用 local_orphans 查看）")
        }
    }

    override suspend fun needsConfirmation(args: JsonObject): Boolean {
        return when (args.stringArg("action")) {
            "local_delete" -> {
                val id = args.stringArg("id").trim()
                if (id.isEmpty()) return false
                settingsStore.settings.first().localWorkspaces.any { it.id == id }
            }
            "rollback" -> {
                val snapId = args.stringArg("id").trim().toLongOrNull() ?: return false
                snapshots?.find(snapId) != null
            }
            "local_purge" -> args.stringArg("dir").trim().isNotEmpty()
            else -> false
        }
    }

    override suspend fun preview(args: JsonObject): String? {
        return when (args.stringArg("action")) {
            "local_delete" -> {
                val id = args.stringArg("id").trim()
                val s = settingsStore.settings.first()
                val target = s.localWorkspaces.firstOrNull { it.id == id } ?: return strings.workspaceDeleteNotFound(id)
                strings.workspaceDeleteConfirm(target.name)
            }
            "rollback" -> {
                val snapId = args.stringArg("id").trim().toLongOrNull() ?: return null
                val entry = snapshots?.find(snapId) ?: return null
                entry.diff().takeIf { it.isNotBlank() } ?: "回滚快照 #$snapId：${entry.path}"
            }
            "local_purge" -> {
                val dir = args.stringArg("dir").trim()
                if (dir.isEmpty()) return null
                if (dir in provider.orphanLocalDirs()) strings.workspacePurgeOrphanConfirm(dir)
                else strings.workspacePurgeOrphanNotFound(dir)
            }
            else -> null
        }
    }

    override suspend fun invoke(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        when (val action = args.stringArg("action", "list")) {
            "list" -> listAll()
            "local_create" -> createLocal(args)
            "local_rename" -> renameLocal(args)
            "local_delete" -> deleteLocal(args)
            "local_orphans" -> listOrphans()
            "local_purge" -> purgeOrphan(args)
            "switch" -> switchTo(args)
            "saf_remove" -> removeSaf(args)
            "snapshots" -> listSnapshots()
            "rollback" -> rollbackSnapshot(args)
            else -> ToolResult.error(
                "未知 action: $action（可用 list / local_create / local_rename / local_delete / local_orphans / local_purge / switch / saf_remove / snapshots / rollback）"
            )
        }
    }

    private suspend fun listAll(): ToolResult {
        val s = settingsStore.settings.first()
        val internal = s.activeWorkspaceUri.isBlank() && s.activeLocalWorkspaceId.isBlank()
        val runWs = currentRunWorkspace()
        val globalWs = provider.current()
        return ToolResult.ok(buildString {
            if (runWs != null && runWs.workspaceKey != globalWs.workspaceKey) {
                append("本轮任务锁定工作区：${runWs.displayName}\n")
                append("全局默认工作区：")
            } else {
                append("当前：")
            }
            when {
                internal -> append("内置（App 私有）\n")
                s.activeLocalWorkspaceId.isNotBlank() -> {
                    val name = s.localWorkspaces.firstOrNull { it.id == s.activeLocalWorkspaceId }?.name ?: "?"
                    append("本地「$name」(id=${s.activeLocalWorkspaceId})\n")
                }
                else -> {
                    val name = s.workspaces.firstOrNull { it.uri == s.activeWorkspaceUri }?.name ?: "?"
                    append("SAF「$name」(${s.activeWorkspaceUri})\n")
                }
            }
            append("本地工作区：\n")
            if (s.localWorkspaces.isEmpty()) {
                append("  (无)\n")
            } else {
                s.localWorkspaces.forEach { w ->
                    val mark = if (w.id == s.activeLocalWorkspaceId) " ←当前" else ""
                    append("  [${w.id}] ${w.name}（目录 ${w.dirName}）$mark\n")
                }
            }
            append("SAF 工作区：\n")
            if (s.workspaces.isEmpty()) {
                append("  (无)\n")
            } else {
                s.workspaces.forEach { w ->
                    val mark = if (w.uri == s.activeWorkspaceUri) " ←当前" else ""
                    append("  ${w.name}：${w.uri}$mark\n")
                }
            }
            append("内置工作区：id 为空，switch 传 id=\"builtin\" 可切回。")
        })
    }

    private suspend fun createLocal(args: JsonObject): ToolResult {
        val name = args.stringArg("name").trim()
        if (name.isEmpty()) return ToolResult.error("local_create 需要 name")
        return provider.addLocal(name).fold(
            onSuccess = { createdName ->
                currentRunScope()?.updateWorkspace(provider.current())
                ToolResult.ok("已创建本地工作区「$createdName」")
            },
            onFailure = { ToolResult.error("创建失败：${it.message ?: "未知错误"}") }
        )
    }

    private suspend fun renameLocal(args: JsonObject): ToolResult {
        val id = args.stringArg("id").trim()
        val name = args.stringArg("name").trim()
        if (id.isEmpty()) return ToolResult.error("local_rename 需要 id")
        if (name.isEmpty()) return ToolResult.error("local_rename 需要 name")
        return provider.renameLocal(id, name).fold(
            onSuccess = { ToolResult.ok("已把本地工作区 $id 改名为「$name」") },
            onFailure = { ToolResult.error("改名失败：${it.message ?: "未知错误"}") }
        )
    }

    private suspend fun deleteLocal(args: JsonObject): ToolResult {
        val id = args.stringArg("id").trim()
        if (id.isEmpty()) return ToolResult.error("local_delete 需要 id")
        val name = settingsStore.settings.first().localWorkspaces.firstOrNull { it.id == id }?.name ?: id
        return provider.deleteLocal(id, deleteFiles = true).fold(
            onSuccess = { ToolResult.ok("已删除本地工作区「$name」(id=$id) 及其文件") },
            onFailure = { ToolResult.error("删除失败：${it.message ?: "未知错误"}") }
        )
    }

    private suspend fun listOrphans(): ToolResult {
        val orphans = provider.orphanLocalDirs()
        if (orphans.isEmpty()) return ToolResult.ok("(没有孤儿目录)")
        return ToolResult.ok(buildString {
            append("孤儿目录（目录还在但不在工作区列表里）：\n")
            orphans.forEach { append("  $it\n") }
            append("用 local_purge（dir=...）删除。")
        })
    }

    private suspend fun purgeOrphan(args: JsonObject): ToolResult {
        val dir = args.stringArg("dir").trim()
        if (dir.isEmpty()) return ToolResult.error("local_purge 需要 dir（先用 local_orphans 查看）")
        return provider.purgeOrphanLocalDir(dir).fold(
            onSuccess = { ToolResult.ok("已删除孤儿目录 $dir") },
            onFailure = { ToolResult.error("删除失败：${it.message ?: "未知错误"}") }
        )
    }

    private suspend fun switchTo(args: JsonObject): ToolResult {
        val id = args.stringArg("id").trim()
        val uri = args.stringArg("uri").trim()
        if (id.isEmpty() && uri.isEmpty()) return ToolResult.error("switch 需要 id（本地）或 uri（SAF）")
        return if (id.isNotEmpty()) {
            if (id == "builtin" || id == "-1") {
                val switched = provider.activateLocalNow("")
                currentRunScope()?.updateWorkspace(switched)
                return ToolResult.ok("已切回内置工作区")
            }
            val exists = settingsStore.settings.first().localWorkspaces.any { it.id == id }
            if (!exists) return ToolResult.error("未找到本地工作区 id=$id（用 list 查看）")
            val switched = provider.activateLocalNow(id)
            currentRunScope()?.updateWorkspace(switched)
            val name = settingsStore.settings.first().localWorkspaces.firstOrNull { it.id == id }?.name ?: id
            ToolResult.ok("已切换到本地工作区「$name」(id=$id)")
        } else {
            val exists = settingsStore.settings.first().workspaces.any { it.uri == uri }
            if (!exists) {
                return ToolResult.error(
                    "该 SAF 工作区未授权：$uri。新增 SAF 工作区必须由用户在「设置 → 工作区」里" +
                        "通过系统文件选择器授权目录，工具无法代办。"
                )
            }
            val switched = provider.activateNow(uri)
            currentRunScope()?.updateWorkspace(switched)
            val name = settingsStore.settings.first().workspaces.firstOrNull { it.uri == uri }?.name ?: uri
            ToolResult.ok("已切换到 SAF 工作区「$name」")
        }
    }

    private suspend fun removeSaf(args: JsonObject): ToolResult {
        val uri = args.stringArg("uri").trim()
        if (uri.isEmpty()) return ToolResult.error("saf_remove 需要 uri")
        val name = settingsStore.settings.first().workspaces.firstOrNull { it.uri == uri }?.name ?: uri
        provider.remove(uri)
        return ToolResult.ok("已移除 SAF 工作区「$name」的记录（不会删除磁盘上的文件）")
    }

    private suspend fun listSnapshots(): ToolResult {
        val store = snapshots ?: return ToolResult.error("当前环境未启用工作区快照")
        val entries = store.list()
        if (entries.isEmpty()) return ToolResult.ok("(暂无写盘快照)")
        val text = entries.take(30).joinToString("\n") { e ->
            "#${e.id}  ${e.toolName}  ${e.path}"
        }
        val more = if (entries.size > 30) "\n...(共 ${entries.size} 条)" else ""
        return ToolResult.ok(text + more)
    }

    private suspend fun rollbackSnapshot(args: JsonObject): ToolResult {
        val store = snapshots ?: return ToolResult.error("当前环境未启用工作区快照")
        val snapId = args.stringArg("id").trim().toLongOrNull()
            ?: return ToolResult.error("rollback 需要数字 id（先调 action=snapshots 查看）")
        val outcome = store.restore(provider.currentForRun(), snapId)
        return ToolResult.ok("已执行快照 #$snapId 回滚：$outcome")
    }
}
