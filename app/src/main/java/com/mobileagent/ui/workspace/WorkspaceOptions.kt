package com.mobileagent.ui.workspace

import com.mobileagent.data.workspace.LOCAL_WORKSPACE_BINDING_PREFIX
import com.mobileagent.model.LocalWorkspace
import com.mobileagent.model.StoredWorkspace

/** 工作区选择浮层的条目；[binding] 为「工作区绑定字符串」，提交与比较都用它。 */
data class WorkspaceOption(
    val name: String,
    val binding: String,
    /** 内置目录与本地工作区（App 私有目录）为 true；外部 SAF 目录为 false。 */
    val isLocal: Boolean
)

/** 内置目录在前，随后本地工作区、外部目录；[internalName] 为内置目录的显示名。 */
fun buildWorkspaceOptions(
    internalName: String,
    locals: List<LocalWorkspace>,
    externals: List<StoredWorkspace>
): List<WorkspaceOption> = buildList {
    add(WorkspaceOption(internalName, LOCAL_WORKSPACE_BINDING_PREFIX, isLocal = true))
    locals.forEach { add(WorkspaceOption(it.name, LOCAL_WORKSPACE_BINDING_PREFIX + it.id, isLocal = true)) }
    externals.forEach { add(WorkspaceOption(it.name, it.uri, isLocal = false)) }
}

/** 当前激活工作区对应的绑定字符串（外部优先，其次本地，兜底内置）。 */
fun activeWorkspaceBinding(activeUri: String, activeLocalId: String): String = when {
    activeUri.isNotBlank() -> activeUri
    activeLocalId.isNotBlank() -> LOCAL_WORKSPACE_BINDING_PREFIX + activeLocalId
    else -> LOCAL_WORKSPACE_BINDING_PREFIX
}
