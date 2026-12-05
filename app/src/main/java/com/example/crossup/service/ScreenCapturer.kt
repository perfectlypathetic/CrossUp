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
import com.example.crossup.parser.BitmapPixelSource
import com.example.crossup.parser.FrameStabilizer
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

    data class CapturedFrame(
        val primary: Bitmap,
        val previous: Bitmap?,
        val stable: Boolean,
        val attempts: Int,
        val boardDiff: Double,
        val scoreDiff: Double
    )

    fun latestBitmap(): Bitmap? = synchronized(lock) { held?.toBitmap() }

    fun frameCount(): Int = frames

    suspend fun capture(label: String = "ekran", setOverlayVisible: (Boolean) -> Unit): Bitmap {
        val cf = captureStable(label = label, setOverlayVisible = setOverlayVisible)
        cf.previous?.let { prev -> if (prev !== cf.primary) runCatching { prev.recycle() } }
        return cf.primary
    }

    /**
     * Overlay gizlendikten sonra ardışık kareleri karşılaştırarak tahta/animasyon sabitlenene kadar bekler.
     */
    suspend fun captureStable(
        label: String = "ekran",
        maxWaitMs: Long = 1200L,
        setOverlayVisible: (Boolean) -> Unit
    ): CapturedFrame {
        val t0 = System.currentTimeMillis()
        val framesBefore = frames
        var prevBmp: Bitmap? = null
        var curBmp: Bitmap? = null
        var stable = false
        var attempts = 0
        var lastBoardDiff = 0.0
        var lastScoreDiff = 0.0

        setOverlayVisible(false)
        try {
            delay(480)
            waitForFrame(framesBefore)
            prevBmp = synchronized(lock) { held?.toBitmap() }
            if (prevBmp != null) {
                val res = stabilizeSamples(prevBmp, t0, maxWaitMs)
                prevBmp = res.prevBmp
                curBmp = res.curBmp
                stable = res.stable
                attempts = res.attempts
                lastBoardDiff = res.boardDiff
                lastScoreDiff = res.scoreDiff
            }
        } finally {
            setOverlayVisible(true)
        }

        val primary = curBmp ?: prevBmp
        val previous = if (curBmp != null) prevBmp else null
        val age = synchronized(lock) { if (heldAt > 0L) System.currentTimeMillis() - heldAt else -1L }
        GameLog.i(
            "Capture",
            "ekran yakalandı ($label): ${if (primary == null) "KARE YOK" else "${primary.width}x${primary.height}"} | " +
                "kararlı=$stable deneme=$attempts tahtaFark=${GameLog.f(lastBoardDiff, 4)} skorFark=${GameLog.f(lastScoreDiff, 4)} | " +
                "son kare ${age}ms önce | toplam kare=$frames | süre=${System.currentTimeMillis() - t0}ms | ${GameLog.mem()}"
        )
        if (primary == null) {
            GameLog.e("Capture", "ekran karesi alınamadı")
            error("Ekran karesi alınamadı")
        }
        if (age > 5000) {
            GameLog.w("Capture", "UYARI: son kare ${age}ms önce geldi. Ekran değişmediği için eski kare olabilir.")
        }
        GameLog.d("Capture", "ekran görüntüsü dosyası: " + GameLog.saveShot(primary, label))
        return CapturedFrame(primary, previous, stable, attempts, lastBoardDiff, lastScoreDiff)
    }

    private data class StabilizationResult(
        val prevBmp: Bitmap,
        val curBmp: Bitmap?,
        val stable: Boolean,
        val attempts: Int,
        val boardDiff: Double,
        val scoreDiff: Double
    )

    private suspend fun stabilizeSamples(
        initialBmp: Bitmap,
        t0: Long,
        maxWaitMs: Long
    ): StabilizationResult {
        var prevBmp = initialBmp
        var curBmp: Bitmap? = null
        var stable = false
        var attempts = 1
        var lastBoardDiff = 0.0
        var lastScoreDiff = 0.0
        var idx = 0
        while (idx < 3 && System.currentTimeMillis() - t0 < maxWaitMs && !stable) {
            idx++
            delay(160)
            val nextBmp = synchronized(lock) { held?.toBitmap() } ?: continue
            attempts++
            val diff = FrameStabilizer.computeDiff(BitmapPixelSource(prevBmp), BitmapPixelSource(nextBmp))
            lastBoardDiff = diff.boardDiffRatio
            lastScoreDiff = diff.scoreDiffRatio
            stable = FrameStabilizer.isStable(diff)
            if (stable) {
                curBmp = nextBmp
            } else {
                runCatching { prevBmp.recycle() }
                prevBmp = nextBmp
            }
        }
        return StabilizationResult(prevBmp, curBmp, stable, attempts, lastBoardDiff, lastScoreDiff)
    }

    private suspend fun waitForFrame(framesBefore: Int) {
        var extra = 0
        while (frames == framesBefore && extra < 250) {
            delay(50)
            extra += 50
        }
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
