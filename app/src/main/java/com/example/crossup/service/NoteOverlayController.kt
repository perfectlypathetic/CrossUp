package com.example.crossup.service

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import com.example.crossup.GameLog
import com.example.crossup.game.GameController
import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.Dir
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.WordSlot

/**
 * Not (kalem) modu arayüzünü yönetir:
 * - Ekranın altında sürüklenebilir Türkçe Q klavye overlay'i
 * - Tahta dokunuşlarıyla hücre/yön seçimi, harf yazma ve silme
 */
class NoteOverlayController(
    private val context: Context,
    private val wm: WindowManager,
    private val markers: MarkerView,
    private val controller: GameController,
    private val setMarkersTouchable: (Boolean) -> Unit,
    private val setOverlayVisible: (Boolean) -> Unit,
    private val refreshNotes: () -> Unit,
    private val onStatus: (String) -> Unit,
    private val onShowNotesEnabled: () -> Unit
) {
    private var kb: LinearLayout? = null
    private var kbLp: WindowManager.LayoutParams? = null
    private var kbInfo: TextView? = null
    private var noteDir = Dir.ACROSS
    private var noteSel: CellPos? = null
    private var lastClearTap = 0L

    var isActive: Boolean = false
        private set
    var board: ParsedBoard? = null
        private set

    fun clearBoard() {
        board = null
    }

    fun setVisible(visible: Boolean) {
        kb?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
    }

    fun enter(b: ParsedBoard) {
        board = b
        markers.board = b
        markers.showNotes = true
        onShowNotesEnabled()
        val keep = noteSel
        noteSel = if (keep != null && keep.r in 0 until b.rows && keep.c in 0 until b.cols &&
            b.kinds[keep.r][keep.c] != CellKind.CLUE
        ) {
            keep
        } else {
            b.cellsOf(CellKind.EMPTY).firstOrNull()
        }
        isActive = true
        showKeyboard()
        setMarkersTouchable(true)
        setOverlayVisible(true)
        ensureDirValid()
        refreshNoteUi()
        GameLog.i("Notes", "not modu açıldı: not=${controller.notes.size}")
    }

    fun exit() {
        isActive = false
        noteSel = null
        markers.selected = null
        markers.wordCells = emptyList()
        setMarkersTouchable(false)
        destroy()
        refreshNotes()
        setOverlayVisible(true)
        onStatus(
            if (controller.notes.size > 0) "Notlar kaydedildi (${controller.notes.size} harf)."
            else "Not modu kapandı."
        )
        GameLog.i("Notes", "not modu kapandı: not=${controller.notes.size}")
    }

    fun destroy() {
        kb?.let { v -> runCatching { wm.removeView(v) } }
        kb = null
        kbLp = null
        kbInfo = null
    }

    fun onBoardTap(x: Float, y: Float) {
        if (!isActive) return
        val b = board ?: return
        var hit: CellPos? = null
        loop@ for (r in 0 until b.rows) for (c in 0 until b.cols) {
            val rc = b.cellRects[r][c]
            if (x >= rc.x0 && x < rc.x1 && y >= rc.y0 && y < rc.y1) {
                hit = CellPos(r, c)
                break@loop
            }
        }
        val h = hit ?: return
        when (b.kinds[h.r][h.c]) {
            CellKind.EMPTY, CellKind.FILLED -> {
                if (noteSel == h) {
                    // aynı hücreye tekrar dokunuş: yön değiştir (diğer yönde kelime varsa)
                    val other = if (noteDir == Dir.ACROSS) Dir.DOWN else Dir.ACROSS
                    if (b.slots.any { it.dir == other && h in it.cells }) noteDir = other
                } else {
                    noteSel = h
                    ensureDirValid()
                }
            }
            CellKind.CLUE -> {
                val slots = b.slots.filter { it.clueCell == h }
                if (slots.isEmpty()) return
                val cur = currentSlot()
                val pick = if (cur != null && cur in slots && slots.size > 1) {
                    slots.first { it != cur }
                } else {
                    slots.firstOrNull { it.dir == noteDir } ?: slots.first()
                }
                noteDir = pick.dir
                noteSel = pick.cells.firstOrNull()
            }
        }
        refreshNoteUi()
    }

    private fun currentSlot(): WordSlot? {
        val b = board ?: return null
        val sel = noteSel ?: return null
        return b.slots.firstOrNull { it.dir == noteDir && sel in it.cells }
    }

    /** Seçili hücre bu yönde bir kelimede değilse, diğer yöne geç. */
    private fun ensureDirValid() {
        if (currentSlot() != null) return
        val b = board ?: return
        val sel = noteSel ?: return
        val other = if (noteDir == Dir.ACROSS) Dir.DOWN else Dir.ACROSS
        if (b.slots.any { it.dir == other && sel in it.cells }) noteDir = other
    }

    private fun typeLetter(ch: Char) {
        val b = board ?: return
        val sel = noteSel ?: return
        if (b.kinds[sel.r][sel.c] == CellKind.EMPTY) {
            controller.putUserNote(sel, ch)
        }
        val slot = currentSlot()
        if (slot != null) {
            val i = slot.cells.indexOf(sel)
            val next = slot.cells.getOrNull(i + 1)
            if (next != null) noteSel = next
        }
        refreshNoteUi()
    }

    private fun backspace() {
        val b = board ?: return
        val sel = noteSel ?: return
        if (b.kinds[sel.r][sel.c] == CellKind.EMPTY &&
            (controller.notes.get(sel) != null || controller.solvedNotes.get(sel) != null)
        ) {
            controller.removeNoteOrSolved(sel)
        } else {
            val slot = currentSlot()
            if (slot != null) {
                val i = slot.cells.indexOf(sel)
                val prev = slot.cells.getOrNull(i - 1)
                if (prev != null) {
                    noteSel = prev
                    if (b.kinds[prev.r][prev.c] == CellKind.EMPTY) controller.removeNoteOrSolved(prev)
                }
            }
        }
        refreshNoteUi()
    }

    private fun clearWordNotes() {
        val b = board ?: return
        val slot = currentSlot() ?: return
        var removed = 0
        for (p in slot.cells) {
            if (b.kinds[p.r][p.c] == CellKind.EMPTY) {
                if (controller.notes.get(p) != null || controller.solvedNotes.get(p) != null) removed++
                controller.removeNoteOrSolved(p)
            }
        }
        GameLog.i(
            "Notes",
            "kelime notları silindi: ${if (slot.dir == Dir.ACROSS) "→" else "↓"}(${slot.clueCell.r + 1},${slot.clueCell.c + 1})×${slot.length} silinen=$removed"
        )
        refreshNoteUi()
    }

    /** Seçimi, notları ve klavyedeki bilgi satırını günceller. */
    private fun refreshNoteUi() {
        val b = board
        val slot = currentSlot()
        markers.selected = noteSel
        markers.wordCells = slot?.cells ?: emptyList()
        markers.notes = controller.notes.snapshot()
        markers.solved = controller.solvedNotes.snapshot()
        markers.invalidate()
        val arrow = if (noteDir == Dir.ACROSS) "→" else "↓"
        kbInfo?.text = if (slot != null && b != null) {
            val pat = slot.cells.joinToString(" ") { p ->
                when (b.kinds[p.r][p.c]) {
                    CellKind.FILLED -> (controller.letterAt(p) ?: '•').toString()
                    else -> (controller.notes.get(p) ?: controller.solvedNotes.get(p) ?: '_').toString()
                }
            }
            "$arrow  $pat  (${slot.length})"
        } else if (noteSel != null) {
            arrow
        } else {
            "Bir hücreye dokun"
        }
    }

    private fun showKeyboard() {
        kb?.let { v -> runCatching { wm.removeView(v) } }
        val dm = context.resources.displayMetrics
        val d = dm.density
        val screenH = wm.currentWindowMetrics.bounds.height()
        val keyRadius = 6f * d
        val mH = (1.5f * d).toInt().coerceAtLeast(1)
        val mV = (3 * d).toInt()

        fun keyBg(normal: Int, pressed: Int) = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply {
                setColor(pressed); cornerRadius = keyRadius
            })
            addState(intArrayOf(), GradientDrawable().apply {
                setColor(normal); cornerRadius = keyRadius
            })
        }

        fun key(
            label: String,
            w: Float = 1f,
            heightDp: Int = 48,
            sp: Float = 16f,
            bg: Int = 0xFF2C2F36.toInt(),
            pressedBg: Int = 0xFF5C85D6.toInt(),
            fg: Int = Color.WHITE,
            onClick: () -> Unit
        ) = TextView(context).apply {
            text = label
            textSize = sp
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fg)
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            isClickable = true
            isFocusable = false
            background = keyBg(bg, pressedBg)
            layoutParams = LinearLayout.LayoutParams(0, (heightDp * d).toInt(), w).apply {
                setMargins(mH, mV, mH, mV)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
        }

        fun spacer(w: Float) = Space(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 0, w)
        }

        val info = TextView(context).apply {
            setTextColor(0xFFE0E0E0.toInt()); textSize = 12f
            setPadding((6 * d).toInt(), 0, (6 * d).toInt(), (4 * d).toInt())
        }
        kbInfo = info

        val handle = TextView(context).apply {
            text = "⠿ sürükle (klavyeyi taşı) ⠿"; setTextColor(0xFFAAAAAA.toInt()); textSize = 11f
            gravity = Gravity.CENTER; setPadding(0, (6 * d).toInt(), 0, (4 * d).toInt())
        }

        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xF014161A.toInt())
            val padH = (2 * d).toInt()
            setPadding(padH, 0, padH, (6 * d).toInt())
            addView(handle); addView(info)

            // Standart Türkçe Q klavye düzeni (özel harfler kendi yerlerinde)
            val qwertyRows = listOf("QWERTYUIOPĞÜ", "ASDFGHJKLŞİ", "ZXCVBNMÖÇ")
            for ((idx, rowLetters) in qwertyRows.withIndex()) {
                val r = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                when (idx) {
                    1 -> r.addView(spacer(0.5f))
                    2 -> r.addView(spacer(1.0f))
                }
                for (c in rowLetters) {
                    val fg = if (c == 'Q' || c == 'W' || c == 'X') 0xFF777C87.toInt() else Color.WHITE
                    r.addView(key(c.toString(), fg = fg) { typeLetter(c) })
                }
                when (idx) {
                    1 -> r.addView(spacer(0.5f))
                    2 -> r.addView(
                        key("⌫", w = 2.0f, sp = 18f, bg = 0xFF4A2E2E.toInt(), pressedBg = 0xFF7A3E3E.toInt()) {
                            backspace()
                        }
                    )
                }
                addView(r)
            }

            val ctl = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            ctl.addView(key("→ / ↓", w = 1.0f, heightDp = 42, sp = 13f, bg = 0xFF343A46.toInt()) {
                val b = board
                val sel = noteSel
                if (b != null && sel != null) {
                    val other = if (noteDir == Dir.ACROSS) Dir.DOWN else Dir.ACROSS
                    if (b.slots.any { it.dir == other && sel in it.cells }) noteDir = other
                }
                refreshNoteUi()
            })
            ctl.addView(key("Kelime sil", w = 1.2f, heightDp = 42, sp = 13f, bg = 0xFF343A46.toInt()) {
                clearWordNotes()
            })
            val clearBtn = key(
                "Hepsini sil", w = 1.3f, heightDp = 42, sp = 13f,
                bg = 0xFF4A2E2E.toInt(), pressedBg = 0xFF7A3E3E.toInt()
            ) {}
            clearBtn.setOnClickListener {
                clearBtn.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                val now = System.currentTimeMillis()
                if (now - lastClearTap < 3000) {
                    controller.clearAllNotes(); lastClearTap = 0L
                    clearBtn.text = "Hepsini sil"
                    clearBtn.background = keyBg(0xFF4A2E2E.toInt(), 0xFF7A3E3E.toInt())
                    refreshNoteUi()
                } else {
                    lastClearTap = now
                    clearBtn.text = "Emin misin?"
                    clearBtn.background = keyBg(0xFFB71C1C.toInt(), 0xFFD32F2F.toInt())
                    clearBtn.postDelayed({
                        clearBtn.text = "Hepsini sil"
                        clearBtn.background = keyBg(0xFF4A2E2E.toInt(), 0xFF7A3E3E.toInt())
                    }, 3000)
                }
            }
            ctl.addView(clearBtn)
            ctl.addView(key(
                "Bitti", w = 1.1f, heightDp = 42, sp = 14f,
                bg = 0xFF2E7D32.toInt(), pressedBg = 0xFF43A047.toInt()
            ) { exit() })
            addView(ctl)
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0; y = (screenH - 320 * d).toInt().coerceAtLeast(0)
        }
        kbLp = lp

        var sy = 0; var oy = 0f
        handle.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sy = lp.y; oy = e.rawY }
                MotionEvent.ACTION_MOVE -> {
                    lp.y = (sy + (e.rawY - oy).toInt()).coerceIn(0, screenH - (60 * d).toInt())
                    runCatching { wm.updateViewLayout(box, lp) }
                }
            }
            true
        }
        wm.addView(box, lp)
        kb = box
        box.post {
            if (kb === box && box.height > 0) {
                lp.y = (screenH - box.height - (16 * d).toInt()).coerceAtLeast(0)
                runCatching { wm.updateViewLayout(box, lp) }
            }
        }
    }
}
