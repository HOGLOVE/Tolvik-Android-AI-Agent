package com.mobileagent.data.backup

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.mobileagent.R
import com.mobileagent.data.db.AgentDatabase
import com.mobileagent.data.db.DeviceScriptDao
import com.mobileagent.data.db.FavoriteDao
import com.mobileagent.data.db.MemoryDao
import com.mobileagent.data.db.MessageDao
import com.mobileagent.data.db.PersonaDao
import com.mobileagent.data.db.ScheduledTaskDao
import com.mobileagent.data.db.SessionDao
import com.mobileagent.data.db.TodoDao
import com.mobileagent.data.db.TokenStatArchiveDao
import com.mobileagent.data.db.TokenStatDao
import com.mobileagent.data.db.ToolCallDao
import com.mobileagent.data.prefs.ExtensionStore
import com.mobileagent.data.prefs.*
import com.mobileagent.data.schedule.TaskScheduler
import com.mobileagent.model.ToolCallEntity
import com.mobileagent.data.repo.normalizeMemory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 备份与恢复：把设置与各表数据导出成一个 JSON 文件，或反向导入。 */
class BackupManager(
    private val context: Context,
    private val database: AgentDatabase,
    private val settingsStore: SettingsStore,
    private val sessionDao: SessionDao,
    private val messageDao: MessageDao,
    private val personaDao: PersonaDao,
    private val memoryDao: MemoryDao,
    private val scheduledTaskDao: ScheduledTaskDao,
    private val favoriteDao: FavoriteDao,
    private val todoDao: TodoDao,
    private val deviceScriptDao: DeviceScriptDao,
    private val toolCallDao: ToolCallDao,
    private val tokenStatDao: TokenStatDao,
    private val tokenStatArchiveDao: TokenStatArchiveDao,
    private val extensionStore: ExtensionStore,
    // 恢复后让扩展仓库重新加载并发布工具
    private val reloadExtensions: suspend () -> Unit,
    private val scheduler: TaskScheduler,
    // 恢复后同步运行时 Key 池（清掉恢复前残留的内存池并按恢复后的 DataStore 重建）
    private val reloadKeyPools: suspend () -> Unit = {}
) {

    /**
     * 导出备份。
     *
     * @param passphrase 为 null 或空时**导出明文 JSON**，与 1.23.98 之前的行为逐字节一致；
     *   非空时用 [BackupCrypto] 加密（B1）。默认 null 是为了让既有调用方与老测试零改动。
     */
    suspend fun export(uri: Uri, passphrase: CharArray? = null): Result<String> = runCatching {
        withContext(Dispatchers.IO) {
            val payload = BackupPayload(
                exportedAt = System.currentTimeMillis(),
                preferences = BackupSecrets.redactPreferences(settingsStore.snapshotPreferences()),
                sessions = sessionDao.all(),
                messages = messageDao.all(),
                personas = personaDao.all(),
                memories = memoryDao.all(),
                scheduledTasks = scheduledTaskDao.all(),
                // 执行历史按保留窗口截断后再导出，避免备份体积随执行次数无限增长。
                scheduledRuns = database.scheduledRunDao().all().let { runs ->
                    val start = com.mobileagent.model.scheduledRunRetentionStart(System.currentTimeMillis())
                    runs.filter { it.startedAt >= start }.take(com.mobileagent.model.SCHEDULED_RUN_MAX_ROWS)
                },
                favorites = favoriteDao.all(),
                todos = todoDao.all(),
                deviceScripts = deviceScriptDao.all(),
                toolCalls = toolCallDao.all(),
                // 统计行可能很多（每次调用一行）：按保留窗口截断，避免备份体积无限增长。
                // INCLUDE_TOKEN_STATS=false 时导出空列表，老备份与行为都不变。
                tokenStats = if (BackupCodec.INCLUDE_TOKEN_STATS) {
                    val start = BackupCodec.tokenStatsRetentionStart(System.currentTimeMillis())
                    tokenStatDao.all().filter { it.createdAt >= start }
                } else {
                    emptyList()
                },
                tokenStatsArchive = if (BackupCodec.INCLUDE_TOKEN_STATS) {
                    tokenStatArchiveDao.all()
                } else {
                    emptyList()
                },
                extensions = BackupSecrets.redactExtensions(extensionStore.snapshot())
            )
            val pass = passphrase?.takeIf { it.isNotEmpty() }
            try {
                if (pass != null) {
                    val plainBytes = BackupCodec.encodeCompactBytes(payload)
                    val encrypted = try {
                        require(plainBytes.size <= BackupCrypto.MAX_ENCRYPTED_BYTES) {
                            context.getString(
                                R.string.backup_too_large_for_encryption,
                                BackupCrypto.MAX_ENCRYPTED_BYTES / 1024 / 1024
                            )
                        }
                        BackupCrypto.encrypt(plainBytes, pass)
                    } finally {
                        plainBytes.fill(0)
                    }
                    context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        out.write(encrypted)
                    } ?: error(context.getString(R.string.backup_write_failed))
                } else {
                    // 明文导出直接流式写入，避免在堆上同时保留整份 String 与 ByteArray。
                    context.contentResolver.openOutputStream(uri, "wt")?.buffered()?.use { out ->
                        BackupCodec.encodeToStream(payload, out)
                        out.flush()
                    } ?: error(context.getString(R.string.backup_write_failed))
                }
            } finally {
                if (passphrase != null) java.util.Arrays.fill(passphrase, '\u0000')
            }

            context.getString(
                R.string.backup_exported,
                payload.sessions.size,
                payload.messages.size,
                payload.personas.size
            )
        }
    }.onFailure { if (it is CancellationException) throw it }

    /**
     * 恢复会**清空并覆盖**现有数据（保留 ids 以维持关联）。
     *
     * @param passphraseProvider 遇到加密备份时用来取口令的回调；返回 null 表示用户取消。
     *   明文备份**不会调用**它，因此老用户导入明文备份的行为与 1.23.98 完全一致（不问口令）。
     *
     * **关键约束**：解密发生在 [RestorePipeline] 之前。口令错/文件损坏时直接抛错返回，
     * 绝不进入清表流程，现有数据不受影响。
     */
    suspend fun restore(
        uri: Uri,
        passphraseProvider: (suspend () -> CharArray?)? = null
    ): Result<String> = com.mobileagent.util.runCatchingCancellable {
        withContext(Dispatchers.IO) {
            val payload = context.contentResolver.openInputStream(uri)?.use { input ->
                val buffered = java.io.BufferedInputStream(input, 8192)
                buffered.mark(BackupCrypto.HEADER_BYTES)
                val probe = ByteArray(BackupCrypto.HEADER_BYTES)
                var probeLen = 0
                while (probeLen < probe.size) {
                    val n = buffered.read(probe, probeLen, probe.size - probeLen)
                    if (n <= 0) break
                    probeLen += n
                }
                buffered.reset()
                when (BackupCrypto.detect(probe.copyOf(probeLen))) {
                    BackupCrypto.Format.PLAIN -> {
                        // 明文备份直接走受界流式反序列化，避免在堆上同时保留 ByteArray 与整份 String。
                        val bounded = BoundedBackupInputStream(buffered, MAX_BACKUP_BYTES)
                        val decoded = BackupCodec.decodeFromStream(bounded)
                        if (bounded.exceeded) {
                            throw IllegalArgumentException(
                                "备份文件超过 ${MAX_BACKUP_BYTES / 1024 / 1024} MB 上限，已拒绝读入"
                            )
                        }
                        decoded ?: error(context.getString(R.string.backup_bad_format))
                    }
                    BackupCrypto.Format.ENCRYPTED -> {
                        val limit = (BackupCrypto.MAX_ENCRYPTED_BYTES + BackupCrypto.HEADER_BYTES + 16).toLong()
                        val bytes = try {
                            readBackupBytesBounded(buffered, limit)
                        } catch (e: IllegalArgumentException) {
                            throw IllegalArgumentException(
                                context.getString(
                                    R.string.backup_too_large_for_encryption,
                                    BackupCrypto.MAX_ENCRYPTED_BYTES / 1024 / 1024
                                ),
                                e
                            )
                        }
                        val pass = passphraseProvider?.invoke()
                        if (pass == null || pass.isEmpty()) {
                            error(context.getString(R.string.backup_passphrase_required))
                        }
                        var plain: ByteArray? = null
                        try {
                            plain = BackupCrypto.decrypt(bytes, pass)
                                ?: error(context.getString(R.string.backup_passphrase_or_corrupt))
                            BackupCodec.decodeFromStream(java.io.ByteArrayInputStream(plain))
                                ?: error(context.getString(R.string.backup_bad_format))
                        } finally {
                            plain?.fill(0)
                            java.util.Arrays.fill(pass, '\u0000')
                        }
                    }
                    BackupCrypto.Format.UNKNOWN -> error(context.getString(R.string.backup_bad_format))
                }
            } ?: error(context.getString(R.string.backup_read_failed))

            // 编排顺序集中在 RestorePipeline（可整流程单测）：
            // 先取旧任务 id → 单事务清表回写 → 取消旧任务 → 非 DB 副作用 → 重新排程。
            RestorePipeline(
                oldTaskIds = { scheduledTaskDao.all().map { it.id } },
                applyData = { payloadToApply -> applyDataFrom(payloadToApply) },
                cancelTasks = { ids -> ids.forEach { scheduler.cancel(it) } },
                applyNonDb = { payloadToApply ->
                    // 先恢复偏好再重载扩展，确保 migrateLegacyPluginToolNames 读取的是恢复后的 enabledTools。
                    if (payloadToApply.preferences.isNotEmpty()) {
                        settingsStore.restorePreferences(
                            BackupSecrets.sanitizeRestoredPreferences(
                                BackupSecrets.unredactPreferences(payloadToApply.preferences)
                            )
                        )
                    }
                    reloadKeyPools()
                    extensionStore.restore(
                        BackupSecrets.sanitizeRestoredExtensions(
                            BackupSecrets.unredactExtensions(payloadToApply.extensions),
                            allowedPluginsRoot = java.io.File(context.filesDir, "plugins")
                        )
                    )
                    reloadExtensions()
                },
                reschedule = { scheduledTaskDao.all().forEach { if (it.enabled) scheduler.enqueue(it) } }
            ).run(payload)

            context.getString(R.string.backup_restored, payload.sessions.size, payload.messages.size)
        }
    }.onFailure { if (it is CancellationException) throw it }

    /**
     * 安全收口：只保留指向本应用私有 filesDir 内的附件路径，防止恶意备份注入任意本地文件路径
     * 并在发送消息时被 WireMessageFactory 直接读取。
     */
    private fun sanitizeBackupMessages(
        messages: List<com.mobileagent.model.MessageEntity>
    ): List<com.mobileagent.model.MessageEntity> {
        val rootPrefix = runCatching { java.io.File(context.filesDir, "attachments").canonicalPath }.getOrNull()
            ?.trimEnd(java.io.File.separatorChar)
            ?.plus(java.io.File.separatorChar)
            ?: return messages.map { if (it.attachmentsJson == null) it else it.copy(attachmentsJson = null) }
        return messages.map { msg ->
            val raw = msg.attachmentsJson ?: return@map msg
            val kept = com.mobileagent.model.decodeAttachments(raw).filter { att ->
                val canon = runCatching { java.io.File(att.path).canonicalPath }.getOrNull()
                canon != null && canon.startsWith(rootPrefix)
            }
            msg.copy(attachmentsJson = com.mobileagent.model.encodeAttachments(kept))
        }
    }

    /** 恢复流程的第 2 步：整段 DB 写入放在一个事务里，失败即整体回滚（QA4 #74）。 */
    private suspend fun applyDataFrom(payload: BackupPayload) {
        run {
            database.withTransaction {
                // tool_calls 靠 messageId 外键挂在 messages 上（onDelete=CASCADE）。
                // 清 messages 时不会连带清掉「备份里没有对应消息」的历史行，所以显式清一次；
                // 必须放在事务内，否则事务回滚后 tool_calls 已被清空（数据丢失）。
                toolCallDao.clear()
                messageDao.clear()
                sessionDao.clear()
                // task_states 不在备份里、也没有外键：恢复时会话 id 会按备份复用，
                // 旧任务状态不清就会绑到别的会话上（1.23.13）。
                database.taskStateDao().clear()
                personaDao.clear()
                memoryDao.clear()
                scheduledTaskDao.clear()
                database.scheduledRunDao().clear()
                favoriteDao.clear()
                todoDao.clear()
                deviceScriptDao.clear()
                // 统计表与 messages 无外键关联：默认导出不包含 token 统计（INCLUDE_TOKEN_STATS=false），
                // 仅当备份确实携带统计数据时才清空并覆盖，避免常规「导出→恢复」静默丢失本地历史统计。
                if (payload.tokenStats.isNotEmpty() || payload.tokenStatsArchive.isNotEmpty()) {
                    tokenStatDao.clear()
                    tokenStatArchiveDao.clear()
                }

                // 全部走批量插入：备份动辄几千上万行，逐条 insert 每次一个事务，
                // 恢复会慢到几十秒（统计表之前就是这么改的，其它表同理）。
                if (payload.sessions.isNotEmpty()) sessionDao.insertAll(payload.sessions)
                if (payload.messages.isNotEmpty()) messageDao.insertAll(sanitizeBackupMessages(payload.messages))
                if (payload.personas.isNotEmpty()) personaDao.insertAll(payload.personas)
                // 记忆的影子列 normalized 必须重算，不能用备份里的值：
                // ① 老备份根本没有这一列（反序列化成 ""）；② 就算有，也是导出时的口径。
                // 不重算的话恢复后所有旧记忆 normalized="" 互相撞车，去重形同失效。
                if (payload.memories.isNotEmpty()) {
                    memoryDao.insertAll(
                        payload.memories.map { it.copy(normalized = normalizeMemory(it.content)) }
                    )
                }
                if (payload.scheduledTasks.isNotEmpty()) {
                    // 安全收口：恢复的 shell 定时任务强制置为停用，防止恢复后立即自动执行任意命令。
                    scheduledTaskDao.insertAll(
                        payload.scheduledTasks.map { task ->
                            if (task.type == com.mobileagent.model.TASK_TYPE_SHELL && task.enabled) {
                                task.copy(enabled = false)
                            } else {
                                task
                            }
                        }
                    )
                }
                if (payload.scheduledRuns.isNotEmpty()) database.scheduledRunDao().insertAll(payload.scheduledRuns)
                if (payload.favorites.isNotEmpty()) favoriteDao.insertAll(payload.favorites)
                if (payload.todos.isNotEmpty()) todoDao.insertAll(payload.todos)
                if (payload.deviceScripts.isNotEmpty()) deviceScriptDao.insertAll(payload.deviceScripts)
                // 工具调用靠 messageId 关联，必须在 messages 之后回写；
                // 备份里可能残留 messageId 指向已不存在消息的行（老版本导出/手工编辑），
                // 外键约束会直接让插入失败，所以先按 messages 过滤一遍。
                val safeToolCalls = reconcileToolCalls(payload.messages, payload.toolCalls)
                if (safeToolCalls.isNotEmpty()) toolCallDao.insertAll(safeToolCalls)
                // 统计回写：批量插入，不逐条 insert（万级行时逐条会把恢复拖到几十秒）。
                if (payload.tokenStats.isNotEmpty()) {
                    tokenStatDao.insertAll(payload.tokenStats)
                }
                if (payload.tokenStatsArchive.isNotEmpty()) {
                    tokenStatArchiveDao.upsert(payload.tokenStatsArchive)
                }
            }
        }
    }
}

