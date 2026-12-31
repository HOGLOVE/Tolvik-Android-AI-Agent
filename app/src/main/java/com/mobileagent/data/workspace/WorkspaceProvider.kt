package com.mobileagent.data.workspace

import android.content.Context
import android.net.Uri
import com.mobileagent.R
import com.mobileagent.data.prefs.*
import com.mobileagent.model.LocalWorkspace
import com.mobileagent.model.StoredWorkspace
import com.mobileagent.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 管理多个工作区：内置目录与用户创建的本地目录都在 App 私有存储内，
 * 外部目录基于 SAF。三者共用一份「当前激活」状态，工具层每次调用通过 current() 取。
 */
class WorkspaceProvider(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val internalRoot: File
) {

    val internalWorkspace = InternalWorkspace(internalRoot)

    /**
     * 本地工作区容器：与内置目录同级（App 私有 filesDir 下）。
     * 与 filesDir 里的其它内容（plugins/linux/…）隔离，删除操作不可能越出这里。
     */
    private val localRoot: File =
        File(internalRoot.parentFile ?: context.filesDir, "workspaces").apply { mkdirs() }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val localMutex = Mutex()

    /** 内置目录 + 已添加的外部目录。 */
    private val _entries = MutableStateFlow<List<StoredWorkspace>>(emptyList())
    val entries: StateFlow<List<StoredWorkspace>> = _entries.asStateFlow()

    /** 用户创建的本地工作区（不含内置目录，内置目录用 id="" 表示）。 */
    private val _localWorkspaces = MutableStateFlow<List<LocalWorkspace>>(emptyList())
    val localWorkspaces: StateFlow<List<LocalWorkspace>> = _localWorkspaces.asStateFlow()

    private val _current = MutableStateFlow<Workspace>(internalWorkspace)
    val current: StateFlow<Workspace> = _current.asStateFlow()

    /** 当前激活的外部目录 uri；空字符串表示未使用外部目录。 */
    private val _activeUri = MutableStateFlow("")
    val activeUri: StateFlow<String> = _activeUri.asStateFlow()

    /** 当前激活的本地工作区 id；空字符串表示内置目录（仅在 [activeUri] 为空时有意义）。 */
    private val _activeLocalId = MutableStateFlow("")
    val activeLocalId: StateFlow<String> = _activeLocalId.asStateFlow()

    /** 初始快照加载完成门闩：阻止启动期早到的增删把空列表写回 DataStore 覆写既有工作区。 */
    private val initReady = kotlinx.coroutines.CompletableDeferred<Unit>()
    private val externalMutex = kotlinx.coroutines.sync.Mutex()
    /** 串行化工作区激活状态变更与 DataStore 持久化，避免并发切换把外/本地两个键交错写坏。 */
    private val activationMutex = Mutex()

    init {
        scope.launch {
            try {
                val saved = settingsStore.settings.first()
                _entries.value = saved.workspaces
                _localWorkspaces.value = saved.localWorkspaces

                val activeUri = saved.activeWorkspaceUri
                if (activeUri.isNotBlank()) {
                    val workspace = buildExternal(activeUri)
                    if (workspace != null) {
                        _current.value = workspace
                        _activeUri.value = activeUri
                        return@launch
                    }
                }

                // 外部目录未设置或已失效：沿用上次的本地选择，缺省回内置目录
                val savedLocal = saved.localWorkspaces.firstOrNull {
                    it.id.isNotBlank() && it.id == saved.activeLocalWorkspaceId
                }
                if (savedLocal != null) {
                    val workspace = buildLocal(savedLocal)
                    if (workspace != null) {
                        _current.value = workspace
                        _activeLocalId.value = savedLocal.id
                    }
                }
            } finally {
                initReady.complete(Unit)
            }
        }
    }

    fun current(): Workspace = _current.value

    /** 内置目录是否正在使用（外部目录或其它本地工作区激活时为 false）。 */
    fun isInternalActive(): Boolean = _activeUri.value.isBlank() && _activeLocalId.value.isBlank()

    /** 添加外部目录并立即激活。SAF 查询是跨进程调用，整段放到 IO 协程里（主线程会 ANR）。 */
    fun addExternal(uri: Uri) {
        scope.launch {
            initReady.await()
            val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, flags)
            }

            val uriString = uri.toString()
            val name = SafWorkspace(context, uri).displayName

            externalMutex.withLock {
                val updated = _entries.value.filterNot { it.uri == uriString } +
                    StoredWorkspace(uri = uriString, name = name)
                _entries.value = updated
                settingsStore.setWorkspaces(updated)
                activateNow(uriString)
            }
        }
    }

    /**
     * 切换工作区（接受「工作区绑定字符串」）：外部 uri、`local:<id>` 或空串（内置目录）。
     * 外部目录不可用时回退内置；绑定的本地工作区已被删除时保持当前激活工作区不变。
     */
    fun activate(binding: String) {
        scope.launch { activateBindingNow(binding) }
    }

    /**
     * 把「工作区绑定字符串」解析为 Workspace 实现：
     * 空串 / `local:` → 内置目录；`local:<id>` → 本地工作区（未知/已删除返回 null）；
     * 其它（`content://…`）→ 外部目录（授权失效返回 null）。
     * 外部目录分支会做 SAF 跨进程查询，需在 IO 线程调用。
     */
    fun workspaceForBinding(value: String): Workspace? = when (val binding = parseWorkspaceBinding(value)) {
        WorkspaceBinding.Internal -> internalWorkspace
        is WorkspaceBinding.Local -> resolveLocalWorkspaceBinding(value, _localWorkspaces.value)?.let { buildLocal(it) }
        is WorkspaceBinding.External -> buildExternal(binding.uri)
    }

    /** 切换本地工作区；id 为空表示内置目录。 */
    fun activateLocal(id: String) {
        scope.launch { activateLocalNow(id) }
    }

    /** 创建本地工作区并立即激活；名称留空时自动生成。返回最终使用的名称。 */
    suspend fun addLocal(name: String): Result<String> = withContext(Dispatchers.IO) {
        initReady.await()
        localMutex.withLock {
            val existing = _localWorkspaces.value
            runCatchingCancellable {
                val existingNames = existing.map { it.name } + builtinName()
                val finalName = if (name.isBlank()) autoLocalName(existingNames) else name
                val normalized = validateLocalWorkspaceName(finalName, existingNames).getOrThrow()

                val id = generateLocalWorkspaceId()
                val dirName = uniqueLocalDirName(
                    localWorkspaceDirName(id),
                    localRoot.list()?.toList().orEmpty()
                )
                val dir = localDirUnder(localRoot, dirName)
                if (dir.exists()) error("目录已存在: $dirName")
                if (!dir.mkdirs()) error("创建目录失败: $dirName")

                val entry = LocalWorkspace(id = id, name = normalized, dirName = dirName)
                val updated = existing + entry
                settingsStore.setLocalWorkspaces(updated)
                _localWorkspaces.value = updated
                activateLocalNow(id)
                normalized
            }
        }
    }

    /** 重命名本地工作区（只改显示名，目录名不变）。返回校验后的新名称。 */
    suspend fun renameLocal(id: String, newName: String): Result<String> =
        withContext(Dispatchers.IO) {
            initReady.await()
            localMutex.withLock {
                val existing = _localWorkspaces.value
                val index = existing.indexOfFirst { it.id == id }
                if (index < 0) return@withLock Result.failure(IllegalArgumentException("工作区不存在"))
                runCatchingCancellable {
                    val others = existing.filterNot { it.id == id }.map { it.name } + builtinName()
                    val normalized = validateLocalWorkspaceName(newName, others).getOrThrow()
                    val updated = existing.toMutableList().apply {
                        set(index, existing[index].copy(name = normalized))
                    }
                    settingsStore.setLocalWorkspaces(updated)
                    _localWorkspaces.value = updated
                    activationMutex.withLock {
                        if (_activeUri.value.isBlank() && _activeLocalId.value == id) {
                            buildLocal(updated[index])?.let { _current.value = it }
                        }
                    }
                    normalized
                }
            }
        }

    /**
     * 删除本地工作区（从列表移除）；[deleteFiles] 为 true 时同时删除目录内容
     * （严格校验目录位于本地工作区根内，见 [localDirUnder]）。
     * 当前激活的条目被删时自动切回内置目录。
     */
    suspend fun deleteLocal(id: String, deleteFiles: Boolean): Result<Unit> =
        withContext(Dispatchers.IO) {
            initReady.await()
            localMutex.withLock {
                val existing = _localWorkspaces.value
                val entry = existing.firstOrNull { it.id == id }
                    ?: return@withLock Result.failure(IllegalArgumentException("工作区不存在"))
                runCatchingCancellable {
                    val updated = existing.filterNot { it.id == id }
                    settingsStore.setLocalWorkspaces(updated)
                    _localWorkspaces.value = updated
                    activationMutex.withLock {
                        if (_activeUri.value.isBlank() && _activeLocalId.value == id) {
                            activateBuiltinLocked()
                        }
                    }
                    if (deleteFiles) {
                        deleteLocalDirUnder(localRoot, entry.dirName).getOrThrow()
                    }
                }
            }
        }

    /**
     * 孤儿目录：`localRoot` 下 `ws_*` 且不属于任何已注册本地工作区的目录名。
     *
     * 注册表取 settingsStore 的持久化列表（不能用 `_localWorkspaces.value`：启动早期它还是空的，
     * 会把全部已注册目录误判成孤儿）。
     */
    suspend fun orphanLocalDirs(): List<String> = withContext(Dispatchers.IO) {
        initReady.await()
        localMutex.withLock {
            val registered = settingsStore.settings.first().localWorkspaces.map { it.dirName }
            orphanLocalDirNames(localRoot, registered)
        }
    }

    /** 删除一个孤儿目录：校验前缀 + 仍未注册后，严格在 [localRoot] 内递归删除。 */
    suspend fun purgeOrphanLocalDir(dirName: String): Result<Unit> = withContext(Dispatchers.IO) {
        initReady.await()
        localMutex.withLock {
            val registered = settingsStore.settings.first().localWorkspaces.map { it.dirName }
            runCatchingCancellable {
                validateOrphanLocalDirName(dirName, registered).getOrThrow()
                deleteLocalDirUnder(localRoot, dirName).getOrThrow()
            }
        }
    }

    private suspend fun activateBindingNow(binding: String) {
        initReady.await()
        activationMutex.withLock {
            when (val parsed = parseWorkspaceBinding(binding)) {
                WorkspaceBinding.Internal -> activateBuiltinLocked()
                is WorkspaceBinding.External -> activateExternalLocked(parsed.uri)
                is WorkspaceBinding.Local -> {
                    val entry = resolveLocalWorkspaceBinding(binding, _localWorkspaces.value)
                    val workspace = entry?.let { buildLocal(it) }
                    if (entry != null && workspace != null) applyLocalActivationLocked(entry, workspace)
                    // 绑定的本地工作区已被删除：保持当前激活工作区不变（不崩溃、不静默切走）
                }
            }
        }
    }

    internal suspend fun activateNow(uriString: String): Workspace {
        initReady.await()
        return activationMutex.withLock {
            activateExternalLocked(uriString)
        }
    }

    private suspend fun activateExternalLocked(uriString: String): Workspace {
        val workspace = buildExternal(uriString)
        if (workspace == null) {
            activateBuiltinLocked()
            return internalWorkspace
        }

        _current.value = workspace
        _activeUri.value = uriString
        _activeLocalId.value = ""
        settingsStore.setActiveWorkspace(uriString)
        settingsStore.setActiveLocalWorkspaceId("")
        return workspace
    }

    internal suspend fun activateLocalNow(id: String): Workspace {
        initReady.await()
        return activationMutex.withLock {
            if (id.isBlank()) {
                activateBuiltinLocked()
                return@withLock internalWorkspace
            }

            val entry = _localWorkspaces.value.firstOrNull { it.id == id }
            val workspace = entry?.let { buildLocal(it) }
            if (entry == null || workspace == null) {
                activateBuiltinLocked()
                return@withLock internalWorkspace
            }

            applyLocalActivationLocked(entry, workspace)
            workspace
        }
    }

    /** 写入本地工作区激活状态并持久化；调用方必须持有 [activationMutex]。 */
    private suspend fun applyLocalActivationLocked(entry: LocalWorkspace, workspace: Workspace) {
        _current.value = workspace
        _activeUri.value = ""
        _activeLocalId.value = entry.id
        settingsStore.setActiveWorkspace("")
        settingsStore.setActiveLocalWorkspaceId(entry.id)
    }

    private suspend fun activateBuiltin() {
        activationMutex.withLock {
            activateBuiltinLocked()
        }
    }

    private suspend fun activateBuiltinLocked() {
        _current.value = internalWorkspace
        _activeUri.value = ""
        _activeLocalId.value = ""
        settingsStore.setActiveWorkspace("")
        settingsStore.setActiveLocalWorkspaceId("")
    }

    /** 移除一个外部工作区；若它正被使用则回退到内置目录。 */
    fun remove(uriString: String) {
        scope.launch {
            initReady.await()
            externalMutex.withLock {
                val updated = _entries.value.filterNot { it.uri == uriString }
                _entries.value = updated
                settingsStore.setWorkspaces(updated)
            }
            activationMutex.withLock {
                if (_activeUri.value == uriString) {
                    activateBuiltinLocked()
                }
            }
        }
    }

    private fun buildExternal(uriString: String): Workspace? = runCatching {
        val workspace = SafWorkspace(context, Uri.parse(uriString))
        // 授权失效时列表会失败，借此判定目录是否仍可用
        if (workspace.list("").isSuccess) workspace else null
    }.getOrNull()

    /** 构造本地工作区；目录名异常（偏好被篡改）时返回 null。 */
    private fun buildLocal(entry: LocalWorkspace): Workspace? = runCatching {
        InternalWorkspace(localDirUnder(localRoot, entry.dirName), entry.name)
    }.getOrNull()

    private fun builtinName(): String = context.getString(R.string.workspace_picker_internal)

    /** 生成不与现有名称冲突的默认名（从最小空闲序号开始，沿用当前语言）。 */
    private fun autoLocalName(existingNames: Collection<String>): String {
        var n = 1
        while (true) {
            val candidate = context.getString(R.string.ws_default_name, n)
            if (existingNames.none { it.trim().equals(candidate, ignoreCase = true) }) return candidate
            n++
        }
    }
}
