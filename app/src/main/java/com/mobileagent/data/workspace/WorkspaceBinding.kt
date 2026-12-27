package com.mobileagent.data.workspace

import com.mobileagent.model.LocalWorkspace

/**
 * 工作区绑定字符串（纯字符串约定，向后兼容，不依赖 Android）：
 * 空串与 `local:` 都表示内置目录；`local:<id>` 表示本地工作区；
 * 其它值（`content://…` 等）沿用旧语义，指向外部 SAF 目录。
 */

/** 本地工作区绑定的前缀；id 为空即 `local:`，表示内置目录。 */
const val LOCAL_WORKSPACE_BINDING_PREFIX = "local:"

/** [parseWorkspaceBinding] 的解析结果。 */
sealed interface WorkspaceBinding {
    /** 内置目录（空串或 `local:`）。 */
    data object Internal : WorkspaceBinding

    /** 本地工作区，[id] 非空；是否存在由 [resolveLocalWorkspaceBinding] 判断。 */
    data class Local(val id: String) : WorkspaceBinding

    /** 外部 SAF 目录等其它取值。 */
    data class External(val uri: String) : WorkspaceBinding
}

/** 解析绑定字符串；只做格式分类，不校验本地工作区是否存在。 */
fun parseWorkspaceBinding(value: String): WorkspaceBinding = when {
    value.isBlank() -> WorkspaceBinding.Internal
    value.startsWith(LOCAL_WORKSPACE_BINDING_PREFIX) -> {
        val id = value.removePrefix(LOCAL_WORKSPACE_BINDING_PREFIX)
        if (id.isBlank()) WorkspaceBinding.Internal else WorkspaceBinding.Local(id)
    }

    else -> WorkspaceBinding.External(value)
}

/** 规范化为统一写法：内置目录 -> `local:`；本地 -> `local:<id>`；外部原样。 */
fun canonicalWorkspaceBinding(value: String): String = when (val binding = parseWorkspaceBinding(value)) {
    WorkspaceBinding.Internal -> LOCAL_WORKSPACE_BINDING_PREFIX
    is WorkspaceBinding.Local -> LOCAL_WORKSPACE_BINDING_PREFIX + binding.id
    is WorkspaceBinding.External -> binding.uri
}

/** 解析绑定字符串对应的本地工作区条目；内置目录、外部目录、未知/已删除的 id 一律返回 null。 */
fun resolveLocalWorkspaceBinding(value: String, locals: List<LocalWorkspace>): LocalWorkspace? =
    (parseWorkspaceBinding(value) as? WorkspaceBinding.Local)
        ?.let { binding -> locals.firstOrNull { it.id == binding.id } }
