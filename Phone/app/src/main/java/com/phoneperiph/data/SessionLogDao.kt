package com.phoneperiph.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SessionLogDao {
    @Query("SELECT * FROM session_logs ORDER BY startedAt DESC LIMIT :limit")
    fun observeRecent(limit: Int = 50): Flow<List<SessionLog>>

    @Insert
    suspend fun insert(log: SessionLog): Long

    @Query("UPDATE session_logs SET endedAt = :endedAt, avgRttMs = :avgRttMs WHERE id = :id")
    suspend fun finishSession(id: Long, endedAt: Long, avgRttMs: Double?)
}
