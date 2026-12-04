package com.example.crossup

import android.app.Application
import android.os.StrictMode
import com.example.crossup.ai.TdkDb
import kotlinx.coroutines.launch

/**
 * Uygulama giriş noktası: süreç başlatıldığında log/çökme yakalayıcıyı ve TDK sözlük ön-ısıtmasını başlatır.
 * Debug derlemelerde ana iş parçacığı G/Ç ve sızıntı denetimi için StrictMode (loglama kipinde) etkinleştirilir.
 */
class CrossUpApp : Application() {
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
        AppScope.launch {
            TdkDb.get(this@CrossUpApp).ensureLoaded()
        }
    }
}
