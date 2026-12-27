package com.mobileagent

import android.content.Context
import com.mobileagent.data.backup.BackupManager
import com.mobileagent.data.db.AgentDatabase
import com.mobileagent.data.prefs.ExtensionStore
import com.mobileagent.data.prefs.SettingsStore
import com.mobileagent.data.repo.ChatRepository
import com.mobileagent.data.repo.FavoriteRepository
import com.mobileagent.data.repo.MemoryEmbedder
import com.mobileagent.data.repo.MemoryEmbeddingConfig
import com.mobileagent.data.repo.MemoryRepository
import com.mobileagent.data.repo.PersonaRepository
import com.mobileagent.data.repo.RoomTransactionRunner
import com.mobileagent.data.repo.ScheduledTaskRepository
import com.mobileagent.data.schedule.TaskScheduler
import com.mobileagent.model.AppSettings
import com.mobileagent.net.OpenAiClient

/**
 * 数据库与仓库装配（第 4 阶段从 [ServiceLocator] 拆出）。
 *
 * 职责边界：Room 实例、DAO 出口、领域仓库与备份管理。跨模块依赖以 lambda 注入，
 * 保持原有 `by lazy` 的按需初始化语义（数据库不会在进程启动时被提前打开）。
 */
internal class DatabaseModule(
    private val context: Context,
    private val settingsStore: () -> SettingsStore,
    /** 最近一次读到的设置，供 embedding 配置使用。 */
    private val cachedSettings: () -> AppSettings,
    private val createPooledProviderClient: (String, String, String, Map<String, String>) -> OpenAiClient,
    /** 扩展本地存储；仅备份管理器需要。 */
    private val extensionStore: () -> ExtensionStore,
    /** 扩展启动入口；备份恢复后触发重新加载（与原 `{ extensionRepository.start() }` 同义）。 */
    private val startExtensions: suspend () -> Unit,
    /** 备份恢复后重新加载运行时 API Key 池，避免内存池与恢复后的 DataStore 脱节。 */
    private val reloadKeyPools: suspend () -> Unit = {}
) {
    val database: AgentDatabase by lazy { AgentDatabase.get(context) }

    // ---- 数据仓库：DAO 之上的领域读写 ----

    val personaRepository by lazy { PersonaRepository(database, database.personaDao()) }

    /** token 统计的记录访问（设置→Token 统计页用）。 */
    val tokenStatDao by lazy { database.tokenStatDao() }

    /** 已删除调用记录的历史累计存档（删除记录不清汇总）。 */
    val tokenStatArchiveDao by lazy { database.tokenStatArchiveDao() }

    /** 设备脚本（设置→设备自动化页用）。 */
    val deviceScriptDao by lazy { database.deviceScriptDao() }

    /** 备份与恢复。 */
    val backupManager by lazy {
        BackupManager(
            context,
            database,
            settingsStore(),
            database.sessionDao(),
            database.messageDao(),
            database.personaDao(),
            database.memoryDao(),
            database.scheduledTaskDao(),
            database.favoriteDao(),
            database.todoDao(),
            database.deviceScriptDao(),
            database.toolCallDao(),
            database.tokenStatDao(),
            database.tokenStatArchiveDao(),
            extensionStore(),
            { startExtensions() },
            TaskScheduler(context),
            { reloadKeyPools() }
        )
    }

    /** 收藏的消息（跨会话）。 */
    val favoriteRepository by lazy { FavoriteRepository(database.favoriteDao()) }

    private val memoryEmbedder by lazy {
        MemoryEmbedder(createPooledProviderClient) {
            val settings = cachedSettings()
            settings.embeddingModel.trim().takeIf { it.isNotEmpty() }?.let { model ->
                MemoryEmbeddingConfig(
                    baseUrl = settings.baseUrl,
                    apiKey = settings.apiKey,
                    apiPath = settings.apiPath,
                    headers = com.mobileagent.util.parseHeaders(settings.extraHeaders),
                    model = model
                )
            }
        }
    }

    val memoryRepository by lazy { MemoryRepository(database.memoryDao(), memoryEmbedder, RoomTransactionRunner(database)) }

    val scheduledTaskRepository by lazy {
        ScheduledTaskRepository(
            database.scheduledTaskDao(),
            TaskScheduler(context),
            database.scheduledRunDao(),
            RoomTransactionRunner(database)
        )
    }

    // ---- 会话与仓库：UI 直接消费的读模型 ----

    val chatRepository by lazy {
        ChatRepository(
            sessionDao = database.sessionDao(),
            messageDao = database.messageDao(),
            toolCallDao = database.toolCallDao(),
            taskStateDao = database.taskStateDao(),
            transactionRunner = RoomTransactionRunner(database)
        )
    }
}
