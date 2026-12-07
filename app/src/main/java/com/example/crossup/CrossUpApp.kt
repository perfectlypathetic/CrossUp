package com.example.crossup

import android.app.Application
import android.content.Context
import android.os.StrictMode
import com.example.crossup.ai.ClueDb
import com.example.crossup.ai.LetterDb
import com.example.crossup.ai.PendingStore
import com.example.crossup.ai.TdkDb
import com.example.crossup.ai.TfliteIconEmbedder
import com.example.crossup.di.AppContainer
import com.example.crossup.logging.CoreLog
import com.example.crossup.logging.CoreLogSink
import com.example.crossup.logging.TelemetryStore
import com.example.crossup.security.AppIntegrityChecker
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Uygulama giriş noktası: Hilt DI, çekirdek log köprüsü, çökme yakalayıcı ve TDK/TFLite ön-ısıtmasını başlatır.
 * Debug derlemelerde ana iş parçacığı G/Ç ve sızıntı denetimi için StrictMode (loglama kipinde) etkinleştirilir.
 */
@HiltAndroidApp
class CrossUpApp : Application() {
    @Inject lateinit var tdkDb: TdkDb

    @Inject lateinit var clueDb: ClueDb

    @Inject lateinit var letterDb: LetterDb

    @Inject lateinit var pendingStore: PendingStore

    @Inject lateinit var iconEmbedder: TfliteIconEmbedder

    val container: AppContainer by lazy { AppContainer.from(this) }

    companion object {
        fun container(ctx: Context): AppContainer = AppContainer.from(ctx)
    }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .detectNetwork()
                    .penaltyLog()
                    .build()
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects()
                    .detectActivityLeaks()
                    .penaltyLog()
                    .build()
            )
        }
        GameLog.init(this)
        CoreLog.sink = object : CoreLogSink {
            override fun d(tag: String, msg: String) = GameLog.d(tag, msg)
            override fun i(tag: String, msg: String) = GameLog.i(tag, msg)
            override fun w(tag: String, msg: String) = GameLog.w(tag, msg)
            override fun e(tag: String, msg: String, t: Throwable?) = GameLog.e(tag, msg, t)
            override fun event(type: String, fields: Map<String, Any?>) = GameLog.event(type, fields)
        }
        TelemetryStore.init(this)
        AppScope.launch {
            val integrity = AppIntegrityChecker.check(this@CrossUpApp)
            GameLog.i("Integrity", integrity.summaryLabel())
            Updater.pruneOldCachedApks(this@CrossUpApp)
            tdkDb.ensureLoaded()
            clueDb.size()
            letterDb.size()
            pendingStore.sessionCount()
            iconEmbedder.ensureInitialized()
        }
    }
}
