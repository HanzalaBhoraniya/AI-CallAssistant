package com.latens0x.silentcallai.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import kotlinx.serialization.Serializable

@Serializable
data class ChatTurn(
    val speaker: String, // "AI" or "Caller"
    val text: String,
    val timestampMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "call_records")
data class CallRecordEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val callerNumber: String,
    val callerName: String,
    val timestampMs: Long,
    val durationSeconds: Int,
    val urgency: String, // "URGENT", "NORMAL", "SPAM"
    val summary: String,
    val transcriptJson: String,
    val sourceType: String = "SIP" // "SIP" or "SANDBOX"
)
