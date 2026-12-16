package com.example.crossup.parser

import kotlin.math.abs
import kotlin.math.roundToInt
import com.example.crossup.logging.CoreLog

/*
 * Cross-Up ızgara okuyucu (saf Kotlin, Android'e bağımlı değil).
 *
 *  1. Izgara sınırları: ipucu yeşili olan her yerin en sol / en alt noktasından bulunur.
 *     SAĞ kenar: köşede resimli ipucu varsa yeşil görünmez; bu yüzden ızgara ekranda
 *     ortalı kabul edilir (sağ kenar = ekran genişliği - sol kenar).
 *  2. Hücre türü: kenar halkasının rengine göre yeşil -> CLUE, beyaz -> EMPTY, diğer -> FILLED.
 *  2a. İlk satır ve ilk sütun HER ZAMAN ipucu hücresidir (resimli olsalar bile).
 *  2b. Ortadaki resimli ipucu hücreleri: yanında ok (üçgen) varsa CLUE yapılır.
 *  3. Ok algılama, bölünmüş hücreler ve kelime yuvaları önceki sürümle aynı.
 */

interface PixelSource {
    val width: Int
    val height: Int
    /** 0xRRGGBB (alfa yok sayılır). */
    fun rgb(x: Int, y: Int): Int
}

enum class CellKind { CLUE, EMPTY, FILLED }
enum class Dir { ACROSS, DOWN }

data class CellPos(val r: Int, val c: Int)
data class Rect(val x0: Int, val y0: Int, val x1: Int, val y1: Int)

/** Bir kelime yuvası; clueRect OCR veya görsel model için kırpılacak bölgedir. */
data class WordSlot(
    val dir: Dir,
    val clueCell: CellPos,
    val clueRect: Rect,
    val cells: List<CellPos>
) {
    val length get() = cells.size
}

class ParsedBoard(
    val rows: Int,
    val cols: Int,
    val kinds: List<List<CellKind>>,
    val cellRects: List<List<Rect>>,
    val slots: List<WordSlot>,
    val orangeSkipped: Int = 0,
    val orangeCells: Set<CellPos> = emptySet(),
    val oppLiveCells: Set<CellPos> = emptySet(),
    val hasAnimBadge: Boolean = false
) {
    fun cellsOf(kind: CellKind): List<CellPos> =
        (0 until rows).flatMap { r -> (0 until cols).map { c -> CellPos(r, c) } }
            .filter { kinds[it.r][it.c] == kind }
}

class ParserConfig(
    val cols: Int = 7,
    val clueGreen: Int = 0xDBEDDE,      // ipucu hücresi arka planı (yeni tasarım)
    val oldClueGreen: Int = 0xD7F1CA,   // eski tasarım ipucu hücresi arka planı
    val white: Int = 0xFEFEFE,          // boş hücre
    val greenTol: Int = 35,
    val oldGreenTol: Int = 40,
    val whiteTol: Int = 25,
    val darkMax: Int = 90,              // eski siyah ok üçgeni: R,G,B hepsi bunun altında
    val arrowGreen: Int = 0x6C9A78,     // yeni tasarım yeşil ok üçgeni
    val busyRingMin: Double = 45.0      // resimli hücre: halkadaki renk dağılımı bundan büyükse "resim"
)

class GridParser(private val cfg: ParserConfig = ParserConfig()) {
    private val GP = "GridParser"

    private val slotResolver = GridSlotResolver(cfg.cols, ::isArrowPx, ::isGreen)

    private data class GridBounds(val top: Int, val left: Int, val right: Int, val bottom: Int, val cw: Double, val rows: Int)

    private fun oldGreenCount3(src: PixelSource, y: Int): Int {
        var g = 0
        var x = 0
        while (x < src.width) { if (isOldGreen(src.rgb(x, y))) g++; x += 3 }
        return g
    }

    private var lastBoundDiag = ""
    private var lastLoggedGeometrySig = ""

