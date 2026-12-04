package com.example.crossup.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        ClueEntity::class,
        LetterEntity::class,
        PendingSessionEntity::class,
        PendingItemEntity::class,
        SyncMetaEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class CrossUpDatabase : RoomDatabase() {
    abstract fun clueDao(): ClueDao
    abstract fun letterDao(): LetterDao
    abstract fun pendingDao(): PendingDao
    abstract fun syncMetaDao(): SyncMetaDao

    companion object {
        private const val DB_NAME = "crossup.db"

        fun create(ctx: Context): CrossUpDatabase =
            Room.databaseBuilder(ctx.applicationContext, CrossUpDatabase::class.java, DB_NAME)
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .allowMainThreadQueries()
                .build()
    }
}
