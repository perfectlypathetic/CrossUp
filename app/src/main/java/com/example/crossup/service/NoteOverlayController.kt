package com.example.crossup.service

import android.annotation.SuppressLint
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
import android.view.ViewConfiguration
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
 * - Herhangi bir yerinden sürüklenebilir Türkçe Q klavye overlay'i (konumu kalıcı)
 * - Yalnızca tahta ızgarasını örten şeffaf dokunuş katmanı (raftaki taşlar ve "Onayla" tuşu her zaman basılabilir)
 * - İsteğe bağlı tahta dokunuş geçişi ("✏ Tahta" / "🎮 Oyun")
 */
@SuppressLint("ClickableViewAccessibility")
class NoteOverlayController(
    private val context: Context,
    private val wm: WindowManager,
    private val markers: MarkerView,
    private val controller: GameController,
    private val setOverlayVisible: (Boolean) -> Unit,
    private val refreshNotes: () -> Unit,
    private val onStatus: (String) -> Unit,
    private val onShowNotesEnabled: () -> Unit
) {
    private companion object {
        const val PREF_OVERLAY = "overlay_ui"
        const val KEY_KB_X = "kb_x"
        const val KEY_KB_Y = "kb_y"
    }

    private var kb: LinearLayout? = null
    private var kbLp: WindowManager.LayoutParams? = null
    private var kbInfo: TextView? = null
    private var passBtn: TextView? = null
    private var boardTouchView: View? = null
    private var boardTouchLp: WindowManager.LayoutParams? = null
    private var boardPassThrough = false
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
        val vis = if (visible) View.VISIBLE else View.INVISIBLE
        kb?.visibility = vis
        boardTouchView?.visibility = vis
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
        boardPassThrough = false
        showBoardTouchCatcher(b)
        showKeyboard()
        setOverlayVisible(true)
        ensureDirValid()
        refreshNoteUi()
        GameLog.i("Notes", "not modu açıldı: not=${controller.notes.size}")
    }

    fun exit() {
        isActive = false
        boardPassThrough = false
        noteSel = null
        markers.selected = null
        markers.wordCells = emptyList()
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
        passBtn = null
        boardTouchView?.let { v -> runCatching { wm.removeView(v) } }
        boardTouchView = null
        boardTouchLp = null
    }

    private fun showBoardTouchCatcher(b: ParsedBoard) {
        boardTouchView?.let { v -> runCatching { wm.removeView(v) } }
        boardTouchView = null
        boardTouchLp = null
        if (b.rows <= 0 || b.cols <= 0) return

        val left = b.cellRects[0][0].x0
        val top = b.cellRects[0][0].y0
        val right = b.cellRects[b.rows - 1][b.cols - 1].x1
        val bottom = b.cellRects[b.rows - 1][b.cols - 1].y1
        val bw = (right - left).coerceAtLeast(1)
        val bh = (bottom - top).coerceAtLeast(1)

        val catcher = object : View(context) {
            override fun onTouchEvent(e: MotionEvent): Boolean {
                if (e.action == MotionEvent.ACTION_DOWN) {
                    onBoardTap(e.x + left, e.y + top)
                }
                return true
            }
        }
        val lp = WindowManager.LayoutParams(
            bw,
            bh,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = left
            y = top
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        wm.addView(catcher, lp)
        boardTouchView = catcher
        boardTouchLp = lp
    }

    private fun toggleBoardPassThrough() {
        boardPassThrough = !boardPassThrough
        val lp = boardTouchLp
        val view = boardTouchView
        if (lp != null && view != null) {
            lp.flags = if (boardPassThrough) {
                lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            runCatching { wm.updateViewLayout(view, lp) }
        }
        updatePassThroughPill()
    }

    private fun updatePassThroughPill() {
        val btn = passBtn ?: return
        val d = context.resources.displayMetrics.density
        btn.text = if (boardPassThrough) "🎮 Oyun" else "✏ Tahta"
        btn.background = GradientDrawable().apply {
            setColor(if (boardPassThrough) 0xFF2E7D32.toInt() else 0xFF343A46.toInt())
            cornerRadius = 6f * d
        }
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
        val bounds = wm.currentWindowMetrics.bounds
        val screenW = bounds.width().coerceAtLeast(dm.widthPixels)
        val screenH = bounds.height().coerceAtLeast(dm.heightPixels)
        val kbWidth = minOf(screenW, (620 * d).toInt())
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
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPadding((6 * d).toInt(), 0, (6 * d).toInt(), (4 * d).toInt())
        }
        kbInfo = info

        val passToggle = TextView(context).apply {
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = false
            setPadding((10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = (4 * d).toInt()
                bottomMargin = (4 * d).toInt()
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                toggleBoardPassThrough()
            }
        }
        passBtn = passToggle
        updatePassThroughPill()

        val infoRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(info)
            addView(passToggle)
        }

        val handle = TextView(context).apply {
            text = "⠿ herhangi bir yerden sürükleyip taşı ⠿"; setTextColor(0xFFAAAAAA.toInt()); textSize = 11f
            gravity = Gravity.CENTER; setPadding(0, (6 * d).toInt(), 0, (4 * d).toInt())
        }

        val prefs = context.getSharedPreferences(PREF_OVERLAY, Context.MODE_PRIVATE)
        val hasSavedX = prefs.contains(KEY_KB_X)
        val hasSavedY = prefs.contains(KEY_KB_Y)
        val defaultX = ((screenW - kbWidth) / 2).coerceAtLeast(0)
        val defaultY = (screenH - 320 * d).toInt().coerceAtLeast(0)

        val lp = WindowManager.LayoutParams(
            kbWidth, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt(KEY_KB_X, defaultX).coerceIn(0, (screenW - kbWidth).coerceAtLeast(0))
            y = prefs.getInt(KEY_KB_Y, defaultY).coerceIn(0, (screenH - (60 * d).toInt()).coerceAtLeast(0))
        }
        kbLp = lp

        val box = createDraggableKeyboardBox(lp, kbWidth, screenW, screenH, d, prefs).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xF014161A.toInt())
            val padH = (2 * d).toInt()
            setPadding(padH, 0, padH, (6 * d).toInt())
            addView(handle); addView(infoRow)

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

            addView(buildKeyboardControlRow(::key, ::keyBg))
        }

        wm.addView(box, lp)
        kb = box
        box.post {
            if (kb === box && box.height > 0) {
                val maxX = (screenW - box.width).coerceAtLeast(0)
                val maxY = (screenH - box.height - (16 * d).toInt()).coerceAtLeast(0)
                lp.x = if (!hasSavedX) ((screenW - box.width) / 2).coerceAtLeast(0) else lp.x.coerceIn(0, maxX)
                lp.y = if (!hasSavedY) maxY else lp.y.coerceIn(0, (screenH - (60 * d).toInt()).coerceAtLeast(0))
                runCatching { wm.updateViewLayout(box, lp) }
            }
        }
    }

    private fun createDraggableKeyboardBox(
        lp: WindowManager.LayoutParams,
        kbWidth: Int,
        screenW: Int,
        screenH: Int,
        d: Float,
        prefs: android.content.SharedPreferences
    ): LinearLayout {
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        return object : LinearLayout(context) {
            private var sx = 0
            private var sy = 0
            private var ox = 0f
            private var oy = 0f
            private var dragging = false

            private fun updatePos(rawX: Float, rawY: Float) {
                val curW = if (width > 0) width else kbWidth
                val maxX = (screenW - curW).coerceAtLeast(0)
                val maxY = (screenH - (60 * d).toInt()).coerceAtLeast(0)
                lp.x = (sx + (rawX - ox).toInt()).coerceIn(0, maxX)
                lp.y = (sy + (rawY - oy).toInt()).coerceIn(0, maxY)
                runCatching { wm.updateViewLayout(this, lp) }
            }

            override fun performClick(): Boolean {
                super.performClick()
                return true
            }

            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = lp.x; sy = lp.y
                        ox = ev.rawX; oy = ev.rawY
                        dragging = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - ox
                        val dy = ev.rawY - oy
                        if (dx * dx + dy * dy > touchSlop * touchSlop) {
                            dragging = true
                            sx = lp.x; sy = lp.y
                            ox = ev.rawX; oy = ev.rawY
                            return true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
                }
                return false
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = lp.x; sy = lp.y
                        ox = ev.rawX; oy = ev.rawY
                        dragging = true
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (dragging) updatePos(ev.rawX, ev.rawY)
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragging) {
                            prefs.edit()
                                .putInt(KEY_KB_X, lp.x)
                                .putInt(KEY_KB_Y, lp.y)
                                .apply()
                        } else {
                            performClick()
                        }
                        dragging = false
                        return true
                    }
                }
                return super.onTouchEvent(ev)
            }
        }
    }

    private fun buildKeyboardControlRow(
        keyFactory: (String, Float, Int, Float, Int, Int, Int, () -> Unit) -> TextView,
        bgFactory: (Int, Int) -> StateListDrawable
    ): LinearLayout {
        val ctl = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        ctl.addView(keyFactory("→ / ↓", 1.0f, 42, 13f, 0xFF343A46.toInt(), 0xFF5C85D6.toInt(), Color.WHITE) {
            val b = board
            val sel = noteSel
            if (b != null && sel != null) {
                val other = if (noteDir == Dir.ACROSS) Dir.DOWN else Dir.ACROSS
                if (b.slots.any { it.dir == other && sel in it.cells }) noteDir = other
            }
            refreshNoteUi()
        })
        ctl.addView(keyFactory("Kelime sil", 1.2f, 42, 13f, 0xFF343A46.toInt(), 0xFF5C85D6.toInt(), Color.WHITE) {
            clearWordNotes()
        })
        val clearBtn = keyFactory(
            "Hepsini sil", 1.3f, 42, 13f,
            0xFF4A2E2E.toInt(), 0xFF7A3E3E.toInt(), Color.WHITE
        ) {}
        clearBtn.setOnClickListener {
            clearBtn.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val now = System.currentTimeMillis()
            if (now - lastClearTap < 3000) {
                controller.clearAllNotes(); lastClearTap = 0L
                clearBtn.text = "Hepsini sil"
                clearBtn.background = bgFactory(0xFF4A2E2E.toInt(), 0xFF7A3E3E.toInt())
                refreshNoteUi()
            } else {
                lastClearTap = now
                clearBtn.text = "Emin misin?"
                clearBtn.background = bgFactory(0xFFB71C1C.toInt(), 0xFFD32F2F.toInt())
                clearBtn.postDelayed({
                    clearBtn.text = "Hepsini sil"
                    clearBtn.background = bgFactory(0xFF4A2E2E.toInt(), 0xFF7A3E3E.toInt())
                }, 3000)
            }
        }
        ctl.addView(clearBtn)
        ctl.addView(keyFactory(
            "Bitti", 1.1f, 42, 14f,
            0xFF2E7D32.toInt(), 0xFF43A047.toInt(), Color.WHITE
        ) { exit() })
        return ctl
    }
}