    /**
     * Yeni tasarımın ızgara çizgileri (#ADC4B2 / #B2C1B6) üzerinden ızgara sınırlarını bulur.
     * Dış arka plan da açık yeşil olduğu için yalnızca yeşil taraması yerine yatay çizgi kümelerini kullanır.
     */
    private fun findGridBoundsByBorders(src: PixelSource): GridBounds? {
        val w = src.width
        val h = src.height
        val yFrom = (h * 0.08).toInt()
        val yTo = (h * 0.85).toInt()
        val minRun = (w * 0.45).toInt()
        val gapMax = maxOf(6, (w * 0.007).roundToInt())
        val centerTol = w * 0.08

        data class HRun(val y: Int, val left: Int, val right: Int)
        val runs = ArrayList<HRun>()
        for (y in yFrom until yTo) {
            var bestLen = 0; var bestL = 0; var bestR = 0
            var curL = -1; var lastB = -100
            var x = 0
            while (x < w) {
                if (isGridBorder(src.rgb(x, y))) {
                    if (curL < 0) curL = x
                    lastB = x
                } else if (curL >= 0 && x - lastB > gapMax) {
                    val ln = lastB - curL
                    if (ln > bestLen) { bestLen = ln; bestL = curL; bestR = lastB }
                    curL = -1
                }
                x += 2
            }
            if (curL >= 0) {
                val ln = lastB - curL
                if (ln > bestLen) { bestLen = ln; bestL = curL; bestR = lastB }
            }
            if (bestLen >= minRun) {
                val cx = (bestL + bestR) * 0.5
                if (abs(cx - w * 0.5) <= centerTol) runs.add(HRun(y, bestL, bestR))
            }
        }
        if (runs.size < 2) return null

        val clusters = ArrayList<MutableList<HRun>>()
        for (r in runs) {
            if (clusters.isEmpty() || r.y - clusters.last().last().y > 6) {
                clusters.add(mutableListOf(r))
            } else {
                clusters.last().add(r)
            }
        }
        if (clusters.size < 2) return null

        // Kalın arka plan bantlarını ele (ör. süre uyarısında üst geçiş bandı 30..60px kalınlığında olabilir;
        // gerçek ızgara çizgileri en fazla birkaç piksel kalınlığındadır).
        val maxClusterThickness = maxOf(10, (h * 0.008).roundToInt())
        clusters.removeAll { it.last().y - it.first().y > maxClusterThickness }
        if (clusters.size < 2) return null

        // İlk satır yeşil doğrulaması başarısız olursa üstteki olası ince arka plan çizgisini atlayıp tekrar dene.
        var lastGreenReject = ""
        val maxTrims = minOf(3, clusters.size - 2)
        for (trim in 0..maxTrims) {
            val top = clusters[trim].last().y + 1
            val bottom = clusters.last().first().y
            val sub = clusters.subList(trim, clusters.size)
            val ls = sub.map { it[it.size / 2].left }.sorted()
            val rs = sub.map { it[it.size / 2].right }.sorted()
            var left = ls[ls.size / 2]
            var right = rs[rs.size / 2] + 1
            val outerLeft = ls.first()
            val outerRight = rs.last() + 1
            val symTol = maxOf(16, (w * 0.025).roundToInt())
            val medAsym = abs((left + right) - w)
            if (outerRight > right + 4 && abs((left + outerRight) - w) < medAsym && abs((left + outerRight) - w) <= symTol) {
                right = outerRight
            }
            if (outerLeft < left - 4 && abs((outerLeft + right) - w) < abs((left + right) - w) && abs((outerLeft + right) - w) <= symTol) {
                left = outerLeft
            }
            if (abs((left + right) - w) > symTol && abs((outerLeft + outerRight) - w) <= symTol) {
                left = outerLeft
                right = outerRight
            }
            if (abs((left + right) - w) > symTol) {
                val expectedRight = w - left
                if (expectedRight in (right + 4) until w &&
                    hasVerticalBorder(src, expectedRight, top, bottom, w, ::isGridBorder)
                ) {
                    right = expectedRight
                }
            }
            if (abs((left + right) - w) > symTol) {
                val expectedLeft = w - right
                if (expectedLeft in 0 until (left - 4) &&
                    hasVerticalBorder(src, expectedLeft, top, bottom, w, ::isGridBorder)
                ) {
                    left = expectedLeft
                }
            }

            // Dış çerçevenin iç kenarına otur (çift çizgi/gölge varsa 1..6px içeri kay).
            // Tek midY yerine dikey süreklilik kontrol edilir; aksi halde çift satırlı
            // taramada midY yatay ızgara çizgisine denk gelip left/right'ı daraltır.
            val outerEdgeLeft = left
            val sampleYs = (top + 4) until (bottom - 4) step 4
            val minBorderHits = maxOf(1, sampleYs.count() / 3)
            var lastLeftB = -1
            for (x in left..minOf(w - 1, left + 8)) {
                if (sampleYs.count { isGridBorder(src.rgb(x, it)) } >= minBorderHits) lastLeftB = x
            }
            if (lastLeftB >= left) left = lastLeftB + 1
            var firstRightB = -1
            for (x in right - 1 downTo maxOf(0, right - 9)) {
                if (sampleYs.count { isGridBorder(src.rgb(x, it)) } >= minBorderHits) firstRightB = x
            }
            if (firstRightB in 1 until right) right = firstRightB

            val cw = (right - left) / cfg.cols.toDouble()
            var rows = if (cw > 0) ((bottom - top) / cw).roundToInt() else 0
            if (cw < 20 || rows !in 2..14) continue

            // Doğrulama: ilk satırda ipucu yeşili bulunmalı (rastgele gri çizgileri ele).
            val row0Bot = minOf(bottom, top + cw.roundToInt())
            var gCnt = 0; var tot = 0
            var yy = top + maxOf(4, (cw * 0.08).roundToInt())
            while (yy < row0Bot - maxOf(4, (cw * 0.08).roundToInt())) {
                var xx = left + maxOf(4, (cw * 0.08).roundToInt())
                while (xx < right - maxOf(4, (cw * 0.08).roundToInt())) {
                    tot++
                    if (isGreen(src.rgb(xx, yy))) gCnt++
                    xx += 6
                }
                yy += 6
            }
            if (tot == 0 || gCnt * 10 < tot) {
                lastGreenReject = "$gCnt/$tot"
                continue
            }

            // Üst satır sağ üstten gelen bildirimle ("+12 Tüm harfleri koydu") bölünebilir;
            // sol dış dikey çerçeve yukarı doğru devam ettiği sürece eksik üst satırları uzat.
            var extTop = top
            val minTopY = (h * 0.12).roundToInt()
            val lx0 = maxOf(0, minOf(left, outerEdgeLeft) - 4)
            val lx1 = minOf(w - 1, maxOf(left, outerEdgeLeft) + 2)
            while (rows < 14) {
                val ry1 = extTop
                val ry0 = (extTop - cw).roundToInt()
                if (ry0 < minTopY) break
                var lHits = 0; var rTot = 0
                var yScan = ry0 + 4
                while (yScan < ry1 - 4) {
                    rTot++
                    var hit = false
                    for (x in lx0..lx1) {
                        if (isGridBorder(src.rgb(x, yScan))) { hit = true; break }
                    }
                    if (hit) lHits++
                    yScan += 2
                }
                if (rTot > 0 && lHits * 10 >= rTot * 6) {
                    rows++
                    extTop = ry0
                } else break
            }

            // Maç Özeti gibi ekranlarda alt satırlardaki siyah çerçeveli yeşil karolar yatay ızgara çizgisini
            // bölebilir; sol dış dikey çerçeve devam ettiği sürece eksik kalan alt satırları uzat.
            var extBottom = bottom
            while (rows < 14) {
                val ry0 = (extTop + rows * cw).roundToInt()
                val ry1 = (extTop + (rows + 1) * cw).roundToInt()
                if (ry1 > h) break
                var lHits = 0; var rTot = 0
                var yScan = ry0 + 4
                while (yScan < ry1 - 4) {
                    rTot++
                    var hit = false
                    for (x in lx0..lx1) {
                        if (isGridBorder(src.rgb(x, yScan))) { hit = true; break }
                    }
                    if (hit) lHits++
                    yScan += 2
                }
                if (rTot > 0 && lHits * 10 >= rTot * 6) {
                    rows++
                    extBottom = ry1
                } else break
            }

            CoreLog.i(GP, "ızgara sınırları (çizgi): üst=$extTop sol=$left sağ=$right alt=$extBottom hücre=${CoreLog.f(cw)}px satır=$rows sütun=${cfg.cols} küme=${sub.size}")
            return GridBounds(extTop, left, right, extBottom, cw, rows)
        }
        if (lastGreenReject.isNotEmpty()) {
            CoreLog.d(GP, "çizgi ızgarası reddedildi: ilk satır yeşil oranı düşük ($lastGreenReject)")
        }
        return null
    }

