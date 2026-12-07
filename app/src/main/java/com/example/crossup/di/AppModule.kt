package com.example.crossup.di

import android.content.Context
import com.example.crossup.ai.AndroidIconClassifier
import com.example.crossup.ai.AndroidTdkDb
import com.example.crossup.ai.ClueDb
import com.example.crossup.ai.IconClassifier
import com.example.crossup.ai.LetterDb
import com.example.crossup.ai.PendingStore
import com.example.crossup.ai.TdkDb
import com.example.crossup.ai.TdkMatcher
import com.example.crossup.ai.TfliteIconEmbedder
import com.example.crossup.data.ClueDao
import com.example.crossup.data.CrossUpDatabase
import com.example.crossup.data.LetterDao
import com.example.crossup.data.PendingDao
import com.example.crossup.game.GameController
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Her yeni yakalama oturumu için taze bir [GameController] üreten Hilt fabrikası.
 */
@Singleton
class GameControllerFactory @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val clueDb: ClueDb,
    private val letterDb: LetterDb,
    private val pendingStore: PendingStore,
    private val tdkDb: TdkDb,
    private val iconClassifier: IconClassifier
) {
    fun create(): GameController =
        GameController(
            ctx = ctx,
            db = clueDb,
            letterDb = letterDb,
            pendingStore = pendingStore,
            tdk = TdkMatcher(ctx, tdkDb),
            iconClassifier = iconClassifier
        )
}

/**
 * Uygulama çapındaki tekil bağımlılıkları sağlayan Hilt DI modülü.
 */
@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext ctx: Context): CrossUpDatabase =
        CrossUpDatabase.create(ctx)

    @Provides
    fun provideClueDao(db: CrossUpDatabase): ClueDao = db.clueDao()

    @Provides
    fun provideLetterDao(db: CrossUpDatabase): LetterDao = db.letterDao()

    @Provides
    fun providePendingDao(db: CrossUpDatabase): PendingDao = db.pendingDao()

    @Provides
    @Singleton
    fun provideClueDb(@ApplicationContext ctx: Context, db: CrossUpDatabase): ClueDb =
        ClueDb.create(ctx, db)

    @Provides
    @Singleton
    fun provideLetterDb(@ApplicationContext ctx: Context, db: CrossUpDatabase): LetterDb =
        LetterDb.create(ctx, db)

    @Provides
    @Singleton
    fun providePendingStore(@ApplicationContext ctx: Context, db: CrossUpDatabase): PendingStore =
        PendingStore.create(ctx, db)

    @Provides
    @Singleton
    fun provideTdkDb(@ApplicationContext ctx: Context): TdkDb =
        AndroidTdkDb.create(ctx)

    @Provides
    @Singleton
    fun provideIconEmbedder(@ApplicationContext ctx: Context): TfliteIconEmbedder =
        TfliteIconEmbedder(ctx)

    @Provides
    @Singleton
    fun provideIconClassifier(
        @ApplicationContext ctx: Context,
        embedder: TfliteIconEmbedder
    ): IconClassifier = AndroidIconClassifier.fromAssets(ctx, embedder)
}
