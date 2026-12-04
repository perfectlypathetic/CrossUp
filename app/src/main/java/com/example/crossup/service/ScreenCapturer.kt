package com.example.crossup.service

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.WindowManager
import com.example.crossup.GameLog
import kotlinx.coroutines.delay

/**
 * MediaProjection + ImageReader + VirtualDisplay yaşam döngüsünü ve ekran karesi yakalamayı yönetir.
 * Android 14+ tek kullanımlık projection token'ı için tek bir VirtualDisplay tutulur.
 */
class ScreenCapturer(
    private val context: Context,
    private val wm: WindowManager
) {
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vd: VirtualDisplay? = null
    private val thread = HandlerThread("cap").apply { start() }
    private val lock = Any()
    private var held: Image? = null
    @Volatile private var heldAt = 0L
    @Volatile private var frames = 0

    fun start(resultCode: Int, data: Intent, onProjectionStopped: () -> Unit) {
        stopSession()
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(resultCode, data)
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (projection !== proj) return
                GameLog.w("Service", "MediaProjection durduruldu (sistem/kullanıcı) → servis kapanıyor")
                onProjectionStopped()
            }
        }, Handler(Looper.getMainLooper()))

        val b = wm.currentWindowMetrics.bounds
        val w = b.width()
        val h = b.height()
        val rdr = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3).apply {
            setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                synchronized(lock) {
                    held?.close()
                    held = img
                    heldAt = System.currentTimeMillis()
                    frames++
                }
            }, Handler(thread.looper))
        }
        reader = rdr
        val dpi = context.resources.displayMetrics.densityDpi
        vd = proj.createVirtualDisplay(
            "crossup", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, rdr.surface, null, null
        )
        GameLog.i("Service", "yakalama kuruldu: ${w}x${h} dpi=$dpi")
    }

    fun latestBitmap(): Bitmap? = synchronized(lock) { held?.toBitmap() }

    fun frameCount(): Int = frames

    suspend fun capture(label: String = "ekran", setOverlayVisible: (Boolean) -> Unit): Bitmap {
        val t0 = System.currentTimeMillis()
        val framesBefore = frames
        setOverlayVisible(false)
        delay(700) // overlay kaybolsun, yeni kare gelsin (panel yakalanmasın)
        var extra = 0
        while (frames == framesBefore && extra < 300) {
            delay(50)
            extra += 50
        }
        val got = synchronized(lock) {
            val b = held?.toBitmap()
            val age = if (heldAt > 0L) System.currentTimeMillis() - heldAt else -1L
            Pair(b, age)
        }
        val bmp = got.first
        val age = got.second
        setOverlayVisible(true)
        GameLog.i(
            "Capture",
            "ekran yakalandı ($label): ${if (bmp == null) "KARE YOK" else "${bmp.width}x${bmp.height}"} | " +
                "son kare ${age}ms önce geldi | toplam kare=$frames (bekleme sırasında yeni=${frames - framesBefore}) | " +
                "süre=${System.currentTimeMillis() - t0}ms | ${GameLog.mem()}"
        )
        if (bmp == null) {
            GameLog.e("Capture", "ekran karesi alınamadı")
            error("Ekran karesi alınamadı")
        }
        if (age > 5000) {
            GameLog.w("Capture", "UYARI: son kare ${age}ms önce geldi. Ekran değişmediği için eski kare olabilir.")
        }
        GameLog.d("Capture", "ekran görüntüsü dosyası: " + GameLog.saveShot(bmp, label))
        return bmp
    }

    fun stopSession() {
        synchronized(lock) {
            held?.close()
            held = null
            heldAt = 0L
            frames = 0
        }
        vd?.release()
        vd = null
        reader?.close()
        reader = null
        val oldProj = projection
        projection = null
        oldProj?.stop()
    }

    fun release() {
        stopSession()
        thread.quitSafely()
    }

    private fun Image.toBitmap(): Bitmap {
        val p = planes[0]
        val rowPad = p.rowStride - p.pixelStride * width
        val full = Bitmap.createBitmap(width + rowPad / p.pixelStride, height, Bitmap.Config.ARGB_8888)
        p.buffer.rewind()
        full.copyPixelsFromBuffer(p.buffer)
        return Bitmap.createBitmap(full, 0, 0, width, height)
    }
}
