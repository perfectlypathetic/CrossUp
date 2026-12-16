package com.example.crossup.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.example.crossup.GameLog
import com.example.crossup.game.HudBadge
import com.example.crossup.game.HudTone
import com.example.crossup.game.TurnTracker
import java.util.concurrent.atomic.AtomicLong

data class OverlayActions(
    val statusLogLabel: () -> String,
    val onAnalyze: () -> Unit,
    val onNoteMode: () -> Unit,
    val onLearn: () -> Unit,
    val onResetGame: () -> Unit,
    val onOpenReview: () -> Unit,
    val onToggleConfirm: () -> Unit,
    val onToggleShowNotes: () -> Boolean,
    val onToggleUseNotes: () -> Boolean,
    val onEndgameStart: (meFirst: Boolean) -> Unit,
    val onEndgameAdvance: () -> Unit,
    val onEndgameReset: () -> Unit,
    val onOppSwap: () -> Unit,
    val onStopService: () -> Unit
)

/**
 * Yüzen kontrol panelinin (sürükleme, konum kalıcılığı, daraltma, ayar ve Son 4 tur düğmeleri)
 * görünüm ve etkileşim yaşam döngüsünü yönetir.
 */
@SuppressLint("SetTextI18n", "ClickableViewAccessibility")
class OverlayPanelController(
    private val context: Context,
    private val wm: WindowManager,
    private val actions: OverlayActions
) {
    companion object {
        private const val PREF_OVERLAY = "overlay_ui"
        private const val KEY_PANEL_X = "panel_x"
        private const val KEY_PANEL_Y = "panel_y"
    }

    private var panel: LinearLayout? = null
    private var panelLp: WindowManager.LayoutParams? = null
    private var hudBadgeView: TextView? = null
    private var statusView: TextView? = null
    private var statusScroll: ScrollView? = null
    private var extraPanelView: LinearLayout? = null

    private var btnShowNotes: Button? = null
    private var btnUseNotes: Button? = null
    private var btnConfirm: Button? = null
    private var btnPending: Button? = null
    private var btnCollapse: Button? = null
    private var btnEndgamePrimary: Button? = null
    private var btnEndgameSecondary: Button? = null
    private var btnOppSwap: Button? = null

    private var panelCollapsed = false
    private val statusSeq = AtomicLong(0L)
    private val statusLock = Any()
    private var pendingStatusRunnable: Runnable? = null

    fun attach(
        initialStatus: String,
        confirmEnabled: Boolean,
        pendingCount: Int,
        turns: TurnTracker,
        showNotes: Boolean,
        useNotes: Boolean
    ) {
        detach()
        val dm = context.resources.displayMetrics
        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

        val badgeTv = createHudBadgeView()
        hudBadgeView = badgeTv

        val statusTv = createStatusTextView(initialStatus)
        statusView = statusTv

        val maxTextH = (dm.heightPixels * 0.26f).toInt()
        val scroll = object : ScrollView(context) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                super.onMeasure(widthSpec, View.MeasureSpec.makeMeasureSpec(maxTextH, View.MeasureSpec.AT_MOST))
            }
        }.apply { addView(statusTv) }
        statusScroll = scroll

        val extraPanel = buildExtraPanel(showNotes, useNotes)
        extraPanelView = extraPanel

        val collapseBtn = btn("▴", 0.5f) { setCollapsed(!panelCollapsed) }
        btnCollapse = collapseBtn

        val mainRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btn("Analiz", 1.4f, actions.onAnalyze))
            addView(btn("✏ Not", 1.1f, actions.onNoteMode))
            addView(
                btn("⚙", 0.55f) {
                    if (panelCollapsed) setCollapsed(false)
                    extraPanel.visibility = if (extraPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }
            )
            addView(collapseBtn)
            addView(btn("✕", 0.55f, actions.onStopService))
        }

        val lp = createLayoutParams(dm.widthPixels, dm.heightPixels, type)
        panelLp = lp

        val handle = TextView(context).apply {
            text = "⠿ sürükle ⠿"
            setTextColor(0xFFBBBBBB.toInt())
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(0, 6, 0, 8)
        }

        val root = createDraggablePanel(dm.widthPixels, dm.heightPixels, lp, scroll).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xCC000000.toInt())
            setPadding(14, 0, 14, 6)
            addView(handle)
            addView(badgeTv)
            addView(scroll)
            addView(mainRow)
            addView(extraPanel)
        }
        panel = root
        wm.addView(root, lp)
        refreshUi(confirmEnabled, pendingCount, turns)
        GameLog.i("Overlay", "panel eklendi: x=${lp.x} y=${lp.y} genişlik=${lp.width}")
    }

    fun detach() {
        statusSeq.incrementAndGet()
        synchronized(statusLock) {
            pendingStatusRunnable?.let { statusView?.removeCallbacks(it) }
            pendingStatusRunnable = null
        }
        panel?.let { runCatching { wm.removeView(it) } }
        panel = null
        panelLp = null
        hudBadgeView = null
        statusView = null
        statusScroll = null
        extraPanelView = null
    }

    fun setStatus(text: CharSequence) {
        statusSeq.incrementAndGet()
        synchronized(statusLock) {
            pendingStatusRunnable?.let { statusView?.removeCallbacks(it) }
            pendingStatusRunnable = null
        }
        val preview = text.toString().lineSequence().firstOrNull().orEmpty().take(90)
        GameLog.d("Panel", "panel metni: $preview")
        statusView?.text = text
    }

    fun postStatus(text: CharSequence, guard: (() -> Boolean)? = null) {
        val tv = statusView ?: return
        val seq = statusSeq.get()
        val preview = text.toString().lineSequence().firstOrNull().orEmpty().take(90)
        lateinit var runnable: Runnable
        runnable = Runnable {
            synchronized(statusLock) {
                if (pendingStatusRunnable === runnable) pendingStatusRunnable = null
            }
            if (statusSeq.get() != seq || (guard != null && !guard())) {
                GameLog.d("Panel", "eski durum güncellemesi atlandı: $preview")
                GameLog.event("stale_status_dropped", mapOf("preview" to preview))
                return@Runnable
            }
            setStatus(text)
        }
        synchronized(statusLock) {
            pendingStatusRunnable?.let { tv.removeCallbacks(it) }
            pendingStatusRunnable = runnable
        }
        tv.post(runnable)
    }

    fun setHudBadge(badge: HudBadge) {
        val host = panel ?: return
        host.post {
            val tv = hudBadgeView ?: return@post
            if (badge.isEmpty) {
                tv.visibility = View.GONE
                tv.text = ""
                return@post
            }
            tv.text = badge.formatCompact()
            val fill = when (badge.tone) {
                HudTone.NEUTRAL -> 0xCC1E293B.toInt()
                HudTone.POSITIVE -> 0xCC14532D.toInt()
                HudTone.WARNING -> 0xCC713F12.toInt()
                HudTone.DANGER -> 0xCC7F1D1D.toInt()
            }
            tv.background = GradientDrawable().apply {
                cornerRadius = 12f
                setColor(fill)
            }
            tv.visibility = View.VISIBLE
        }
    }

    fun setCollapsed(collapsed: Boolean) {
        panelCollapsed = collapsed
        statusScroll?.visibility = if (collapsed) View.GONE else View.VISIBLE
        if (collapsed) extraPanelView?.visibility = View.GONE
        btnCollapse?.text = if (collapsed) "▾" else "▴"
    }

    fun setPanelVisible(visible: Boolean, noteModeActive: Boolean) {
        panel?.visibility = when {
            noteModeActive -> View.GONE
            visible -> View.VISIBLE
            else -> View.INVISIBLE
        }
    }

    fun setShowNotesLabel(show: Boolean) {
        btnShowNotes?.text = if (show) "👁 Notlar: görünür" else "👁 Notlar: gizli"
    }

    fun refreshUi(confirmEnabled: Boolean, pendingCount: Int, turns: TurnTracker) {
        btnConfirm?.text = if (confirmEnabled) "✔ Onay: açık" else "Onay: kapalı"
        btnPending?.text = "📋 Bekleyen ($pendingCount)"
        if (turns.endgame) {
            btnEndgamePrimary?.text = "Sıra →"
            btnEndgameSecondary?.text = "Son4 kapat"
        } else {
            btnEndgamePrimary?.text = "Son4: Ben"
            btnEndgameSecondary?.text = "Son4: Rakip"
        }
    }

    private fun buildExtraPanel(showNotes: Boolean, useNotes: Boolean): LinearLayout {
        val confirmBtn = btn("Onay") { actions.onToggleConfirm() }
        btnConfirm = confirmBtn

        val pendingBtn = btn("Bekleyen") { actions.onOpenReview() }
        btnPending = pendingBtn

        val showBtn = btn(if (showNotes) "👁 Notlar: görünür" else "👁 Notlar: gizli") {
            setShowNotesLabel(actions.onToggleShowNotes())
        }
        btnShowNotes = showBtn

        val useBtn = btn(if (useNotes) "Analizde: açık" else "Analizde: kapalı") {
            val active = actions.onToggleUseNotes()
            btnUseNotes?.text = if (active) "Analizde: açık" else "Analizde: kapalı"
        }
        btnUseNotes = useBtn

        val primaryEndBtn = btn("Son4: Ben") {
            if (btnEndgamePrimary?.text == "Sıra →") actions.onEndgameAdvance() else actions.onEndgameStart(true)
        }
        btnEndgamePrimary = primaryEndBtn

        val secondaryEndBtn = btn("Son4: Rakip") {
            if (btnEndgameSecondary?.text == "Son4 kapat") actions.onEndgameReset() else actions.onEndgameStart(false)
        }
        btnEndgameSecondary = secondaryEndBtn

        val swapBtn = btn("Rakip değiş") { actions.onOppSwap() }
        btnOppSwap = swapBtn

        val row1 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btn("Öğren") { actions.onLearn() })
            addView(btn("Yeni oyun") { actions.onResetGame() })
            addView(pendingBtn)
        }
        val row2 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(confirmBtn)
            addView(showBtn)
            addView(useBtn)
        }
        val row3 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(primaryEndBtn)
            addView(secondaryEndBtn)
            addView(swapBtn)
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(row1)
            addView(row2)
            addView(row3)
        }
    }

    private fun createHudBadgeView(): TextView =
        TextView(context).apply {
            setTextColor(0xFFF8FAFC.toInt())
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(16, 6, 16, 6)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 6 }
        }

    private fun createStatusTextView(initialStatus: String): TextView =
        TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            GameLog.d("Panel", "panel metni: $initialStatus")
            text = initialStatus
        }

    private fun createLayoutParams(screenW: Int, screenH: Int, type: Int): WindowManager.LayoutParams {
        val panelW = (screenW * 0.92f).toInt()
        val maxX = (screenW - panelW).coerceAtLeast(0)
        val maxY = (screenH - 100).coerceAtLeast(0)
        val overlayPrefs = context.getSharedPreferences(PREF_OVERLAY, Context.MODE_PRIVATE)
        val defaultX = (screenW * 0.04f).toInt().coerceIn(0, maxX)
        val defaultY = (screenH * 0.55f).toInt().coerceIn(0, maxY)
        return WindowManager.LayoutParams(
            panelW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = overlayPrefs.getInt(KEY_PANEL_X, defaultX).coerceIn(0, maxX)
            y = overlayPrefs.getInt(KEY_PANEL_Y, defaultY).coerceIn(0, maxY)
        }
    }

    private fun createDraggablePanel(
        screenW: Int,
        screenH: Int,
        lp: WindowManager.LayoutParams,
        scroll: ScrollView
    ): LinearLayout {
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        return object : LinearLayout(context) {
            private var sx = 0
            private var sy = 0
            private var ox = 0f
            private var oy = 0f
            private var dragging = false
            private var touchInScroll = false

            private fun updatePos(rawX: Float, rawY: Float) {
                lp.x = (sx + (rawX - ox).toInt()).coerceIn(0, (screenW - lp.width).coerceAtLeast(0))
                lp.y = (sy + (rawY - oy).toInt()).coerceIn(0, (screenH - 100).coerceAtLeast(0))
                wm.updateViewLayout(this, lp)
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
                        touchInScroll = ev.x >= scroll.left && ev.x <= scroll.right &&
                            ev.y >= scroll.top && ev.y <= scroll.bottom
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - ox
                        val dy = ev.rawY - oy
                        if (dx * dx + dy * dy > touchSlop * touchSlop) {
                            val canScrollText = touchInScroll &&
                                kotlin.math.abs(dy) > kotlin.math.abs(dx) &&
                                ((dy < 0f && scroll.canScrollVertically(1)) || (dy > 0f && scroll.canScrollVertically(-1)))
                            if (!canScrollText) {
                                dragging = true
                                sx = lp.x; sy = lp.y
                                ox = ev.rawX; oy = ev.rawY
                                return true
                            }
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
                            context.getSharedPreferences(PREF_OVERLAY, Context.MODE_PRIVATE).edit()
                                .putInt(KEY_PANEL_X, lp.x)
                                .putInt(KEY_PANEL_Y, lp.y)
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

    private fun btn(title: String, weight: Float = 1f, onClick: () -> Unit): Button =
        Button(context).apply {
            text = title
            textSize = 10f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(8, 0, 8, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
            setOnClickListener {
                GameLog.i("UI", "BUTON: '${this.text}' | ${actions.statusLogLabel()}")
                onClick()
            }
        }
}
