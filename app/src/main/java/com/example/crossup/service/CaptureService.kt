package com.example.crossup.service

import android.app.*
import android.content.Intent
import android.graphics.*
import android.os.*
import android.view.*
import android.widget.*
import com.example.crossup.AppScope
import com.example.crossup.GameLog
import com.example.crossup.R
import com.example.crossup.ReviewActivity
import com.example.crossup.ai.AskLetter
import com.example.crossup.ai.CloudSync
import com.example.crossup.ai.ClueDb
import com.example.crossup.ai.PendingStore
import com.example.crossup.ai.TR_ALPHABET
import com.example.crossup.di.GameControllerFactory
import com.example.crossup.game.Analysis
import com.example.crossup.game.BoardReadException
import com.example.crossup.game.BoardReadReason
import com.example.crossup.game.GameController
import com.example.crossup.game.HudBadge
import com.example.crossup.game.LearnResult
import com.example.crossup.logging.AnalysisTrace
import com.example.crossup.parser.BitmapPixelSource
import com.example.crossup.parser.CellKind
import com.example.crossup.parser.GridParser
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import kotlin.coroutines.resume

/** Foreground servis: ekranı yakalar, overlay panel + hücre işaretleri gösterir. */
@AndroidEntryPoint
class CaptureService : Service() {
    companion object {
        const val EXTRA_CAL_RECTS = "cal_rects"
        const val STARTUP_OK = 1
        const val STARTUP_FILTER = 2
        const val STARTUP_ABORTED = 3
        const val CAL_BLUE = 0xFF2196F3.toInt()
        @Volatile var onStartupResult: ((Int, String?) -> Unit)? = null

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var wm: WindowManager
    private var capturer: ScreenCapturer? = null
    private var startupJob: Job? = null
    private var startupPending = false

    @Inject lateinit var gameControllerFactory: GameControllerFactory

    @Inject lateinit var pendingStore: PendingStore

    private lateinit var controller: GameController
    private var overlay: OverlayPanelController? = null
    private lateinit var markers: MarkerView
    private lateinit var markersLp: WindowManager.LayoutParams
    private var noteOverlay: NoteOverlayController? = null
    private var busy = false

    @Volatile private var waitingForLearnModal = false
    private var activeOpJob: Job? = null
    @Volatile private var progressGen = 0

    override fun onBind(i: Intent?): IBinder? = null

    private fun notifyStartup(code: Int, msg: String? = null) {
        if (!startupPending) return
        startupPending = false
        val cb = onStartupResult
        onStartupResult = null
        if (cb != null) Handler(Looper.getMainLooper()).post { cb(code, msg) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra("data", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("data")
        }
        val calRects = intent?.getIntArrayExtra(EXTRA_CAL_RECTS)
        GameLog.init(applicationContext, forceNew = true)
        GameLog.section("SERVİS BAŞLADI")
        GameLog.i("Service", "onStartCommand: kod=$code veri=${data != null} cal=${calRects?.size ?: 0} DEBUG_TDK=${GameController.DEBUG_TDK}")
        if (data == null) {
            GameLog.e("Service", "ekran yakalama izni verisi yok → servis kapanıyor")
            startupPending = true
            notifyStartup(STARTUP_ABORTED)
            stopSelf(); return START_NOT_STICKY
        }

        // Önceki çalışmadan kalan kaynak varsa temizle (Başlat tekrarlandıysa).
        startupJob?.cancel(); startupJob = null
        noteOverlay?.destroy(); noteOverlay = null
        overlay?.detach(); overlay = null
        if (::wm.isInitialized && ::markers.isInitialized) {
            runCatching { wm.removeView(markers) }
        }
        capturer?.stopSession()

        val runId = AnalysisTrace.startServiceRun()
        GameLog.event("service_run_start", mapOf("runId" to runId))
        startupPending = true
        startForeground(1, notification())          // Android 14: önce foreground, sonra projection
        _isRunning.value = true
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val cap = capturer ?: ScreenCapturer(applicationContext, wm).also { capturer = it }
        cap.start(code, data) { stopSelf() }

        startupJob = scope.launch {
            if (calRects != null && calRects.size >= 10) {
                val errMsg = StartupFilterChecker.check(calRects, cap)
                if (errMsg != null) {
                    notifyStartup(STARTUP_FILTER, errMsg)
                    stopSelf()
                    return@launch
                }
            }
            finishStartupOk()
        }
        return START_NOT_STICKY
    }

    private suspend fun finishStartupOk() {
        val (ctrl, waiting) = withContext(Dispatchers.IO) {
            val c = gameControllerFactory.create()
            pendingStore.ensureLoaded()
            val w = pendingStore.peekSessionCount()
            c to w
        }
        controller = ctrl
        GameLog.i("Service", "GameController hazır")
        setupOverlay(waiting)
        noteOverlay = NoteOverlayController(
            context = this,
            wm = wm,
            markers = markers,
            controller = controller,
            setOverlayVisible = ::setOverlayVisible,
            refreshNotes = ::refreshNotes,
            onStatus = { overlay?.setStatus(it) },
            onShowNotesEnabled = { overlay?.setShowNotesLabel(true) }
        )
        GameLog.i("Service", "yakalama + overlay kuruldu | ${GameLog.mem()}")
        notifyStartup(STARTUP_OK)
    }

    private suspend fun capture(label: String = "ekran"): Bitmap =
        (capturer ?: error("ScreenCapturer başlatılmamış")).capture(label, ::setOverlayVisible)

    /** Bulut bağlıysa verileri arka planda eşitler (sessiz). */
    private fun cloudPush() {
        if (CloudSync.uri(applicationContext) == null) return
        val app = applicationContext
        AppScope.launch { CloudSync.sync(app) }
    }

    // ---------- overlay ----------
    private fun setOverlayVisible(v: Boolean) {
        overlay?.setPanelVisible(v, noteOverlay?.isActive == true)
        markers.visibility = if (v) View.VISIBLE else View.INVISIBLE
        noteOverlay?.setVisible(v)
    }

    private fun smallBtn(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t; textSize = 10f; isAllCaps = false; minWidth = 0; minimumWidth = 0
        setPadding(8, 0, 8, 0)
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        setOnClickListener {
            GameLog.i("UI", "BUTON: '$t' | ${controller.scoreLabel()} | ${controller.phaseLabel()}")
            onClick()
        }
    }

    private fun setupOverlay(initialPendingCount: Int) {
        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        markers = MarkerView(this)
        // Normalde dokunulamaz (oyuna dokunuşlar geçer). Sadece not modunda dokunulabilir olur.
        markersLp = WindowManager.LayoutParams(
            -1, -1, type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Çentikli ekranlarda işaretlerin kaymaması için tüm ekranı kapla.
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        wm.addView(markers, markersLp)

        val initialText = "Hazır. 'Analiz'e bas." +
            if (initialPendingCount > 0) "\n📋 Onay bekleyen $initialPendingCount bulmaca var ('Bekleyen' tuşuna bas)." else ""

        val ctrl = OverlayPanelController(
            context = this,
            wm = wm,
            actions = OverlayActions(
                statusLogLabel = { "${controller.scoreLabel()} | ${controller.phaseLabel()}" },
                onAnalyze = ::analyze,
                onNoteMode = ::enterNoteMode,
                onLearn = ::learn,
                onResetGame = {
                    cancelActiveOp("Yeni oyun")
                    overlay?.setStatus(controller.resetGame())
                    overlay?.setHudBadge(HudBadge())
                    noteOverlay?.clearBoard()
                    markers.board = null
                    markers.clear()
                    refreshNotes()
                    refreshOverlayUi()
                },
                onOpenReview = ::openReview,
                onToggleConfirm = {
                    val on = !PendingStore.confirmEnabled(applicationContext)
                    PendingStore.setConfirmEnabled(applicationContext, on)
                    refreshOverlayUi()
                    GameLog.i("UI", "onay modu değişti → ${if (on) "AÇIK" else "KAPALI"}")
                    overlay?.setStatus(
                        if (on) "Kelime onayı AÇIK: yeni kelimeler önce sana sorulur, sen onaylayınca kaydedilir."
                        else "Kelime onayı KAPALI: yeni kelimeler sormadan doğrudan kaydedilir."
                    )
                },
                onToggleShowNotes = {
                    markers.showNotes = !markers.showNotes
                    GameLog.i("UI", "not görünürlüğü → ${if (markers.showNotes) "görünür" else "gizli"}")
                    markers.invalidate()
                    markers.showNotes
                },
                onToggleUseNotes = {
                    controller.useNotes = !controller.useNotes
                    GameLog.i("UI", "analizde not kullanımı → ${if (controller.useNotes) "açık" else "kapalı"}")
                    controller.useNotes
                },
                onEndgameStart = { meFirst ->
                    controller.turns.start(meFirst)
                    refreshOverlayUi()
                    overlay?.setStatus("${controller.turns.label}\nSon 4 kesin hesap aktif. Şimdi 'Analiz'e bas.")
                },
                onEndgameAdvance = {
                    controller.turns.advance()
                    refreshOverlayUi()
                    overlay?.setStatus(controller.turns.label)
                },
                onEndgameReset = {
                    controller.turns.reset()
                    refreshOverlayUi()
                    overlay?.setStatus("Son 4 tur takibi kapatıldı (normal faz).")
                },
                onOppSwap = {
                    overlay?.setStatus(controller.addOppSwap())
                },
                onStopService = { stopSelf() }
            )
        )
        overlay = ctrl
        ctrl.attach(
            initialStatus = initialText,
            confirmEnabled = PendingStore.confirmEnabled(applicationContext),
            pendingCount = initialPendingCount,
            turns = controller.turns,
            showNotes = markers.showNotes,
            useNotes = controller.useNotes
        )
    }

    private fun refreshOverlayUi() {
        scope.launch {
            val pendingCount = withContext(Dispatchers.IO) {
                pendingStore.sessionCount()
            }
            overlay?.refreshUi(PendingStore.confirmEnabled(applicationContext), pendingCount, controller.turns)
        }
    }

    /** Onay ekranını açar (bekleyen kelimeler, çözülmemiş yuvalar, bulmaca görüntüsü). */
    private fun openReview(sessionId: String? = null, fromLearn: Boolean = false) {
        scope.launch {
            val waiting = withContext(Dispatchers.IO) {
                pendingStore.sessionCount()
            }
            if (waiting == 0) {
                overlay?.setStatus("Onay bekleyen bir şey yok.")
                return@launch
            }
            try {
                val intent = Intent(this@CaptureService, ReviewActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                if (sessionId != null) intent.putExtra("sid", sessionId)
                if (fromLearn) intent.putExtra(ReviewActivity.EXTRA_FROM_LEARN, true)
                startActivity(intent)
            } catch (e: Throwable) {
                GameLog.e("Review", "onay ekranı açılamadı", e)
                overlay?.setStatus("Onay ekranı açılamadı: ${e.message ?: e.javaClass.simpleName}\nUygulamayı açıp 'Bekleyen onaylar' tuşuna bas.")
            }
        }
    }

    // ---------- "Bu harf hangisi?" penceresi ----------
    private suspend fun askLetter(crop: Bitmap, guess: Char?, remaining: Int): Char? =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Char?> { cont ->
                val dm = resources.displayMetrics
                val box = LinearLayout(this@CaptureService)
                var removed = false
                fun finish(ch: Char?) {
                    GameLog.i("AskLetter", "kullanıcı cevabı: ${ch ?: "ATLA"}")
                    if (!removed) { removed = true; runCatching { wm.removeView(box) } }
                    if (cont.isActive) cont.resume(ch)
                }

                box.orientation = LinearLayout.VERTICAL
                GameLog.i("AskLetter", "'Bu harf hangisi?' penceresi açıldı: tahmin=${guess ?: "yok"} kalan=$remaining")
                box.setBackgroundColor(0xEE000000.toInt())
                box.setPadding(16, 16, 16, 16)

                box.addView(TextView(this@CaptureService).apply {
                    setTextColor(Color.WHITE); textSize = 14f
                    text = "Bu harf hangisi? (kalan: $remaining)\nHarf değilse 'Atla'ya bas." +
                        (if (guess != null) "\nTahmin: $guess (yeşil)" else "")
                })
                box.addView(ImageView(this@CaptureService).apply {
                    setImageBitmap(crop)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(0xFFDDDDDD.toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, (dm.heightPixels * 0.12f).toInt()
                    ).apply { topMargin = 8; bottomMargin = 8 }
                })
                for (chunk in TR_ALPHABET.chunked(6)) {
                    val r = LinearLayout(this@CaptureService).apply { orientation = LinearLayout.HORIZONTAL }
                    for (c in chunk) {
                        r.addView(smallBtn(c.toString()) { finish(c) }.also {
                            it.textSize = 16f
                            if (c == guess) it.setBackgroundColor(0xFF2E7D32.toInt())
                        })
                    }
                    box.addView(r)
                }
                val skipRow = LinearLayout(this@CaptureService).apply { orientation = LinearLayout.HORIZONTAL }
                skipRow.addView(smallBtn("Atla (bilmiyorum)") { finish(null) })
                box.addView(skipRow)

                val lp = WindowManager.LayoutParams(
                    (dm.widthPixels * 0.92f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = (dm.heightPixels * 0.06f).toInt()
                }
                wm.addView(box, lp)
                cont.invokeOnCancellation { box.post { finish(null) } }
            }
        }

    private suspend fun runSingleAnalyze(
        cap: ScreenCapturer,
        gen: Int
    ): Pair<ScreenCapturer.CapturedFrame, Analysis> {
        val captured = cap.captureStable("analiz", setOverlayVisible = ::setOverlayVisible)
        try {
            val secondary = if (!captured.stable || captured.scoreDiff > 0.01) captured.previous else null
            controller.setNextFrameContext(
                secondaryBmp = secondary,
                stabilityRetries = (captured.attempts - 1).coerceAtLeast(0),
                frameStable = captured.stable
            )
            val a = withTimeoutOrNull(300_000) {
                withContext(Dispatchers.Default) {
                    controller.analyze(captured.primary, { c, g, n -> askLetter(c, g, n) }) { msg ->
                        if (progressGen == gen) overlay?.postStatus(msg) { progressGen == gen }
                    }
                }
            } ?: error("Analiz zaman aşımına uğradı.")
            return captured to a
        } catch (e: Throwable) {
            captured.previous?.let { prev -> if (prev !== captured.primary) runCatching { prev.recycle() } }
            runCatching { captured.primary.recycle() }
            throw e
        }
    }

    private fun cancelActiveOp(reason: String) {
        val job = activeOpJob
        val wasBusy = busy || job?.isActive == true
        progressGen++
        activeOpJob = null
        busy = false
        if (job != null && job.isActive) {
            job.cancel(CancellationException(reason))
        }
        if (wasBusy) {
            GameLog.i("Service", "aktif işlem iptal edildi: $reason")
        }
    }

    private fun checkActiveGen(gen: Int, msg: String) {
        if (progressGen != gen) throw CancellationException(msg)
    }

    private fun analyze() {
        if (busy) { GameLog.w("Analyze", "ANALİZ isteği yok sayıldı: başka işlem sürüyor"); return }
        overlay?.setCollapsed(false)
        busy = true; overlay?.setStatus("Ekran yakalanıyor…")
        val gen = ++progressGen
        lateinit var job: Job
        job = scope.launch {
            val tStart = System.currentTimeMillis()
            GameLog.section("ANALİZ (Analiz tuşu)")
            var frame: ScreenCapturer.CapturedFrame? = null
            try {
                val cap = capturer ?: error("ScreenCapturer başlatılmamış")
                val (captured, a) = try {
                    runSingleAnalyze(cap, gen)
                } catch (e: BoardReadException) {
                    if (e.reason == BoardReadReason.RACK_ON_BOARD || progressGen != gen) throw e
                    GameLog.w("Analyze", "geçici okuma kesintisi reason=${e.reason} → 700ms sonra otomatik tekrar")
                    overlay?.setStatus("Bildirim/animasyon bekleniyor, tekrar deneniyor…")
                    delay(700)
                    checkActiveGen(gen, "Analiz iptal edildi")
                    runSingleAnalyze(cap, gen)
                }
                checkActiveGen(gen, "Analiz iptal edildi")
                frame = captured
                progressGen++
                show(a)
                GameLog.i("Analyze", "ANALİZ bitti, toplam süre=${System.currentTimeMillis() - tStart}ms")
            } catch (e: CancellationException) {
                if (progressGen == gen) progressGen++
                throw e
            } catch (e: BoardReadException) {
                if (progressGen == gen) progressGen++
                GameLog.w("Analyze", "analiz tamamlanamadı reason=${e.reason}: ${e.message}")
                when (e.reason) {
                    BoardReadReason.RACK_EMPTY -> GameLog.event("rack_empty", mapOf("msg" to (e.message ?: "")))
                    BoardReadReason.RACK_ON_BOARD -> GameLog.event("rack_on_board", mapOf("msg" to (e.message ?: "")))
                    else -> Unit
                }
                overlay?.setStatus(e.message ?: "Izgara okunamadı.")
            } catch (e: Throwable) {
                if (progressGen == gen) progressGen++
                android.util.Log.e("CrossUp", "analyze", e)
                GameLog.e("Analyze", "ANALİZ HATASI", e)
                overlay?.setStatus("Hata: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                AnalysisTrace.clear()
                controller.setNextFrameContext(null, 0, true)
                frame?.previous?.let { prev ->
                    if (prev !== frame.primary) runCatching { prev.recycle() }
                }
                if (activeOpJob === job) activeOpJob = null
                busy = false
                refreshOverlayUi()
            }
        }
        activeOpJob = job
    }

    private enum class ModalDismissOutcome { DISMISSED, NEW_EMPTY_BOARD, TIMED_OUT }

    private suspend fun probeModalDismissalOnce(gridParser: GridParser): ModalProbeState {
        val peek = capturer?.latestBitmap() ?: return ModalProbeState.MODAL_VISIBLE
        return withContext(Dispatchers.Default) {
            try {
                val pxSrc = BitmapPixelSource(peek)
                if (gridParser.detectModalOverlay(pxSrc) || gridParser.isTopRimDimmed(pxSrc)) {
                    return@withContext ModalProbeState.MODAL_VISIBLE
                }
                val board = gridParser.parse(pxSrc, includeOrangeAsFilled = true)
                val validBoard = board != null && board.rows >= 6 && board.cols >= 5 && board.slots.size >= 6
                if (!validBoard) {
                    // Karartma şeridi ve açılır kart kaybolduğuna göre alt satırları kapatan kendi panelimizdir;
                    // temiz capture("ogren") tetiklenip overlay gizlenerek tahta okunabilir.
                    return@withContext ModalProbeState.BOARD_READY
                }
                val emptyCells = board!!.cellsOf(CellKind.EMPTY).size
                val filledCells = board.cellsOf(CellKind.FILLED).size
                LearnModalWatchPolicy.classifyGridProbe(
                    parseSucceeded = true,
                    emptyCells = emptyCells,
                    totalPlayCells = emptyCells + filledCells
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                ModalProbeState.MODAL_VISIBLE
            } finally {
                runCatching { peek.recycle() }
            }
        }
    }

    private suspend fun waitForModalDismissal(gen: Int): Pair<ModalDismissOutcome, Int> {
        val gridParser = GridParser()
        val state = LearnModalWatchState()
        val t0 = System.currentTimeMillis()
        var lastStatusAt = 0L
        while (true) {
            checkActiveGen(gen, "Öğren iptal edildi")
            val probe = probeModalDismissalOnce(gridParser)
            val elapsedMs = System.currentTimeMillis() - t0
            when (state.onProbe(probe, elapsedMs)) {
                ModalWatchAction.TRIGGER_LEARN -> {
                    delay(LearnModalWatchPolicy.SETTLE_DELAY_MS)
                    return ModalDismissOutcome.DISMISSED to state.polls
                }
                ModalWatchAction.ABORT_NEW_MATCH -> return ModalDismissOutcome.NEW_EMPTY_BOARD to state.polls
                ModalWatchAction.TIMED_OUT -> return ModalDismissOutcome.TIMED_OUT to state.polls
                ModalWatchAction.CONTINUE_WAITING -> {
                    if (progressGen == gen && (lastStatusAt == 0L || elapsedMs - lastStatusAt >= 1500L)) {
                        lastStatusAt = elapsedMs
                        val sec = (elapsedMs / 1000L).toInt()
                        overlay?.setStatus("Rövanş/açılır pencere algılandı — kapanınca Öğren otomatik devam edecek (${sec}s)")
                    }
                    delay(LearnModalWatchPolicy.POLL_INTERVAL_MS)
                }
            }
        }
    }

    private suspend fun runLearnWithModalRetry(
        ask: AskLetter?,
        gen: Int
    ): LearnResult {
        var captureCycles = 0
        var totalPolls = 0
        while (true) {
            checkActiveGen(gen, "Öğren iptal edildi")
            val bmp = capture("ogren")
            try {
                val res = withTimeoutOrNull(300_000) {
                    withContext(Dispatchers.Default) {
                        controller.learn(bmp, ask) { msg ->
                            if (progressGen == gen) overlay?.postStatus(msg) { progressGen == gen }
                        }
                    }
                } ?: error("Zaman aşımı.")
                checkActiveGen(gen, "Öğren iptal edildi")
                if (captureCycles > 0) {
                    val recoveredWords = res.fullSlots > 0 || res.queued > 0
                    val summary = if (recoveredWords) {
                        "açılır pencere kapandı, Öğren otomatik devam etti (döngü=$captureCycles, yoklama=$totalPolls)"
                    } else {
                        "açılır pencere sonrası yeni/boş tahta algılandı — öğrenme atlandı (döngü=$captureCycles, yoklama=$totalPolls)"
                    }
                    GameLog.i("Learn", summary)
                    GameLog.event(
                        "learn_modal_retry",
                        mapOf(
                            "outcome" to if (recoveredWords) "recovered" else "new_empty_board",
                            "cycles" to captureCycles,
                            "polls" to totalPolls,
                            "recovered" to recoveredWords
                        )
                    )
                }
                return res
            } catch (e: BoardReadException) {
                checkActiveGen(gen, "Öğren iptal edildi")
                if (e.reason != BoardReadReason.GRID_PARTIAL || captureCycles >= LearnModalWatchPolicy.MAX_CAPTURE_CYCLES) {
                    if (captureCycles > 0 && e.reason == BoardReadReason.GRID_PARTIAL) {
                        GameLog.event(
                            "learn_modal_retry",
                            mapOf("outcome" to "max_cycles", "cycles" to captureCycles, "polls" to totalPolls, "recovered" to false)
                        )
                    }
                    throw e
                }
                captureCycles++
                waitingForLearnModal = true
                GameLog.i("Learn", "açılır pencere algılandı — overlay gizlenmeden pasif izleme başladı (döngü=$captureCycles)")
                val (outcome, polls) = try {
                    waitForModalDismissal(gen)
                } finally {
                    waitingForLearnModal = false
                }
                totalPolls += polls
                when (outcome) {
                    ModalDismissOutcome.DISMISSED ->
                        GameLog.i("Learn", "açılır pencere kapandı (yoklama=$polls) — Öğren yeniden çalıştırılıyor")
                    ModalDismissOutcome.NEW_EMPTY_BOARD -> {
                        GameLog.i("Learn", "rövanş kabul edildi / yeni boş tahta algılandı — Öğren otomatik sonlandırıldı")
                        GameLog.event(
                            "learn_modal_retry",
                            mapOf("outcome" to "new_empty_board", "cycles" to captureCycles, "polls" to totalPolls, "recovered" to false)
                        )
                        return LearnResult(0, 0, 0, ClueDb.get(applicationContext).peekSize())
                    }
                    ModalDismissOutcome.TIMED_OUT -> {
                        GameLog.event(
                            "learn_modal_retry",
                            mapOf("outcome" to "timeout", "cycles" to captureCycles, "polls" to totalPolls, "recovered" to false)
                        )
                        throw e
                    }
                }
            }
        }
    }

    /** Sadece öğrenme: ekrandaki dolu yuvaları veritabanına kaydeder. */
    private fun learn() {
        if (busy) {
            if (waitingForLearnModal) {
                GameLog.i("Learn", "ÖĞREN zaten pencere kapanmasını bekliyor — yinelenen dokunuş atlandı")
                overlay?.setStatus("Öğren beklemede — pencere kapanınca otomatik devam edecek…")
            } else {
                GameLog.w("Learn", "ÖĞREN isteği yok sayıldı: başka işlem sürüyor")
            }
            return
        }
        busy = true; overlay?.setStatus("Ekran yakalanıyor…")
        val gen = ++progressGen
        lateinit var job: Job
        job = scope.launch {
            GameLog.section("ÖĞREN (tuş)")
            try {
                val r = runLearnWithModalRetry({ c, g, n -> askLetter(c, g, n) }, gen)
                progressGen++
                markers.clear()
                if (r.confirmMode) {
                    val n = r.queued + r.unsolved
                    overlay?.setStatus(
                        if (n == 0) {
                            "Öğren: yeni kelime yok (hepsi zaten kayıtlı).\n" +
                                (if (r.unreadCells > 0) "Okunamayan hücre: ${r.unreadCells} (tekrar bas)\n" else "") +
                                "Kayıtlı toplam: ${r.total}"
                        } else {
                            "Onay bekleyen: ${r.queued} kelime" +
                                (if (r.unsolved > 0) ", ${r.unsolved} çözülmemiş yuva" else "") + "\n" +
                                (if (r.unreadCells > 0) "Okunamayan hücre: ${r.unreadCells} (tekrar bas)\n" else "") +
                                "Onay ekranı açılıyor…"
                        }
                    )
                    refreshOverlayUi()
                    if (n > 0) openReview(sessionId = r.sessionId, fromLearn = true)
                } else {
                    overlay?.setStatus(
                        "Öğrenme bitti.\n" +
                            "Dolu yuva: ${r.fullSlots} → yeni kelime: ${r.added}\n" +
                            (if (r.unreadCells > 0) "Okunamayan hücre: ${r.unreadCells} (tekrar bas)\n" else "") +
                            "Kayıtlı toplam: ${r.total}"
                    )
                }
            } catch (e: CancellationException) {
                if (progressGen == gen) progressGen++
                throw e
            } catch (e: BoardReadException) {
                if (progressGen == gen) progressGen++
                if (e.reason == BoardReadReason.GRID_NOT_FOUND) {
                    GameLog.w("Learn", "ÖĞREN: ızgara görünmüyor")
                    overlay?.setStatus("Izgara görünmüyor — Maç Özeti ekranını açıp Öğren'e bas.")
                } else {
                    GameLog.w("Learn", "ÖĞREN okunamadı (${e.reason}): ${e.message}")
                    overlay?.setStatus(e.message ?: "Izgara okunamadı")
                }
            } catch (e: Throwable) {
                if (progressGen == gen) progressGen++
                android.util.Log.e("CrossUp", "learn", e)
                GameLog.e("Learn", "ÖĞREN HATASI", e)
                overlay?.setStatus("Hata: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                if (activeOpJob === job) activeOpJob = null
                busy = false
                cloudPush()
                refreshOverlayUi()
            }
        }
        activeOpJob = job
    }

    /** Sonucu göster: ekranda koyulacak harfler işaretlenir, panelde plan ve nedenler yazar. */
    private fun show(a: Analysis) {
        markers.set(a)
        refreshNotes()
        if (a.noteWarn.isNotEmpty()) {
            Toast.makeText(this, a.noteWarn, Toast.LENGTH_LONG).show()
        }
        val p = a.plan
        val moves = when {
            p.swap.isNotEmpty() -> "HARF DEĞİŞTİR: " + p.swap.joinToString(" ")
            p.pass -> "PAS"
            else -> p.placements.joinToString("   ") { "${it.letter} → (${it.cell.r + 1},${it.cell.c + 1})" }
        }
        val sb = StringBuilder()
        sb.append("Raf: ").append(a.rack.joinToString("")).append("\n").append(moves)
        if (p.lines.isNotEmpty()) sb.append("\n").append(p.lines.joinToString("\n"))
        if (a.note.isNotEmpty()) sb.append("\n").append(a.note)
        overlay?.setHudBadge(a.hudBadge)
        overlay?.setStatus(sb.toString())
        GameLog.i("Show", "KULLANICIYA GÖSTERİLEN:\n" + sb.toString())
        for (pl in p.placements) {
            val r = a.board.cellRects[pl.cell.r][pl.cell.c]
            GameLog.d("Show", "işaret: ${pl.letter} → hücre(${pl.cell.r + 1},${pl.cell.c + 1}) piksel=[${r.x0},${r.y0}-${r.x1},${r.y1}] olasılık=${GameLog.f(pl.p)}")
        }
    }

    private fun refreshNotes() {
        markers.notes = controller.notes.snapshot()
        markers.solved = controller.solvedNotes.snapshot()
        markers.invalidate()
    }

    private fun enterNoteMode() {
        if (busy) { GameLog.w("Notes", "NOT isteği yok sayıldı: başka işlem sürüyor"); return }
        busy = true; overlay?.setStatus("Tahta okunuyor…")
        scope.launch {
            GameLog.section("NOT MODU AÇILIYOR (tuş)")
            try {
                val bmp = capture("not")
                val fallback = noteOverlay?.board ?: markers.board
                val b = withContext(Dispatchers.Default) {
                    try {
                        controller.readGrid(bmp)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        if (fallback == null) throw e
                        GameLog.w("Notes", "tahta yeniden okunamadı (${e.message}), son bilinen ızgara kullanılıyor")
                        fallback
                    }
                }
                noteOverlay?.enter(b)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.e("CrossUp", "enterNoteMode", e)
                GameLog.e("Notes", "NOT MODU HATASI", e)
                overlay?.setStatus("Hata: ${e.message ?: e.javaClass.simpleName}")
            } finally { busy = false }
        }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("cap", getString(R.string.notif_channel_capture), NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, "cap").setContentTitle(getString(R.string.notif_capture_title))
            .setSmallIcon(R.drawable.ic_notif_crossup).build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        GameLog.w("Service", "uygulama son uygulamalardan kaydırıldı (onTaskRemoved) | ${GameLog.mem()}")
        GameLog.flush()
        super.onTaskRemoved(rootIntent)
    }

    override fun onTrimMemory(level: Int) {
        @Suppress("DEPRECATION")
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            GameLog.w("Service", "bellek uyarısı onTrimMemory level=$level | ${GameLog.mem()}")
            GameLog.flush()
        }
        super.onTrimMemory(level)
    }

    override fun onDestroy() {
        GameLog.section("SERVİS KAPANIYOR")
        cancelActiveOp("servis kapanıyor")
        if (::controller.isInitialized) controller.onServiceStopping()
        _isRunning.value = false
        scope.cancel()
        notifyStartup(STARTUP_ABORTED)
        noteOverlay?.destroy(); noteOverlay = null
        overlay?.detach(); overlay = null
        if (::wm.isInitialized && ::markers.isInitialized) {
            runCatching { wm.removeView(markers) }
        }
        capturer?.release(); capturer = null
        GameLog.i("Service", "servis kapandı")
        GameLog.flush()
        super.onDestroy()
    }
}
