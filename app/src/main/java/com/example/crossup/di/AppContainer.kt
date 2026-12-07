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
import com.example.crossup.data.CrossUpDatabase
import com.example.crossup.game.GameController
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

/**
 * Statik yardımcıların (`ClueDb.get`, `LetterDb.get`, `PendingStore.get`) Hilt tekillerine erişim kapısı.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface CrossUpEntryPoint {
    fun clueDb(): ClueDb
    fun letterDb(): LetterDb
    fun pendingStore(): PendingStore
    fun tdkDb(): TdkDb
    fun iconClassifier(): IconClassifier
    fun iconEmbedder(): TfliteIconEmbedder
    fun gameControllerFactory(): GameControllerFactory
}

/**
 * Geriye dönük uyumlu bağımlılık erişim noktası.
 * Uygulama içinde doğrudan Hilt tekillerine delege eder; Hilt dışı birim testlerinde yerel fallback kurar.
 */
class AppContainer private constructor(
    ctx: Context,
    private val entryPoint: CrossUpEntryPoint?
) {
    constructor(ctx: Context) : this(ctx, null)

    val appContext: Context = ctx.applicationContext

    private val localDb: CrossUpDatabase by lazy { CrossUpDatabase.create(appContext) }
    val clueDb: ClueDb by lazy { entryPoint?.clueDb() ?: ClueDb.create(appContext, localDb) }
    val letterDb: LetterDb by lazy { entryPoint?.letterDb() ?: LetterDb.create(appContext, localDb) }
    val pendingStore: PendingStore by lazy { entryPoint?.pendingStore() ?: PendingStore.create(appContext, localDb) }
    val tdkDb: TdkDb by lazy { entryPoint?.tdkDb() ?: AndroidTdkDb.create(appContext) }
    val iconEmbedder: TfliteIconEmbedder by lazy { entryPoint?.iconEmbedder() ?: TfliteIconEmbedder(appContext) }
    val iconClassifier: IconClassifier by lazy {
        entryPoint?.iconClassifier() ?: AndroidIconClassifier.fromAssets(appContext, iconEmbedder)
    }

    fun createTdkMatcher(): TdkMatcher = TdkMatcher(appContext, tdkDb)

    fun createGameController(): GameController =
        entryPoint?.gameControllerFactory()?.create()
            ?: GameController(
                ctx = appContext,
                db = clueDb,
                letterDb = letterDb,
                pendingStore = pendingStore,
                tdk = createTdkMatcher(),
                iconClassifier = iconClassifier
            )

    companion object {
        @Volatile
        private var fallback: AppContainer? = null

        fun from(ctx: Context): AppContainer {
            val app = ctx.applicationContext
            val ep = runCatching {
                EntryPointAccessors.fromApplication(app, CrossUpEntryPoint::class.java)
            }.getOrNull()
            if (ep != null) return AppContainer(app, ep)
            return fallback ?: synchronized(this) {
                fallback ?: AppContainer(app, null).also { fallback = it }
            }
        }
    }
}
