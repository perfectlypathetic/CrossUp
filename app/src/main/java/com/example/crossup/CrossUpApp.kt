package com.example.crossup

import android.app.Application
import android.content.Context
import android.os.StrictMode
import android.os.SystemClock
import com.example.crossup.ai.AndroidTdkDb
import com.example.crossup.ai.ClueDb
import com.example.crossup.ai.LetterDb
import com.example.crossup.ai.PendingStore
import com.example.crossup.ai.TdkDb
import com.example.crossup.ai.TfliteIconEmbedder
import com.example.crossup.di.AppContainer
import com.example.crossup.logging.CoreLog
import com.example.crossup.logging.CoreLogSink
import com.example.crossup.logging.StartupMetrics
import com.example.crossup.logging.StartupTimingSnapshot
import com.example.crossup.logging.TelemetryStore
import com.example.crossup.security.AppIntegrityChecker
import com.example.crossup.service.BackupSyncScheduler
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
            val t0 = SystemClock.elapsedRealtime()
            val integrityJob = async {
                val integrity = AppIntegrityChecker.check(this@CrossUpApp)
                GameLog.i("Integrity", integrity.summaryLabel())
                Updater.pruneOldCachedApks(this@CrossUpApp)
                BackupSyncScheduler.scheduleIfNeeded(this@CrossUpApp)
            }
            val tdkJob = async(Dispatchers.IO) {
                val s = SystemClock.elapsedRealtime()
                val ok = tdkDb.ensureLoaded()
                AndroidTdkDb.notifyReady(ok)
                SystemClock.elapsedRealtime() - s
            }
            val dbJob = async(Dispatchers.IO) {
                val s = SystemClock.elapsedRealtime()
                clueDb.ensureLoaded()
                letterDb.ensureLoaded()
                pendingStore.ensureLoaded()
                val elapsedDb = SystemClock.elapsedRealtime() - s
                GameLog.event(
                    "startup_db_loaded",
                    mapOf(
                        "clueCount" to clueDb.peekSize(),
                        "letterCount" to letterDb.peekSize(),
                        "pendingSessions" to pendingStore.peekSessionCount(),
                        "loadMs" to elapsedDb
                    )
                )
                elapsedDb
            }
            val visionJob = async(Dispatchers.IO) {
                val s = SystemClock.elapsedRealtime()
                iconEmbedder.ensureInitialized()
                SystemClock.elapsedRealtime() - s
            }
            val tdkMs = tdkJob.await()
            val dbMs = dbJob.await()
            val visionMs = visionJob.await()
            integrityJob.await()
            val totalMs = SystemClock.elapsedRealtime() - t0
            StartupMetrics.latest = StartupTimingSnapshot(totalMs, tdkMs, dbMs, visionMs)
            GameLog.i("Startup", "ön-ısıtma tamam: toplam=${totalMs}ms (tdk=${tdkMs}ms db=${dbMs}ms görselAI=${visionMs}ms)")
            GameLog.event(
                "startup_ready",
                mapOf("totalMs" to totalMs, "tdkMs" to tdkMs, "dbMs" to dbMs, "visionMs" to visionMs)
            )
        }
    }
}
