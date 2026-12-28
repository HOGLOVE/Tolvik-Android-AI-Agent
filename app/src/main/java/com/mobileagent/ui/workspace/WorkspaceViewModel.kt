package com.mobileagent.ui.workspace

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.R
import com.mobileagent.ServiceLocator
import com.mobileagent.data.workspace.LOCAL_WORKSPACE_BINDING_PREFIX
import com.mobileagent.data.workspace.Workspace
import com.mobileagent.data.workspace.WorkspaceBinding
import com.mobileagent.data.workspace.parseWorkspaceBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class WorkspaceItem(
    val uri: String,
    val name: String,
    val isInternal: Boolean,
    /**
     * 本地工作区 id；外部目录为空字符串。
     * 内置目录的 id 也是 ""，配合 [isInternal] 与 [uri] 区分三类条目。
     */
    val localId: String = ""
)

data class WorkspaceUiState(
    val locationName: String = "",
    val isExternal: Boolean = false,
    val writable: Boolean = true,
    val currentDir: String = "",
    val entries: List<Workspace.Entry> = emptyList(),
    val editingPath: String? = null,
    val editingContent: String = "",
    val savedContent: String = "",
    /** 正在预览的图片路径（非空时展示预览而非编辑器）。 */
    val previewPath: String? = null,
    val previewBytes: ByteArray? = null,
    val workspaces: List<WorkspaceItem> = emptyList(),
    val activeUri: String = "",
    /** 当前激活的本地工作区 id；空字符串 = 内置目录（仅在 activeUri 为空时生效）。 */
    val activeLocalId: String = "",
    /** 文件浏览页当前正在查看的外部目录 uri（与全局 activeUri 独立，浏览不改全局激活工作区）。 */
    val browsingUri: String = "",
    /** 文件浏览页当前正在查看的本地工作区 id（空字符串 = 内置目录）。 */
    val browsingLocalId: String = "",
    val message: String? = null
) {
    /** 编辑中且有未保存改动。 */
    val dirty: Boolean get() = editingPath != null && editingContent != savedContent

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WorkspaceUiState) return false
        return locationName == other.locationName &&
            isExternal == other.isExternal &&
            writable == other.writable &&
            currentDir == other.currentDir &&
            entries == other.entries &&
            editingPath == other.editingPath &&
            editingContent == other.editingContent &&
            savedContent == other.savedContent &&
            previewPath == other.previewPath &&
            (previewBytes === other.previewBytes || (previewBytes != null && other.previewBytes != null && previewBytes.contentEquals(other.previewBytes))) &&
            workspaces == other.workspaces &&
            activeUri == other.activeUri &&
            activeLocalId == other.activeLocalId &&
            browsingUri == other.browsingUri &&
            browsingLocalId == other.browsingLocalId &&
            message == other.message
    }

    override fun hashCode(): Int {
        var result = locationName.hashCode()
        result = 31 * result + isExternal.hashCode()
        result = 31 * result + writable.hashCode()
        result = 31 * result + currentDir.hashCode()
        result = 31 * result + entries.hashCode()
        result = 31 * result + (editingPath?.hashCode() ?: 0)
        result = 31 * result + editingContent.hashCode()
        result = 31 * result + savedContent.hashCode()
        result = 31 * result + (previewPath?.hashCode() ?: 0)
        result = 31 * result + (previewBytes?.contentHashCode() ?: 0)
        result = 31 * result + workspaces.hashCode()
        result = 31 * result + activeUri.hashCode()
        result = 31 * result + activeLocalId.hashCode()
        result = 31 * result + browsingUri.hashCode()
        result = 31 * result + browsingLocalId.hashCode()
        result = 31 * result + (message?.hashCode() ?: 0)
        return result
    }
}

class WorkspaceViewModel(app: Application) : AndroidViewModel(app) {

    private val locator = ServiceLocator.from(app)
    private val provider = locator.workspaceProvider
    private val saveSeq = java.util.concurrent.atomic.AtomicLong(0L)

    private fun str(id: Int, vararg args: Any): String =
        getApplication<Application>().getString(id, *args)

