package com.mobileagent.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.mobileagent.model.FavoriteEntity
import androidx.room.OnConflictStrategy
import kotlinx.coroutines.flow.Flow


@Dao
interface FavoriteDao {

    @Query("SELECT * FROM favorites ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<FavoriteEntity>>

    @Query("SELECT * FROM favorites ORDER BY id ASC")
    suspend fun all(): List<FavoriteEntity>

    @Query("DELETE FROM favorites")
    suspend fun clear()

    @Insert
    suspend fun insert(favorite: FavoriteEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(favorites: List<FavoriteEntity>)

    @Query("DELETE FROM favorites WHERE id = :id")
    suspend fun delete(id: Long)
}
