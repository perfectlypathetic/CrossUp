package com.example.crossup.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import com.example.crossup.GameLog
import com.example.crossup.game.Candidate
import com.example.crossup.game.TR
import com.example.crossup.parser.FrameStabilizer
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.Rect
import com.example.crossup.parser.crop
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** [TdkMatcher.readClueDetailed] sonucu: düz yazı (resimli ipucunda boş) + varsa resimli ek deseni (`"MA_Tİ"`). */
data class ClueOcrResult(
    val text: String,
    val picAffix: String = "",
    val isPicSub: Boolean = false,
    val picAffixFallback: String = ""
)

/** Üst skor barı OCR sonucu; `son4Banner = true` ise "son K hamle!" bildirimi skoru örtmüştür. */
data class ScreenScoreResult(
    val my: Int?,
    val opp: Int?,
    val bannerBlocked: Boolean = false,
    val son4Banner: Boolean = false,
    val son4Remaining: Int? = null,
    val turnTimerSec: Int? = null
)

/**
 * TDK ile çevrimdışı ipucu çözücü.
 *  0) "... SİMGESİ" ipuçları: element tablosundan (OKSİJEN -> O, AZOT -> N ...).
 *  1) readClue: ipucu görüntüsünü ML Kit ile okur (yazı yoksa boş döner).
 *  2) candidates: yazıdan kök çıkarır, uzunluğa ve desene uyan kelimeleri tanım örtüşmesine göre sıralar.
 * Güven düşükse candidates null döner.
 */