    private fun findGridBounds(src: PixelSource, minG: Int): GridBounds? {
        val gap = (src.width * 0.35).toInt()
        val confirmDy = maxOf(2, (src.width * 0.0055).roundToInt())
        val minRowGreen = maxOf(6, src.width / 100)
        val symTol = maxOf(4, (src.width * 0.005).roundToInt())
        var y = 0
        var maxG3 = 0
        var lastReject = ""
        while (y < src.height) {
            val g0 = oldGreenCount3(src, y)
            if (g0 > maxG3) maxG3 = g0
            if (g0 <= minG) { y++; continue }
            if (y + confirmDy < src.height && oldGreenCount3(src, y + confirmDy) <= minG) { y++; continue }

            val top = y
            var minX = Int.MAX_VALUE
            var maxX = -1
            var lastGreen = top
            var yy = top
            while (yy < src.height) {
                var cnt = 0
                var rMin = Int.MAX_VALUE
                var rMax = -1
                var x = 0
                while (x < src.width) {
                    if (isOldGreen(src.rgb(x, yy))) {
                        cnt++
                        if (x < rMin) rMin = x
                        if (x > rMax) rMax = x
                    }
                    x += 2
                }
                if (cnt >= minRowGreen) {
                    lastGreen = yy
                    if (rMin < minX) minX = rMin
                    if (rMax > maxX) maxX = rMax
                } else if (yy - lastGreen > gap) break
                yy += 2
            }

            if (maxX >= 0) {
                val validated = validateCandidateBounds(src, top, minX, maxX, lastGreen, symTol)
                if (validated.first != null) return validated.first
                lastReject = validated.second
            }
            y = maxOf(y + 1, lastGreen + 4)
        }
        lastBoundDiag = "minG=$minG maxYeşilSatır=$maxG3" + (if (lastReject.isNotEmpty()) " sonRed=$lastReject" else "")
        return null
    }

    private fun validateCandidateBounds(
        src: PixelSource,
        top: Int,
        minX: Int,
        maxX: Int,
        lastGreen: Int,
        symTol: Int
    ): Pair<GridBounds?, String> {
        val left = minX
        val expectedRight = src.width - left          // ızgara ekranda ortalı
        var right = maxX + 1
        if (abs(right - expectedRight) > symTol) right = expectedRight   // sağ köşe resimliydi veya sağ kenardan +1 rozeti taştı
        val cw = (right - left) / cfg.cols.toDouble()
        val bottom = lastGreen + 2
        val rows = if (cw > 0) ((bottom - top) / cw).roundToInt() else 0
        val fullWidthBg = left <= 2 && right >= src.width - 2
        if (!fullWidthBg && cw >= 20 && rows >= 2) {
            CoreLog.i(
                GP,
                "ızgara sınırları: üst=$top sol=$left sağ=$right (beklenen sağ=$expectedRight, " +
                    "yeşilden bulunan sağ=${maxX + 1}) alt=$bottom hücre=${CoreLog.f(cw)}px satır=$rows sütun=${cfg.cols}"
            )
            return GridBounds(top, left, right, bottom, cw, rows) to ""
        }
        val tag = if (fullWidthBg) " tamGenişlik" else ""
        val reject = "üst=$top alt=$bottom sol=$left sağ=$right cw=${CoreLog.f(cw)} rows=$rows$tag"
        CoreLog.d(GP, "aday ızgara reddedildi: $reject")
        return null to reject
    }

