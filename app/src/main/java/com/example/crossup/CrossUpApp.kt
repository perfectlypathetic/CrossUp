package com.example.crossup

import android.app.Application
import android.content.Context
import android.os.StrictMode
import com.example.crossup.di.AppContainer
import com.example.crossup.logging.TelemetryStore
import com.example.crossup.security.AppIntegrityChecker
import kotlinx.coroutines.launch

/**
 * Uygulama giriş noktası: bağımlılık konteynerini, log/çökme yakalayıcıyı ve TDK ön-ısıtmasını başlatır.
 * Debug derlemelerde ana iş parçacığı G/Ç ve sızıntı denetimi için StrictMode (loglama kipinde) etkinleştirilir.
 */
class CrossUpApp : Application() {
    val container: AppContainer by lazy { AppContainer(this) }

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
        TelemetryStore.init(this)
        AppScope.launch {
            val integrity = AppIntegrityChecker.check(this@CrossUpApp)
            GameLog.i("Integrity", integrity.summaryLabel())
            Updater.pruneOldCachedApks(this@CrossUpApp)
            container.tdkDb.ensureLoaded()
            container.clueDb
            container.letterDb
            container.pendingStore
        }
    }
}
