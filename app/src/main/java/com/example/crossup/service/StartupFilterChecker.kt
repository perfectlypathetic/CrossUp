package com.example.crossup.service

import android.graphics.Bitmap
import com.example.crossup.GameLog
import kotlinx.coroutines.delay
import kotlin.math.abs

/**
 * Başlatma sırasında MainActivity'deki bilinen referans şeridini (beyaz #FFFFFF + mavi #2196F3)
 * gerçek yakalanan kareden ölçerek Twilight / mavi ışık / karartma / gri tonlama filtresi olup
 * olmadığını doğrular.
 */
object StartupFilterChecker {

    /**
     * Renkler temizse (veya örnek kare alınamadıysa) null, filtre tespit edilirse kullanıcıya
     * gösterilecek uyarı metnini döner.
     */
    suspend fun check(calRects: IntArray, capturer: ScreenCapturer): String? {
        delay(400) // Android 14 MediaProjection izin penceresinin karartma/kapanma animasyonu bitsin.
        val screenW = calRects[8]
        val screenH = calRects[9]
        var lastBmp: Bitmap? = null
        var lastWhite: Triple<Int, Int, Int>? = null
        var lastBlue: Triple<Int, Int, Int>? = null

        val maxAttempts = 10
        for (attempt in 1..maxAttempts) {
            val bmp = capturer.latestBitmap()
            if (bmp != null) {
                val sx = if (screenW > 0) bmp.width.toFloat() / screenW else 1f
                val sy = if (screenH > 0) bmp.height.toFloat() / screenH else 1f
                val wRgb = sampleMedianRgb(bmp, calRects[0], calRects[1], calRects[2], calRects[3], sx, sy)
                val cRgb = sampleMedianRgb(bmp, calRects[4], calRects[5], calRects[6], calRects[7], sx, sy)
                if (wRgb != null && cRgb != null) {
                    lastBmp = bmp
                    lastWhite = wRgb
                    lastBlue = cRgb
                    val (wr, wg, wb) = wRgb
                    val (cr, cg, cb) = cRgb
                    val wMaxDiff = maxOf(255 - wr, 255 - wg, 255 - wb)
                    val wTint = maxOf(wr, wg, wb) - minOf(wr, wg, wb)
                    val cMaxDiff = maxOf(abs(cr - 0x21), abs(cg - 0x96), abs(cb - 0xF3))
                    val whiteOk = wMaxDiff < 10 && wTint < 8
                    val colorOk = cMaxDiff < 14
                    if (whiteOk && colorOk) {
                        GameLog.i("Filter", "başlangıç renk kontrolü TEMİZ (deneme #$attempt): beyaz=($wr,$wg,$wb) mavi=($cr,$cg,$cb)")
                        return null
                    }
                    GameLog.d("Filter", "başlangıç renk kontrolü deneme #$attempt: beyaz=($wr,$wg,$wb) [sapma=$wMaxDiff ton=$wTint] mavi=($cr,$cg,$cb) [sapma=$cMaxDiff]")
                }
            }
            if (attempt < maxAttempts) delay(150)
        }

        val wRgb = lastWhite
        val cRgb = lastBlue
        if (wRgb == null || cRgb == null) {
            GameLog.w("Filter", "başlangıç renk kontrolü: kare/örnek alınamadı (frames=${capturer.frameCount()}), kontrol atlanıp devam ediliyor")
            return null
        }

        val (wr, wg, wb) = wRgb
        val (cr, cg, cb) = cRgb
        val wMaxDiff = maxOf(255 - wr, 255 - wg, 255 - wb)
        val wTint = maxOf(wr, wg, wb) - minOf(wr, wg, wb)
        lastBmp?.let { GameLog.d("Filter", "başlangıç filtre görüntüsü: " + GameLog.saveShot(it, "startup_filter")) }
        GameLog.w("Filter", "başlangıç renk kontrolü BAŞARISIZ: beyaz=($wr,$wg,$wb) [beklenen 255,255,255] mavi=($cr,$cg,$cb) [beklenen 33,150,243] → başlatma iptal")

        return when {
            wTint >= 8 ->
                "Ekranda renk değişimi tespit edildi (saf beyaz $wr,$wg,$wb görünüyor).\n\n" +
                    "Twilight, gece ışığı, göz konforu veya benzeri bir ekran filtresi açık görünüyor. " +
                    "Renkler değiştiği için harf ve tahta okuma hatalı çalışır.\n\n" +
                    "Başlatmak için önce filtreyi kapatmalısın."
            wMaxDiff >= 10 && wr < 40 && wg < 40 && wb < 40 ->
                "Ekranda renk ters çevirme veya aşırı karartma tespit edildi (saf beyaz $wr,$wg,$wb görünüyor).\n\n" +
                    "Başlatmak için önce bu ekran filtresini kapatmalısın."
            wMaxDiff >= 10 ->
                "Ekranda karartma filtresi tespit edildi (saf beyaz $wr,$wg,$wb görünüyor).\n\n" +
                    "Twilight karartması, Ekstra karartma (Extra dim) veya benzeri bir filtre açık görünüyor. " +
                    "Başlatmak için önce filtreyi kapatmalısın."
            else ->
                "Ekranda renk filtresi tespit edildi (referans mavi $cr,$cg,$cb görünüyor).\n\n" +
                    "Gri tonlama (Uyku modu), renk düzeltme veya benzeri bir ekran filtresi açık görünüyor. " +
                    "Başlatmak için önce filtreyi kapatmalısın."
        }
    }

    private fun sampleMedianRgb(
        bmp: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int, sx: Float, sy: Float
    ): Triple<Int, Int, Int>? {
        val rx0 = (x0 * sx).toInt()
        val ry0 = (y0 * sy).toInt()
        val rx1 = (x1 * sx).toInt()
        val ry1 = (y1 * sy).toInt()
        val rw = rx1 - rx0
        val rh = ry1 - ry0
        if (rw < 6 || rh < 4) return null
        val ix0 = (rx0 + rw * 20 / 100).coerceIn(0, bmp.width - 1)
        val ix1 = (rx1 - rw * 20 / 100).coerceIn(ix0 + 1, bmp.width)
        val iy0 = (ry0 + rh * 25 / 100).coerceIn(0, bmp.height - 1)
        val iy1 = (ry1 - rh * 25 / 100).coerceIn(iy0 + 1, bmp.height)
        val rs = ArrayList<Int>(40)
        val gs = ArrayList<Int>(40)
        val bs = ArrayList<Int>(40)
        for (row in 0 until 4) {
            val y = (iy0 + (iy1 - iy0) * (row * 2 + 1) / 8).coerceIn(0, bmp.height - 1)
            for (col in 0 until 10) {
                val x = (ix0 + (ix1 - ix0) * (col * 2 + 1) / 20).coerceIn(0, bmp.width - 1)
                val p = bmp.getPixel(x, y)
                rs.add((p shr 16) and 0xFF)
                gs.add((p shr 8) and 0xFF)
                bs.add(p and 0xFF)
            }
        }
        if (rs.isEmpty()) return null
        rs.sort(); gs.sort(); bs.sort()
        return Triple(rs[rs.size / 2], gs[gs.size / 2], bs[bs.size / 2])
    }
}