    /** Izgara bulunamazsa null döner (ör. oyun ekranı açık değil). */
    fun parse(src: PixelSource): ParsedBoard? = parse(src, includeOrangeAsFilled = false)

    /** Izgara bulunamazsa null döner; [includeOrangeAsFilled] Maç Özeti ekranında turuncu karoları dolu sayar. */
    fun parse(src: PixelSource, includeOrangeAsFilled: Boolean): ParsedBoard? {
        CoreLog.d(GP, "parse başladı: ekran ${src.width}x${src.height}")
        // Önce yeni tasarımın ızgara çizgilerinden bul; olmazsa eski tasarım yeşil taramasına düş.
        val bounds = findGridBoundsByBorders(src)
            ?: findGridBounds(src, src.width / 10)
            ?: findGridBounds(src, src.width / 20)
        if (bounds == null) {
            CoreLog.w(GP, "Izgara YOK: ekranda geçerli ızgara bulunamadı (ekran ${src.width}x${src.height} | $lastBoundDiag)")
            return null
        }
        val (top, left, _, _, cw, rows) = bounds
        val ch = cw                                    // hücreler kare
        val rects = List(rows) { r ->
            List(cfg.cols) { c ->
                Rect(
                    (left + c * cw).roundToInt(),
                    (top + r * ch).roundToInt(),
                    (left + (c + 1) * cw).roundToInt(),
                    (top + (r + 1) * ch).roundToInt()
                )
            }
        }
        val cl = classifyBoardCells(src, rects, rows, includeOrangeAsFilled)
        val preSlotSig = buildString {
            append(rows).append('x').append(cfg.cols).append(':')
            for (r in 0 until rows) for (c in 0 until cfg.cols) {
                if (cl.kinds[r][c] == CellKind.CLUE) append(r).append(',').append(c).append(';')
            }
        }
        val verboseGeometry = preSlotSig != lastLoggedGeometrySig
        val slots = slotResolver.collectBoardSlots(src, rects, rows, cl, verboseLog = verboseGeometry)

        var clueCnt = 0; var emptyCnt = 0; var filledCnt = 0
        for (r in 0 until rows) for (c in 0 until cfg.cols) when (cl.kinds[r][c]) {
            CellKind.CLUE -> clueCnt++
            CellKind.EMPTY -> emptyCnt++
            CellKind.FILLED -> filledCnt++
        }
        val pb = ParsedBoard(
            rows, cfg.cols, cl.kinds, rects, slots,
            cl.orangeSkipped, cl.orangeCells, cl.oppLiveCells, cl.hasAnimBadge
        )
        val fullSig = "$preSlotSig#${slots.size}"
        val includeSlotList = fullSig != lastLoggedGeometrySig
        lastLoggedGeometrySig = fullSig
        val slotDesc = if (includeSlotList) "\n" + pb.describeSlots() else ""
        CoreLog.i(
            GP,
            "Izgara okundu: $rows satır x ${cfg.cols} sütun, ${slots.size} yuva " +
                "(ipucu=$clueCnt boş=$emptyCnt dolu=$filledCnt turuncuAtlanan=${cl.orangeSkipped} " +
                "rakipCanlı=${cl.oppLiveCells.size} rozet=${cl.hasAnimBadge} ozetMod=${cl.summaryMode})\n" +
                pb.dump() + slotDesc
        )
        return pb
    }

