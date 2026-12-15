package com.example.crossup.parser

import com.example.crossup.logging.CoreLog
import kotlin.math.abs
import kotlin.math.roundToInt

internal class ClassifiedBoardCells(
    val kinds: List<MutableList<CellKind>>,
    val orangeCells: Set<CellPos>,
    val oppLiveCells: Set<CellPos>,
    val greenTileCells: Set<CellPos>,
    val summaryOrangeCells: Set<CellPos>,
    val orangeSkipped: Int,
    val summaryMode: Boolean,
    val hasAnimBadge: Boolean = false
)

/**
 * Sınıflandırılmış ızgara hücrelerinden ok yönlerini ve kelime yuvalarını çözer.
 * Turuncu canlı/taslak karoların veya Maç Özeti karolarının örttüğü okları yapısal olarak kurtarır.
 */
internal class GridSlotResolver(
    private val cols: Int,
    private val isArrowPx: (Int) -> Boolean,
    private val isGreen: (Int) -> Boolean
) {
    private class ArrowOutcome(
        val ratioRight: Double?,
        val ratioDown: Boolean,
        val note: String
    )

    fun promoteMiddlePictureClue(
        src: PixelSource,
        rc: Rect,
        kinds: List<MutableList<CellKind>>,
        r: Int,
        c: Int,
        rows: Int
    ) {
        val h = rc.y1 - rc.y0
        val w = rc.x1 - rc.x0
        val rightOpen = c + 1 < cols && kinds[r][c + 1] != CellKind.CLUE
        val downOpen = r + 1 < rows && kinds[r + 1][c] != CellKind.CLUE
        val hasRight = rightOpen && isArrowSize(rightArrowRows(src, rc), h) && rightArrowTapers(src, rc)
        val hasDown = downOpen && isArrowSize(downArrowCols(src, rc), w) && downArrowTapers(src, rc)
        if (hasRight || hasDown) {
            kinds[r][c] = CellKind.CLUE
            CoreLog.d(TAG, "resimli ipucu hücresi bulundu: (${r + 1},${c + 1}) sağOk=$hasRight aşağıOk=$hasDown")
        }
    }

    fun collectBoardSlots(
        src: PixelSource,
        rects: List<List<Rect>>,
        rows: Int,
        cl: ClassifiedBoardCells,
        verboseLog: Boolean = true
    ): List<WordSlot> {
        val slots = ArrayList<WordSlot>()
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if (cl.kinds[r][c] != CellKind.CLUE) continue
                addSlotsForClue(src, rects[r][c], r, c, rows, cl, slots, verboseLog)
            }
        }
        return slots
    }

    private fun addSlotsForClue(
        src: PixelSource,
        rc: Rect,
        r: Int,
        c: Int,
        rows: Int,
        cl: ClassifiedBoardCells,
        slots: MutableList<WordSlot>,
        verboseLog: Boolean
    ) {
        val arrows = resolveArrows(src, rc, r, c, rows, cl, verboseLog)
        val (acrossRect, downRect) = when {
            arrows.ratioRight != null && arrows.ratioDown && arrows.ratioRight < 0.4 -> halves(rc).let { it.first to it.second }
            arrows.ratioRight != null && arrows.ratioDown && arrows.ratioRight > 0.6 -> halves(rc).let { it.second to it.first }
            else -> inset(rc) to inset(rc)
        }
        if (arrows.ratioRight != null) {
            val cells = ArrayList<CellPos>()
            var cc = c + 1
            while (cc < cols && cl.kinds[r][cc] != CellKind.CLUE) {
                cells.add(CellPos(r, cc))
                cc++
            }
            if (cells.isNotEmpty()) slots.add(WordSlot(Dir.ACROSS, CellPos(r, c), acrossRect, cells))
        }
        if (arrows.ratioDown) {
            val cells = ArrayList<CellPos>()
            var rr = r + 1
            while (rr < rows && cl.kinds[rr][c] != CellKind.CLUE) {
                cells.add(CellPos(rr, c))
                rr++
            }
            if (cells.isNotEmpty()) slots.add(WordSlot(Dir.DOWN, CellPos(r, c), downRect, cells))
        }
    }

    private fun resolveArrows(
        src: PixelSource,
        rc: Rect,
        r: Int,
        c: Int,
        rows: Int,
        cl: ClassifiedBoardCells,
        verboseLog: Boolean
    ): ArrowOutcome {
        val rightNonClue = c + 1 < cols && cl.kinds[r][c + 1] != CellKind.CLUE
        val downNonClue = r + 1 < rows && cl.kinds[r + 1][c] != CellKind.CLUE
        val rightIsOrange = rightNonClue && isDraftOrLive(r, c + 1, cl)
        val downIsOrange = downNonClue && isDraftOrLive(r + 1, c, cl)
        val rightCovered = isNeighborCovered(rightNonClue, r, c + 1, cl)
        val downCovered = isNeighborCovered(downNonClue, r + 1, c, cl)
        val rightOpen = rightNonClue && !rightIsOrange
        val downOpen = downNonClue && !downIsOrange

        val note = StringBuilder()
        var (ratioRight, ratioDown) =
            recoverEdgeCoveredArrows(
                src,
                rc,
                rightOpen,
                downOpen,
                if (rightOpen) rightArrowRatio(src, rc) else null,
                if (downOpen) downArrowPresent(src, rc) else false,
                note
            )
        val coveredRight = recoverCoveredRight(
            src, rc, rightCovered, ratioRight, downNonClue, c == 0 && r > 0, ratioDown || downCovered
        )
        if (coveredRight != null) {
            ratioRight = coveredRight
            note.append(" (sağda örtücü karo → sağ yuva korundu)")
        }
        if (recoverCoveredDown(downCovered, ratioDown, rightNonClue, r == 0 && c > 0, ratioRight)) {
            ratioDown = true
            note.append(" (altta örtücü karo → aşağı yuva korundu)")
        }
        if (verboseLog || note.isNotEmpty()) {
            logArrowDecision(r, c, rightOpen, ratioRight, downOpen, ratioDown, note.toString())
        }
        return ArrowOutcome(ratioRight, ratioDown, note.toString())
    }

    private fun recoverEdgeCoveredArrows(
        src: PixelSource,
        rc: Rect,
        rightOpen: Boolean,
        downOpen: Boolean,
        initRight: Double?,
        initDown: Boolean,
        note: StringBuilder
    ): Pair<Double?, Boolean> {
        var ratioRight = initRight
        var ratioDown = initDown
        if (rightOpen && ratioRight == null && isRightEdgeOrangeCovered(src, rc)) {
            ratioRight = recoverRightRatio(downOpen, ratioDown, hasHorizontalDivider(src, rc))
            if (ratioRight != null) note.append(" (sağ ok turuncu çerçeveyle örtülü → eklendi)")
        }
        if (downOpen && !ratioDown && isBottomEdgeOrangeCovered(src, rc) && recoverDownFlag(rightOpen, ratioRight)) {
            ratioDown = true
            note.append(" (aşağı ok turuncu çerçeveyle örtülü → eklendi)")
        }
        return ratioRight to ratioDown
    }

    private fun logArrowDecision(
        r: Int,
        c: Int,
        rightOpen: Boolean,
        ratioRight: Double?,
        downOpen: Boolean,
        ratioDown: Boolean,
        note: String
    ) {
        val ratioTxt = if (ratioRight == null) "yok" else CoreLog.f(ratioRight)
        CoreLog.d(
            TAG,
            "ipucu hücresi (${r + 1},${c + 1}): sağAçık=$rightOpen sağOkOranı=$ratioTxt aşağıAçık=$downOpen aşağıOk=$ratioDown$note"
        )
    }

    private fun recoverCoveredRight(
        src: PixelSource,
        rc: Rect,
        rightCovered: Boolean,
        ratioRight: Double?,
        downNonClue: Boolean,
        leftBorderNonCorner: Boolean,
        downPresentOrCovered: Boolean
    ): Double? {
        if (!rightCovered || ratioRight != null) return null
        return recoverCoveredRightRatio(downNonClue, leftBorderNonCorner, downPresentOrCovered, hasHorizontalDivider(src, rc))
    }

    private fun recoverCoveredDown(
        downCovered: Boolean,
        ratioDown: Boolean,
        rightNonClue: Boolean,
        topBorderNonCorner: Boolean,
        ratioRight: Double?
    ): Boolean = downCovered && !ratioDown && recoverCoveredDownFlag(rightNonClue, topBorderNonCorner, ratioRight)

    private fun isDraftOrLive(r: Int, c: Int, cl: ClassifiedBoardCells): Boolean {
        val pos = CellPos(r, c)
        return pos in cl.orangeCells || pos in cl.oppLiveCells
    }

    private fun isNeighborCovered(open: Boolean, r: Int, c: Int, cl: ClassifiedBoardCells): Boolean {
        if (!open) return false
        val pos = CellPos(r, c)
        return pos in cl.orangeCells || pos in cl.oppLiveCells || pos in cl.greenTileCells || pos in cl.summaryOrangeCells
    }

    private fun recoverRightRatio(downOpen: Boolean, ratioDown: Boolean, split: Boolean): Double? = when {
        !downOpen -> 0.5
        ratioDown && split -> 0.25
        else -> null
    }

    private fun recoverDownFlag(rightOpen: Boolean, ratioRight: Double?): Boolean = when {
        !rightOpen -> true
        ratioRight != null && (ratioRight < 0.4 || ratioRight > 0.6) -> true
        else -> false
    }

    private fun recoverCoveredRightRatio(
        downNonClue: Boolean,
        leftBorderNonCorner: Boolean,
        downPresentOrCovered: Boolean,
        split: Boolean
    ): Double? = when {
        !downNonClue || leftBorderNonCorner -> 0.5
        downPresentOrCovered && split -> 0.25
        else -> null
    }

    private fun recoverCoveredDownFlag(
        rightNonClue: Boolean,
        topBorderNonCorner: Boolean,
        ratioRight: Double?
    ): Boolean = when {
        !rightNonClue || topBorderNonCorner -> true
        ratioRight != null && (ratioRight < 0.4 || ratioRight > 0.6) -> true
        else -> false
    }

    private fun edgeMargin(len: Int) = maxOf(minOf(8, len / 6), (len * 0.15).toInt())
    private fun arrowStart(len: Int) = maxOf(1, (len * 0.015).roundToInt())
    private fun arrowEnd(len: Int) = maxOf(6, (len * 0.10).roundToInt())
    private fun arrowMinPx(len: Int) = maxOf(3, (len * 0.04).roundToInt())
    private fun isArrowSize(count: Int, len: Int) = count >= arrowMinPx(len) && count <= len * 0.4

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

    private fun halves(rc: Rect): Pair<Rect, Rect> {
        val p = maxOf(2, ((rc.x1 - rc.x0) * 0.02).roundToInt())
        val mid = (rc.y0 + rc.y1) / 2
        return Rect(rc.x0 + p, rc.y0 + p, rc.x1 - p, mid - 1) to Rect(rc.x0 + p, mid + 1, rc.x1 - p, rc.y1 - p)
    }

    private fun inset(rc: Rect): Rect {
        val p = maxOf(2, ((rc.x1 - rc.x0) * 0.02).roundToInt())
        return Rect(rc.x0 + p, rc.y0 + p, rc.x1 - p, rc.y1 - p)
    }

    companion object {
        private const val TAG = "GridParser"
    }
}
