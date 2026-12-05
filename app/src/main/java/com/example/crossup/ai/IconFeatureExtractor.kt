package com.example.crossup.ai

import com.example.crossup.parser.PixelSource
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 48 boyutlu görsel ikon öznitelik vektörü:
 * - [0..11]: 12 dilimli HSV renk tonu (Hue) histogramı (30° aralık)
 * - [12..14]: 3 renksiz (koyu, gri, beyaz) ön plan dağılımı
 * - [15..17]: ön plan doluluk oranı, renkli piksel oranı, ton çeşitliliği
 * - [18..22]: en/boy oranı, doluluk yoğunluğu, yatay simetri, dikey simetri, halka/boşluk oranı
 * - [23..31]: 3x3 uzamsal ön plan yoğunluk ızgarası
 * - [32..35]: 4 yönlü kenar eğim histogramı (0°, 45°, 90°, 135°)
 * - [36..47]: 4x3 kaba parlaklık profili
 */
data class IconFeatureVector(
    val values: FloatArray,
    val foregroundRatio: Float,
    val aspect: Float
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IconFeatureVector) return false
        return foregroundRatio == other.foregroundRatio &&
            aspect == other.aspect &&
            values.contentEquals(other.values)
    }

    override fun hashCode(): Int {
        var r = values.contentHashCode()
        r = 31 * r + foregroundRatio.hashCode()
        r = 31 * r + aspect.hashCode()
        return r
    }
}

/**
 * Resimli ipuçları için hafif, cihaz içi (on-device) görsel öznitelik çıkarıcı.
 * Tamamen [PixelSource] üzerinde çalışır; JVM birim testlerinde doğrudan koşar.
 */
object IconFeatureExtractor {
    const val DIM = 48
    private const val GRID = 32
    private const val BG_DIST_SQ = 28 * 28 * 3

    fun extract(src: PixelSource): IconFeatureVector? {
        if (src.width < 12 || src.height < 12) return null
        val mx = (src.width * 0.08).toInt().coerceAtLeast(1)
        val my = (src.height * 0.08).toInt().coerceAtLeast(1)
        val x0 = mx
        val y0 = my
        val x1 = (src.width - mx).coerceAtLeast(x0 + 4)
        val y1 = (src.height - my).coerceAtLeast(y0 + 4)
        val cw = x1 - x0
        val ch = y1 - y0

        val bg = estimateCornerBg(src, x0, y0, x1 - 1, y1 - 1)
        val fgMask = BooleanArray(GRID * GRID)
        val lumGrid = FloatArray(GRID * GRID)
        val hueBins = FloatArray(12)
        val counts = FloatArray(4) // dark, gray, white, chrom
        val bounds = intArrayOf(GRID, GRID, -1, -1, 0) // minX, minY, maxX, maxY, fgCount

        for (gy in 0 until GRID) {
            val py = y0 + (gy * ch) / GRID
            for (gx in 0 until GRID) {
                val px = x0 + (gx * cw) / GRID
                sampleGridPixel(src.rgb(px, py), gx, gy, bg, fgMask, lumGrid, hueBins, counts, bounds)
            }
        }

        val fgCount = bounds[4]
        val fgRatio = fgCount / (GRID * GRID).toFloat()
        if (fgRatio < 0.03f || bounds[2] <= bounds[0] || bounds[3] <= bounds[1]) return null

        val out = FloatArray(DIM)
        val hueSum = hueBins.sum().coerceAtLeast(1e-5f)
        for (i in 0 until 12) out[i] = hueBins[i] / hueSum

        val fgF = fgCount.toFloat()
        out[12] = counts[0] / fgF
        out[13] = counts[1] / fgF
        out[14] = counts[2] / fgF
        out[15] = fgRatio
        out[16] = counts[3] / fgF
        out[17] = out.slice(0 until 12).count { it > 0.08f } / 12f

        val bw = (bounds[2] - bounds[0] + 1).toFloat()
        val bh = (bounds[3] - bounds[1] + 1).toFloat()
        val aspect = (bw / bh) * (cw.toFloat() / ch.toFloat())
        out[18] = (aspect.coerceIn(0.25f, 4f)) / 4f
        out[19] = fgF / (bw * bh)
        val (symH, symV, hollow) = shapeDescriptors(fgMask, bounds[0], bounds[1], bounds[2], bounds[3])
        out[20] = symH
        out[21] = symV
        out[22] = hollow

        fillSpatialAndEdgeFeatures(out, fgMask, lumGrid, bounds[0], bounds[1], bounds[2], bounds[3])
        return IconFeatureVector(out, fgRatio, aspect)
    }

