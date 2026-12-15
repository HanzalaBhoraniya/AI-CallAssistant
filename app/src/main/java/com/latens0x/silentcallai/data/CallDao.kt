package com.latens0x.silentcallai.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface CallDao {

    @Query("SELECT * FROM call_records ORDER BY timestampMs DESC")
    fun observeAllCalls(): Flow<List<CallRecordEntity>>

    @Query(
        """
        SELECT * FROM call_records
        WHERE callerNumber LIKE '%' || :query || '%'
           OR callerName LIKE '%' || :query || '%'
           OR summary LIKE '%' || :query || '%'
           OR transcriptJson LIKE '%' || :query || '%'
           OR urgency LIKE '%' || :query || '%'
        ORDER BY timestampMs DESC
        """
    )
    fun searchCalls(query: String): Flow<List<CallRecordEntity>>

    @Query("SELECT * FROM call_records WHERE id = :id LIMIT 1")
    suspend fun getCallById(id: Long): CallRecordEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCall(record: CallRecordEntity): Long

    @Query("DELETE FROM call_records WHERE id = :id")
    suspend fun deleteCallById(id: Long)

    @Query("DELETE FROM call_records")
    suspend fun deleteAll()
}
