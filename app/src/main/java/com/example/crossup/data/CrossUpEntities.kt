package com.example.crossup.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "clues",
    primaryKeys = ["clueKey", "word"]
)
data class ClueEntity(
    val clueKey: String,
    val word: String,
    val updatedAt: Long
)

@Entity(
    tableName = "letters",
    indices = [Index(value = ["bits", "letter"], unique = true)]
)
data class LetterEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bits: String,
    val aspect: Float,
    val letter: String,
    val updatedAt: Long
)

@Entity(tableName = "pending_sessions")
data class PendingSessionEntity(
    @PrimaryKey val id: String,
    val createdAt: Long,
    val updatedAt: Long,
    val slotIdsJson: String,
    val shotFile: String,
    val dismissedJson: String,
    val clueKeysJson: String
)

@Entity(
    tableName = "pending_items",
    primaryKeys = ["sessionId", "id"],
    foreignKeys = [
        ForeignKey(
            entity = PendingSessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("sessionId")]
)
data class PendingItemEntity(
    val sessionId: String,
    val id: String,
    val clueKey: String,
    val length: Int,
    val pattern: String,
    val word: String,
    val arrow: String,
    val row: Int,
    val col: Int,
    val clueFile: String,
    val typed: String,
    val checked: Boolean
)

@Entity(tableName = "sync_meta")
data class SyncMetaEntity(
    @PrimaryKey val key: String,
    val revision: Long,
    val updatedAt: Long
)