    /**
     * Izgara bulunamadığında ekranda "rövanş istiyor" gibi ortalanmış beyaz bir diyalog penceresi
     * olup olmadığını kontrol eder (dış kenarlar karartılmış gri, orta alan parlak beyaz).
     */
    fun detectModalOverlay(src: PixelSource): Boolean {
        val w = src.width
        val h = src.height
        if (w < 100 || h < 100) return false
        var centerTotal = 0
        var centerWhite = 0
        var y = (h * 0.35).toInt()
        val yEnd = (h * 0.65).toInt()
        while (y < yEnd) {
            var x = (w * 0.22).toInt()
            val xEnd = (w * 0.78).toInt()
            while (x < xEnd) {
                val p = src.rgb(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (r > 235 && g > 235 && b > 235) centerWhite++
                centerTotal++
                x += 8
            }
            y += 8
        }
        if (centerTotal == 0 || centerWhite * 100 < centerTotal * 65) return false
        val bands = listOf((h * 0.06).toInt() to (h * 0.12).toInt(), (h * 0.88).toInt() to (h * 0.94).toInt())
        return areBandsDimmed(src, bands)
    }

    /** Üst kenar şeridinin (0.06h..0.12h) açılır pencere arka planıyla karartılıp karartılmadığını kontrol eder. */
    fun isTopRimDimmed(src: PixelSource): Boolean {
        val w = src.width
        val h = src.height
        if (w < 100 || h < 100) return false
        return areBandsDimmed(src, listOf((h * 0.06).toInt() to (h * 0.12).toInt()))
    }

    private fun areBandsDimmed(src: PixelSource, bands: List<Pair<Int, Int>>): Boolean {
        val w = src.width
        var rimTotal = 0
        var rimDimmed = 0
        for ((by0, by1) in bands) {
            var ry = by0
            while (ry < by1) {
                var rx = (w * 0.08).toInt()
                val rxEnd = (w * 0.92).toInt()
                while (rx < rxEnd) {
                    val p = src.rgb(rx, ry)
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    val lum = (r * 30 + g * 59 + b * 11) / 100
                    val spread = maxOf(r, g, b) - minOf(r, g, b)
                    if (lum in 110..215 && spread <= 28) rimDimmed++
                    rimTotal++
                    rx += 10
                }
                ry += 8
            }
        }
        return rimTotal > 0 && rimDimmed * 100 >= rimTotal * 55
    }

    private fun classifyBoardCells(
        src: PixelSource,
        rects: List<List<Rect>>,
        rows: Int,
        includeOrangeAsFilled: Boolean
    ): ClassifiedBoardCells {
        val kinds = List(rows) { r -> MutableList(cfg.cols) { c -> classify(src, rects[r][c]) } }
        // İlk satır ve ilk sütun her zaman ipucu hücresidir (resimli olsalar bile).
        for (r in 0 until rows) for (c in 0 until cfg.cols) {
            if (r == 0 || c == 0) kinds[r][c] = CellKind.CLUE
        }
        val greenTileCells = HashSet<CellPos>()
        for (r in 1 until rows) for (c in 1 until cfg.cols) {
            if (kinds[r][c] != CellKind.CLUE && isGreenTile(src, rects[r][c])) {
                kinds[r][c] = CellKind.FILLED
                greenTileCells.add(CellPos(r, c))
            }
        }
        val summaryMode = includeOrangeAsFilled || greenTileCells.isNotEmpty()
        var orangeSkipped = 0
        val orangeCells = HashSet<CellPos>()
        val oppLiveCells = HashSet<CellPos>()
        val summaryOrangeCells = HashSet<CellPos>()
        for (r in 0 until rows) for (c in 0 until cfg.cols) {
            if (kinds[r][c] != CellKind.FILLED) continue
            val pos = CellPos(r, c)
            if (pos in greenTileCells) continue
            val rc = rects[r][c]
            if (isOrangeTile(src, rc)) {
                if (summaryMode) {
                    summaryOrangeCells.add(pos)
                } else {
                    kinds[r][c] = CellKind.EMPTY
                    orangeCells.add(pos)
                    orangeSkipped++
                }
                continue
            }
            if (isOpponentLiveTile(src, rc)) {
                if (summaryMode) {
                    summaryOrangeCells.add(pos)
                } else {
                    kinds[r][c] = CellKind.EMPTY
                    oppLiveCells.add(pos)
                }
                continue
            }
            slotResolver.promoteMiddlePictureClue(src, rc, kinds, r, c, rows)
        }
        val hasAnimBadge = !summaryMode && detectAnyAnimBadge(src, rects, rows, kinds)
        return ClassifiedBoardCells(
            kinds, orangeCells, oppLiveCells, greenTileCells, summaryOrangeCells, orangeSkipped, summaryMode, hasAnimBadge
        )
    }

    private fun detectAnyAnimBadge(
        src: PixelSource,
        rects: List<List<Rect>>,
        rows: Int,
        kinds: List<List<CellKind>>
    ): Boolean {
        for (r in 1 until rows) {
            for (c in 1 until cfg.cols) {
                if (kinds[r][c] != CellKind.CLUE && hasCellAnimBadge(src, rects[r][c])) return true
            }
        }
        return detectScoreBarAnimBadge(src, rects)
    }

    /** Üst skor barının altındaki (+1/+2) uçan yeşil puan rozetini aktif oyuncu çerçevesi ve saatle karıştırmadan yakalar. */
    private fun detectScoreBarAnimBadge(src: PixelSource, rects: List<List<Rect>>): Boolean {
        if (rects.isEmpty() || rects[0].isEmpty()) return false
        val r0 = rects[0][0]
        val top = r0.y0
        val cw = r0.x1 - r0.x0
        if (cw <= 0 || top < (cw * 0.25).roundToInt()) return false
        val y0 = maxOf(0, (top - cw * 0.16).roundToInt())
        val y1 = maxOf(y0, top - 2)
        if (y1 <= y0) return false
        val left = maxOf(0, r0.x0)
        val right = minOf(src.width, rects[0].last().x1)
        val mid = src.width / 2
        val timerMargin = (cw * 0.62).roundToInt()
        return hasCompactGreenBadge(src, left, minOf(right, mid - timerMargin), y0, y1, cw) ||
            hasCompactGreenBadge(src, maxOf(left, mid + timerMargin), right, y0, y1, cw)
    }

    private fun hasCompactGreenBadge(
        src: PixelSource,
        x0: Int,
        x1: Int,
        y0: Int,
        y1: Int,
        cw: Int
    ): Boolean {
        if (x1 <= x0) return false
        var count = 0
        var bx0 = Int.MAX_VALUE
        var bx1 = Int.MIN_VALUE
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                if (isAnimBadgeGreen(src.rgb(x, y))) {
                    count++
                    if (x < bx0) bx0 = x
                    if (x > bx1) bx1 = x
                }
                x += 2
            }
            y += 2
        }
        return count >= 12 && (bx1 - bx0) <= (cw * 0.65).roundToInt()
    }

    // ---- hücre sınıflandırma ----

    private fun classify(src: PixelSource, rc: Rect): CellKind {
        var n = 0; var g = 0; var w = 0
        fun sample(x0: Int, y0: Int, x1: Int, y1: Int) {
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val p = src.rgb(x, y)
                    if (!isAnimBadgeGreen(p)) {
                        n++
                        if (isGreen(p)) g++ else if (isWhite(p) || isSelectedEmpty(p)) w++
                    }
                    x += 2
                }
                y += 2
            }
        }
        val len = minOf(rc.x1 - rc.x0, rc.y1 - rc.y0)
        val m0 = maxOf(2, (len * 0.04).roundToInt())
        val m1 = maxOf(m0 + 4, (len * 0.11).roundToInt())
        sample(rc.x0 + m0, rc.y0 + m0, rc.x1 - m0, rc.y0 + m1)       // üst şerit
        sample(rc.x0 + m0, rc.y1 - m1, rc.x1 - m0, rc.y1 - m0)       // alt şerit
        sample(rc.x0 + m0, rc.y0 + m0, rc.x0 + m1, rc.y1 - m0)       // sol şerit
        sample(rc.x1 - m1, rc.y0 + m0, rc.x1 - m0, rc.y1 - m0)       // sağ şerit
        return when {
            n > 0 && g * 2 > n -> CellKind.CLUE
            n > 0 && w * 2 > n && !hasCenterInk(src, rc) -> CellKind.EMPTY
            else -> CellKind.FILLED
        }
    }

    /**
     * Hücre içinde animasyon "+1" / "+2" puan rozeti (canlı yeşil daire) varsa dış sınırlayıcı kutusunu döner.
     */
    private fun findAnimBadgeBounds(src: PixelSource, rc: Rect): Rect? {
        var count = 0
        var bx0 = Int.MAX_VALUE; var by0 = Int.MAX_VALUE
        var bx1 = Int.MIN_VALUE; var by1 = Int.MIN_VALUE
        var y = rc.y0
        while (y < rc.y1) {
            var x = rc.x0
            while (x < rc.x1) {
                if (isAnimBadgeGreen(src.rgb(x, y))) {
                    count++
                    if (x < bx0) bx0 = x
                    if (y < by0) by0 = y
                    if (x > bx1) bx1 = x
                    if (y > by1) by1 = y
                }
                x += 3
            }
            y += 3
        }
        if (count < 10) return null
        val pad = 6
        return Rect(
            maxOf(rc.x0, bx0 - pad),
            maxOf(rc.y0, by0 - pad),
            minOf(rc.x1, bx1 + pad),
            minOf(rc.y1, by1 + pad)
        )
    }

    private fun hasCellAnimBadge(src: PixelSource, rc: Rect): Boolean =
        findAnimBadgeBounds(src, rc) != null

    /**
     * Hücrenin orta %50'lik alanında harf mürekkebi (siyah veya mavi harf) var mı?
     * Tamamlanmış kelimelerde kullanıcının koyduğu mavi harflerin arka planı beyaza döner;
     * dış halka beyaz görünse bile ortadaki mürekkep sayesinde EMPTY sanılmasını önler.
     * Hücre üzerinde uçan yeşil "+1" animasyon rozeti varsa rozet alanı hariç tutulur.
     */
    private fun hasCenterInk(src: PixelSource, rc: Rect): Boolean {
        val badgeBox = findAnimBadgeBounds(src, rc)
        val cw = rc.x1 - rc.x0
        val ch = rc.y1 - rc.y0
        val ix0 = rc.x0 + cw / 4; val ix1 = rc.x1 - cw / 4
        val iy0 = rc.y0 + ch / 4; val iy1 = rc.y1 - ch / 4
        var ink = 0; var total = 0
        var y = iy0
        while (y < iy1) {
            var x = ix0
            while (x < ix1) {
                if (badgeBox != null && x in badgeBox.x0..badgeBox.x1 && y in badgeBox.y0..badgeBox.y1) {
                    x += 3
                    continue
                }
                val p = src.rgb(x, y)
                val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                val lum = (r * 30 + g * 59 + b * 11) / 100
                // Turuncu/sarı rakip isim rozeti ("wiwi" vb.) boş hücrenin alt kenarına taşabilir;
                // harf mürekkebi ya koyu/silik gri nötr (r-b < 35, |r-g| < 25) ya da mavi harftir.
                if ((lum < 210 && r - b < 35 && abs(r - g) < 25) || (b - r >= 25 && r < 160)) ink++
                total++
                x += 3
            }
            y += 3
        }
        val minInk = maxOf(3, (minOf(cw, ch) * 0.04).roundToInt())
        return total > 0 && ink >= minInk && ink * 50 >= total
    }

    // ---- yardımcılar ----

    /** Hücre oyuncunun ahşap turuncu (taslak) harf karosu mu? Kenar halkası VE iç köşeler ahşap turuncuysa true. */
    private fun isOrangeTile(src: PixelSource, rc: Rect): Boolean {
        var n = 0; var orange = 0
        fun isWoodOrangePx(p: Int): Boolean {
            val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
            return r >= 220 && g in 170..235 && b in 120..198 && r - b >= 45
        }
        fun sample(x0: Int, y0: Int, x1: Int, y1: Int) {
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    if (isWoodOrangePx(src.rgb(x, y))) orange++
                    n++
                    x += 2
                }
                y += 2
            }
        }
        val len = minOf(rc.x1 - rc.x0, rc.y1 - rc.y0)
        val m0 = maxOf(3, (len * 0.053).roundToInt())
        val m1 = maxOf(m0 + 4, (len * 0.11).roundToInt())
        sample(rc.x0 + m0, rc.y0 + m0, rc.x1 - m0, rc.y0 + m1)
        sample(rc.x0 + m0, rc.y1 - m1, rc.x1 - m0, rc.y1 - m0)
        sample(rc.x0 + m0, rc.y0 + m0, rc.x0 + m1, rc.y1 - m0)
        sample(rc.x1 - m1, rc.y0 + m0, rc.x1 - m0, rc.y1 - m0)
        if (n <= 0 || orange * 2 <= n) return false
        val cw = rc.x1 - rc.x0
        val ch = rc.y1 - rc.y0
        val ix = maxOf(m1 + 2, (cw * 0.17).roundToInt())
        val iy = maxOf(m1 + 2, (ch * 0.17).roundToInt())
        val corners = listOf(
            src.rgb(rc.x0 + ix, rc.y0 + iy),
            src.rgb(rc.x1 - ix, rc.y0 + iy),
            src.rgb(rc.x0 + ix, rc.y1 - iy),
            src.rgb(rc.x1 - ix, rc.y1 - iy)
        )
        return corners.count(::isWoodOrangePx) >= 2
    }

    /** Maç Özeti ekranındaki kullanıcının koyduğu yeşil karo (#40B069, siyah çerçeveli, beyaz harfli). */
    private fun isGreenTile(src: PixelSource, rc: Rect): Boolean {
        var n = 0; var gr = 0
        fun sample(x0: Int, y0: Int, x1: Int, y1: Int) {
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val p = src.rgb(x, y); n++
                    val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                    if (g > r + 35 && g > b + 20 && g in 100..215 && r < 120) gr++
                    x += 2
                }
                y += 2
            }
        }
        val len = minOf(rc.x1 - rc.x0, rc.y1 - rc.y0)
        val m0 = maxOf(4, (len * 0.12).roundToInt())
        val m1 = maxOf(m0 + 4, (len * 0.22).roundToInt())
        sample(rc.x0 + m0, rc.y0 + m0, rc.x1 - m0, rc.y0 + m1)
        sample(rc.x0 + m0, rc.y1 - m1, rc.x1 - m0, rc.y1 - m0)
        sample(rc.x0 + m0, rc.y0 + m0, rc.x0 + m1, rc.y1 - m0)
        sample(rc.x1 - m1, rc.y0 + m0, rc.x1 - m0, rc.y1 - m0)
        return n > 0 && gr * 2 > n
    }

    /** Yeni tasarım ızgara çerçeve/bölücü çizgisi (#ADC4B2 / #B2C1B6). */
    private fun isGridBorder(p: Int): Boolean {
        val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
        return r in 145..205 && g in 160..215 && b in 150..205 && abs(r - b) <= 18 && g >= r - 2
    }

    /** Eski tasarım ipucu yeşili (0xD7F1CA): dış arka planı beyaz olan eski sürüm taraması için. */
    private fun isOldGreen(p: Int): Boolean {
        if (!near(p, cfg.oldClueGreen, cfg.oldGreenTol)) return false
        val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
        return g - r >= 8 && g - b >= 15
    }

    /** Canlı yeşil "+1" animasyon puan rozeti pikseli (pastel ipucu yeşilinden ve ok üçgenlerinden ayrılır). */
    private fun isAnimBadgeGreen(p: Int): Boolean {
        val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
        return g >= 130 && g - r >= 65 && g - b >= 45 && r < 110
    }

    /** İpucu yeşili: yeni (0xDBEDDE) veya eski (0xD7F1CA) ipucu arka planı. */
    private fun isGreen(p: Int): Boolean {
        val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
        if (near(p, cfg.clueGreen, cfg.greenTol) && g - r >= 8 && g - b >= 8) return true
        return isOldGreen(p)
    }
    /** Boş hücre beyazı: nötr beyaza yakın VE mavi karo tonu yok. */
    private fun isWhite(p: Int): Boolean {
        if (!near(p, cfg.white, cfg.whiteTol)) return false
        val r = (p shr 16) and 0xFF; val b = p and 0xFF
        return b - r < 6
    }
    /** Seçili kelimedeki boş hücre açık yeşili (ör. ~#E7F4EA): ipucu yeşili veya dolu karo değildir. */
    private fun isSelectedEmpty(p: Int): Boolean {
        if (!near(p, 0xE7F4EA, 45)) return false
        val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
        return r >= 210 && g >= 225 && b >= 215 && g - r in 4..25 && g - b in 2..14
    }
    private fun isDark(p: Int) =
        maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) < cfg.darkMax

    /** Yeni tasarım yeşil ok üçgeni (#6C9A78). */
    private fun isArrowGreen(p: Int): Boolean {
        if (!near(p, cfg.arrowGreen, 60)) return false
        val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
        return g - r >= 20 && g - b >= 15
    }

    /** Ok üçgeni pikseli: eski siyah veya yeni yeşil üçgen. */
    private fun isArrowPx(p: Int) = isDark(p) || isArrowGreen(p)

    private fun near(p: Int, ref: Int, tol: Int): Boolean =
        abs(((p shr 16) and 0xFF) - ((ref shr 16) and 0xFF)) +
        abs(((p shr 8) and 0xFF) - ((ref shr 8) and 0xFF)) +
        abs((p and 0xFF) - (ref and 0xFF)) < tol
}

