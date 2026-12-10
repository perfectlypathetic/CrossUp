package com.example.crossup.parser

import android.graphics.Bitmap
import com.example.crossup.GameLog

class BitmapPixelSource(private val bmp: Bitmap) : PixelSource {
    override val width = bmp.width
    override val height = bmp.height
    private val pixels: IntArray = if (width > 0 && height > 0) {
        IntArray(width * height).also { bmp.getPixels(it, 0, width, 0, 0, width, height) }
    } else {
        IntArray(0)
    }

    override fun rgb(x: Int, y: Int): Int {
        if (x < 0 || y < 0 || x >= width || y >= height) return 0xFFFFFF
        return pixels[y * width + x] and 0xFFFFFF
    }
}

fun Bitmap.crop(r: Rect): Bitmap {
    val x0 = r.x0.coerceIn(0, width - 1); val y0 = r.y0.coerceIn(0, height - 1)
    val x1 = r.x1.coerceIn(x0 + 1, width); val y1 = r.y1.coerceIn(y0 + 1, height)
    return Bitmap.createBitmap(this, x0, y0, x1 - x0, y1 - y0)
}

/**
 * Night light / mavi ışık filtresi / ekran karartması düzeltmesi.
 *
 * Bu filtreler her renk kanalını ayrı bir oranla çarpar (ör. beyaz -> 185,150,148).
 * Izgara okuyucu ve harf okuyucu sabit renklere baktığı için filtre açıkken "ızgara bulunamadı" der.
 * Çözüm: ızgaranın solundaki boş kenar (normalde saf beyaz) kaç renkteyse, tüm ekranı o orana
 * bölerek filtreyi geri alırız. Filtre yoksa bitmap aynen döner (hiçbir şey değişmez).
 */
fun Bitmap.normalizeTint(): Bitmap {
    val w = width; val h = height
    if (w < 16 || h < 16) return this

    fun edgeMedian(x: Int): Triple<Int, Int, Int>? {
        val rs = ArrayList<Int>(); val gs = ArrayList<Int>(); val bs = ArrayList<Int>()
        var y = h * 12 / 100
        val yEnd = h * 72 / 100
        while (y < yEnd) {
            val p = getPixel(x, y)
            rs.add((p shr 16) and 0xFF); gs.add((p shr 8) and 0xFF); bs.add(p and 0xFF)
            y += 4
        }
        if (rs.isEmpty()) return null
        rs.sort(); gs.sort(); bs.sort()
        return Triple(rs[rs.size / 2], gs[gs.size / 2], bs[bs.size / 2])
    }

    val left = edgeMedian(3) ?: return this
    val right = edgeMedian(w - 4)
    val (mr, mg, mb) = if (right != null && (right.first + right.second + right.third) > (left.first + left.second + left.third)) right else left

    // Kenar zaten (neredeyse) beyazsa veya yeni tasarımın açık nane-yeşili arka planıysa filtre yok.
    // Çok koyuysa (koyu tema vb.) dokunma.
    if (mr >= 246 && mg >= 246 && mb >= 246) {
        GameLog.d("Tint", "renk filtresi yok (sol kenar rengi $mr,$mg,$mb)")
        return this
    }
    if (mr in 185..248 && mg in 215..253 && mb in 195..248 && mg - mr >= 6 && mg >= mb - 2) {
        GameLog.d("Tint", "renk filtresi yok (yeşil oyun arka planı $mr,$mg,$mb)")
        return this
    }
    if (minOf(mr, mg, mb) < 120) {
        GameLog.w("Tint", "sol kenar çok koyu ($mr,$mg,$mb): düzeltme yapılmadı (koyu tema / farklı ekran?)")
        return this
    }

    // Süre azaldığında oyunun yalnızca dış kenarları kırmızı/pembe yanıp söner; tahtanın ortası
    // gerçek ipucu yeşili (yeni 0xDBEDDE / eski 0xD7F1CA) ve beyaz (0xFEFEFE) olarak kalır.
    // Oyun sonunda beyaz boş hücre kalmayabileceği için yalnızca yeşil ipucu oranı da yeterlidir.
    var cTot = 0; var cGreen = 0; var cWhite = 0
    val cx0 = w * 18 / 100; val cx1 = w * 82 / 100
    var cy = h * 18 / 100; val cy1 = h * 72 / 100
    while (cy < cy1) {
        var cx = cx0
        while (cx < cx1) {
            val p = getPixel(cx, cy)
            val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
            cTot++
            val isNewGreen = kotlin.math.abs(r - 0xDB) + kotlin.math.abs(g - 0xED) + kotlin.math.abs(b - 0xDE) < 35 &&
                g - r >= 8 && g - b >= 8
            val isOldGreen = kotlin.math.abs(r - 0xD7) + kotlin.math.abs(g - 0xF1) + kotlin.math.abs(b - 0xCA) < 35 &&
                g - r >= 8 && g - b >= 15
            if (isNewGreen || isOldGreen) cGreen++
            else if (kotlin.math.abs(r - 254) + kotlin.math.abs(g - 254) + kotlin.math.abs(b - 254) < 20 &&
                b - r < 6) cWhite++
            cx += 8
        }
        cy += 8
    }
    if (cTot > 0 && ((cGreen * 100 >= cTot * 12) || (cGreen * 100 >= cTot && cWhite * 33 >= cTot))) {
        GameLog.d("Tint", "kenar renkli ($mr,$mg,$mb) ama tahta ortası temiz (yeşil=${cGreen * 100 / cTot}%, beyaz=${cWhite * 100 / cTot}%) → düzeltme atlandı")
        return this
    }

    val gr = minOf(2.2f, 255f / mr)
    val gg = minOf(2.2f, 255f / mg)
    val gb = minOf(2.2f, 255f / mb)
    GameLog.i("Tint", "renk filtresi düzeltiliyor: sol kenar=$mr,$mg,$mb kazanç=${GameLog.f(gr.toDouble())},${GameLog.f(gg.toDouble())},${GameLog.f(gb.toDouble())}")

    val px = IntArray(w * h)
    getPixels(px, 0, w, 0, 0, w, h)
    for (i in px.indices) {
        val p = px[i]
        val r = minOf(255, (((p shr 16) and 0xFF) * gr + 0.5f).toInt())
        val g = minOf(255, (((p shr 8) and 0xFF) * gg + 0.5f).toInt())
        val b = minOf(255, ((p and 0xFF) * gb + 0.5f).toInt())
        px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
    return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
}
