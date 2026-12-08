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
    val orangeCells: Set<CellPos> = emptySet()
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

    private data class GridBounds(val top: Int, val left: Int, val right: Int, val bottom: Int, val cw: Double, val rows: Int)

    private fun oldGreenCount3(src: PixelSource, y: Int): Int {
        var g = 0
        var x = 0
        while (x < src.width) { if (isOldGreen(src.rgb(x, y))) g++; x += 3 }
        return g
    }

    private var lastBoundDiag = ""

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
                val left = minX
                val expectedRight = src.width - left          // ızgara ekranda ortalı
                var right = maxX + 1
                if (abs(right - expectedRight) > symTol) right = expectedRight   // sağ köşe resimliydi veya sağ kenardan +1 rozeti taştı
                val cw = (right - left) / cfg.cols.toDouble()
                val bottom = lastGreen + 2
                val rows = if (cw > 0) ((bottom - top) / cw).roundToInt() else 0
                if (cw >= 20 && rows >= 2) {
                    CoreLog.i(GP, "ızgara sınırları: üst=$top sol=$left sağ=$right (beklenen sağ=$expectedRight, yeşilden bulunan sağ=${maxX + 1}) alt=$bottom hücre=${CoreLog.f(cw)}px satır=$rows sütun=${cfg.cols}")
                    return GridBounds(top, left, right, bottom, cw, rows)
                }
                lastReject = "üst=$top alt=$bottom sol=$left sağ=$right cw=${CoreLog.f(cw)} rows=$rows"
                CoreLog.d(GP, "aday ızgara reddedildi: $lastReject")
            }
            y = maxOf(y + 1, lastGreen + 4)
        }
        lastBoundDiag = "minG=$minG maxYeşilSatır=$maxG3" + (if (lastReject.isNotEmpty()) " sonRed=$lastReject" else "")
        return null
    }

    /** Izgara bulunamazsa null döner (ör. oyun ekranı açık değil). */
    fun parse(src: PixelSource): ParsedBoard? {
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

        fun rect(r: Int, c: Int) = Rect(
            (left + c * cw).roundToInt(), (top + r * ch).roundToInt(),
            (left + (c + 1) * cw).roundToInt(), (top + (r + 1) * ch).roundToInt()
        )
        val rects = List(rows) { r -> List(cfg.cols) { c -> rect(r, c) } }

        // 3) Hücre türleri.
        val kinds = List(rows) { r -> MutableList(cfg.cols) { c -> classify(src, rects[r][c]) } }

        // 3a) İlk satır ve ilk sütun her zaman ipucu hücresidir (resimli olsalar bile).
        for (r in 0 until rows) for (c in 0 until cfg.cols) {
            if (r == 0 || c == 0) kinds[r][c] = CellKind.CLUE
        }

        // 3b) Ortadaki resimli ipucu hücrelerini (FILLED sanılanları) CLUE yap.
        //     Ölçüt: yanında/altında üçgen gibi sivrileren bir ok var ve ok açık bir hücreye bakıyor.
        //     Turuncu taslak harf karoları onaylanmamış taslaktır: EMPTY sayılır ve asla CLUE olmaz.
        var orangeSkipped = 0
        val orangeCells = HashSet<CellPos>()
        val greenTileCells = HashSet<CellPos>()
        for (r in 0 until rows) for (c in 0 until cfg.cols) {
            if (kinds[r][c] != CellKind.FILLED) continue
            val rc = rects[r][c]
            val h = rc.y1 - rc.y0
            val w = rc.x1 - rc.x0
            if (isOrangeTile(src, rc) || isOpponentLiveTile(src, rc)) {
                kinds[r][c] = CellKind.EMPTY
                orangeCells.add(CellPos(r, c))
                orangeSkipped++
                continue
            }
            if (isGreenTile(src, rc)) {
                greenTileCells.add(CellPos(r, c))
                continue
            }

            val rightOpen = c + 1 < cfg.cols && kinds[r][c + 1] != CellKind.CLUE
            val downOpen = r + 1 < rows && kinds[r + 1][c] != CellKind.CLUE

            val hasRight = rightOpen && isArrowSize(rightArrowRows(src, rc), h) && rightArrowTapers(src, rc)
            val hasDown = downOpen && isArrowSize(downArrowCols(src, rc), w) && downArrowTapers(src, rc)

            if (hasRight || hasDown) {
                kinds[r][c] = CellKind.CLUE
                CoreLog.d(GP, "resimli ipucu hücresi bulundu: (${r + 1},${c + 1}) sağOk=$hasRight aşağıOk=$hasDown")
            }
        }

        // 4) Oklar ve kelime yuvaları.
        val slots = ArrayList<WordSlot>()
        for (r in 0 until rows) for (c in 0 until cfg.cols) {
            if (kinds[r][c] != CellKind.CLUE) continue
            val rc = rects[r][c]

            val rightNonClue = c + 1 < cfg.cols && kinds[r][c + 1] != CellKind.CLUE
            val downNonClue = r + 1 < rows && kinds[r + 1][c] != CellKind.CLUE
            val rightIsOrange = rightNonClue && CellPos(r, c + 1) in orangeCells
            val downIsOrange = downNonClue && CellPos(r + 1, c) in orangeCells
            val rightIsGreenTile = rightNonClue && CellPos(r, c + 1) in greenTileCells
            val downIsGreenTile = downNonClue && CellPos(r + 1, c) in greenTileCells
            val rightOpen = rightNonClue && !rightIsOrange
            val downOpen = downNonClue && !downIsOrange
            var ratioRight = if (rightOpen) rightArrowRatio(src, rc) else null
            var ratioDown = if (downOpen) downArrowPresent(src, rc) else false
            var orangeCoveredNote = ""
            if (rightOpen && ratioRight == null && isRightEdgeOrangeCovered(src, rc)) {
                if (!downOpen) {
                    ratioRight = 0.5
                    orangeCoveredNote = " (sağ ok turuncu çerçeveyle örtülü → eklendi)"
                } else if (ratioDown && hasHorizontalDivider(src, rc)) {
                    ratioRight = 0.25
                    orangeCoveredNote = " (sağ ok turuncu çerçeveyle örtülü + bölünmüş ipucu → eklendi)"
                }
            }
            if (downOpen && !ratioDown && isBottomEdgeOrangeCovered(src, rc)) {
                if (!rightOpen) {
                    ratioDown = true
                    orangeCoveredNote += " (aşağı ok turuncu çerçeveyle örtülü → eklendi)"
                } else if (ratioRight != null && (ratioRight < 0.4 || ratioRight > 0.6)) {
                    ratioDown = true
                    orangeCoveredNote += " (aşağı ok turuncu çerçeveyle örtülü + bölünmüş ipucu → eklendi)"
                }
            }
            // Taslak (turuncu) karo veya Maç Özeti'ndeki siyah çerçeveli yeşil karo komşu oka bastığında yönü yapısal olarak kurtar.
            val rightCovered = rightIsOrange || rightIsGreenTile
            val downCovered = downIsOrange || downIsGreenTile
            if (rightCovered && ratioRight == null) {
                if (!downNonClue || (c == 0 && r > 0)) {
                    ratioRight = 0.5
                    orangeCoveredNote += " (sağda örtücü karo → sağ yuva korundu)"
                } else if ((ratioDown || downCovered) && hasHorizontalDivider(src, rc)) {
                    ratioRight = 0.25
                    orangeCoveredNote += " (sağda örtücü karo + bölünmüş ipucu → sağ yuva korundu)"
                }
            }
            if (downCovered && !ratioDown) {
                if (!rightNonClue || (r == 0 && c > 0)) {
                    ratioDown = true
                    orangeCoveredNote += " (altta örtücü karo → aşağı yuva korundu)"
                } else if (ratioRight != null && (ratioRight < 0.4 || ratioRight > 0.6)) {
                    ratioDown = true
                    orangeCoveredNote += " (altta örtücü karo + bölünmüş ipucu → aşağı yuva korundu)"
                }
            }
            CoreLog.d(GP, "ipucu hücresi (${r + 1},${c + 1}): sağAçık=$rightOpen sağOkOranı=${if (ratioRight == null) "yok" else CoreLog.f(ratioRight)} aşağıAçık=$downOpen aşağıOk=$ratioDown$orangeCoveredNote")

            // İki ipucu üst üste mi? Sağ okun yüksekliğinden anlaşılır.
            val (acrossRect, downRect) = when {
                ratioRight != null && ratioDown && ratioRight < 0.4 -> halves(rc).let { it.first to it.second }
                ratioRight != null && ratioDown && ratioRight > 0.6 -> halves(rc).let { it.second to it.first }
                else -> inset(rc) to inset(rc)
            }

            if (ratioRight != null) {
                val cells = ArrayList<CellPos>()
                var cc = c + 1
                while (cc < cfg.cols && kinds[r][cc] != CellKind.CLUE) { cells.add(CellPos(r, cc)); cc++ }
                if (cells.isNotEmpty()) slots.add(WordSlot(Dir.ACROSS, CellPos(r, c), acrossRect, cells))
            }
            if (ratioDown) {
                val cells = ArrayList<CellPos>()
                var rr = r + 1
                while (rr < rows && kinds[rr][c] != CellKind.CLUE) { cells.add(CellPos(rr, c)); rr++ }
                if (cells.isNotEmpty()) slots.add(WordSlot(Dir.DOWN, CellPos(r, c), downRect, cells))
            }
        }
        var clueCnt = 0; var emptyCnt = 0; var filledCnt = 0
        for (r in 0 until rows) for (c in 0 until cfg.cols) when (kinds[r][c]) {
            CellKind.CLUE -> clueCnt++
            CellKind.EMPTY -> emptyCnt++
            CellKind.FILLED -> filledCnt++
        }
        val pb = ParsedBoard(rows, cfg.cols, kinds, rects, slots, orangeSkipped, orangeCells)
        CoreLog.i(GP, "Izgara okundu: $rows satır x ${cfg.cols} sütun, ${slots.size} yuva (ipucu=$clueCnt boş=$emptyCnt dolu=$filledCnt turuncuAtlanan=$orangeSkipped)\n" + pb.dump() + "\n" + pb.describeSlots())
        return pb
    }

    // ---- hücre sınıflandırma ----

    private fun classify(src: PixelSource, rc: Rect): CellKind {
        var n = 0; var g = 0; var w = 0
        fun sample(x0: Int, y0: Int, x1: Int, y1: Int) {
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val p = src.rgb(x, y); n++
                    if (isGreen(p)) g++ else if (isWhite(p) || isSelectedEmpty(p)) w++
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
            g * 2 > n -> CellKind.CLUE
            w * 2 > n && !hasCenterInk(src, rc) -> CellKind.EMPTY
            else -> CellKind.FILLED
        }
    }

    /**
     * Hücrenin orta %50'lik alanında harf mürekkebi (siyah veya mavi harf) var mı?
     * Tamamlanmış kelimelerde kullanıcının koyduğu mavi harflerin arka planı beyaza döner;
     * dış halka beyaz görünse bile ortadaki mürekkep sayesinde EMPTY sanılmasını önler.
     */
    private fun hasCenterInk(src: PixelSource, rc: Rect): Boolean {
        val cw = rc.x1 - rc.x0
        val ch = rc.y1 - rc.y0
        val ix0 = rc.x0 + cw / 4; val ix1 = rc.x1 - cw / 4
        val iy0 = rc.y0 + ch / 4; val iy1 = rc.y1 - ch / 4
        var ink = 0; var total = 0
        var y = iy0
        while (y < iy1) {
            var x = ix0
            while (x < ix1) {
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

    // ---- ok algılama ----

    /** Köşelerdeki yuvarlak karo kenarlarını atlamak için kenar payı (%15). */
    private fun edgeMargin(len: Int) = maxOf(minOf(8, len / 6), (len * 0.15).toInt())

    /** Hücre kenarından dışarı ok tarama mesafeleri (hücre boyutuna orantılı; 150px'de 2..15, min=6). */
    private fun arrowStart(len: Int) = maxOf(1, (len * 0.015).roundToInt())
    private fun arrowEnd(len: Int) = maxOf(6, (len * 0.10).roundToInt())
    private fun arrowMinPx(len: Int) = maxOf(3, (len * 0.04).roundToInt())

    /** Hücre turuncu (taslak) harf karosu mu? Kenar halkası düz şeftali/turuncuysa true. */
    private fun isOrangeTile(src: PixelSource, rc: Rect): Boolean {
        var n = 0; var orange = 0
        fun sample(x0: Int, y0: Int, x1: Int, y1: Int) {
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val p = src.rgb(x, y); n++
                    val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                    if (r >= 220 && g in 175..235 && b in 130..195 && r - b >= 35) orange++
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
        return n > 0 && orange * 2 > n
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

    /** Hücrenin sağ kenarının hemen dışındaki ok üçgeninin dikey konumu (0..1); yoksa null. */
    private fun rightArrowRatio(src: PixelSource, rc: Rect): Double? {
        val h = rc.y1 - rc.y0
        val m = edgeMargin(h)
        val a0 = arrowStart(h); val a1 = arrowEnd(h)
        var sum = 0.0; var count = 0
        for (y in rc.y0 + m until rc.y1 - m) {
            var hit = false
            for (x in rc.x1 + a0..rc.x1 + a1) if (isArrowPx(src.rgb(x, y))) { hit = true; break }
            if (hit) { sum += (y - rc.y0); count++ }
        }
        return if (count < arrowMinPx(h)) null else (sum / count) / h
    }

    private fun downArrowPresent(src: PixelSource, rc: Rect): Boolean {
        val w = rc.x1 - rc.x0
        val m = edgeMargin(w)
        val a0 = arrowStart(w); val a1 = arrowEnd(w)
        var count = 0
        for (x in rc.x0 + m until rc.x1 - m) {
            var hit = false
            for (y in rc.y1 + a0..rc.y1 + a1) if (isArrowPx(src.rgb(x, y))) { hit = true; break }
            if (hit) count++
        }
        return count >= arrowMinPx(w)
    }

    /** Rakip son hamle vurgusu (turuncu çerçeve) sağ ok şeridini örtüyor mu? */
    private fun isRightEdgeOrangeCovered(src: PixelSource, rc: Rect): Boolean {
        val h = rc.y1 - rc.y0
        val m = edgeMargin(h)
        val a0 = arrowStart(h); val a1 = arrowEnd(h)
        var orangeRows = 0; var total = 0
        for (y in rc.y0 + m until rc.y1 - m) {
            total++
            for (x in rc.x1 + a0..rc.x1 + a1) if (isOrangeHighlight(src.rgb(x, y))) { orangeRows++; break }
        }
        return total > 0 && orangeRows * 2 >= total
    }

    /** Rakip son hamle vurgusu (turuncu çerçeve) alt ok şeridini örtüyor mu? */
    private fun isBottomEdgeOrangeCovered(src: PixelSource, rc: Rect): Boolean {
        val w = rc.x1 - rc.x0
        val m = edgeMargin(w)
        val a0 = arrowStart(w); val a1 = arrowEnd(w)
        var orangeCols = 0; var total = 0
        for (x in rc.x0 + m until rc.x1 - m) {
            total++
            for (y in rc.y1 + a0..rc.y1 + a1) if (isOrangeHighlight(src.rgb(x, y))) { orangeCols++; break }
        }
        return total > 0 && orangeCols * 2 >= total
    }

    private fun isOrangeHighlight(p: Int): Boolean {
        val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
        return r >= 185 && g in 105..215 && r - b >= 50
    }

    /** İpucu hücresi ortadan yatay ince çizgiyle ikiye bölünmüş mü? */
    private fun hasHorizontalDivider(src: PixelSource, rc: Rect): Boolean {
        val w = rc.x1 - rc.x0
        if (w < 20) return false
        val mid = (rc.y0 + rc.y1) / 2
        val x0 = rc.x0 + maxOf(4, (w * 0.08).roundToInt())
        val x1 = rc.x1 - maxOf(4, (w * 0.08).roundToInt())
        val span = x1 - x0
        if (span <= 0) return false
        for (y in (mid - 3)..(mid + 3)) {
            var linePx = 0
            for (x in x0 until x1) {
                val p = src.rgb(x, y)
                val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                if (!isGreen(p) && r in 115..235 && abs(r - g) <= 24 && abs(g - b) <= 20) linePx++
            }
            if (linePx * 10 >= span * 8) return true
        }
        return false
    }

    /** Sağ kenarın dışında ok pikseli içeren satır sayısı. */
    private fun rightArrowRows(src: PixelSource, rc: Rect): Int {
        val h = rc.y1 - rc.y0
        val m = edgeMargin(h)
        val a0 = arrowStart(h); val a1 = arrowEnd(h)
        var count = 0
        for (y in rc.y0 + m until rc.y1 - m) {
            for (x in rc.x1 + a0..rc.x1 + a1) if (isArrowPx(src.rgb(x, y))) { count++; break }
        }
        return count
    }

    /** Alt kenarın dışında ok pikseli içeren sütun sayısı. */
    private fun downArrowCols(src: PixelSource, rc: Rect): Int {
        val w = rc.x1 - rc.x0
        val m = edgeMargin(w)
        val a0 = arrowStart(w); val a1 = arrowEnd(w)
        var count = 0
        for (x in rc.x0 + m until rc.x1 - m) {
            for (y in rc.y1 + a0..rc.y1 + a1) if (isArrowPx(src.rgb(x, y))) { count++; break }
        }
        return count
    }

    /**
     * Sağdaki ok şekli üçgen gibi sivriliyor ve bitişik bir küme oluşturuyor mu?
     * Karo çerçevesi/köşesi ise ya uzun bir çizgi olur, ya iki uçta kopuk kalır, ya da ucu dışarı taşmaz.
     */
    private fun rightArrowTapers(src: PixelSource, rc: Rect): Boolean {
        val h = rc.y1 - rc.y0
        val m = edgeMargin(h)
        val s0 = arrowStart(h)
        val s1 = maxOf(s0 + 1, (h * 0.027).roundToInt())
        val s2 = maxOf(s1 + 2, (h * 0.067).roundToInt())
        val s3 = maxOf(s2 + 2, arrowEnd(h))
        var base = 0; var mid = 0; var far = 0; var count = 0
        var firstY = Int.MAX_VALUE; var lastY = -1
        for (y in rc.y0 + m until rc.y1 - m) {
            var b = false; var md = false; var f = false
            for (x in rc.x1 + s0..rc.x1 + s1) if (isArrowPx(src.rgb(x, y))) { b = true; break }
            for (x in rc.x1 + s1 + 1..rc.x1 + s2) if (isArrowPx(src.rgb(x, y))) { md = true; break }
            for (x in rc.x1 + s2 + 1..rc.x1 + s3) if (isArrowPx(src.rgb(x, y))) { f = true; break }
            if (b || md || f) {
                count++
                if (y < firstY) firstY = y
                lastY = y
            }
            if (b) base++
            if (md) mid++
            if (f) far++
        }
        val span = if (count > 0) lastY - firstY + 1 else 0
        val minBase = arrowMinPx(h)
        val minMid = maxOf(2, (h * 0.02).roundToInt())
        return base >= minBase && mid >= minMid && far * 2 <= base && count >= minBase &&
            span <= h * 0.45 && count * 2 >= span
    }

    /** Alttaki ok şekli üçgen gibi sivriliyor ve bitişik bir küme oluşturuyor mu? */
    private fun downArrowTapers(src: PixelSource, rc: Rect): Boolean {
        val w = rc.x1 - rc.x0
        val m = edgeMargin(w)
        val s0 = arrowStart(w)
        val s1 = maxOf(s0 + 1, (w * 0.027).roundToInt())
        val s2 = maxOf(s1 + 2, (w * 0.067).roundToInt())
        val s3 = maxOf(s2 + 2, arrowEnd(w))
        var base = 0; var mid = 0; var far = 0; var count = 0
        var firstX = Int.MAX_VALUE; var lastX = -1
        for (x in rc.x0 + m until rc.x1 - m) {
            var b = false; var md = false; var f = false
            for (y in rc.y1 + s0..rc.y1 + s1) if (isArrowPx(src.rgb(x, y))) { b = true; break }
            for (y in rc.y1 + s1 + 1..rc.y1 + s2) if (isArrowPx(src.rgb(x, y))) { md = true; break }
            for (y in rc.y1 + s2 + 1..rc.y1 + s3) if (isArrowPx(src.rgb(x, y))) { f = true; break }
            if (b || md || f) {
                count++
                if (x < firstX) firstX = x
                lastX = x
            }
            if (b) base++
            if (md) mid++
            if (f) far++
        }
        val span = if (count > 0) lastX - firstX + 1 else 0
        val minBase = arrowMinPx(w)
        val minMid = maxOf(2, (w * 0.02).roundToInt())
        return base >= minBase && mid >= minMid && far * 2 <= base && count >= minBase &&
            span <= w * 0.45 && count * 2 >= span
    }

    /** Üçgen boyutunda mı? Çok küçük (gürültü) veya çok büyük (karo çerçevesi/yazı) olmamalı. */
    private fun isArrowSize(count: Int, len: Int) = count >= arrowMinPx(len) && count <= len * 0.4

    // ---- yardımcılar ----

    private fun halves(rc: Rect): Pair<Rect, Rect> {
        val p = maxOf(2, ((rc.x1 - rc.x0) * 0.02).roundToInt())
        val mid = (rc.y0 + rc.y1) / 2
        return Rect(rc.x0 + p, rc.y0 + p, rc.x1 - p, mid - 1) to Rect(rc.x0 + p, mid + 1, rc.x1 - p, rc.y1 - p)
    }

    private fun inset(rc: Rect): Rect {
        val p = maxOf(2, ((rc.x1 - rc.x0) * 0.02).roundToInt())
        return Rect(rc.x0 + p, rc.y0 + p, rc.x1 - p, rc.y1 - p)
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
