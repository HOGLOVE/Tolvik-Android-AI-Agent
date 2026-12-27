package com.mobileagent.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.mobileagent.model.PersonaEntity
import androidx.room.OnConflictStrategy
import kotlinx.coroutines.flow.Flow


@Dao
interface PersonaDao {

    @Query("SELECT * FROM personas ORDER BY id ASC")
    fun observeAll(): Flow<List<PersonaEntity>>

    @Query("SELECT * FROM personas ORDER BY id ASC")
    suspend fun all(): List<PersonaEntity>

    @Query("DELETE FROM personas")
    suspend fun clear()

    @Query("SELECT * FROM personas WHERE id = :id")
    suspend fun findById(id: Long): PersonaEntity?

    @Insert
    suspend fun insert(persona: PersonaEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(personas: List<PersonaEntity>)

    @Update
    suspend fun update(persona: PersonaEntity)

    @Query("DELETE FROM personas WHERE id = :id")
    suspend fun delete(id: Long)
}
