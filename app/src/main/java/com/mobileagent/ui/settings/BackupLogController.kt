package com.mobileagent.ui.settings

import android.app.Application
import android.net.Uri
import com.mobileagent.R
import com.mobileagent.ServiceLocator
import com.mobileagent.data.backup.BackupCrypto
import com.mobileagent.util.AppLog
import com.mobileagent.util.LogEntry
import com.mobileagent.util.LogLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 备份导入导出与运行日志查看/清理控制器。
 *
 * 从 `SettingsViewModel` 抽出，隔离文件 IO 与日志读取状态流。
 */
internal class BackupLogController(
    private val app: Application,
    private val locator: ServiceLocator,
    private val scope: CoroutineScope,
    private val onRefreshCacheSize: () -> Unit,
    private val str: (Int, Array<out Any?>) -> String
) {
    private val _logContent = MutableStateFlow("")
    val logContent: StateFlow<String> = _logContent.asStateFlow()

    /** 逐条卡片数据：ERROR + WARN + INFO（新 → 旧）；TRACE 量太大不进列表。 */
    private val _logEntries = MutableStateFlow<List<LogEntry>>(emptyList())
    val logEntries: StateFlow<List<LogEntry>> = _logEntries.asStateFlow()

    private val _backupBusy = MutableStateFlow(false)
    val backupBusy: StateFlow<Boolean> = _backupBusy.asStateFlow()

    private val _backupMessage = MutableStateFlow<String?>(null)
    val backupMessage: StateFlow<String?> = _backupMessage.asStateFlow()

    private var refreshLogJob: kotlinx.coroutines.Job? = null

    fun refreshLog() {
        refreshLogJob?.cancel()
        refreshLogJob = scope.launch {
            val (entries, text) = withContext(Dispatchers.IO) {
                val errors = AppLog.entries(limit = 300, level = LogLevel.ERROR)
                val warns = AppLog.entries(limit = 100, level = LogLevel.WARN)
                val infos = AppLog.entries(limit = 200, level = LogLevel.INFO)
                (errors + warns + infos) to AppLog.read()
            }
            _logEntries.value = entries
            _logContent.value = text
        }
    }

    /** 删除单条日志后重读：偏移变化会让其余条目的 id 变化，不能只在内存里移除。 */
    fun deleteLogEntry(entry: LogEntry) {
        scope.launch {
            withContext(Dispatchers.IO) { AppLog.deleteEntry(entry) }
            refreshLog()
        }
    }

    fun clearLog() {
        refreshLogJob?.cancel()
        refreshLogJob = null
        scope.launch {
            withContext(Dispatchers.IO) { AppLog.clear() }
            _logEntries.value = emptyList()
            _logContent.value = ""
        }
    }

    /** 导出备份：passphrase 非空则加密导出，null/空走明文。 */
    fun exportBackup(uri: Uri, passphrase: CharArray? = null) {
        if (_backupBusy.value) return
        scope.launch {
            _backupBusy.value = true
            try {
                _backupMessage.value = locator.backupManager.export(uri, passphrase).fold(
                    onSuccess = { it },
                    onFailure = {
                        str(
                            R.string.msg_backup_export_failed,
                            arrayOf(it.message ?: str(R.string.chat_unknown_error, emptyArray()))
                        )
                    }
                )
            } finally {
                _backupBusy.value = false
            }
        }
    }

    /** 导入备份：遇到加密备份时通过 passphraseProvider 取口令。 */
    fun importBackup(uri: Uri, passphraseProvider: (suspend () -> CharArray?)? = null) {
        if (_backupBusy.value) return
        scope.launch {
            _backupBusy.value = true
            try {
                _backupMessage.value = locator.backupManager.restore(uri, passphraseProvider).fold(
                    onSuccess = { it },
                    onFailure = {
                        str(
                            R.string.msg_backup_restore_failed,
                            arrayOf(it.message ?: str(R.string.chat_unknown_error, emptyArray()))
                        )
                    }
                )
            } finally {
                _backupBusy.value = false
                onRefreshCacheSize()
            }
        }
    }

    /** 只读探测备份文件格式，只取文件头部 [PROBE_BYTES] 字节做判定。 */
    suspend fun probeBackupFormat(uri: Uri): BackupCrypto.Format = withContext(Dispatchers.IO) {
        com.mobileagent.util.runCatchingCancellable {
            app.contentResolver.openInputStream(uri)?.use { input ->
                val head = ByteArray(PROBE_BYTES)
                var filled = 0
                while (filled < PROBE_BYTES) {
                    val n = input.read(head, filled, PROBE_BYTES - filled)
                    if (n < 0) break
                    filled += n
                }
                BackupCrypto.detect(head.copyOf(filled))
            } ?: BackupCrypto.Format.UNKNOWN
        }.getOrDefault(BackupCrypto.Format.UNKNOWN)
    }

    private companion object {
        const val PROBE_BYTES = 64
    }
}