private fun hasVerticalBorder(
    src: PixelSource,
    xEdge: Int,
    top: Int,
    bottom: Int,
    w: Int,
    isBorder: (Int) -> Boolean
): Boolean {
    val x0 = (xEdge - 3).coerceAtLeast(0)
    val x1 = (xEdge + 2).coerceAtMost(w - 1)
    var hits = 0
    var tot = 0
    var y = top + 4
    while (y < bottom - 4) {
        tot++
        var hit = false
        for (x in x0..x1) {
            if (isBorder(src.rgb(x, y))) { hit = true; break }
        }
        if (hit) hits++
        y += 4
    }
    return tot > 0 && hits * 100 >= tot * 15
}

/** Rakip oynarken canlı koyduğu harflerin etrafındaki doygun turuncu çerçeveyi tanır. */
private fun isOpponentLiveTile(src: PixelSource, rc: Rect): Boolean {
    val w = rc.x1 - rc.x0
    val h = rc.y1 - rc.y0
    val len = minOf(w, h)
    if (len < 16) return false
    val band = maxOf(5, (len * 0.07).roundToInt())
    val mx = maxOf(4, (w * 0.14).roundToInt())
    val my = maxOf(4, (h * 0.14).roundToInt())

    fun isOrangeBorderPx(p: Int): Boolean {
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        return r >= 185 && g in 105..215 && r - b >= 50
    }

    fun rowOrangeFrac(y0: Int, y1: Int): Double {
        var hit = 0; var tot = 0
        for (x in rc.x0 + mx until rc.x1 - mx step 2) {
            tot++
            for (y in y0 until y1) {
                if (isOrangeBorderPx(src.rgb(x, y))) { hit++; break }
            }
        }
        return if (tot == 0) 0.0 else hit.toDouble() / tot
    }

    fun colOrangeFrac(x0: Int, x1: Int): Double {
        var hit = 0; var tot = 0
        for (y in rc.y0 + my until rc.y1 - my step 2) {
            tot++
            for (x in x0 until x1) {
                if (isOrangeBorderPx(src.rgb(x, y))) { hit++; break }
            }
        }
        return if (tot == 0) 0.0 else hit.toDouble() / tot
    }

    val topHit = rowOrangeFrac(rc.y0, minOf(rc.y1, rc.y0 + band)) >= 0.45
    val botHit = rowOrangeFrac(maxOf(rc.y0, rc.y1 - band), rc.y1) >= 0.45
    val leftHit = colOrangeFrac(rc.x0, minOf(rc.x1, rc.x0 + band)) >= 0.45
    val rightHit = colOrangeFrac(maxOf(rc.x0, rc.x1 - band), rc.x1) >= 0.45
    val edges = (if (topHit) 1 else 0) + (if (botHit) 1 else 0) + (if (leftHit) 1 else 0) + (if (rightHit) 1 else 0)
    return edges >= 2
}

