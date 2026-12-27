package com.mobileagent.data.repo

import androidx.room.withTransaction
import com.mobileagent.data.db.AgentDatabase
import com.mobileagent.data.db.PersonaDao
import com.mobileagent.model.PersonaEntity
import kotlinx.coroutines.flow.Flow

/**
 * 助手（人设）仓库。
 *
 * 1.21.2 起会话按助手分组：删除助手必须连带删掉它绑定的会话（消息靠 messages 表对
 * sessions 的外键 ON DELETE CASCADE 跟删）。两条删除入口（设置页 [com.mobileagent.ui.settings.SettingsViewModel]
 * 与 AI 的 assistant 工具 [com.mobileagent.agent.tools.AssistantTool]）都必须走
 * [deleteWithSessions]，不能各自拼逻辑，否则两边行为会漂移。
 *
 * 之所以不用 ForeignKey 把 sessions.personaId 绑到 personas：给已有表加外键会让 Room
 * 生成「重建表 + 搬数据」的迁移，对存量库风险大；改在仓库层用事务保证原子性。
 */
class PersonaRepository(
    private val database: AgentDatabase,
    private val personaDao: PersonaDao
) {

    fun observeAll(): Flow<List<PersonaEntity>> = personaDao.observeAll()

    suspend fun get(id: Long): PersonaEntity? = personaDao.findById(id)

    suspend fun add(name: String, systemPrompt: String): Long {
        val now = System.currentTimeMillis()
        return personaDao.insert(
            PersonaEntity(name = name, systemPrompt = systemPrompt, createdAt = now, updatedAt = now)
        )
    }

    suspend fun update(persona: PersonaEntity) =
        personaDao.update(persona.copy(updatedAt = System.currentTimeMillis()))

    /**
     * 删除助手并连带删除它绑定的全部会话，返回被删掉的会话数。
     *
     * 两步必须在同一事务里：先删会话再删助手，避免中途失败留下「助手没了但会话还挂着
     * 一个已不存在的 personaId」的孤儿数据。personaId = -1（默认助手）没有实体行，
     * 走不到这里——它的会话不会被误删。
     */
    suspend fun deleteWithSessions(id: Long): Int = database.withTransaction {
        // task_states 无外键；同时连带清理历史遗留 personaId=-1 但 parentSessionId 指向主会话的子代理会话。
        val allSessions = database.sessionDao().all()
        val mainIds = allSessions.asSequence().filter { it.personaId == id }.map { it.id }.toSet()
        val childIds = allSessions.asSequence()
            .filter { it.parentSessionId != null && it.parentSessionId in mainIds }
            .map { it.id }
            .toList()
        val targetIds = (mainIds + childIds).toList()
        database.taskStateDao().deleteByPersona(id)
        var removedSessions = 0
        targetIds.chunked(500).forEach { chunk ->
            database.taskStateDao().deleteBySessionIds(chunk)
            database.toolCallDao().deleteBySessionIds(chunk)
            database.messageDao().deleteBySessionIds(chunk)
            removedSessions += database.sessionDao().deleteByIds(chunk)
        }
        personaDao.delete(id)
        removedSessions
    }
}
