package com.phoneperiph.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface PairedDeviceDao {
    @Query("SELECT * FROM paired_devices WHERE id = :id LIMIT 1")
    fun observeById(id: String): Flow<PairedDevice?>

    @Query("SELECT * FROM paired_devices WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): PairedDevice?

    @Query("SELECT * FROM paired_devices ORDER BY lastSeen DESC")
    fun observeAll(): Flow<List<PairedDevice>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(device: PairedDevice)
}