    private val _state = MutableStateFlow(WorkspaceUiState())
    val state: StateFlow<WorkspaceUiState> = _state.asStateFlow()

    /**
     * 当前文件浏览页绑定的工作区；null 表示跟随全局激活工作区（例如从聊天页直接点「浏览文件」），
     * 非 null 表示用户从工作区列表/页内切换器显式打开的特定工作区，浏览过程不修改全局激活工作区。
     */
    @Volatile
    private var browsingBinding: String? = null

    @Volatile
    private var browsingWorkspace: Workspace = provider.current()

    init {
        viewModelScope.launch {
            provider.current.collect { ws ->
                if (browsingBinding == null) {
                    browsingWorkspace = ws
                    refresh(ws, provider.activeUri.value, provider.activeLocalId.value)
                }
            }
        }
        viewModelScope.launch {
            provider.entries.collect { rebuildWorkspaceList() }
        }
        viewModelScope.launch {
            provider.localWorkspaces.collect { rebuildWorkspaceList() }
        }
        viewModelScope.launch {
            provider.activeUri.collect { uri ->
                _state.update { it.copy(activeUri = uri) }
            }
        }
        viewModelScope.launch {
            provider.activeLocalId.collect { id ->
                _state.update { it.copy(activeLocalId = id) }
            }
        }
    }

    private fun rebuildWorkspaceList() {
        val items = buildList {
            add(WorkspaceItem(uri = "", name = str(R.string.workspace_picker_internal), isInternal = true))
            provider.localWorkspaces.value.forEach { entry ->
                add(WorkspaceItem(uri = "", name = entry.name, isInternal = false, localId = entry.id))
            }
            provider.entries.value.forEach { entry ->
                add(WorkspaceItem(uri = entry.uri, name = entry.name, isInternal = false))
            }
        }
        _state.update { it.copy(workspaces = items) }
    }

    private var refreshJob: kotlinx.coroutines.Job? = null
    private var openWorkspaceJob: kotlinx.coroutines.Job? = null