class TdkMatcher(
    ctx: Context,
    private val db: TdkDb = AndroidTdkDb.get(ctx)
) {
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val joiner = ClueTextJoiner(db)
    private val solver = ClueSolver(db)

    /** Son candidates()/solve() çağrısının sonucu (teşhis için): neden çözüldü / neden elendi. */
    @Volatile var lastReason: String = ""
        private set

    /** Son readClue() çağrısında birleştirilen parçalar (teşhis için), ör. "KUYRUKL+U". */
    @Volatile var lastJoins: String = ""
        private set

    companion object {
        private const val TAG = "TdkMatcher"
        /** OCR öncesi görüntü bu yüksekliğe (piksel) büyütülür (en çok 4 kat). */
        private const val TARGET_H = 360f
        /** enlarge() ile eklenen kenar boşluğu (piksel). */
        private const val PAD = 24

        const val MIN_TOP = ClueSolver.MIN_TOP
        const val MIN_TOP_SHORT = ClueSolver.MIN_TOP_SHORT
        const val KEEP_RATIO = ClueSolver.KEEP_RATIO
        const val MAX_CANDS = ClueSolver.MAX_CANDS
        const val MAX_TIED = ClueSolver.MAX_TIED
        const val MAX_TIED_SHORT = ClueSolver.MAX_TIED_SHORT
        const val MIN_LETTERS = ClueSolver.MIN_LETTERS
        internal val ANTONYMS: Map<String, List<String>> get() = ClueSolver.ANTONYMS

        internal fun extractScoreNumber(text: String, isLeft: Boolean): Int? {
            val standaloneNum = Regex("(?<![\\p{L}\\d])(\\d+)(?![\\p{L}\\d])")
            val raw = if (isLeft) {
                val nums = standaloneNum.findAll(text)
                    .mapNotNull { it.groupValues[1].toIntOrNull() }
                    .filter { it in 0..300 }
                    .toList()
                when {
                    nums.size >= 2 && nums.last() in 0..9 && nums[nums.size - 2] >= 10 -> nums[nums.size - 2]
                    nums.isNotEmpty() -> nums.last()
                    Regex("(?:^|\\s)[Oo][^\\p{L}\\d]*$").containsMatchIn(text) -> 0
                    else -> null
                }
            } else {
                Regex("^[^\\p{L}\\d]*(\\d+)(?![\\p{L}\\d])").find(text)?.groupValues?.get(1)?.toIntOrNull()
                    ?: if (Regex("^[^\\p{L}\\d]*[Oo](?:\\s|$)").containsMatchIn(text)) 0 else null
            }
            return if (raw != null && raw in 0..300) raw else null
        }
    }

    /** Sözlüğü yükler (ilk seferde ~0,5 sn). Başarılıysa true. */
    suspend fun prepare(): Boolean = withContext(Dispatchers.IO) { db.ensureLoaded() }

    val ready: Boolean get() = db.isLoaded

    /** Kelime TDK sözlüğünde başlık kelime olarak var mı? */
    fun isWord(word: String): Boolean = db.isLoaded && db.isWord(TdkDb.fold(word))

    /** Desene (ör. "?TR", büyük harf) uyan en az bir TDK kelimesi var mı? */
    fun hasMatch(pattern: String): Boolean = db.isLoaded && db.hasMatch(pattern)

    /** Sözlük yüklenemediyse sebebi (teşhis için). */
    val loadError: String get() = db.lastError

    private suspend fun ocrLines(bmp: Bitmap): List<ClueLine> {
        val big = enlarge(bmp)
        val contentW = (big.width - 2 * PAD).toFloat().coerceAtLeast(1f)
        return suspendCancellableCoroutine { cont ->
            recognizer.process(InputImage.fromBitmap(big, 0))
                .addOnSuccessListener { t ->
                    val out = ArrayList<ClueLine>()
                    for (b in t.textBlocks) for (l in b.lines) {
                        val bb = l.boundingBox
                        out.add(ClueLine(l.text, bb?.top ?: 0, bb?.bottom ?: 0, bb?.left ?: 0, bb?.let { it.width() / contentW }, bb?.right ?: 0))
                    }
                    if (cont.isActive) cont.resume(ClueTextJoiner.dedupOverlappingLines(out))
                }
                .addOnFailureListener {
                    GameLog.w(TAG, "OCR (ML Kit) hata verdi: ${it.message}")
                    if (cont.isActive) cont.resume(emptyList())
                }
        }
    }

    /** İpucu kırpması yeşil arka planlı yazılı ipucu mu (resimli değil)? */
    private fun isGreenClueBg(crop: Bitmap): Boolean {
        val w = crop.width; val h = crop.height
        if (w < 16 || h < 16) return false
        var bgGreen = 0; var nonGreenColor = 0; var tot = 0
        var y = 2
        while (y < h - 2) {
            var x = 2
            while (x < w - 2) {
                val p = crop.getPixel(x, y)
                val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                tot++
                val isNewClueGreen = kotlin.math.abs(r - 0xDB) + kotlin.math.abs(g - 0xED) + kotlin.math.abs(b - 0xDE) < 40
                val isOldClueGreen = kotlin.math.abs(r - 0xD7) + kotlin.math.abs(g - 0xF1) + kotlin.math.abs(b - 0xCA) < 45
                if (isNewClueGreen || isOldClueGreen) bgGreen++
                else if (maxOf(r, g, b) > 125 && maxOf(r, g, b) - minOf(r, g, b) > 25) nonGreenColor++
                x += 2
            }
            y += 2
        }
        return tot > 0 && bgGreen * 2 >= tot && nonGreenColor * 10 <= tot
    }

    /**
     * "KOMP_" veya "İ_İN" gibi tek satırlı boşluklu ipuçlarındaki alt çizgiyi (_) görsel olarak bulur.
     * ML Kit alt çizgiyi ya tamamen atlar ("KOMP") ya da komşu harfle birleştirir ("LİN").
     * Dönüş: (solVar, sağVar, x0, x1, yTop, yBot) veya null.
     */
    private fun findUnderscore(crop: Bitmap): IntArray? {
        val w = crop.width; val h = crop.height
        if (!isGreenClueBg(crop)) return null

        fun isInk(px: Int, py: Int): Boolean {
            val p = crop.getPixel(px, py)
            return maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) < 120
        }

        val xMin = 3; val xMax = w - 3
        val yMin = 3; val yMax = h - 3
        if (xMax <= xMin || yMax <= yMin) return null
        val rowHas = BooleanArray(yMax - yMin) { ry ->
            val py = yMin + ry
            (xMin until xMax).any { px -> isInk(px, py) }
        }
        val gapMax = maxOf(2, h / 32)
        val bands = ArrayList<Pair<Int, Int>>()
        var i = 0
        while (i < rowHas.size) {
            if (!rowHas[i]) { i++; continue }
            val s = i
            while (i < rowHas.size) {
                if (rowHas[i]) { i++; continue }
                var next = -1
                for (d in 1..gapMax) if (i + d < rowHas.size && rowHas[i + d]) { next = i + d; break }
                if (next >= 0) i = next else break
            }
            bands.add((yMin + s) to (yMin + i - 1))
        }
        // Ğ/İ/Ö/Ü üzerindeki nokta/yay veya alt çizginin ince ayrı şeridini ana metin şeridiyle birleştir.
        var merged = true
        while (merged && bands.size > 1) {
            merged = false
            for (bi in 0 until bands.size - 1) {
                val a = bands[bi]; val b = bands[bi + 1]
                val ha = a.second - a.first + 1
                val hb = b.second - b.first + 1
                val gap = b.first - a.second - 1
                val thinLimit = maxOf(5, maxOf(ha, hb) / 3)
                if (gap <= maxOf(6, h / 10) && minOf(ha, hb) <= thinLimit) {
                    bands[bi] = a.first to b.second
                    bands.removeAt(bi + 1)
                    merged = true
                    break
                }
            }
        }
        if (bands.size != 1) return null
        val (yt, yb) = bands[0]
        val lh = yb - yt + 1
        if (lh < 8) return null

        // Ş/Ç çengeli yb'yi alt çizginin altına çekebilir; alt %30 bandı alt çizgiyi güvenle kapsar.
        val botCut = yb - maxOf(2, (lh * 0.30).toInt())
        val topCut = botCut
        val cols = xMax - xMin
        var bestS = -1; var bestE = -1; var curS = -1
        for (ci in 0 until cols) {
            val px = xMin + ci
            val hasUpper = (yt until topCut).any { py -> isInk(px, py) }
            val hasLower = (botCut..yb).any { py -> isInk(px, py) }
            val isBar = hasLower && !hasUpper
            if (isBar) {
                if (curS < 0) curS = ci
            } else if (curS >= 0) {
                if (ci - 1 - curS > bestE - bestS) { bestS = curS; bestE = ci - 1 }
                curS = -1
            }
        }
        if (curS >= 0 && cols - 1 - curS > bestE - bestS) { bestS = curS; bestE = cols - 1 }
        if (bestS < 0) return null

        val bw = bestE - bestS + 1
        val bx0 = xMin + bestS; val bx1 = xMin + bestE
        if (bw < maxOf(4, (lh * 0.35).toInt()) || bw > (w * 0.65).toInt()) return null
        // Alt çizginin gerçek dikey aralığını bul (harf tabanının altında kalabilir;
        // ör. "_AYIK"ta A'nın sol ayağı üst satırda biterken alt çizgi daha aşağıdadır).
        var barY0 = yb; var barY1 = botCut
        for (py in botCut..yb) {
            if ((bx0..bx1).any { px -> isInk(px, py) }) {
                if (py < barY0) barY0 = py
                if (py > barY1) barY1 = py
            }
        }
        // Alt çizgi yatay olarak harften kopuk olmalı (L harfinin alt çizgisi sol dikmeye yapışıktır).
        val leftConn = bx0 > xMin && (barY0..barY1).any { py -> isInk(bx0 - 1, py) }
        val rightConn = bx1 + 1 < xMax && (barY0..barY1).any { py -> isInk(bx1 + 1, py) }
        if (leftConn || rightConn) return null

        val hasLeft = (xMin until (bx0 - 1)).any { px -> (yt..yb).any { py -> isInk(px, py) } }
        val hasRight = ((bx1 + 2) until xMax).any { px -> (yt..yb).any { py -> isInk(px, py) } }
        if (!hasLeft && !hasRight) return null
        return intArrayOf(if (hasLeft) 1 else 0, if (hasRight) 1 else 0, bx0, bx1, yt, yb)
    }

    /**
     * Alt çizgisi temizlenmiş kırpmada ML Kit sembollerini x konumuna göre sol/sağ olarak ayırır.
     * Tek harfli dar kırpmalarda ML Kit'in harfi çiftlemesini ("U" -> "UU") ve üst üste binen blok
     * tekrarlarını ("İZ" -> "İİZZ") önler.
     */
    private suspend fun ocrSplitAtX(cleaned: Bitmap, splitXCrop: Float): Pair<String, String> {
        val scale = (TARGET_H / cleaned.height.toFloat()).coerceIn(1f, 4f)
        val splitBig = PAD + splitXCrop * scale
        val big = enlarge(cleaned)
        return suspendCancellableCoroutine { cont ->
            recognizer.process(InputImage.fromBitmap(big, 0))
                .addOnSuccessListener { t ->
                    val leftSyms = ArrayList<Triple<Int, Int, String>>()
                    val rightSyms = ArrayList<Triple<Int, Int, String>>()
                    for (b in t.textBlocks) for (l in b.lines) for (el in l.elements) {
                        val syms = el.symbols
                        if (syms.isNotEmpty()) {
                            for (s in syms) {
                                val bb = s.boundingBox ?: continue
                                val cx = (bb.left + bb.right) * 0.5f
                                val sym = Triple(bb.left, bb.right, s.text)
                                if (cx < splitBig) leftSyms.add(sym) else rightSyms.add(sym)
                            }
                        } else {
                            val bb = el.boundingBox ?: continue
                            val cx = (bb.left + bb.right) * 0.5f
                            val sym = Triple(bb.left, bb.right, el.text)
                            if (cx < splitBig) leftSyms.add(sym) else rightSyms.add(sym)
                        }
                    }
                    fun mergeDedup(list: List<Triple<Int, Int, String>>): String {
                        val kept = ArrayList<Triple<Int, Int, String>>()
                        for (s in list.sortedWith(compareBy({ it.first }, { it.second }))) {
                            val prev = kept.lastOrNull()
                            if (prev != null) {
                                val ov = minOf(prev.second, s.second) - maxOf(prev.first, s.first)
                                val minW = minOf(prev.second - prev.first, s.second - s.first).coerceAtLeast(1)
                                if (ov * 10 >= minW * 4) continue
                            }
                            kept.add(s)
                        }
                        return kept.joinToString("") { it.third }.replace(Regex("\\s+"), "").uppercase(TR)
                    }
                    val l = mergeDedup(leftSyms)
                    val r = mergeDedup(rightSyms)
                    if (cont.isActive) cont.resume(l to r)
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume("" to "")
                }
        }
    }

    /** Verilen yatay aralıktaki bağımsız mürekkep sütun kümelerinin sayısını döner (harf sayısı tahmini). */
    private fun countInkClusters(crop: Bitmap, yMin: Int, yMax: Int, xStart: Int, xEnd: Int): Int {
        val xs = xStart.coerceIn(0, crop.width)
        val xe = xEnd.coerceIn(xs, crop.width)
        var clusters = 0
        var inInk = false
        for (px in xs until xe) {
            var has = false
            for (py in yMin..yMax) {
                val p = crop.getPixel(px, py)
                if (maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) < 120) {
                    has = true; break
                }
            }
            if (has && !inInk) { clusters++; inInk = true }
            else if (!has) inInk = false
        }
        return clusters
    }

    /**
     * ML Kit'in atladığı tek başına ince dikey 'I' veya 'İ' harfini yapısal olarak tanır
     * (ör. "MAKSATL" + alt satırda tek "I").
     */
    private fun detectSingleI(crop: Bitmap, yMin: Int, yMax: Int, xStart: Int = 4, xEnd: Int = crop.width - 6): String? {
        val bh = yMax - yMin + 1
        if (bh < 10) return null
        val xs = xStart.coerceIn(0, crop.width)
        val xe = xEnd.coerceIn(xs, crop.width)
        var xMin = xe; var xMax = -1; var ink = 0
        val rowInk = IntArray(bh)
        for (py in yMin..yMax) {
            var r = 0
            for (px in xs until xe) {
                val p = crop.getPixel(px, py)
                if (maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) < 130) {
                    r++
                    if (px < xMin) xMin = px
                    if (px > xMax) xMax = px
                }
            }
            rowInk[py - yMin] = r
            ink += r
        }
        if (xMax < xMin) return null
        val bw = xMax - xMin + 1
        if (bw < 2 || bw > maxOf(5, (bh * 0.42).toInt())) return null
        // Üst bölgede boş satır aralığı varsa noktalı 'İ', kesintisiz dikey çubuksa 'I'.
        val dotLimit = (bh * 0.42).toInt().coerceAtLeast(2)
        var gapStart = -1; var gapEnd = -1
        for (i in 1 until dotLimit) {
            if (rowInk[i] == 0) {
                if (gapStart < 0) gapStart = i
                gapEnd = i
            } else if (gapStart >= 0) break
        }
        if (gapStart > 0 && gapEnd < bh - 4) {
            val dotRows = (0 until gapStart).count { rowInk[it] > 0 }
            val stemRows = (gapEnd + 1 until bh).count { rowInk[it] > 0 }
            val stemSpan = bh - (gapEnd + 1)
            if (dotRows >= 1 && stemRows * 10 >= stemSpan * 8 && stemSpan * 10 >= bh * 5) return "İ"
        }
        val filledRows = rowInk.count { it > 0 }
        return if (filledRows * 10 >= bh * 8 && ink * 10 >= bw * bh * 5) "I" else null
    }

    /** İpucu görüntüsündeki yazıyı okur. Okunamazsa boş metin döner. Ortadan bölünmüş kelimeler birleştirilir. */
    suspend fun readClue(crop: Bitmap): String = readClueDetailed(crop).text

    /** İpucu görüntüsündeki yazıyı ve varsa resimli harf çıkarma ek desenini (`"MA_Tİ"`) okur. */
    suspend fun readClueDetailed(crop: Bitmap): ClueOcrResult {
        if (!db.isLoaded) return ClueOcrResult("")
        return try {
            readUnderscoreClue(crop)?.let { return ClueOcrResult(it) }
            val lines = ocrLines(crop).toMutableList()
            val greenBg = isGreenClueBg(crop)
            val initialJoined = joiner.joinLines(lines).text.uppercase(TR)
            if (ClueTextJoiner.isPicSubText(lines, initialJoined, greenBg)) {
                return picSubClueResult(crop, lines, initialJoined)
            }
            if (lines.isNotEmpty() && greenBg) {
                appendExtraBottomLine(crop, lines)
            }
            val joinRes = joiner.joinLines(lines)
            lastJoins = joinRes.joins
            val joined = ClueTextJoiner.fixZeroAsO(joinRes.text.uppercase(TR))
            if (ClueTextJoiner.isPicSubText(lines, joined, greenBg)) {
                return picSubClueResult(crop, lines, joined)
            }
            GameLog.d(
                TAG,
                "OCR ${crop.width}x${crop.height}: ${lines.size} satır: " +
                    lines.joinToString(" | ") {
                        "\"${it.text}\"@${it.top},${it.left},dolgu=${it.fill?.let { f -> GameLog.f(f.toDouble()) } ?: "?"}"
                    } + " → \"$joined\" birleştirmeler=[${joinRes.joins}]"
            )
            ClueOcrResult(joined)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            GameLog.e(TAG, "OCR istisna", e)
            ClueOcrResult("")
        }
    }

    private fun picSubClueResult(crop: Bitmap, lines: List<ClueLine>, joined: String): ClueOcrResult {
        val candidates = ClueTextJoiner.extractPicAffixCandidates(lines, joined)
        val affix = candidates.getOrElse(0) { "" }
        val fallback = candidates.getOrElse(1) { "" }
        val affixNote = if (affix.isNotEmpty()) {
            " (ek deseni=\"$affix\"" + (if (fallback.isNotEmpty()) ", yedek=\"$fallback\"" else "") + ")"
        } else {
            ""
        }
        GameLog.d(TAG, "OCR ${crop.width}x${crop.height}: \"$joined\" → resimli harf çıkarma ipucu, metin yok sayıldı$affixNote")
        return ClueOcrResult("", affix, isPicSub = true, picAffixFallback = fallback)
    }

    private suspend fun readUnderscoreClue(crop: Bitmap): String? {
        val under = findUnderscore(crop) ?: return null
        val hasLeft = under[0] == 1
        val hasRight = under[1] == 1
        val bx0 = under[2]
        val bx1 = under[3]
        val yt = under[4]
        val yb = under[5]
        // Alt çizgiyi arka plan rengiyle boyayıp tam kutuda oku (dar tek-harf kırpma halüsinasyonunu önler).
        val cleaned = crop.copy(Bitmap.Config.ARGB_8888, true)
        val bgPx = (0xFF shl 24) or (crop.getPixel(minOf(1, crop.width - 1), minOf(1, crop.height - 1)) and 0xFFFFFF)
        for (py in yt..yb) for (px in bx0..bx1) cleaned.setPixel(px, py, bgPx)
        val (sLeft, sRight) = ocrSplitAtX(cleaned, (bx0 + bx1) * 0.5f)
        val y0Tight = (yt - 4).coerceAtLeast(0)
        val y1Tight = (yb + 5).coerceAtMost(crop.height)
        val leftRaw = if (!hasLeft) "" else sLeft.ifEmpty {
            val lc = crop.crop(Rect(0, y0Tight, bx0.coerceAtLeast(2), y1Tight))
            joiner.joinLines(ocrLines(lc)).text.replace(Regex("\\s+"), "").uppercase(TR)
                .ifEmpty { detectSingleI(crop, yt, yb, 2, bx0) ?: "" }
        }
        val rightRaw = if (!hasRight) "" else sRight.ifEmpty {
            val rx = (bx1 + 1).coerceAtMost(crop.width - 2)
            val rc = crop.crop(Rect(rx, y0Tight, crop.width, y1Tight))
            joiner.joinLines(ocrLines(rc)).text.replace(Regex("\\s+"), "").uppercase(TR)
                .ifEmpty { detectSingleI(crop, yt, yb, rx, crop.width - 2) ?: "" }
        }
        val leftTxt = if (leftRaw.isEmpty()) "" else ClueTextJoiner.collapseDoubledOcr(leftRaw, countInkClusters(crop, yt, yb, 3, bx0))
        val rightTxt = if (rightRaw.isEmpty()) "" else ClueTextJoiner.collapseDoubledOcr(rightRaw, countInkClusters(crop, yt, yb, bx1 + 1, crop.width - 3))
        if (leftTxt.isEmpty() && rightTxt.isEmpty()) return null
        val res = ClueTextJoiner.fixZeroAsO("${leftTxt}_$rightTxt")
        lastJoins = ""
        val fixNote = if (leftTxt != leftRaw || rightTxt != rightRaw) " (çiftleme düzeltildi: ${leftRaw}_$rightRaw)" else ""
        GameLog.d(TAG, "OCR ${crop.width}x${crop.height} (altçizgi x=$bx0..$bx1): \"$res\"$fixNote")
        return res
    }

    private suspend fun appendExtraBottomLine(crop: Bitmap, lines: MutableList<ClueLine>) {
        val scale = (TARGET_H / crop.height.toFloat()).coerceIn(1f, 4f)
        val lastBotBig = lines.maxOf { it.bottom }
        val lastBotCrop = ((lastBotBig - PAD) / scale).toInt().coerceIn(0, crop.height)
        if (crop.height - lastBotCrop < 14) return
        var yMin = crop.height
        var yMax = -1
        var inkTot = 0
        for (py in (lastBotCrop + 3) until (crop.height - 3)) {
            var rowInk = 0
            for (px in 4 until (crop.width - 6)) {
                val p = crop.getPixel(px, py)
                if (maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) < 130) rowInk++
            }
            if (rowInk >= 2) {
                inkTot += rowInk
                if (py < yMin) yMin = py
                yMax = py
            }
        }
        if (inkTot < 25 || yMax - yMin < 6) return
        val sub = crop.crop(Rect(0, (yMin - 4).coerceAtLeast(0), crop.width, (yMax + 5).coerceAtMost(crop.height)))
        val hc = toBlackOnWhite(sub, 115, 200)
        val extra = ocrLines(hc).toMutableList()
        if (extra.isEmpty()) {
            detectSingleI(crop, yMin, yMax)?.let { ch ->
                extra.add(ClueLine(ch, 0, 0, 0, 0.1f))
            }
        }
        GameLog.d(TAG, "ek alt satır OCR (y=$yMin..$yMax, mürekkep=$inkTot): ${extra.size} satır [${extra.joinToString(",") { it.text }}]")
        for ((idx, el) in extra.withIndex()) {
            lines.add(ClueLine(el.text, lastBotBig + 10 + idx * 40, lastBotBig + 40 + idx * 40, el.left, el.fill))
        }
    }

    /**
     * Tahtanın üstündeki "Sen <puan>" ve "<puan> <rakip>" kutularından gerçek oyun skorlarını okur.
     * Okunamayan taraf null döner.
     */
    suspend fun readScreenScores(bmp: Bitmap, board: ParsedBoard): Pair<Int?, Int?> =
        readScreenScoresDetailed(bmp, board).let { it.my to it.opp }

    suspend fun readScreenScoresDetailed(
        bmp: Bitmap,
        board: ParsedBoard,
        readTimer: Boolean = false
    ): ScreenScoreResult {
        return try {
            val r0 = board.cellRects[0][0]
            val cw = (r0.x1 - r0.x0).toDouble()
            val top = r0.y0
            val left = r0.x0
            val right = board.cellRects[0].last().x1
            val mid = bmp.width / 2
            val y0 = (top - cw * 1.08).toInt().coerceIn(0, bmp.height - 8)
            val y1 = (top - cw * 0.24).toInt().coerceIn(y0 + 8, bmp.height)
            val lx0 = (left + cw * 0.60).toInt().coerceIn(0, mid - 8)
            val lx1 = (mid - cw * 0.78).toInt().coerceIn(lx0 + 8, bmp.width)
            val rx0 = (mid + cw * 0.78).toInt().coerceIn(0, bmp.width - 8)
            val rx1 = (right - cw * 0.60).toInt().coerceIn(rx0 + 8, bmp.width)

            val (lPair, rPair, timerTxt) = coroutineScope {
                val leftDef = async { ocrScoreRegion(bmp, Rect(lx0, y0, lx1, y1)) }
                val rightDef = async { ocrScoreRegion(bmp, Rect(rx0, y0, rx1, y1)) }
                val timerDef = if (readTimer) {
                    val tx0 = (mid - cw * 0.62).toInt().coerceIn(0, mid - 4)
                    val tx1 = (mid + cw * 0.62).toInt().coerceIn(tx0 + 8, bmp.width)
                    async { ocrScoreRegion(bmp, Rect(tx0, y0, tx1, y1)).first }
                } else {
                    null
                }
                Triple(leftDef.await(), rightDef.await(), timerDef?.await())
            }
            val (lTxt, lEls) = lPair
            val (rTxt, rEls) = rPair
            val son4Banner = FrameStabilizer.isSon4BannerText(lTxt, rTxt)
            var fullBannerTxt = ""
            val son4Remaining = if (son4Banner) {
                val bannerY0 = (top - cw * 1.45).toInt().coerceIn(0, y0)
                fullBannerTxt = ocrScoreRegion(bmp, Rect(left, bannerY0, right, y1)).first
                FrameStabilizer.parseSon4Remaining(fullBannerTxt)
                    ?: FrameStabilizer.parseSon4Remaining("$lTxt $rTxt")
            } else {
                null
            }
            val gluedLeft = Regex("[\\p{L}]\\d|\\d[\\p{L}]").containsMatchIn(lTxt)
            val gluedRight = Regex("^[^\\p{L}\\d]*\\d+[\\p{L}]").containsMatchIn(rTxt)
            val bannerBlocked = son4Banner || gluedLeft || gluedRight
            val turnTimerSec = if (timerTxt != null && !bannerBlocked) {
                FrameStabilizer.parseTurnTimerSec(timerTxt)
            } else {
                null
            }

            val lxScoreMin = (mid - cw * 1.75).toInt().coerceIn(lx0, lx1 - 8)
            val rxScoreMax = (mid + cw * 1.85).toInt().coerceIn(rx0 + 8, rx1)
            val (my, myFallback) = resolveSideScore(bmp, Rect(lxScoreMin, y0, lx1, y1), lEls, isLeft = true, bannerBlocked, cw)
            val (opp, oppFallback) = resolveSideScore(bmp, Rect(rx0, y0, rxScoreMax, y1), rEls, isLeft = false, bannerBlocked, cw)
            val bannerNote = when {
                son4Banner && son4Remaining != null ->
                    " [Son $son4Remaining hamle bildirimi algılandı → torba=0 | banner=\"${fullBannerTxt.replace('\n', ' ')}\"]"
                son4Banner -> " [Son 4 hamle bildirimi algılandı → torba=0]"
                bannerBlocked -> " [bildirim/bozuk OCR → yoksayıldı]"
                else -> ""
            }
            val timerNote = if (turnTimerSec != null) " saat=${turnTimerSec}s" else ""
            GameLog.d(
                TAG,
                "ekran skoru OCR: sol=\"${lTxt.replace('\n', ' ')}\"→${my ?: "?"}$myFallback " +
                    "sağ=\"${rTxt.replace('\n', ' ')}\"→${opp ?: "?"}$oppFallback$timerNote$bannerNote"
            )
            ScreenScoreResult(
                my = my,
                opp = opp,
                bannerBlocked = bannerBlocked,
                son4Banner = son4Banner,
                son4Remaining = son4Remaining,
                turnTimerSec = turnTimerSec
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            GameLog.w(TAG, "ekran skoru OCR hatası: ${e.message ?: e.javaClass.simpleName}")
            ScreenScoreResult(null, null)
        }
    }

    private suspend fun ocrScoreRegion(
        bmp: Bitmap,
        rect: Rect,
        blackAt: Int = 175,
        whiteAt: Int = 238,
        scale: Int = 3
    ): Pair<String, List<Triple<String, Double, Double>>> {
        val c = bmp.crop(rect)
        val enh = toBlackOnWhite(c, blackAt, whiteAt)
        val sw = enh.width * scale
        val sh = enh.height * scale
        val pad = 16
        val out = Bitmap.createBitmap(sw + 2 * pad, sh + 2 * pad, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(0xFFFFFFFF.toInt())
        canvas.drawBitmap(
            enh, null,
            android.graphics.Rect(pad, pad, pad + sw, sh + pad),
            Paint(Paint.FILTER_BITMAP_FLAG)
        )
        return suspendCancellableCoroutine { cont ->
            recognizer.process(InputImage.fromBitmap(out, 0))
                .addOnSuccessListener { t ->
                    val els = ArrayList<Triple<String, Double, Double>>()
                    for (b in t.textBlocks) for (l in b.lines) for (el in l.elements) {
                        val bb = el.boundingBox ?: continue
                        val ox0 = rect.x0 + (bb.left - pad) / scale.toDouble()
                        val ox1 = rect.x0 + (bb.right - pad) / scale.toDouble()
                        els.add(Triple(el.text.trim(), ox0, ox1))
                    }
                    if (cont.isActive) cont.resume(t.text.trim() to els)
                }
                .addOnFailureListener { if (cont.isActive) cont.resume("" to emptyList()) }
        }
    }

    private fun filterLeftEdgeNoise(
        filtered: List<Triple<String, Double, Double>>,
        numRect: Rect,
        isLeft: Boolean,
        cw: Double
    ): List<Triple<String, Double, Double>> {
        if (!isLeft) return filtered
        val numericEls = filtered.filter { it.first.isNotEmpty() && it.first.all(Char::isDigit) }
        if (numericEls.size < 2) return filtered
        val widest = numericEls.maxOf { it.third - it.second }
        if (widest < cw * 0.16) return filtered
        return filtered.filterNot { el ->
            val isNum = el.first.isNotEmpty() && el.first.all(Char::isDigit)
            val w = el.third - el.second
            val nearRightEdge = el.third >= numRect.x1 - cw * 0.16
            isNum && w < cw * 0.14 && nearRightEdge
        }
    }

    private suspend fun resolveSideScore(
        bmp: Bitmap,
        numRect: Rect,
        els: List<Triple<String, Double, Double>>,
        isLeft: Boolean,
        bannerBlocked: Boolean,
        cw: Double
    ): Pair<Int?, String> {
        if (bannerBlocked) return null to ""
        val filtered = els
            .filter { val midX = (it.second + it.third) * 0.5; if (isLeft) midX >= numRect.x0 else midX <= numRect.x1 }
            .sortedBy { it.second }
        val scoreTxt = filterLeftEdgeNoise(filtered, numRect, isLeft, cw).joinToString(" ") { it.first }
        var value = extractScoreNumber(scoreTxt, isLeft)
        var note = ""
        if (value == null) {
            var t = ocrScoreRegion(bmp, numRect).first
            if (t.isBlank()) t = ocrScoreRegion(bmp, numRect, blackAt = 205, whiteAt = 242, scale = 3).first
            val norm = if (t.equals("O", ignoreCase = true)) "0" else t
            val hasLetters = norm.any { it.isLetter() }
            val zeroGlyph = t.isEmpty() && isZeroGlyph(bmp.crop(numRect))
            value = if (hasLetters) null else extractScoreNumber(norm, isLeft) ?: if (zeroGlyph) 0 else null
            val sideTag = if (isLeft) "solYedek" else "sağYedek"
            note = " [$sideTag=\"${t.replace('\n', ' ')}\" sıfırGlif=$zeroGlyph]"
        }
        if (value != null && value >= 100) {
            val digits = value.toString().length
            val (groups, ratio) = countScoreInkGroups(bmp.crop(numRect))
            if (groups in 1 until digits && ratio < 1.75) {
                val t2 = ocrScoreRegion(bmp, numRect, blackAt = 165, whiteAt = 232, scale = 2).first
                val norm2 = if (t2.equals("O", ignoreCase = true)) "0" else t2
                val n2 = if (norm2.any { it.isLetter() }) null else extractScoreNumber(norm2, isLeft)
                val chosen = if (n2 != null && n2.toString().length <= groups) n2 else null
                note += " [basamakDoğrulama:$value→${chosen ?: "?"}(grup=$groups,enBoy=${GameLog.f(ratio)},tekrar=\"${t2.replace('\n', ' ')}\")]"
                value = chosen
            }
        }
        return value to note
    }

    /**
     * OCR metninden adayları ve teşhis nedenini durumsuz biçimde üretir (eşzamanlı çağrılar için güvenli).
     */
    fun solve(clueText: String, length: Int, pattern: String, exactAt: BooleanArray? = null): MatchResult {
        val res = solver.solve(clueText, length, pattern, exactAt)
        lastReason = res.reason
        val r = res.candidates
        GameLog.d(TAG, "candidates uzunluk=$length desen=$pattern yazı=\"${clueText.take(80)}\" → " +
            (if (r == null) "ÇÖZÜLEMEDİ" else r.joinToString(",") { it.word + "(" + GameLog.f(it.weight) + ")" }) +
            " | neden: ${res.reason}")
        return res
    }

    /** Resimli harf çıkarma ipuçlarından çıkarılan ek desenini (`"MA_Tİ"`) TDK ile çözer. */
    fun solvePicAffix(affixPattern: String, length: Int, pattern: String, exactAt: BooleanArray? = null): MatchResult {
        val res = solver.solvePicAffix(affixPattern, length, pattern, exactAt)
        lastReason = res.reason
        val r = res.candidates
        GameLog.d(TAG, "candidates (resimli ek) uzunluk=$length desen=$pattern ek=\"$affixPattern\" → " +
            (if (r == null) "ÇÖZÜLEMEDİ" else r.joinToString(",") { it.word + "(" + GameLog.f(it.weight) + ")" }) +
            " | neden: ${res.reason}")
        return res
    }

    /** Yüksek doluluklu (en az %50 harfi bilinen, 1-2 boşluklu) yuvalarda TDK/ikon çözemezse desen yedeği arar. */
    fun solveByPatternOnly(length: Int, pattern: String, exactAt: BooleanArray? = null): MatchResult {
        val res = solver.solveByPatternOnly(length, pattern, exactAt)
        lastReason = res.reason
        return res
    }

    /**
     * OCR metninden aday üretir.
     * null  = güven düşük / yazı yok / TDK'da uygun kelime yok.
     * liste = en olası adaylar (weight: en iyiye göre göreli).
     */
    fun candidates(clueText: String, length: Int, pattern: String, exactAt: BooleanArray? = null): List<Candidate>? =
        solve(clueText, length, pattern, exactAt).candidates

    /** Kontrast germe ile beyaz arka plan üzerinde siyah mürekkep görüntüsü üretir. */
    private fun toBlackOnWhite(c: Bitmap, blackAt: Int, whiteAt: Int): Bitmap {
        val w = c.width; val h = c.height
        val px = IntArray(w * h)
        c.getPixels(px, 0, w, 0, 0, w, h)
        val span = (whiteAt - blackAt).coerceAtLeast(1)
        for (i in px.indices) {
            val p = px[i]
            val minC = minOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)
            val g = (((minC - blackAt) * 255) / span).coerceIn(0, 255)
            px[i] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Sayı kutusundaki ayrık yatay mürekkep gruplarını (basamak sayısı tahmini) ve en/boy oranını döndürür. */
    private fun countScoreInkGroups(c: Bitmap): Pair<Int, Double> {
        val w = c.width; val h = c.height
        if (w < 8 || h < 8) return 0 to 0.0
        val y0 = (h * 0.12).toInt().coerceIn(1, h - 2)
        val y1 = (h * 0.88).toInt().coerceIn(y0 + 1, h - 1)
        var bx0 = w; var bx1 = -1; var by0 = h; var by1 = -1
        var groups = 0; var runLen = 0
        for (x in 2 until w - 2) {
            var colInk = false
            for (y in y0..y1) {
                val p = c.getPixel(x, y)
                if (minOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) < 210) {
                    colInk = true
                    if (x < bx0) bx0 = x; if (x > bx1) bx1 = x
                    if (y < by0) by0 = y; if (y > by1) by1 = y
                }
            }
            if (colInk) {
                runLen++
            } else {
                if (runLen >= 2) groups++
                runLen = 0
            }
        }
        if (runLen >= 2) groups++
        val bw = (bx1 - bx0 + 1).coerceAtLeast(0)
        val bh = (by1 - by0 + 1).coerceAtLeast(1)
        return groups to (bw.toDouble() / bh)
    }

    /** ML Kit tek başına duran soluk '0' rakamını atladığında, ortalı boş halkayı yapısal olarak tanır. */
    private fun isZeroGlyph(c: Bitmap): Boolean {
        val w = c.width; val h = c.height
        if (w < 12 || h < 12) return false
        fun isDarkPx(x: Int, y: Int): Boolean {
            val p = c.getPixel(x, y)
            return minOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) < 205
        }
        var bx0 = w; var by0 = h; var bx1 = -1; var by1 = -1
        for (y in 2 until h - 2) for (x in 2 until w - 2) {
            if (isDarkPx(x, y)) {
                if (x < bx0) bx0 = x; if (x > bx1) bx1 = x
                if (y < by0) by0 = y; if (y > by1) by1 = y
            }
        }
        val bw = bx1 - bx0 + 1; val bh = by1 - by0 + 1
        if (bw < 6 || bh < 10 || bw > bh * 1.1) return false
        val cx0 = bx0 + bw / 3; val cx1 = bx1 - bw / 3
        val cy0 = by0 + bh / 3; val cy1 = by1 - bh / 3
        if (cx1 < cx0 || cy1 < cy0) return false
        var cTot = 0; var cBright = 0
        for (y in cy0..cy1) for (x in cx0..cx1) {
            cTot++
            val p = c.getPixel(x, y)
            if (minOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) >= 215) cBright++
        }
        if (cTot == 0 || cBright * 5 < cTot * 4) return false
        val topWall = (bx0..bx1).any { x -> (by0..minOf(by1, by0 + bh / 4)).any { y -> isDarkPx(x, y) } }
        val botWall = (bx0..bx1).any { x -> (maxOf(by0, by1 - bh / 4)..by1).any { y -> isDarkPx(x, y) } }
        val leftWall = (by0..by1).any { y -> (bx0..minOf(bx1, bx0 + bw / 4)).any { x -> isDarkPx(x, y) } }
        val rightWall = (by0..by1).any { y -> (maxOf(bx0, bx1 - bw / 4)..bx1).any { x -> isDarkPx(x, y) } }
        return topWall && botWall && leftWall && rightWall
    }

    /** Küçük yazıyı ML Kit okuyabilsin diye büyütür ve kenarlarına boşluk ekler. */
    private fun enlarge(src: Bitmap): Bitmap {
        val scale = (TARGET_H / src.height.toFloat()).coerceIn(1f, 4f)
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        val pad = PAD
        val out = Bitmap.createBitmap(w + 2 * pad, h + 2 * pad, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val p = src.getPixel(minOf(1, src.width - 1), minOf(1, src.height - 1))
        canvas.drawColor((0xFF shl 24) or (p and 0xFFFFFF))
        canvas.drawBitmap(
            src, null,
            android.graphics.Rect(pad, pad, pad + w, pad + h),
            Paint(Paint.FILTER_BITMAP_FLAG)
        )
        return out
    }
}
