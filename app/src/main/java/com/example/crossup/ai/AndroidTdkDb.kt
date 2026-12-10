package com.example.crossup.ai

import android.content.Context
import android.util.Log
import com.example.crossup.GameLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Android varlıkları (`assets/tdk.bin`, `assets/tdk.txt`) ve uygulama dosyaları (`filesDir/tdk.txt`)
 * üzerinden [TdkDb] yükleyici köprüsü.
 */
object AndroidTdkDb {
    private const val TAG = "TdkDb"

    @Volatile
    private var inst: TdkDb? = null

    private val _readyFlow = MutableStateFlow(false)
    val readyFlow: StateFlow<Boolean> = _readyFlow.asStateFlow()

    fun notifyReady(ready: Boolean) {
        if (ready) _readyFlow.value = true
    }

    fun get(ctx: Context): TdkDb =
        inst ?: synchronized(this) {
            inst ?: create(ctx.applicationContext).also { inst = it }
        }

    fun create(ctx: Context): TdkDb {
        val app = ctx.applicationContext
        return TdkDb { db -> loadFromAndroid(app, db) }.also { db ->
            db.addOnLoadedListener { _readyFlow.value = true }
        }
    }

    private fun localFile(ctx: Context): File = File(ctx.filesDir, TdkDb.ASSET)

    private fun openAsset(ctx: Context): InputStream {
        val local = localFile(ctx)
        if (local.exists() && local.length() > 0) return local.inputStream()
        val assets = ctx.assets
        try {
            return assets.open(TdkDb.ASSET)
        } catch (e: IOException) {
            val names = runCatching { assets.list("")?.toList() }.getOrNull().orEmpty()
            val alt = names.firstOrNull { it.startsWith("tdk", ignoreCase = true) }
            if (alt != null) return assets.open(alt)
            val found = if (names.isEmpty()) "assets klasörü boş/yok" else names.take(8).joinToString(",")
            throw IOException("assets'te tdk.txt yok. Bulunanlar: $found", e)
        }
    }

    private fun loadFromAndroid(ctx: Context, db: TdkDb): Boolean {
        val t0 = System.currentTimeMillis()
        GameLog.i(TAG, "sözlük yükleniyor…")
        return try {
            val local = localFile(ctx)
            val hasLocal = local.exists() && local.length() > 0
            if (!hasLocal) {
                val binLoaded = runCatching {
                    ctx.assets.open(TdkDb.BINARY_ASSET).use { inp ->
                        db.loadBinaryStream(BufferedInputStream(inp, 64 * 1024))
                    }
                }
                val stemCount = binLoaded.getOrNull()
                if (stemCount != null) {
                    Log.i(TAG, "TDK ikili indeksten yüklendi: ${db.wordCount} kelime, $stemCount kök")
                    GameLog.i(
                        TAG,
                        "TDK yüklendi: ${db.wordCount} kelime, $stemCount kök, ${System.currentTimeMillis() - t0} ms, kaynak=assets(ikili indeks)"
                    )
                    return true
                }
                binLoaded.exceptionOrNull()?.let { ex ->
                    GameLog.d(TAG, "ikili indeks atlandı (${ex.message}), metin sözlüğe düşülüyor")
                }
            }
            val stemCount = openAsset(ctx).use { inp -> db.loadTextStream(inp) }
            Log.i(TAG, "TDK yüklendi: ${db.wordCount} kelime, $stemCount kök")
            GameLog.i(
                TAG,
                "TDK yüklendi: ${db.wordCount} kelime, $stemCount kök, ${System.currentTimeMillis() - t0} ms, " +
                    "kaynak=${if (hasLocal) "telefona yüklenmiş kopya" else "assets"}"
            )
            true
        } catch (e: Throwable) {
            val msg = (e.message ?: e.javaClass.simpleName).take(120)
            db.markLoadError(msg)
            Log.w(TAG, "TDK yüklenemedi: $msg")
            GameLog.e(TAG, "TDK YÜKLENEMEDİ: $msg", e)
            false
        }
    }

    @Synchronized
    fun installFrom(ctx: Context, db: TdkDb, inp: InputStream): Boolean {
        val app = ctx.applicationContext
        return try {
            val f = localFile(app)
            val t = File(app.filesDir, "tdk.txt.tmp")
            t.outputStream().use { out -> inp.copyTo(out) }
            if (t.length() == 0L) throw IOException("seçilen dosya boş")
            f.delete()
            if (!t.renameTo(f)) {
                t.copyTo(f, overwrite = true)
                t.delete()
            }
            db.resetLoaded()
            db.ensureLoaded()
        } catch (e: Throwable) {
            val msg = (e.message ?: e.javaClass.simpleName).take(120)
            db.markLoadError(msg)
            GameLog.e(TAG, "TDK dosyası kurulamadı: $msg", e)
            false
        }
    }
}
