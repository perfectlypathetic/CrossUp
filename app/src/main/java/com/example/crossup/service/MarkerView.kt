package com.example.crossup.service

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.example.crossup.game.Analysis
import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.ParsedBoard

/**
 * Hücrelerin üstüne çizer (ekran görüntüsü koordinatı = ekran koordinatı).
 * Planın önerdiği hamleler: kırmızı daire içinde koyulacak harf. Bilgisi olmayan hücreler: sarı nokta.
 * Kullanıcı notları: hücrede mavi (kalem) harf. Not modunda seçili kelime sarı, seçili hücre turuncu çerçeve.
 * Her zaman dokunulmazdır (`FLAG_NOT_TOUCHABLE`); tahta dokunuşlarını [NoteOverlayController] yakalar.
 */
class MarkerView(ctx: Context) : View(ctx) {
    private var a: Analysis? = null
    /** En son bilinen tahta (analizden veya not modundan); notları çizmek için gerekir. */
    var board: ParsedBoard? = null
    var notes: Map<CellPos, Char> = emptyMap()
    var solved: Map<CellPos, Char> = emptyMap()
    var showNotes = true
    var selected: CellPos? = null
    var wordCells: List<CellPos> = emptyList()

    private val bg = Paint().apply { color = 0xCCE53935.toInt(); style = Paint.Style.FILL }
    private val uncertainRing = Paint().apply {
        color = 0xFFFFB300.toInt(); style = Paint.Style.STROKE; strokeWidth = 5f; isAntiAlias = true
    }
    private val probTx = Paint().apply {
        color = 0xFFFFF8E1.toInt(); textAlign = Paint.Align.CENTER; isFakeBoldText = true; isAntiAlias = true
    }
    private val pillBg = Paint().apply { color = 0xE01B5E20.toInt(); style = Paint.Style.FILL; isAntiAlias = true }
    private val swapPillBg = Paint().apply { color = 0xE03949AB.toInt(); style = Paint.Style.FILL; isAntiAlias = true }
    private val pillBorder = Paint().apply {
        color = 0xFFFFD54F.toInt(); style = Paint.Style.STROKE; strokeWidth = 3f; isAntiAlias = true
    }
    private val pillTx = Paint().apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER; isFakeBoldText = true; isAntiAlias = true
    }
    private val pillRect = RectF()
    private val tx = Paint().apply { color = Color.WHITE; textAlign = Paint.Align.CENTER; isFakeBoldText = true; isAntiAlias = true }
    // Kelimesi bilinmeyen (bilgi yok) hücreler: küçük sarı nokta.
    private val unk = Paint().apply { color = 0xCCFFC107.toInt(); style = Paint.Style.FILL; isAntiAlias = true }
    private val wordTint = Paint().apply { color = 0x55FFEB3B.toInt(); style = Paint.Style.FILL }
    private val selFill = Paint().apply { color = 0x66FF9800.toInt(); style = Paint.Style.FILL }
    private val selLine = Paint().apply { color = 0xFFFF6D00.toInt(); style = Paint.Style.STROKE; strokeWidth = 5f }
    private val noteBg = Paint().apply { color = 0x2E1565C0.toInt(); style = Paint.Style.FILL }
    private val noteTx = Paint().apply { color = 0xFF0D47A1.toInt(); textAlign = Paint.Align.CENTER; isFakeBoldText = true; isAntiAlias = true }
    private val solvedBg = Paint().apply { color = 0x282E7D32.toInt(); style = Paint.Style.FILL }
    private val solvedTx = Paint().apply { color = 0xFF1B5E20.toInt(); textAlign = Paint.Align.CENTER; isFakeBoldText = true; isAntiAlias = true }

    fun set(x: Analysis) { a = x; board = x.board; invalidate() }
    fun clear() { a = null; invalidate() }

    override fun onDraw(c: Canvas) {
        val b = board
        if (b != null) {
            // Seçili kelime ve seçili hücre (sadece not modunda doludur).
            for (p in wordCells) {
                val r = b.cellRects[p.r][p.c]
                c.drawRect(r.x0.toFloat(), r.y0.toFloat(), r.x1.toFloat(), r.y1.toFloat(), wordTint)
            }
            selected?.let { p ->
                val r = b.cellRects[p.r][p.c]
                c.drawRect(r.x0.toFloat(), r.y0.toFloat(), r.x1.toFloat(), r.y1.toFloat(), selFill)
                c.drawRect(r.x0.toFloat() + 3f, r.y0.toFloat() + 3f, r.x1.toFloat() - 3f, r.y1.toFloat() - 3f, selLine)
            }
            // Analizin kendi çözdüğü harfler (yeşil) ve kullanıcı notları (mavi): sadece hâlâ BOŞ olan hücrelerde.
            if (showNotes) {
                val plannedCells = a?.plan?.placements?.map { it.cell }?.toSet().orEmpty()
                for ((p, ch) in solved) {
                    if (p in notes || p in plannedCells) continue
                    if (p.r !in 0 until b.rows || p.c !in 0 until b.cols) continue
                    if (b.kinds[p.r][p.c] != CellKind.EMPTY) continue
                    val r = b.cellRects[p.r][p.c]
                    c.drawRect(r.x0.toFloat() + 2f, r.y0.toFloat() + 2f, r.x1.toFloat() - 2f, r.y1.toFloat() - 2f, solvedBg)
                    val cx = (r.x0 + r.x1) / 2f; val cy = (r.y0 + r.y1) / 2f
                    solvedTx.textSize = (r.x1 - r.x0) * 0.62f
                    c.drawText(ch.toString(), cx, cy + solvedTx.textSize * 0.35f, solvedTx)
                }
                for ((p, ch) in notes) {
                    if (p.r !in 0 until b.rows || p.c !in 0 until b.cols) continue
                    if (b.kinds[p.r][p.c] != CellKind.EMPTY) continue
                    val r = b.cellRects[p.r][p.c]
                    c.drawRect(r.x0.toFloat() + 2f, r.y0.toFloat() + 2f, r.x1.toFloat() - 2f, r.y1.toFloat() - 2f, noteBg)
                    val cx = (r.x0 + r.x1) / 2f; val cy = (r.y0 + r.y1) / 2f
                    noteTx.textSize = (r.x1 - r.x0) * 0.62f
                    c.drawText(ch.toString(), cx, cy + noteTx.textSize * 0.35f, noteTx)
                }
            }
        }
        val an = a ?: return
        for (uc in an.plan.unknownCells) {
            if (b != null && (uc.r !in 0 until b.rows || uc.c !in 0 until b.cols || b.kinds[uc.r][uc.c] != CellKind.EMPTY)) continue
            val r = an.board.cellRects[uc.r][uc.c]
            val cx = (r.x0 + r.x1) / 2f; val cy = (r.y0 + r.y1) / 2f
            c.drawCircle(cx, cy, (r.x1 - r.x0) * 0.09f, unk)
        }
        for (pl in an.plan.placements) {
            if (b != null && (pl.cell.r !in 0 until b.rows || pl.cell.c !in 0 until b.cols || b.kinds[pl.cell.r][pl.cell.c] != CellKind.EMPTY)) continue
            val r = an.board.cellRects[pl.cell.r][pl.cell.c]
            val cx = (r.x0 + r.x1) / 2f; val cy = (r.y0 + r.y1) / 2f
            val rad = (r.x1 - r.x0) * 0.38f
            c.drawCircle(cx, cy, rad, bg)
            if (pl.p < 0.85) {
                c.drawCircle(cx, cy, rad + 2f, uncertainRing)
                tx.textSize = rad * 1.05f
                c.drawText(pl.letter.toString(), cx, cy + tx.textSize * 0.22f, tx)
                probTx.textSize = rad * 0.48f
                c.drawText("%${(pl.p * 100).toInt()}", cx, cy + rad * 0.82f, probTx)
            } else {
                tx.textSize = rad * 1.2f
                c.drawText(pl.letter.toString(), cx, cy + tx.textSize * 0.35f, tx)
            }
        }
        drawPlanBanner(c, an)
    }

    private fun drawPlanBanner(c: Canvas, an: Analysis) {
        val label = when {
            an.plan.swap.isNotEmpty() -> "DEĞİŞTİR: ${an.plan.swap.joinToString(" ")}"
            an.plan.pass -> "PAS GEÇ"
            else -> return
        }
        val b = an.board
        val firstCell = b.cellRects[0][0]
        val lastCell = b.cellRects[b.rows - 1][b.cols - 1]
        val cx = (firstCell.x0 + lastCell.x1) / 2f
        val cw = (firstCell.x1 - firstCell.x0).toFloat().coerceAtLeast(1f)
        pillTx.textSize = (cw * 0.26f).coerceIn(24f, 44f)
        val padX = pillTx.textSize * 0.9f
        val padY = pillTx.textSize * 0.45f
        val textW = pillTx.measureText(label)
        val halfW = textW / 2f + padX
        val pillH = pillTx.textSize + padY * 2f
        val topY = (firstCell.y0 - pillH * 0.45f).coerceAtLeast(12f)
        pillRect.set(cx - halfW, topY, cx + halfW, topY + pillH)
        val radius = pillH / 2f
        c.drawRoundRect(pillRect, radius, radius, if (an.plan.swap.isNotEmpty()) swapPillBg else pillBg)
        c.drawRoundRect(pillRect, radius, radius, pillBorder)
        c.drawText(label, cx, pillRect.centerY() + pillTx.textSize * 0.35f, pillTx)
    }
}
