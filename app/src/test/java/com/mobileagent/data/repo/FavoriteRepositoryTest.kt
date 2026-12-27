package com.mobileagent.data.repo

import com.mobileagent.data.db.FavoriteDao
import com.mobileagent.model.FavoriteEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class FavoriteRepositoryTest {

    private class FakeFavoriteDao : FavoriteDao {
        private val rows = MutableStateFlow<List<FavoriteEntity>>(emptyList())
        private var nextId = 1L

        override fun observeAll(): Flow<List<FavoriteEntity>> = rows
        override suspend fun all(): List<FavoriteEntity> = rows.value
        override suspend fun clear() { rows.value = emptyList() }
        override suspend fun insert(favorite: FavoriteEntity): Long {
            val id = nextId++
            rows.value = rows.value + favorite.copy(id = id)
            return id
        }
        override suspend fun insertAll(favorites: List<FavoriteEntity>) {
            rows.value = rows.value + favorites.map { it.copy(id = nextId++) }
        }
        override suspend fun delete(id: Long) {
            rows.value = rows.value.filterNot { it.id == id }
        }
    }

    @Test
    fun `add and delete are reflected by observed favorites`() = runBlocking {
        val repository = FavoriteRepository(FakeFavoriteDao())

        repository.add("保存的回答", "assistant", "model-a")
        val added = repository.observeAll().first()
        assertEquals(1, added.size)
        assertEquals("保存的回答", added.single().content)
        assertEquals("assistant", added.single().role)

        repository.delete(added.single().id)
        assertEquals(emptyList<FavoriteEntity>(), repository.observeAll().first())
    }

    @Test
    fun `blank favorites are ignored`() = runBlocking {
        val repository = FavoriteRepository(FakeFavoriteDao())
        repository.add("   ", "assistant", null)
        assertEquals(emptyList<FavoriteEntity>(), repository.observeAll().first())
    }
}