/**
 * Tahtayı yazı olarak çizer (log için). 1 tabanlı satır/sütun.
 * [#] = ipucu hücresi, " . " = boş, harf = dolu hücre (? = dolu ama harfi bilinmiyor).
 */
fun ParsedBoard.dump(letters: Map<CellPos, Char>? = null): String {
    val sb = StringBuilder()
    sb.append("    ")
    for (c in 0 until cols) sb.append(" ").append(c + 1).append(" ")
    for (r in 0 until rows) {
        sb.append("\n").append("r${r + 1}".padEnd(4))
        for (c in 0 until cols) {
            when (kinds[r][c]) {
                CellKind.CLUE -> sb.append("[#]")
                CellKind.EMPTY -> sb.append(" . ")
                CellKind.FILLED -> sb.append(" ").append(letters?.get(CellPos(r, c)) ?: '?').append(" ")
            }
        }
    }
    return sb.toString()
}

/** Yuvaların listesi (log için). */
fun ParsedBoard.describeSlots(): String =
    slots.joinToString("\n") { s ->
        val dir = if (s.dir == Dir.ACROSS) "→" else "↓"
        val first = s.cells.first()
        val last = s.cells.last()
        "yuva ipucu(${s.clueCell.r + 1},${s.clueCell.c + 1}) $dir uzunluk=${s.length} hücreler=(${first.r + 1},${first.c + 1})..(${last.r + 1},${last.c + 1}) ipucuKutusu=[${s.clueRect.x0},${s.clueRect.y0}-${s.clueRect.x1},${s.clueRect.y1}]"
    }
