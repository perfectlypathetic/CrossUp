package com.example.crossup.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface ClueDao {
    @Query("SELECT * FROM clues")
    fun getAll(): List<ClueEntity>

    @Query("SELECT * FROM clues WHERE updatedAt > :sinceMs")
    fun getUpdatedSince(sinceMs: Long): List<ClueEntity>

    @Query("SELECT COUNT(*) FROM clues")
    fun count(): Int

    @Query("SELECT COUNT(*) FROM clues")
    fun observeCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertAll(items: List<ClueEntity>)

    @Query("DELETE FROM clues WHERE clueKey = :clueKey")
    fun deleteByKey(clueKey: String)

    @Query("DELETE FROM clues WHERE clueKey = :clueKey AND word = :word")
    fun deleteEntry(clueKey: String, word: String)

    @Query("DELETE FROM clues")
    fun deleteAll()

    @Transaction
    fun replaceKeyAndInsert(oldKey: String?, newItems: List<ClueEntity>) {
        if (oldKey != null) deleteByKey(oldKey)
        if (newItems.isNotEmpty()) insertAll(newItems)
    }

    @Transaction
    fun replaceAll(items: List<ClueEntity>) {
        deleteAll()
        if (items.isNotEmpty()) insertAll(items)
    }
}

@Dao
interface LetterDao {
    @Query("SELECT * FROM letters ORDER BY id ASC")
    fun getAll(): List<LetterEntity>

    @Query("SELECT * FROM letters WHERE updatedAt > :sinceMs ORDER BY id ASC")
    fun getUpdatedSince(sinceMs: Long): List<LetterEntity>

    @Query("SELECT COUNT(*) FROM letters")
    fun count(): Int

    @Query("SELECT COUNT(*) FROM letters")
    fun observeCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertAll(items: List<LetterEntity>)

    @Query("DELETE FROM letters")
    fun deleteAll()

    @Transaction
    fun replaceAll(items: List<LetterEntity>) {
        deleteAll()
        if (items.isNotEmpty()) insertAll(items)
    }
}

@Dao
interface PendingDao {
    @Query("SELECT * FROM pending_sessions ORDER BY createdAt ASC")
    fun getAllSessions(): List<PendingSessionEntity>

    @Query("SELECT * FROM pending_items")
    fun getAllItems(): List<PendingItemEntity>

    @Query("SELECT COUNT(*) FROM pending_sessions")
    fun observeSessionCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM pending_items")
    fun observeItemCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertSession(session: PendingSessionEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertItems(items: List<PendingItemEntity>)

    @Query("DELETE FROM pending_items WHERE sessionId = :sessionId")
    fun deleteItemsForSession(sessionId: String)

    @Query("DELETE FROM pending_sessions WHERE id = :sessionId")
    fun deleteSession(sessionId: String)

    @Query("DELETE FROM pending_sessions")
    fun deleteAllSessions()

    @Transaction
    fun replaceAll(sessions: List<PendingSessionEntity>, items: List<PendingItemEntity>) {
        deleteAllSessions()
        for (s in sessions) upsertSession(s)
        if (items.isNotEmpty()) upsertItems(items)
    }

    @Transaction
    fun saveSession(session: PendingSessionEntity, items: List<PendingItemEntity>) {
        upsertSession(session)
        deleteItemsForSession(session.id)
        if (items.isNotEmpty()) upsertItems(items)
    }
}

@Dao
interface SyncMetaDao {
    @Query("SELECT * FROM sync_meta WHERE `key` = :key LIMIT 1")
    fun get(key: String): SyncMetaEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsert(meta: SyncMetaEntity)

    @Transaction
    fun bumpRevision(key: String, nowMs: Long = System.currentTimeMillis()): Long {
        val next = (get(key)?.revision ?: 0L) + 1L
        upsert(SyncMetaEntity(key, next, nowMs))
        return next
    }
}
