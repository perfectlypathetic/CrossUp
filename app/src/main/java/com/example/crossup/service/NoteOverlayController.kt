package com.example.crossup.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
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
 * - Herhangi bir yerinden sürüklenebilir, büyük tuşlu 3 satırlı Türkçe QWERTY klavye (Q/W/X pasif,
 *   basış önizleme balonu, kalıcı konum ve A / A+ / A++ boyutu)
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
    companion object {
        private const val PREF_OVERLAY = "overlay_ui"
        private const val KEY_KB_Y = "kb_y"
        private const val KEY_KB_SIZE = "kb_size"
        private const val PASSIVE_KEY_WEIGHT = 0.72f

        internal val KEYBOARD_ROWS = listOf("QWERTYUIOPĞÜ", "ASDFGHJKLŞİ", "ZXCVBNMÖÇ")
        internal val PASSIVE_LETTERS = setOf('Q', 'W', 'X')
    }

    internal enum class KbSize(
        val prefValue: Int,
        val pillLabel: String,
        val keyHeightDp: Int,
        val keySp: Float,
        val ctlHeightDp: Int,
        val ctlSp: Float
    ) {
        COMPACT(0, "A", keyHeightDp = 52, keySp = 17.5f, ctlHeightDp = 42, ctlSp = 13f),
        LARGE(1, "A+", keyHeightDp = 62, keySp = 20.5f, ctlHeightDp = 46, ctlSp = 13.5f),
        XLARGE(2, "A++", keyHeightDp = 72, keySp = 23f, ctlHeightDp = 50, ctlSp = 14f);

        fun next(): KbSize = when (this) {
            COMPACT -> LARGE
            LARGE -> XLARGE
            XLARGE -> COMPACT
        }

        companion object {
            fun fromPref(value: Int): KbSize = entries.firstOrNull { it.prefValue == value } ?: LARGE
        }
    }

    private var kb: FrameLayout? = null
    private var kbLp: WindowManager.LayoutParams? = null
    private var kbInfo: TextView? = null
    private var sizeBtn: TextView? = null
    private var passBtn: TextView? = null
    private var boardTouchView: View? = null
    private var boardTouchLp: WindowManager.LayoutParams? = null
    private var boardPassThrough = false
    private var noteDir = Dir.ACROSS
    private var noteSel: CellPos? = null
    private var lastClearTap = 0L
    private var noteSessionStartMs = 0L
    private val sessionAdded = ArrayList<String>()
    private val sessionRemoved = ArrayList<String>()
    private var sessionDismissedGreen = 0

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
        noteSessionStartMs = System.currentTimeMillis()
        sessionAdded.clear()
        sessionRemoved.clear()
        sessionDismissedGreen = 0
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
        val durSec = if (noteSessionStartMs > 0L) ((System.currentTimeMillis() - noteSessionStartMs) / 1000L).coerceAtLeast(0L) else 0L
        GameLog.i(
            "Notes",
            "not modu kapandı (${durSec}s): eklenen=[${sessionAdded.joinToString(",")}] " +
                "silinen=[${sessionRemoved.joinToString(",")}] reddedilenYeşil=$sessionDismissedGreen toplamNot=${controller.notes.size}"
        )
        if (noteSessionStartMs > 0L) {
            GameLog.event(
                "note_session",
                mapOf(
                    "sec" to durSec,
                    "added" to sessionAdded.size,
                    "removed" to sessionRemoved.size,
                    "dismissedGreen" to sessionDismissedGreen,
                    "total" to controller.notes.size
                )
            )
            noteSessionStartMs = 0L
        }
    }

    fun destroy() {
        kb?.let { v -> runCatching { wm.removeView(v) } }
        kb = null
        kbLp = null
        kbInfo = null
        sizeBtn = null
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

    private fun cycleKeyboardSize(current: KbSize) {
        context.getSharedPreferences(PREF_OVERLAY, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_KB_SIZE, current.next().prefValue)
            .apply()
        showKeyboard()
        refreshNoteUi()
    }

    private fun updateSizePill(kbSize: KbSize) {
        val btn = sizeBtn ?: return
        val d = context.resources.displayMetrics.density
        btn.text = kbSize.pillLabel
        btn.background = GradientDrawable().apply {
            setColor(0xFF343A46.toInt())
            cornerRadius = 6f * d
        }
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
            sessionAdded.add("$ch@(${sel.r + 1},${sel.c + 1})")
        }
        val slot = currentSlot()
        if (slot != null) {
            val i = slot.cells.indexOf(sel)
            val next = slot.cells.getOrNull(i + 1)
            if (next != null) noteSel = next
        }
        refreshNoteUi()
    }

    private fun recordAndRemoveCell(p: CellPos) {
        val oldN = controller.notes.get(p)
        val oldS = controller.solvedNotes.get(p)
        if (oldN != null) sessionRemoved.add("$oldN@(${p.r + 1},${p.c + 1})")
        if (oldS != null) sessionDismissedGreen++
        controller.removeNoteOrSolved(p)
    }

    private fun backspace() {
        val b = board ?: return
        val sel = noteSel ?: return
        if (b.kinds[sel.r][sel.c] == CellKind.EMPTY &&
            (controller.notes.get(sel) != null || controller.solvedNotes.get(sel) != null)
        ) {
            recordAndRemoveCell(sel)
        } else {
            val slot = currentSlot()
            if (slot != null) {
                val i = slot.cells.indexOf(sel)
                val prev = slot.cells.getOrNull(i - 1)
                if (prev != null) {
                    noteSel = prev
                    if (b.kinds[prev.r][prev.c] == CellKind.EMPTY) recordAndRemoveCell(prev)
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
                recordAndRemoveCell(p)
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
        val screenH = bounds.height().coerceAtLeast(dm.heightPixels)
        val prefs = context.getSharedPreferences(PREF_OVERLAY, Context.MODE_PRIVATE)
        val kbSize = KbSize.fromPref(prefs.getInt(KEY_KB_SIZE, KbSize.LARGE.prefValue))
        val keyRadius = 7f * d
        val insetH = (1f * d).toInt().coerceAtLeast(1)
        val insetV = (2f * d).toInt().coerceAtLeast(1)
        val bubblePx = (52 * d).toInt()

        val hasSavedY = prefs.contains(KEY_KB_Y)
        val defaultY = (screenH - 340 * d).toInt().coerceAtLeast(0)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = prefs.getInt(KEY_KB_Y, defaultY).coerceIn(0, (screenH - (60 * d).toInt()).coerceAtLeast(0))
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        }
        kbLp = lp

        val box = createDraggableKeyboardBox(lp, screenH, d, prefs)
        val previewBubble = createPreviewBubble(bubblePx, d)
        var activePreviewKey: View? = null

        fun keyBg(normal: Int, pressed: Int): Drawable =
            createKeyDrawable(normal, pressed, keyRadius, insetH, insetV)

        fun key(
            label: String,
            w: Float = 1f,
            heightDp: Int = kbSize.keyHeightDp,
            sp: Float = kbSize.keySp,
            bg: Int = 0xFF2C2F36.toInt(),
            pressedBg: Int = 0xFF4C8BF5.toInt(),
            fg: Int = Color.WHITE,
            enabled: Boolean = true,
            showPreview: Boolean = false,
            onClick: (() -> Unit)? = null
        ) = createKeyTextView(showPreview) { keyView, pressed ->
            if (pressed) {
                activePreviewKey = keyView
                showPreviewBubble(box, previewBubble, keyView, label, bubblePx, d)
            } else if (activePreviewKey === keyView) {
                activePreviewKey = null
                previewBubble.visibility = View.GONE
            }
        }.apply {
            text = label
            textSize = sp
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fg)
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            isEnabled = enabled
            isClickable = enabled && onClick != null
            isFocusable = false
            background = keyBg(bg, pressedBg)
            layoutParams = LinearLayout.LayoutParams(0, (heightDp * d).toInt(), w)
            if (enabled && onClick != null) {
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onClick()
                }
            }
        }

        val handle = TextView(context).apply {
            text = "⠿ herhangi bir yerden sürükleyip taşı ⠿"; setTextColor(0xFFAAAAAA.toInt()); textSize = 11f
            gravity = Gravity.CENTER; setPadding(0, (6 * d).toInt(), 0, (4 * d).toInt())
        }
        fun fullRowLp() = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xF014161A.toInt())
            setPadding(0, 0, 0, (6 * d).toInt())
            addView(handle, fullRowLp())
            addView(buildInfoRow(kbSize, d), fullRowLp())
            for (rowView in buildLetterRows(kbSize, ::key)) {
                addView(rowView, fullRowLp())
            }
            addView(buildKeyboardControlRow(::key, ::keyBg, kbSize.ctlHeightDp, kbSize.ctlSp), fullRowLp())
        }
        box.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
        box.addView(
            previewBubble,
            FrameLayout.LayoutParams(bubblePx, bubblePx, Gravity.TOP or Gravity.START)
        )

        wm.addView(box, lp)
        kb = box
        box.post {
            if (kb === box && box.height > 0) {
                val maxY = (screenH - box.height - (16 * d).toInt()).coerceAtLeast(0)
                lp.x = 0
                lp.y = if (!hasSavedY) maxY else lp.y.coerceIn(0, maxY)
                runCatching { wm.updateViewLayout(box, lp) }
            }
        }
    }

    private fun createKeyDrawable(
        normal: Int,
        pressed: Int,
        radius: Float,
        insetH: Int,
        insetV: Int
    ): Drawable {
        val stateList = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply {
                setColor(pressed); cornerRadius = radius
            })
            addState(intArrayOf(), GradientDrawable().apply {
                setColor(normal); cornerRadius = radius
            })
        }
        return InsetDrawable(stateList, insetH, insetV, insetH, insetV)
    }

    @SuppressLint("AppCompatCustomView")
    private fun createKeyTextView(
        showPreview: Boolean,
        onPressChange: (View, Boolean) -> Unit
    ): TextView {
        if (!showPreview) return TextView(context)
        return object : TextView(context) {
            override fun setPressed(pressed: Boolean) {
                val changed = isPressed != pressed
                super.setPressed(pressed)
                if (changed) onPressChange(this, pressed)
            }
        }
    }

    private fun createPreviewBubble(bubblePx: Int, d: Float): TextView = TextView(context).apply {
        visibility = View.GONE
        isClickable = false
        isFocusable = false
        textSize = 28f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        includeFontPadding = false
        elevation = 6f * d
        background = GradientDrawable().apply {
            setColor(0xFF4C8BF5.toInt())
            cornerRadius = 10f * d
        }
        minWidth = bubblePx
        minHeight = bubblePx
    }

    private fun showPreviewBubble(
        box: FrameLayout,
        bubble: TextView,
        target: View,
        label: String,
        bubblePx: Int,
        d: Float
    ) {
        var vx = 0f
        var vy = 0f
        var cur: View? = target
        while (cur != null && cur !== box) {
            vx += cur.left
            vy += cur.top
            cur = cur.parent as? View
        }
        if (cur !== box || box.width <= 0) return
        bubble.text = label
        bubble.translationX = (vx + target.width / 2f - bubblePx / 2f)
            .coerceIn(0f, (box.width - bubblePx).toFloat().coerceAtLeast(0f))
        bubble.translationY = (vy - bubblePx - 4f * d).coerceAtLeast(0f)
        bubble.visibility = View.VISIBLE
    }

    private fun buildInfoRow(kbSize: KbSize, d: Float): LinearLayout {
        val info = TextView(context).apply {
            setTextColor(0xFFE0E0E0.toInt())
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPadding((6 * d).toInt(), 0, (6 * d).toInt(), (4 * d).toInt())
        }
        kbInfo = info

        val sizeToggle = TextView(context).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = false
            setPadding((10 * d).toInt(), (5 * d).toInt(), (10 * d).toInt(), (5 * d).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = (6 * d).toInt()
                bottomMargin = (4 * d).toInt()
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                cycleKeyboardSize(kbSize)
            }
        }
        sizeBtn = sizeToggle
        updateSizePill(kbSize)

        val passToggle = TextView(context).apply {
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = false
            setPadding((10 * d).toInt(), (5 * d).toInt(), (10 * d).toInt(), (5 * d).toInt())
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

        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(info)
            addView(sizeToggle)
            addView(passToggle)
        }
    }

    private fun buildLetterRows(
        kbSize: KbSize,
        keyFactory: (String, Float, Int, Float, Int, Int, Int, Boolean, Boolean, (() -> Unit)?) -> TextView
    ): List<LinearLayout> {
        val passiveSp = (kbSize.keySp - 4f).coerceAtLeast(13f)
        return KEYBOARD_ROWS.mapIndexed { idx, rowLetters ->
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in rowLetters) {
                if (c in PASSIVE_LETTERS) {
                    row.addView(
                        keyFactory(
                            c.toString(),
                            PASSIVE_KEY_WEIGHT,
                            kbSize.keyHeightDp,
                            passiveSp,
                            0xFF1D2026.toInt(),
                            0xFF1D2026.toInt(),
                            0xFF5E6470.toInt(),
                            false,
                            false,
                            null
                        )
                    )
                } else {
                    row.addView(
                        keyFactory(
                            c.toString(),
                            1f,
                            kbSize.keyHeightDp,
                            kbSize.keySp,
                            0xFF2C2F36.toInt(),
                            0xFF4C8BF5.toInt(),
                            Color.WHITE,
                            true,
                            true
                        ) { typeLetter(c) }
                    )
                }
            }
            if (idx == KEYBOARD_ROWS.lastIndex) {
                row.addView(
                    keyFactory(
                        "⌫",
                        1.6f,
                        kbSize.keyHeightDp,
                        kbSize.keySp + 2f,
                        0xFF4A2E2E.toInt(),
                        0xFF7A3E3E.toInt(),
                        Color.WHITE,
                        true,
                        false
                    ) { backspace() }
                )
            }
            row
        }
    }

    private fun createDraggableKeyboardBox(
        lp: WindowManager.LayoutParams,
        screenH: Int,
        d: Float,
        prefs: android.content.SharedPreferences
    ): FrameLayout {
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        val dragSlop = maxOf(touchSlop * 2, (16 * d).toInt())
        return object : FrameLayout(context) {
            private var sy = 0
            private var ox = 0f
            private var oy = 0f
            private var dragging = false

            private fun updatePos(rawY: Float) {
                val maxY = (screenH - (60 * d).toInt()).coerceAtLeast(0)
                lp.x = 0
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
                        sy = lp.y
                        ox = ev.rawX; oy = ev.rawY
                        dragging = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - ox
                        val dy = ev.rawY - oy
                        if (dx * dx + dy * dy > dragSlop * dragSlop) {
                            dragging = true
                            sy = lp.y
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
                        sy = lp.y
                        ox = ev.rawX; oy = ev.rawY
                        dragging = true
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (dragging) updatePos(ev.rawY)
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragging) {
                            prefs.edit()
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
        keyFactory: (String, Float, Int, Float, Int, Int, Int, Boolean, Boolean, (() -> Unit)?) -> TextView,
        bgFactory: (Int, Int) -> Drawable,
        ctlHeightDp: Int,
        ctlSp: Float
    ): LinearLayout {
        val ctl = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        ctl.addView(keyFactory("→ / ↓", 1.0f, ctlHeightDp, ctlSp, 0xFF343A46.toInt(), 0xFF4C8BF5.toInt(), Color.WHITE, true, false) {
            val b = board
            val sel = noteSel
            if (b != null && sel != null) {
                val other = if (noteDir == Dir.ACROSS) Dir.DOWN else Dir.ACROSS
                if (b.slots.any { it.dir == other && sel in it.cells }) noteDir = other
            }
            refreshNoteUi()
        })
        ctl.addView(keyFactory("Kelime sil", 1.2f, ctlHeightDp, ctlSp, 0xFF343A46.toInt(), 0xFF4C8BF5.toInt(), Color.WHITE, true, false) {
            clearWordNotes()
        })
        val clearBtn = keyFactory(
            "Hepsini sil", 1.3f, ctlHeightDp, ctlSp,
            0xFF4A2E2E.toInt(), 0xFF7A3E3E.toInt(), Color.WHITE, true, false, null
        )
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
            "Bitti", 1.1f, ctlHeightDp, ctlSp + 0.5f,
            0xFF2E7D32.toInt(), 0xFF43A047.toInt(), Color.WHITE, true, false
        ) { exit() })
        return ctl
    }
}