/**
 * 备份里 tool_calls 的 messageId 必须能在 messages 里找到，否则回写时被外键拦下。
 * 抽成纯函数以便单测：调用方是 [BackupManager.restore]。
 */
internal fun reconcileToolCalls(
    messages: List<com.mobileagent.model.MessageEntity>,
    toolCalls: List<ToolCallEntity>
): List<ToolCallEntity> {
    val messageIds = messages.mapTo(HashSet(messages.size)) { it.id }
    return toolCalls.filter { it.messageId in messageIds }
}


/** Read backup input with a hard byte cap before allocating an unbounded byte array. */
internal fun readBackupUtf8Bounded(input: java.io.InputStream, maxBytes: Long): String =
    readBackupBytesBounded(input, maxBytes).toString(Charsets.UTF_8)

/**
 * 按字节读取并施加上限（[readBackupUtf8Bounded] 的底层实现）。
 *
 * 单独暴露出来是因为加密备份是**二进制**：按 UTF-8 解码会破坏 GCM 密文，
 * 必须先拿到原始字节做格式嗅探与解密。上限语义与文本版一致。
 */
internal fun readBackupBytesBounded(input: java.io.InputStream, maxBytes: Long): ByteArray {
    require(maxBytes >= 0) { "maxBytes 不能为负数" }
    val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 64 * 1024L).toInt())
    val buffer = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (count == 0) continue
        total += count
        require(total <= maxBytes) { "备份文件超过大小上限（${maxBytes / 1024 / 1024}MB）" }
        out.write(buffer, 0, count)
    }
    return out.toByteArray()
}

private const val MAX_BACKUP_BYTES = 128L * 1024L * 1024L

/** 受界输入流：限制明文备份流式反序列化的最大读入字节数。 */
private class BoundedBackupInputStream(
    private val delegate: java.io.InputStream,
    private val maxBytes: Long
) : java.io.InputStream() {
    private var readSoFar = 0L
    @Volatile
    var exceeded = false
        private set

    override fun read(): Int {
        val b = delegate.read()
        if (b >= 0) {
            readSoFar++
            if (readSoFar > maxBytes) {
                exceeded = true
                throw java.io.IOException("备份文件超过 ${maxBytes / 1024 / 1024} MB 上限")
            }
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = delegate.read(b, off, len)
        if (n > 0) {
            readSoFar += n
            if (readSoFar > maxBytes) {
                exceeded = true
                throw java.io.IOException("备份文件超过 ${maxBytes / 1024 / 1024} MB 上限")
            }
        }
        return n
    }
}
