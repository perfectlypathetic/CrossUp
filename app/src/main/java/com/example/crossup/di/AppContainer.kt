package com.example.crossup.di

import android.content.Context
import com.example.crossup.CrossUpApp
import com.example.crossup.ai.ClueDb
import com.example.crossup.ai.IconClassifier
import com.example.crossup.ai.LetterDb
import com.example.crossup.ai.PendingStore
import com.example.crossup.ai.TdkDb
import com.example.crossup.ai.TdkMatcher
import com.example.crossup.data.CrossUpDatabase
import com.example.crossup.game.GameController

/**
 * Uygulama bağımlılık konteyneri (manuel DI).
 * Veritabanı, önbellekler ve oyun denetleyicisi için tek sahiplik noktası sağlar.
 */
class AppContainer(ctx: Context) {
    val appContext: Context = ctx.applicationContext

    val database: CrossUpDatabase by lazy { CrossUpDatabase.create(appContext) }
    val clueDb: ClueDb by lazy { ClueDb.create(appContext, database) }
    val letterDb: LetterDb by lazy { LetterDb.create(appContext, database) }
    val pendingStore: PendingStore by lazy { PendingStore.create(appContext, database) }
    val tdkDb: TdkDb by lazy { TdkDb.get(appContext) }
    val iconClassifier: IconClassifier by lazy { IconClassifier.fromAssets(appContext) }

    fun createTdkMatcher(): TdkMatcher = TdkMatcher(appContext)

    fun createGameController(): GameController =
        GameController(
            ctx = appContext,
            db = clueDb,
            letterDb = letterDb,
            pendingStore = pendingStore,
            tdk = createTdkMatcher(),
            iconClassifier = iconClassifier
        )

    companion object {
        @Volatile private var fallback: AppContainer? = null

        fun from(ctx: Context): AppContainer {
            val app = ctx.applicationContext
            if (app is CrossUpApp) return app.container
            return fallback ?: synchronized(this) {
                fallback ?: AppContainer(app).also { fallback = it }
            }
        }
    }
}
