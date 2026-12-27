package com.mobileagent.data.repo

import com.mobileagent.data.db.FavoriteDao
import com.mobileagent.model.FavoriteEntity
import kotlinx.coroutines.flow.Flow

/** 收藏的消息（跨会话）。 */
class FavoriteRepository(private val dao: FavoriteDao) {

    fun observeAll(): Flow<List<FavoriteEntity>> = dao.observeAll()

    suspend fun add(content: String, role: String, model: String?) {
        if (content.isBlank()) return
        dao.insert(
            FavoriteEntity(
                content = content,
                role = role,
                model = model,
                createdAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun delete(id: Long) = dao.delete(id)
}
