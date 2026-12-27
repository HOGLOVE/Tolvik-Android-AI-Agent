package com.mobileagent.ui.workspace

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.R
import com.mobileagent.ServiceLocator
import com.mobileagent.data.workspace.RestoreOutcome
import com.mobileagent.data.workspace.WorkspaceSnapshots
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 快照历史页状态。
 *
 * 三态由 [loading] / [error] / [entries] 表达（与设置里那批 ViewModel 一样，用单个
 * `data class` + `MutableStateFlow` 而不是拆成多个 Flow：界面要同时看三者决定渲染分支）。
 */
data class SnapshotHistoryUiState(
    val loading: Boolean = true,
    val entries: List<WorkspaceSnapshots.Entry> = emptyList(),
    /** 当前激活工作区的展示名；跨工作区的记录不给恢复按钮。 */
    val activeWorkspaceName: String = "",
    /** 读盘失败的原因（非空时界面显示错误态 + 重试）。 */
    val error: String? = null,
    /** 一次性操作结果（恢复/删除），用 snackbar 显示后清空。 */
    val message: String? = null,
    /** 正在恢复/删除的条目 id，用于禁用该行按钮防重复点击。 */
    val busyId: Long? = null
) {
    /** 空态：读完且没有错误也没有记录。 */
    val isEmpty: Boolean get() = !loading && error == null && entries.isEmpty()
}

/**
 * 工作区快照历史页（设置 → 账户 → 快照历史）的状态持有者。
 *
 * 依赖走 [ServiceLocator]：快照目录是 App 私有的单例，界面自己 `new` 一个会读到另一份内存队列。
 *
 * 所有磁盘动作（`list` / `restore` / `delete`）都在 IO 线程：`list` 首次调用要
 * `mkdirs()` + 读 seq 文件，SAF 工作区的 `displayName` 还是跨进程查询。
 */
class SnapshotHistoryViewModel(app: Application) : AndroidViewModel(app) {

    private val locator = ServiceLocator.from(app)
    private val provider = locator.workspaceProvider
    private val snapshots = locator.workspaceSnapshots

    private val _state = MutableStateFlow(SnapshotHistoryUiState())
    val state: StateFlow<SnapshotHistoryUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    private fun str(id: Int, vararg args: Any): String =
        getApplication<Application>().getString(id, *args)

    private var refreshJob: kotlinx.coroutines.Job? = null

    /** 重新读快照列表与当前工作区名（进页面、恢复/删除后、下拉重试都走它）。 */
    fun refresh() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            val result = com.mobileagent.util.runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    // displayName 对 SAF 是跨进程查询（慢提供方能到秒级），必须离开主线程
                    val name = provider.current().displayName
                    name to snapshots.list()
                }
            }
            _state.update { st ->
                result.fold(
                    onSuccess = { (name, entries) ->
                        st.copy(
                            loading = false,
                            entries = entries,
                            activeWorkspaceName = name,
                            error = null
                        )
                    },
                    onFailure = {
                        st.copy(
                            loading = false,
                            error = str(R.string.snapui_error, it.message ?: it.javaClass.simpleName)
                        )
                    }
                )
            }
        }
    }

    /**
     * 恢复一条快照：把文件写回改动前的内容。
     *
     * 成功/失败都通过 [SnapshotHistoryUiState.message] 反馈（文案区分「已恢复」
     * 「记录已不存在」「属于别的工作区」「写盘失败」四种），随后刷新列表。
     */
    fun restore(id: Long) {
        if (_state.value.busyId != null) return
        viewModelScope.launch {
            _state.update { it.copy(busyId = id, message = null) }
            val outcome = snapshots.restore(provider.current(), id)
            val message = when (outcome) {
                is RestoreOutcome.Restored -> str(R.string.snapui_restore_done, outcome.entry.path)
                RestoreOutcome.NotFound -> str(R.string.snapui_restore_not_found)
                is RestoreOutcome.WorkspaceMismatch -> str(R.string.snap_other_workspace, outcome.expected)
                is RestoreOutcome.Failed -> str(R.string.snapui_restore_failed, outcome.reason)
            }
            _state.update { it.copy(busyId = null, message = message) }
            refresh()
        }
    }

    /** 删除一条历史记录：只从队列里移除，不动工作区文件。 */
    fun delete(id: Long) {
        if (_state.value.busyId != null) return
        viewModelScope.launch {
            _state.update { it.copy(busyId = id) }
            val removed = withContext(Dispatchers.IO) { snapshots.delete(id) }
            _state.update { it.copy(
                busyId = null,
                // 本地先摘掉，省一次整表重读；返回值只用来区分提示文案
                entries = it.entries.filterNot { entry -> entry.id == id },
                message = str(if (removed) R.string.snapui_deleted else R.string.snapui_delete_missing)
            ) }
        }
    }

    /** 清空全部历史（不动工作区文件）。 */
    fun clearHistory() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { snapshots.clear() }
            _state.update { it.copy(entries = emptyList(), message = str(R.string.snapui_cleared)) }
        }
    }

    /** snackbar 显示完把一次性消息清掉，避免旋转/重组后重复弹出。 */
    fun consumeMessage() {
        _state.update { if (it.message != null) it.copy(message = null) else it }
    }
}