    /**
     * 切换文件浏览页正在查看的工作区（不修改全局激活工作区，不影响正在执行的任务）。
     * [binding] 为 null 时跟随当前全局激活工作区。
     */
    fun openWorkspace(binding: String?) {
        openWorkspaceJob?.cancel()
        refreshJob?.cancel()
        dirJob?.cancel()
        fileJob?.cancel()
        browsingBinding = binding
        if (binding == null) {
            val ws = provider.current()
            browsingWorkspace = ws
            refresh(ws, provider.activeUri.value, provider.activeLocalId.value)
            return
        }
        // 切到指定工作区解析期间先清空旧目录/编辑态，避免短暂闪现或误操作上一个工作区的文件
        _state.update {
            it.copy(
                currentDir = "",
                entries = emptyList(),
                editingPath = null,
                previewPath = null,
                previewBytes = null
            )
        }
        openWorkspaceJob = viewModelScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                provider.workspaceForBinding(binding)
            }
            if (resolved == null) {
                browsingBinding = null
                val fallback = provider.current()
                browsingWorkspace = fallback
                refresh(fallback, provider.activeUri.value, provider.activeLocalId.value)
                return@launch
            }
            val (uri, localId) = when (val parsed = parseWorkspaceBinding(binding)) {
                WorkspaceBinding.Internal -> "" to ""
                is WorkspaceBinding.Local -> "" to parsed.id
                is WorkspaceBinding.External -> parsed.uri to ""
            }
            browsingWorkspace = resolved
            refresh(resolved, uri, localId)
        }
    }

    fun browseLocalWorkspace(id: String) {
        openWorkspace(LOCAL_WORKSPACE_BINDING_PREFIX + id)
    }

    fun browseExternalWorkspace(uri: String) {
        openWorkspace(uri)
    }

    private fun refresh(workspace: Workspace, uri: String, localId: String) {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            // displayName / writable 对 SAF 是跨进程查询（DocumentFile.fromTreeUri / canWrite），
            // 慢提供方能到秒级；主线程调用会 ANR，必须在 IO 上取
            val (name, writable) = withContext(Dispatchers.IO) {
                workspace.displayName to workspace.writable
            }
            _state.update {
                it.copy(
                    locationName = name,
                    isExternal = uri.isNotBlank(),
                    writable = writable,
                    browsingUri = uri,
                    browsingLocalId = localId,
                    currentDir = "",
                    editingPath = null,
                    previewPath = null,
                    previewBytes = null
                )
            }
            openDir("")
        }
    }

    private var dirJob: kotlinx.coroutines.Job? = null
    private var fileJob: kotlinx.coroutines.Job? = null

    fun openDir(relativePath: String) {
        dirJob?.cancel()
        fileJob?.cancel()
        dirJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                browsingWorkspace.list(relativePath)
            }
            result.fold(
                onSuccess = { entries ->
                    _state.update {
                        it.copy(
                            currentDir = relativePath,
                            entries = entries,
                            editingPath = null,
                            previewPath = null,
                            previewBytes = null
                        )
                    }
                },
                onFailure = { err ->
                    _state.update {
                        it.copy(
                            currentDir = relativePath,
                            entries = emptyList(),
                            message = err.message
                        )
                    }
                }
            )
        }
    }

    fun openFile(relativePath: String) {
        if (isImagePath(relativePath)) {
            openImage(relativePath)
            return
        }
        dirJob?.cancel()
        fileJob?.cancel()
        fileJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                browsingWorkspace.read(relativePath)
            }
            result.onSuccess { content ->
                _state.update {
                    it.copy(
                        editingPath = relativePath,
                        editingContent = content,
                        savedContent = content,
                        previewPath = null,
                        previewBytes = null,
                        message = null
                    )
                }
            }.onFailure { err ->
                _state.update { it.copy(message = str(R.string.wsvm_open_failed, err.message ?: "")) }
            }
        }
    }

    private fun openImage(relativePath: String) {
        dirJob?.cancel()
        fileJob?.cancel()
        fileJob = viewModelScope.launch {
            val knownSize = _state.value.entries.firstOrNull { it.path == relativePath }?.size ?: -1L
            if (knownSize > MAX_PREVIEW_BYTES.toLong()) {
                _state.update { it.copy(message = str(R.string.wsvm_image_too_large, (knownSize / 1024L / 1024L).toInt())) }
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                val ws = browsingWorkspace
                val localSize = ws.localPath(relativePath)?.let { java.io.File(it).takeIf { f -> f.isFile }?.length() } ?: -1L
                if (localSize > MAX_PREVIEW_BYTES.toLong()) {
                    return@withContext Result.failure<ByteArray>(IllegalStateException("IMAGE_TOO_LARGE:$localSize"))
                }
                ws.readBytesCapped(relativePath, MAX_PREVIEW_BYTES.toLong())
            }
            result.onSuccess { bytes ->
                if (bytes.size > MAX_PREVIEW_BYTES) {
                    _state.update { it.copy(message = str(R.string.wsvm_image_too_large, bytes.size / 1024 / 1024)) }
                    return@onSuccess
                }
                _state.update {
                    it.copy(
                        previewPath = relativePath,
                        previewBytes = bytes,
                        editingPath = null,
                        message = null
                    )
                }
            }.onFailure { err ->
                val msg = err.message.orEmpty()
                if (msg.startsWith("IMAGE_TOO_LARGE:")) {
                    val mb = (msg.removePrefix("IMAGE_TOO_LARGE:").toLongOrNull() ?: 0L) / 1024L / 1024L
                    _state.update { it.copy(message = str(R.string.wsvm_image_too_large, mb.toInt())) }
                } else {
                    _state.update { it.copy(message = str(R.string.wsvm_open_failed, msg)) }
                }
            }
        }
    }

    fun closePreview() {
        _state.update { it.copy(previewPath = null, previewBytes = null) }
    }

    fun onContentChange(text: String) {
        _state.update { it.copy(editingContent = text) }
    }

    fun saveFile() {
        val path = _state.value.editingPath ?: return
        val content = _state.value.editingContent
        val workspace = browsingWorkspace
        val seq = saveSeq.incrementAndGet()
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                workspace.write(path, content)
            }
            if (saveSeq.get() != seq) return@launch
            _state.update { st ->
                if (result.isSuccess) {
                    if (st.editingPath == path) {
                        st.copy(message = str(R.string.wsvm_saved, path), savedContent = content)
                    } else {
                        st.copy(message = str(R.string.wsvm_saved, path))
                    }
                } else {
                    st.copy(message = str(R.string.wsvm_save_failed, result.exceptionOrNull()?.message ?: ""))
                }
            }
        }
    }

    fun newFile(name: String) {
        val dir = _state.value.currentDir
        val originWorkspace = _state.value.browsingUri to _state.value.browsingLocalId
        val workspace = browsingWorkspace
        val path = if (dir.isBlank()) name else "$dir/$name"
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                workspace.write(path, "")
            }
            if (result.isSuccess) {
                // 先在 IO 刷新目录条目再打开文件，避免 openFile 立刻取消 openDir 的 dirJob。
                val refreshed = withContext(Dispatchers.IO) {
                    workspace.list(dir).getOrNull()
                }
                var samePlace = false
                _state.update { cur ->
                    samePlace = cur.currentDir == dir && (cur.browsingUri to cur.browsingLocalId) == originWorkspace
                    if (refreshed != null && samePlace) cur.copy(entries = refreshed) else cur
                }
                if (samePlace) {
                    openFile(path)
                }
            } else {
                _state.update { it.copy(message = str(R.string.wsvm_create_failed, result.exceptionOrNull()?.message ?: "")) }
            }
        }
    }

    fun delete(path: String) {
        val originDir = _state.value.currentDir
        val originWorkspace = _state.value.browsingUri to _state.value.browsingLocalId
        val workspace = browsingWorkspace
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                workspace.delete(path)
            }
            val msg = if (result.isSuccess) {
                str(R.string.wsvm_deleted, path)
            } else {
                str(R.string.wsvm_delete_failed, result.exceptionOrNull()?.message ?: "")
            }
            _state.update { cur ->
                val clearedEditing = if (cur.editingPath == path) null else cur.editingPath
                val clearedPreview = if (cur.previewPath == path) null else cur.previewPath
                cur.copy(
                    message = msg,
                    editingPath = clearedEditing,
                    previewPath = clearedPreview,
                    previewBytes = if (clearedPreview == null) null else cur.previewBytes
                )
            }
            // 仅当用户仍停留在原目录/工作区且未切进别的文件编辑/预览时刷新列表，避免打断并发打开的文件。
            val after = _state.value
            if (after.currentDir == originDir && (after.browsingUri to after.browsingLocalId) == originWorkspace &&
                after.editingPath == null && after.previewPath == null
            ) {
                openDir(originDir)
            }
        }
    }

    fun navigateUp() {
        val parent = _state.value.currentDir.substringBeforeLast('/', "")
        openDir(parent)
    }

    fun pickWorkspace(uri: Uri) {
        browsingBinding = null
        provider.addExternal(uri)
        _state.update { it.copy(message = str(R.string.wsvm_added_workspace)) }
    }

    fun activateWorkspace(uri: String) {
        provider.activate(uri)
    }

    fun activateLocalWorkspace(id: String) {
        provider.activateLocal(id)
    }

    fun removeWorkspace(uri: String) {
        provider.remove(uri)
        if (_state.value.browsingUri == uri) {
            openWorkspace(null)
        }
        _state.update { it.copy(message = str(R.string.wsvm_removed_workspace)) }
    }

    fun addLocalWorkspace(name: String) {
        viewModelScope.launch {
            val result = provider.addLocal(name)
            _state.update { st ->
                st.copy(
                    message = result.fold(
                        onSuccess = { str(R.string.ws_msg_created, it) },
                        onFailure = { str(R.string.ws_err_create, it.message ?: "") }
                    )
                )
            }
        }
    }

    fun renameLocalWorkspace(id: String, newName: String) {
        viewModelScope.launch {
            val result = provider.renameLocal(id, newName)
            if (result.isSuccess && _state.value.browsingUri.isEmpty() && _state.value.browsingLocalId == id) {
                openWorkspace(LOCAL_WORKSPACE_BINDING_PREFIX + id)
            }
            _state.update { st ->
                st.copy(
                    message = result.fold(
                        onSuccess = { str(R.string.ws_msg_renamed, it) },
                        onFailure = { str(R.string.ws_err_rename, it.message ?: "") }
                    )
                )
            }
        }
    }

    fun deleteLocalWorkspace(id: String, deleteFiles: Boolean) {
        viewModelScope.launch {
            val result = provider.deleteLocal(id, deleteFiles)
            if (result.isSuccess && _state.value.browsingUri.isEmpty() && _state.value.browsingLocalId == id) {
                openWorkspace(null)
            }
            _state.update { st ->
                st.copy(
                    message = result.fold(
                        onSuccess = { str(if (deleteFiles) R.string.ws_msg_deleted else R.string.ws_msg_removed) },
                        onFailure = { str(R.string.ws_err_delete, it.message ?: "") }
                    )
                )
            }
        }
    }

    fun resetWorkspace() {
        provider.activate("")
        _state.update { it.copy(message = str(R.string.wsvm_switched_internal)) }
    }

    fun dismissMessage() {
        _state.update { it.copy(message = null) }
    }

    // ---- 改动历史与单步回滚（1.19.3）----
    /** 快照列表与最近一次操作结果；界面进历史页时读它。 */
    private val _snapshots = MutableStateFlow<List<com.mobileagent.data.workspace.WorkspaceSnapshots.Entry>>(
        emptyList()
    )
    val snapshots: StateFlow<List<com.mobileagent.data.workspace.WorkspaceSnapshots.Entry>> =
        _snapshots.asStateFlow()

    private val _snapshotMessage = MutableStateFlow<String?>(null)
    val snapshotMessage: StateFlow<String?> = _snapshotMessage.asStateFlow()

    fun refreshSnapshots() {
        // 首次访问会触发 `ServiceLocator.workspaceSnapshots` 的 lazy 构造，其 init 里有
        // mkdirs() + counterFile.readText()。viewModelScope 默认 Main.immediate，
        // 不切 IO 就等于在主线程读盘（列表页首次打开会掉帧）。
        viewModelScope.launch {
            _snapshots.value = withContext(Dispatchers.IO) { locator.workspaceSnapshots.list() }
        }
    }

    fun dismissSnapshotMessage() {
        _snapshotMessage.value = null
    }

    /**
     * 回滚一条快照。
     *
     * 用**当前激活的工作区**执行写回：如果这条记录来自别的工作区，界面层已经不给按钮
     * （跨工作区回滚会把内容写进错误目录，比不回滚更糟）。这里再兜一层校验。
     */
    fun rollbackSnapshot(entry: com.mobileagent.data.workspace.WorkspaceSnapshots.Entry) {
        viewModelScope.launch {
            val workspace = browsingWorkspace
            val name = withContext(Dispatchers.IO) { workspace.displayName }
            if (name != entry.workspaceName) {
                _snapshotMessage.value = str(R.string.snap_other_workspace, entry.workspaceName)
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                locator.snapshotRecorder.rollback(workspace, entry)
            }
            _snapshotMessage.value = result.fold(
                onSuccess = { str(R.string.snap_rollback_done, entry.path) },
                onFailure = { str(R.string.snap_rollback_failed, it.message ?: "") }
            )
            refreshSnapshots()
            // 内容可能被改回去：仅当仍停留在同一工作区时刷新，避免覆盖期间切换后的新工作区状态
            if (browsingWorkspace === workspace) {
                refresh(workspace, _state.value.browsingUri, _state.value.browsingLocalId)
            }
        }
    }

    fun clearSnapshots() {
        viewModelScope.launch {
            // 同 refreshSnapshots：locator 首访若发生在这里，构造期的读盘不能留在主线程。
            withContext(Dispatchers.IO) { locator.workspaceSnapshots.clear() }
            _snapshots.value = emptyList()
            _snapshotMessage.value = str(R.string.snap_cleared)
        }
    }

    private companion object {
        const val MAX_PREVIEW_BYTES = 12 * 1024 * 1024

        fun isImagePath(path: String): Boolean =
            path.substringAfterLast('.', "").lowercase() in
            setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")
    }
}
