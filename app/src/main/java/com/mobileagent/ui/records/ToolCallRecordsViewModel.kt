package com.mobileagent.ui.records

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.data.db.AgentDatabase
import com.mobileagent.data.db.ToolCallRecordRow
import com.mobileagent.data.export.ExportFormat
import com.mobileagent.data.export.ExportOptions
import com.mobileagent.data.export.exportConversationPaged
import com.mobileagent.model.MessageEntity
import com.mobileagent.model.SessionEntity
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 工具调用记录页的状态持有者。
 *
 * 依赖直接从 [AgentDatabase] 取 DAO（与设置页那批 ViewModel 一致：走 ServiceLocator 暴露的
 * 仓储/DAO，避免在 UI 层另起一套数据库实例）。
 *
 * 记录量会随使用无限增长，所以一次性只观察最近 [ROW_LIMIT] 条，筛选与导出都在这批里做：
 * 三个筛选条件互相独立、组合爆炸，放 SQL 侧要为每种组合写一条查询，收益不值当。
 */
class ToolCallRecordsViewModel(app: Application) : AndroidViewModel(app) {

    private val toolCallDao = AgentDatabase.get(app).toolCallDao()
    private val sessionDao = AgentDatabase.get(app).sessionDao()

    /** 会话下拉的候选（按 updatedAt DESC，与抽屉顺序一致）。 */
    val sessions: StateFlow<List<SessionEntity>> = sessionDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val allRows: StateFlow<List<ToolCallRecordRow>> =
        toolCallDao.observeRecentWithSession(ROW_LIMIT)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _sessionFilter = MutableStateFlow<Long?>(null)
    val sessionFilter: StateFlow<Long?> = _sessionFilter.asStateFlow()

    private val _onlyFailed = MutableStateFlow(false)
    val onlyFailed: StateFlow<Boolean> = _onlyFailed.asStateFlow()

    private val _keyword = MutableStateFlow("")
    val keyword: StateFlow<String> = _keyword.asStateFlow()

    /** 当前筛选结果（列表与导出共用同一份，保证「清空当前筛选范围」所见即所删）。 */
    val rows: StateFlow<List<ToolCallRecordRow>> = combine(
        allRows, _sessionFilter, _onlyFailed, _keyword
    ) { rows, sessionId, failed, kw ->
        filterToolCallRows(rows, sessionId, failed, kw)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** 未筛选时的记录数（下拉/开关上方显示「共 N 条」）。 */
    val totalCount: StateFlow<Int> = allRows.map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    fun setSessionFilter(sessionId: Long?) {
        _sessionFilter.value = sessionId
    }

    fun setOnlyFailed(value: Boolean) {
        _onlyFailed.value = value
    }

    fun setKeyword(value: String) {
        _keyword.value = value
    }

    /** 清空当前筛选范围（不是整表清空）：按 id 分批删，避开 SQLite 单语句变量上限。 */
    fun clearFiltered() {
        val ids = rows.value.map { it.call.id }
        if (ids.isEmpty()) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                ids.chunked(DELETE_CHUNK).forEach { chunk -> toolCallDao.deleteByIds(chunk) }
            }
        }
    }

    /** 把当前筛选结果转成导出用的纯数据行（会话标题在这里补齐）。 */
    fun exportRows(): List<ToolCallExportRow> {
        val titles = sessions.value.associate { it.id to it.title }
        return rows.value.map { it.toExportRow(titles[it.sessionId].orEmpty()) }
    }

    // ---- WP-3.1 会话导出：分页读取 + SAF 写文件 ----

    /** 会话导出进行中的会话 id；null 表示空闲。用于 UI 显示进度与「取消」。 */
    private val _exportingSessionId = MutableStateFlow<Long?>(null)
    val exportingSessionId: StateFlow<Long?> = _exportingSessionId.asStateFlow()

    /** 导出结果提示（成功条数或错误文案由 UI 注入格式化）。null 表示无提示。 */
    private val _exportNotice = MutableStateFlow<String?>(null)
    val exportNotice: StateFlow<String?> = _exportNotice.asStateFlow()

    @Volatile
    private var exportJob: Job? = null

    fun clearExportNotice() {
        _exportNotice.value = null
    }

    /**
     * 把指定会话导出到 SAF [uri]：按 id 游标分页读取，避免大会话一次性进内存；
     * 每页之间检查 [exportJob] 的取消状态。写完的文本由 [exportConversation] 生成（已脱敏）。
     * [formatTime] 与成功提示 [onDone] 由 UI 注入，保证跟随界面语言。
     */
    fun exportConversationToUri(
        sessionId: Long,
        uri: Uri,
        format: ExportFormat,
        formatTime: (Long) -> String,
        onDone: (Int) -> String
    ) {
        exportJob?.cancel()
        val job = viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val currentJob = coroutineContext[Job]
            _exportingSessionId.value = sessionId
            _exportNotice.value = null
            try {
                val session = sessionDao.findById(sessionId)
                if (session == null) {
                    if (exportJob === currentJob) _exportNotice.value = "session-not-found"
                    return@launch
                }
                val outputStream = getApplication<Application>().contentResolver
                    .openOutputStream(uri) ?: run {
                    if (exportJob === currentJob) _exportNotice.value = "open-output-failed"
                    return@launch
                }
                val exportedCount = outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                    exportConversationPaged(
                        session = session,
                        writer = writer,
                        options = ExportOptions(format = format),
                        formatTime = formatTime,
                        pageSize = EXPORT_PAGE,
                        isCancelled = { currentJob?.isActive != true },
                        fetchPage = { afterCreatedAt, afterId, limit -> messageDao().bySessionPageAfter(sessionId, afterCreatedAt, afterId, limit) }
                    )
                }
                if (exportedCount == null) {
                    if (exportJob === currentJob) _exportNotice.value = "cancelled"
                    return@launch
                }
                if (exportJob === currentJob) _exportNotice.value = onDone(exportedCount)
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (exportJob === currentJob) _exportNotice.value = "cancelled"
                throw e
            } catch (t: Exception) {
                if (exportJob === currentJob) {
                    _exportNotice.value = "error:" + (t.message ?: "unknown")
                }
            } finally {
                if (exportJob === currentJob) _exportingSessionId.value = null
            }
        }
        exportJob = job
        job.start()
    }

    /** 取消当前会话导出（协作式：在分页间隙与写盘前检查）。 */
    fun cancelExport() {
        exportJob?.cancel()
    }

    private fun messageDao() = AgentDatabase.get(getApplication<Application>()).messageDao()

    private companion object {
        /** 会话导出每页读取条数：大会话按此游标分批，不整会话进内存。 */
        const val EXPORT_PAGE = 200

        /** 首屏最多读这么多条；超出部分靠筛选/导出无法覆盖，属已知取舍。 */
        const val ROW_LIMIT = 2000

        /** 单条 DELETE 语句里的最大 id 数（SQLite 默认变量上限 999，留余量）。 */
        const val DELETE_CHUNK = 500
    }
}