    private fun sampleGridPixel(
        rgb: Int,
        gx: Int,
        gy: Int,
        bg: IntArray,
        fgMask: BooleanArray,
        lumGrid: FloatArray,
        hueBins: FloatArray,
        counts: FloatArray,
        bounds: IntArray
    ) {
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        lumGrid[gy * GRID + gx] = (0.299f * r + 0.587f * g + 0.114f * b) / 255f

        val dr = r - bg[0]; val dg = g - bg[1]; val db = b - bg[2]
        if (dr * dr + dg * dg + db * db <= BG_DIST_SQ) return

        fgMask[gy * GRID + gx] = true
        bounds[4]++
        if (gx < bounds[0]) bounds[0] = gx
        if (gy < bounds[1]) bounds[1] = gy
        if (gx > bounds[2]) bounds[2] = gx
        if (gy > bounds[3]) bounds[3] = gy

        val hsv = rgbToHsv(r, g, b)
        if (hsv[1] >= 0.22f && hsv[2] >= 0.18f) {
            counts[3] += 1f
            val bin = (((hsv[0] + 15f) % 360f) / 30f).toInt().coerceIn(0, 11)
            hueBins[bin] += hsv[1]
        } else {
            when {
                hsv[2] < 0.30f -> counts[0] += 1f
                hsv[2] > 0.75f -> counts[2] += 1f
                else -> counts[1] += 1f
            }
        }
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Double {
        val len = minOf(a.size, b.size)
        var dot = 0.0; var na = 0.0; var nb = 0.0
        for (i in 0 until len) {
            val va = a[i].toDouble(); val vb = b[i].toDouble()
            dot += va * vb
            na += va * va
            nb += vb * vb
        }
        val denom = sqrt(na * nb)
        return if (denom <= 1e-9) 0.0 else (dot / denom).coerceIn(0.0, 1.0)
    }

    private fun estimateCornerBg(src: PixelSource, x0: Int, y0: Int, x1: Int, y1: Int): IntArray {
        val pts = listOf(
            src.rgb(x0, y0), src.rgb(x1, y0),
            src.rgb(x0, y1), src.rgb(x1, y1)
        )
        val rs = pts.map { (it shr 16) and 0xFF }.sorted()
        val gs = pts.map { (it shr 8) and 0xFF }.sorted()
        val bs = pts.map { it and 0xFF }.sorted()
        return intArrayOf((rs[1] + rs[2]) / 2, (gs[1] + gs[2]) / 2, (bs[1] + bs[2]) / 2)
    }

    private fun shapeDescriptors(
        fg: BooleanArray,
        minX: Int,
        minY: Int,
        maxX: Int,
        maxY: Int
    ): Triple<Float, Float, Float> {
        var matchH = 0; var matchV = 0; var unionH = 0; var unionV = 0
        var centerFg = 0; var centerTot = 0; var ringFg = 0; var ringTot = 0
        val bw = maxX - minX + 1
        val bh = maxY - minY + 1
        for (y in minY..maxY) {
            val my = maxY - (y - minY)
            for (x in minX..maxX) {
                val mx = maxX - (x - minX)
                val a = fg[y * GRID + x]
                val ah = fg[y * GRID + mx]
                val av = fg[my * GRID + x]
                if (a || ah) unionH++
                if (a && ah) matchH++
                if (a || av) unionV++
                if (a && av) matchV++

                val nx = (x - minX).toFloat() / bw
                val ny = (y - minY).toFloat() / bh
                val inCenter = nx in 0.30f..0.70f && ny in 0.30f..0.70f
                if (inCenter) {
                    centerTot++
                    if (a) centerFg++
                } else {
                    ringTot++
                    if (a) ringFg++
                }
            }
        }
        val symH = if (unionH == 0) 0f else matchH.toFloat() / unionH
        val symV = if (unionV == 0) 0f else matchV.toFloat() / unionV
        val cRate = if (centerTot == 0) 0f else centerFg.toFloat() / centerTot
        val rRate = if (ringTot == 0) 0f else ringFg.toFloat() / ringTot
        val hollow = if (rRate <= 0.05f) 0f else ((rRate - cRate) / rRate).coerceIn(0f, 1f)
        return Triple(symH, symV, hollow)
    }

    private fun fillSpatialAndEdgeFeatures(
        out: FloatArray,
        fg: BooleanArray,
        lum: FloatArray,
        minX: Int,
        minY: Int,
        maxX: Int,
        maxY: Int
    ) {
        val bw = (maxX - minX + 1).coerceAtLeast(1)
        val bh = (maxY - minY + 1).coerceAtLeast(1)
        val sHits = FloatArray(9)
        val sTot = FloatArray(9)
        val lSum = FloatArray(12)
        val lTot = FloatArray(12)
        val edges = FloatArray(4)

        for (y in minY..maxY) {
            val ry = ((y - minY) * 3 / bh).coerceIn(0, 2)
            val ly = ((y - minY) * 3 / bh).coerceIn(0, 2)
            for (x in minX..maxX) {
                val rx = ((x - minX) * 3 / bw).coerceIn(0, 2)
                val lx = ((x - minX) * 4 / bw).coerceIn(0, 3)
                val idx3 = ry * 3 + rx
                sTot[idx3] += 1f
                if (fg[y * GRID + x]) sHits[idx3] += 1f
                val idx12 = ly * 4 + lx
                lTot[idx12] += 1f
                lSum[idx12] += lum[y * GRID + x]

                if (x in 1 until (GRID - 1) && y in 1 until (GRID - 1)) {
                    val gx = lum[y * GRID + x + 1] - lum[y * GRID + x - 1]
                    val gy = lum[(y + 1) * GRID + x] - lum[(y - 1) * GRID + x]
                    val mag = abs(gx) + abs(gy)
                    if (mag > 0.08f) {
                        val bin = edgeOrientationBin(gx, gy)
                        edges[bin] += mag
                    }
                }
            }
        }
        for (i in 0 until 9) out[23 + i] = if (sTot[i] > 0f) sHits[i] / sTot[i] else 0f
        val edgeSum = edges.sum().coerceAtLeast(1e-5f)
        for (i in 0 until 4) out[32 + i] = edges[i] / edgeSum
        for (i in 0 until 12) out[36 + i] = if (lTot[i] > 0f) lSum[i] / lTot[i] else 0.5f
    }

    private fun edgeOrientationBin(gx: Float, gy: Float): Int {
        val ax = abs(gx); val ay = abs(gy)
        return when {
            ax > ay * 2f -> 2 // dikey kenar (x ekseninde değişim)
            ay > ax * 2f -> 0 // yatay kenar
            (gx >= 0f) == (gy >= 0f) -> 1 // 45° çapraz
            else -> 3 // 135° çapraz
        }
    }

    private fun rgbToHsv(r: Int, g: Int, b: Int): FloatArray {
        val rf = r / 255f; val gf = g / 255f; val bf = b / 255f
        val mx = maxOf(rf, gf, bf)
        val mn = minOf(rf, gf, bf)
        val delta = mx - mn
        val hue = when {
            delta < 1e-5f -> 0f
            mx == rf -> 60f * (((gf - bf) / delta) % 6f)
            mx == gf -> 60f * (((bf - rf) / delta) + 2f)
            else -> 60f * (((rf - gf) / delta) + 4f)
        }.let { if (it < 0f) it + 360f else it }
        val sat = if (mx <= 1e-5f) 0f else delta / mx
        return floatArrayOf(hue, sat, mx)
    }
}
