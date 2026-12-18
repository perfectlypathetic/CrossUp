package com.example.crossup.game

import android.content.Context
import android.graphics.Bitmap
import com.example.crossup.CrossUpApp
import com.example.crossup.GameLog
import com.example.crossup.ai.AskLetter
import com.example.crossup.ai.ClueDb
import com.example.crossup.ai.IconClassifier
import com.example.crossup.ai.LetterReader
import com.example.crossup.ai.LetterDb
import com.example.crossup.ai.PendingEntry
import com.example.crossup.ai.PendingStore
import com.example.crossup.ai.TdkMatcher
import com.example.crossup.logging.AnalysisTrace
import com.example.crossup.parser.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class GameController(
    ctx: Context,
    private val db: ClueDb = CrossUpApp.container(ctx).clueDb,
    private val letterDb: LetterDb = CrossUpApp.container(ctx).letterDb,
    private val pendingStore: PendingStore = CrossUpApp.container(ctx).pendingStore,
    private val tdk: TdkMatcher = CrossUpApp.container(ctx).createTdkMatcher(),
    private val iconClassifier: IconClassifier = CrossUpApp.container(ctx).iconClassifier
) {
    companion object {
        /**
         * TDK teşhisi. true = analiz notunda her ipucu için OCR'ın okuduğu yazı ve
         * sözlüğün neden çözdüğü / çözemediği görünür. Sorun çözülünce false yap.
         */
        const val DEBUG_TDK = false

        /** Notla uyuşan adayların ağırlığı bununla çarpılır (kullanıcının tahmini = güçlü ipucu, kesin değil). */
        const val NOTE_BOOST = 3.0
    }

    private val parser = GridParser()
    private val letters = LetterReader(ctx)
    private val appCtx: Context = ctx.applicationContext
    val turns = TurnTracker()
    private val scoreTracker = ScoreTracker()
    private val noteManager = BoardNoteManager()
    private val matchTurnAudits = ArrayList<TurnAuditEntry>()
    private val matchStrategySnapshots = ArrayList<TurnStrategySnapshot>()
    private var matchScoreDrifts = 0
    private var matchAnimGuards = 0
    private var matchAuditDone = false
    private var lastAuditedRackKey: String? = null
    private var lastProjectedFinalScore: Pair<Int, Int>? = null
    private var lastProjectedBoardLetters: Map<CellPos, Char> = emptyMap()

    /** Kullanıcının kalem notları (tahmin harfleri). */
    val notes: NoteBook get() = noteManager.notes
    /** Analizin kendi çözdüğü/tahmin ettiği harfler (ekranda yeşil görünür, kullanıcı silebilir). */
    val solvedNotes: NoteBook get() = noteManager.solvedNotes
    /** false ise notlar ekranda kalır ama analizde KULLANILMAZ. */
    var useNotes: Boolean
        get() = noteManager.useNotes
        set(value) { noteManager.useNotes = value }

    fun putUserNote(p: CellPos, ch: Char) = noteManager.putUserNote(p, ch)

    fun removeNoteOrSolved(p: CellPos) = noteManager.removeNoteOrSolved(p)

    fun clearAllNotes() = noteManager.clearAll()

    /** Okunmuş (tahtada duran) harf; bilinmiyorsa null. Not klavyesi kelime desenini göstermek için kullanır. */
    fun letterAt(p: CellPos): Char? = letterCache[p]

    init {
        GameLog.i(
            "Game",
            "GameController oluşturuldu: DEBUG_TDK=$DEBUG_TDK | önbellek kelime=${db.peekSize()} | " +
                "harf şablonu=${letterDb.peekSize()} | TDK yüklü=${tdk.ready}"
        )
    }

    private var signature = ""
    private val letterCache = HashMap<CellPos, Char>()
    /** Harfi GEVŞEK eşleşmeyle okunmuş (emin olunmayan) hücreler: bunlardan kelime öğrenilmez. */
    private val relaxedCells = HashSet<CellPos>()
    /** Oyun başında (ipuçları henüz silikleşmeden) yakalanan orijinal ipucu (ckey, bitmap) önbelleği: slotKey -> (ckey, clue). */
    private val gameClues = ConcurrentHashMap<String, Pair<String, Bitmap>>()
    /** Elle sıfırlama ("Yeni oyun") sonrasında Maç Özeti'nden Öğren basılırsa normal tahtadaki ipucu kırpmalarını korumak için yedek. */
    private var prevGameClues: Map<String, Pair<String, Bitmap>> = emptyMap()
    private var prevGameSlotKeys: Set<String> = emptySet()
    // NOT: Aşağıdaki üç önbellek yuva konumuna değil, İPUCU GÖRÜNTÜSÜNÜN parmak izine göre tutulur.
    // Izgara okuması bir an şaşsa / yeni oyun başlasa bile aynı ipucu bir daha sorulmaz / okunmaz.
    private val candCache = ConcurrentHashMap<String, List<Candidate>>()
    private val tdkPatternCache = ConcurrentHashMap<String, List<Candidate>>()

    @Volatile private var candCacheDbVersion: Long = -1L
    /** İpucu görüntüsünden okunan yazı (OCR). Sadece DOLU sonuçlar kalıcı tutulur. */
    private val ocrCache = ConcurrentHashMap<String, String>()
    /** OCR'ın yazı bulamadığı (resimli) ipuçları; sadece bu oyun için, yeni oyunda sıfırlanır. */
    private val ocrEmpty: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Resimli harf çıkarma ipuçlarından çıkarılan ek desenleri (`imgKey -> "MA_Tİ"`). */
    private val picAffixCache = ConcurrentHashMap<String, String>()
    private val picAffixFallbackCache = ConcurrentHashMap<String, String>()
    private val picSubClues: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val iconPredictCache = ConcurrentHashMap<String, Pair<List<Candidate>, String?>>()
    private val iconEventLogged: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Bu analizde TDK ile çözülen ipucu sayısı. */
    private var tdkHits = 0
    private var dbHits = 0
    private var iconHits = 0
    private val tdkCacheHits = AtomicInteger(0)
    /** Teşhis satırları (DEBUG_TDK açıkken). */
    private val tdkDebug = ArrayList<String>()
    private var lastSlotKeys: Set<String> = emptySet()
    private var canonicalBoard: ParsedBoard? = null
    private var runNo = 0
    private var matchSeq = 0
    private var son4BannerSeen = false
    private var autoEndgameRemaining: Int? = null
    private var prevBagAfterOppDraw: Int? = null
    private var prevTurnTimerSec: Int? = null
    private var prevTurnWallMs: Long? = null
    private val bagTracker = BagTracker()
    private var fairSplitEventSent = false
    private val matchTracker = MatchSessionTracker()

    @Volatile
    private var pendingFrameCtx: CaptureFrameContext? = null

    fun setNextFrameContext(secondaryBmp: Bitmap?, stabilityRetries: Int, frameStable: Boolean) {
        pendingFrameCtx = if (secondaryBmp == null && stabilityRetries == 0 && frameStable) {
            null
        } else {
            CaptureFrameContext(secondaryBmp, stabilityRetries, frameStable)
        }
    }

    fun addOppSwap(): String = scoreTracker.addOppSwap()

    fun scoreLabel(): String = scoreTracker.scoreLabel()

    fun phaseLabel(): String = when {
        turns.endgame -> turns.label
        autoEndgameRemaining != null -> "otomatik Son4 (kalan=$autoEndgameRemaining)"
        else -> "normal faz"
    }

    /** Elle skor düzeltme (rakibin yanlış harfleri gibi görünmeyen şeyler için). */
    fun adjustScore(me: Boolean, delta: Int): String = scoreTracker.adjustScore(me, delta)

    private fun flushMatchAudit(board: ParsedBoard? = canonicalBoard) {
        if (matchAuditDone || matchTurnAudits.isEmpty() || letterCache.isEmpty()) return
        matchAuditDone = true
        val cachedTruth = HashMap(letterCache).apply { putAll(lastProjectedBoardLetters) }
        AnalysisFrameHelper.logMatchAudit(matchSeq, matchTurnAudits, cachedTruth, matchScoreDrifts, matchAnimGuards)
        AnalysisFrameHelper.logMatchStrategyAudit(matchSeq, board, matchStrategySnapshots, cachedTruth)
    }

    /** Yeni oyun: önceki yarım maçı kaydeder, skorları ve tur sırasını sıfırlar. */
    fun resetGame(): String {
        GameLog.section("YENİ OYUN (elle sıfırlama)")
        GameLog.i("Game", "sıfırlanmadan önce: ${scoreLabel()} | ${phaseLabel()}")
        flushMatchAudit()
        val proj = lastProjectedFinalScore
        if (proj != null) {
            GameLog.i("Game", "son hamle projeksiyonuyla maç tamamlandı sayıldı: ${proj.first}-${proj.second}")
            matchTracker.maybeRecord(appCtx, proj.first, proj.second, complete = true)
        } else {
            matchTracker.maybeRecord(appCtx, scoreTracker.myScore, scoreTracker.oppScore, complete = false)
        }
        lastProjectedFinalScore = null
        lastProjectedBoardLetters = emptyMap()
        son4BannerSeen = false
        autoEndgameRemaining = null
        prevBagAfterOppDraw = null
        prevTurnTimerSec = null
        prevTurnWallMs = null
        bagTracker.reset()
        fairSplitEventSent = false
        tdkPatternCache.clear()
        scoreTracker.reset()
        turns.reset()
        noteManager.reset()
        if (gameClues.isNotEmpty()) {
            prevGameClues = HashMap(gameClues)
            prevGameSlotKeys = HashSet(lastSlotKeys)
        }
        gameClues.clear()
        signature = ""
        lastSlotKeys = emptySet()
        canonicalBoard = null
        letterCache.clear(); relaxedCells.clear(); ocrEmpty.clear()
        picAffixCache.clear(); picAffixFallbackCache.clear(); picSubClues.clear()
        iconPredictCache.clear(); iconEventLogged.clear()
        matchTracker.reset()
        matchTurnAudits.clear()
        matchStrategySnapshots.clear()
        matchScoreDrifts = 0
        matchAnimGuards = 0
        matchAuditDone = false
        lastAuditedRackKey = null
        matchSeq = 0
        AnalysisTrace.resetMatch()
        return "Sıfırlandı. " + scoreLabel()
    }

    /** Servis kapanırken yarım kalan aktif maç varsa kaydeder ve oturum özetini loglar. */
    fun onServiceStopping() {
        flushMatchAudit()
        val proj = lastProjectedFinalScore
        if (proj != null) {
            GameLog.i("Game", "son hamle projeksiyonuyla maç tamamlandı sayıldı: ${proj.first}-${proj.second}")
            matchTracker.maybeRecord(appCtx, proj.first, proj.second, complete = true)
        } else {
            matchTracker.maybeRecord(appCtx, scoreTracker.myScore, scoreTracker.oppScore, complete = false)
        }
        lastProjectedFinalScore = null
        lastProjectedBoardLetters = emptyMap()
        GameLog.logSessionSummary()
        AnalysisTrace.resetMatch()
    }

    private fun computeProjectedFinalScore(
        board: ParsedBoard,
        known: Map<CellPos, Char>,
        emptyCount: Int,
        plan: Plan
    ): Pair<Int, Int>? {
        if (emptyCount !in 1..6 || plan.placements.size != emptyCount) return null
        if (plan.placements.any { it.p < 0.90 }) return null
        val placed = plan.placements.map { it.cell }.toSet()
        var pts = placed.size
        for (slot in board.slots) {
            val hadEmpty = slot.cells.any { it !in known }
            val allFilledNow = slot.cells.all { it in known || it in placed }
            if (hadEmpty && allFilledNow) {
                pts += slot.cells.count { it in placed } * (FINISH_LETTER_POINTS - 1)
            }
        }
        if (placed.size >= 6) pts += BONUS_6_LETTERS else if (placed.size == 5) pts += BONUS_5_LETTERS
        return (scoreTracker.myScore + pts) to scoreTracker.oppScore
    }

    private fun slotKey(s: WordSlot) = "${s.dir}${s.clueCell.r},${s.clueCell.c}:${s.length}"

    /** Tahtayı okumadan önce hafif renk sapmalarını normalize eder. Filtre kontrolü başlatma sırasında yapılır. */
    private fun prep(bmp: Bitmap): Bitmap = bmp.normalizeTint()

    private fun parseBoard(bmp: Bitmap, includeOrangeAsFilled: Boolean = false): ParsedBoard {
        val t0 = System.currentTimeMillis()
        val pxSrc = BitmapPixelSource(bmp)
        val board = parser.parse(pxSrc, includeOrangeAsFilled) ?: handleMissingBoard(bmp, pxSrc)
        if (board.rows < 6 || board.cols < 5 || board.slots.size < 6) {
            GameLog.w("Game", "ızgara eksik/bozuk okundu (${board.rows}x${board.cols}, ${board.slots.size} yuva) — ekranda pencere/animasyon olabilir")
            throw BoardReadException(
                BoardReadReason.GRID_PARTIAL,
                "Izgara tam okunamadı (${board.rows}x${board.cols}, ${board.slots.size} yuva). Ekrandaki pencere kapanınca tekrar dene."
            )
        }
        GameLog.i("Game", "ızgara ${System.currentTimeMillis() - t0}ms'de okundu: ${board.rows}x${board.cols}, ${board.slots.size} yuva")
        return board
    }

    private fun handleMissingBoard(bmp: Bitmap, pxSrc: BitmapPixelSource): Nothing {
        if (parser.detectModalOverlay(pxSrc)) {
            GameLog.i("Game", "açılır pencere/diyalog algılandı (rövanş/bildirim, ekran ${bmp.width}x${bmp.height})")
            GameLog.event("modal_overlay_detected", mapOf("w" to bmp.width, "h" to bmp.height))
            throw BoardReadException(
                BoardReadReason.GRID_PARTIAL,
                "Ekranda açılır pencere (rövanş/diyalog) var — kapatıp tekrar dene."
            )
        }
        GameLog.w("Game", "IZGARA BULUNAMADI (ekran ${bmp.width}x${bmp.height}) - oyun ekranı açık mı?")
        throw BoardReadException(BoardReadReason.GRID_NOT_FOUND, "Izgara bulunamadı (oyun ekranı açık mı?)")
    }

    private fun parseWithRawFallback(rawBmp: Bitmap, includeOrangeAsFilled: Boolean = false): Pair<Bitmap, ParsedBoard> {
        val tinted = prep(rawBmp)
        return try {
            tinted to parseBoard(tinted, includeOrangeAsFilled)
        } catch (e: BoardReadException) {
            if (e.reason == BoardReadReason.GRID_NOT_FOUND && tinted !== rawBmp) {
                GameLog.w("Game", "tint sonrası ızgara bulunamadı → ham görüntüyle yeniden deneniyor")
                rawBmp to parseBoard(rawBmp, includeOrangeAsFilled)
            } else {
                throw e
            }
        }
    }

    private fun mergeWithCanonical(can: ParsedBoard, cur: ParsedBoard): ParsedBoard =
        AnalysisFrameHelper.mergeWithCanonical(can, cur)

    /** Yeni oyun mu? İpucu hücrelerinin düzeni veya ipucu içerikleri değiştiyse her şeyi sıfırla. */
    private fun syncSignature(bmp: Bitmap, board: ParsedBoard): ParsedBoard {
        val keys: Set<String> = board.slots.map { slotKey(it) }.toSet()
        val sig = board.slots.joinToString("|") { slotKey(it) }
        var clueSame = 0
        var clueDiff = 0
        if (gameClues.isNotEmpty()) {
            for (s in board.slots) {
                val prev = gameClues[slotKey(s)] ?: continue
                val ck = db.key(bmp.crop(s.clueRect))
                if (ck == "BLANK" || ck.length < 258 || ck[256] != '@') continue
                if (ClueDb.sameKey(prev.first, ck)) clueSame++ else clueDiff++
            }
        }
        val pf = scoreTracker.prevFilled
        val sameBoardGrowing = sig == signature && pf != null &&
            board.cellsOf(CellKind.FILLED).size >= pf.size
        val cluesChanged = !sameBoardGrowing && clueSame < 2 && clueDiff >= 2
        if (sig != signature || cluesChanged) {
            val denom = maxOf(1, maxOf(keys.size, lastSlotKeys.size))
            val overlap = keys.intersect(lastSlotKeys).size.toDouble() / denom
            val newGame = cluesChanged || (!(clueSame >= 2 && clueDiff == 0) && signature.isNotEmpty() && overlap < 0.5)
            val can = canonicalBoard
            if (newGame && can != null && signature.isNotEmpty() && board.cols == can.cols && board.rows < can.rows && board.slots.isNotEmpty()) {
                // Üstten/alttan gelen bildirim ("+12 Tüm harfleri koydu" vb.) ilk/son satırı kapatıp
                // ızgarayı 1..2 satır eksik ve kaymış okutabilir; aynı oyunsa durumu sıfırlama!
                var bestShift = 0
                var bestShiftOverlap = 0.0
                for (dr in 1..(can.rows - board.rows)) {
                    val shifted = board.slots.map { "${it.dir}${it.clueCell.r + dr},${it.clueCell.c}:${it.length}" }.toSet()
                    val ov = shifted.intersect(lastSlotKeys).size.toDouble() / shifted.size
                    if (ov > bestShiftOverlap) { bestShiftOverlap = ov; bestShift = dr }
                }
                if (bestShiftOverlap >= 0.6) {
                    GameLog.w("Game", "ızgara eksik/kaymış okundu (${board.rows}x${board.cols} vs ${can.rows}x${can.cols}, kayma=+$bestShift örtüşme=${GameLog.f(bestShiftOverlap)}) — bildirim/pencere üst satırı kapatmış olabilir, oyun durumu korundu")
                    throw BoardReadException(
                        BoardReadReason.GRID_PARTIAL,
                        "Izgara eksik okundu (${board.rows}x${board.cols}). Ekrandaki bildirim kapanınca tekrar dene."
                    )
                }
            }
            if (!newGame && can != null && board.rows == can.rows && board.cols == can.cols && !keys.containsAll(lastSlotKeys)) {
                val missing = lastSlotKeys - keys
                GameLog.i("Game", "ızgara geçici okuma farkı (yuva=${keys.size}→${can.slots.size} korundu, eksik=${missing.joinToString(" ")}) → harf önbelleği korundu")
                return mergeWithCanonical(can, board)
            }
            val addedSlots = if (lastSlotKeys.isEmpty()) emptySet() else keys - lastSlotKeys
            val removedSlots = if (lastSlotKeys.isEmpty()) emptySet() else lastSlotKeys - keys
            GameLog.i("Game", "ızgara imzası değişti: yuva=${keys.size} önceki yuva=${lastSlotKeys.size} örtüşme=${GameLog.f(overlap)} ipucu(aynı=$clueSame,farklı=$clueDiff) → ${if (signature.isEmpty()) "ilk okuma" else if (newGame) "YENİ OYUN algılandı: skor/tur/rakip eli sıfırlandı" else "aynı oyun (okuma farkı), harf önbelleği temizlendi"}" +
                (if (addedSlots.isNotEmpty()) "\n  eklenen yuvalar: ${addedSlots.joinToString(" ")}" else "") +
                (if (removedSlots.isNotEmpty()) "\n  çıkan yuvalar: ${removedSlots.joinToString(" ")}" else ""))
            // Harfler konuma bağlı olduğu için yeni düzende sıfırlanır. İpucu önbellekleri
            // (görüntüye bağlı) silinmez; sadece "yazı yok" listesi temizlenir.
            val wasInitial = signature.isEmpty()
            signature = sig; lastSlotKeys = keys; canonicalBoard = board
            if (newGame) {
                flushMatchAudit()
                val proj = lastProjectedFinalScore
                if (proj != null) {
                    GameLog.i("Game", "yeni tahta öncesi son hamle projeksiyonu kaydedildi: ${proj.first}-${proj.second}")
                    matchTracker.maybeRecord(appCtx, proj.first, proj.second, complete = true)
                } else {
                    matchTracker.maybeRecord(
                        appCtx,
                        scoreTracker.myScore,
                        scoreTracker.oppScore,
                        complete = (pf?.size ?: 0) >= 28
                    )
                }
                lastProjectedFinalScore = null
                lastProjectedBoardLetters = emptyMap()
            }
            letterCache.clear(); relaxedCells.clear(); ocrEmpty.clear()
            picAffixCache.clear(); picAffixFallbackCache.clear(); picSubClues.clear()
            iconPredictCache.clear(); iconEventLogged.clear()
            if (newGame) {
                son4BannerSeen = false
                autoEndgameRemaining = null
                prevBagAfterOppDraw = null
                prevTurnTimerSec = null
                prevTurnWallMs = null
                bagTracker.reset()
                fairSplitEventSent = false
                tdkPatternCache.clear()
                turns.reset()
                scoreTracker.reset()
                noteManager.reset()
                gameClues.clear()
                matchTracker.reset()
                matchTurnAudits.clear()
                matchStrategySnapshots.clear()
                matchScoreDrifts = 0
                matchAnimGuards = 0
                matchAuditDone = false
                lastAuditedRackKey = null
                matchSeq = AnalysisTrace.allocateNextMatchNo()
                AnalysisTrace.attachMatchToCurrentRun(matchSeq)
            } else if (wasInitial && matchSeq == 0) {
                matchSeq = AnalysisTrace.allocateNextMatchNo()
                AnalysisTrace.attachMatchToCurrentRun(matchSeq)
            }
        }
        return board
    }

    /** Oyun başındaki (silikleşmemiş) ipucu görüntülerini ve parmak izlerini yuva bazında bir kez saklar. */
    private fun captureClues(bmp: Bitmap, board: ParsedBoard) {
        if (gameClues.isEmpty() && prevGameClues.isNotEmpty()) {
            val keys = board.slots.map { slotKey(it) }.toSet()
            if (keys == prevGameSlotKeys) {
                var same = 0
                for (s in board.slots) {
                    val prev = prevGameClues[slotKey(s)] ?: continue
                    val ck = db.key(bmp.crop(s.clueRect))
                    if (ck == "BLANK" || ck.length < 258 || ck[256] != '@') continue
                    if (ClueDb.sameKey(prev.first, ck)) same++
                }
                if (same >= 2) {
                    gameClues.putAll(prevGameClues)
                    GameLog.i("Clue", "önceki oyunun orijinal ipuçları geri yüklendi (${gameClues.size} yuva, eşleşen=$same)")
                    return
                }
            }
        }
        var added = 0
        for (s in board.slots) {
            val sk = slotKey(s)
            if (gameClues.containsKey(sk)) continue
            val belowClue = CellPos(s.clueCell.r + 1, s.clueCell.c)
            if (belowClue in board.oppLiveCells) continue
            val clue = bmp.crop(s.clueRect)
            val ck = db.key(clue)
            if (ck != "BLANK" && ck.length >= 258 && ck[256] == '@') {
                gameClues[sk] = ck to clue
                added++
            }
        }
        if (added > 0) GameLog.d("Clue", "ipucu görüntüsü yakalandı: +$added (toplam=${gameClues.size}/${board.slots.size})")
    }

    /** Yuva için oyun başında yakalanan orijinal ipucunu döndürür; yoksa güncel görüntüden okur. */
    private fun clueFor(bmp: Bitmap, s: WordSlot): Pair<String, Bitmap> {
        gameClues[slotKey(s)]?.let { return it }
        val clue = bmp.crop(s.clueRect)
        return db.key(clue) to clue
    }

    /** İpucu görüntüsündeki yazıyı bir kez OCR ile okur ve önbellekler. */
    private suspend fun readClueText(imgKey: String, crop: Bitmap): String {
        ocrCache[imgKey]?.let { return it }
        if (imgKey in ocrEmpty) return ""
        val res = tdk.readClueDetailed(crop)
        if (res.text.isEmpty()) {
            ocrEmpty.add(imgKey)
            if (res.isPicSub) picSubClues.add(imgKey)
            if (res.picAffix.isNotEmpty()) picAffixCache[imgKey] = res.picAffix
            if (res.picAffixFallback.isNotEmpty()) picAffixFallbackCache[imgKey] = res.picAffixFallback
        } else {
            ocrCache[imgKey] = res.text
        }
        return res.text
    }

    /** Yazılı ipuçları için normalize edilmiş metin anahtarı, resimli ipuçları için görsel parmak izi döner. */
    private suspend fun resolveClueKey(imgKey: String, crop: Bitmap): String {
        val text = readClueText(imgKey, crop)
        return ClueDb.textKey(text) ?: imgKey
    }

    /**
     * NOT MODU için: sadece ızgarayı okur (harf okumaz, analiz yapmaz).
     * Oyunda dolmuş hücrelerin eski notlarını siler.
     */
    fun readGrid(rawBmp: Bitmap): ParsedBoard {
        GameLog.section("IZGARA OKU (not modu)")
        val bmp = prep(rawBmp)
        val board = syncSignature(bmp, parseBoard(bmp))
        captureClues(bmp, board)
        val removed = noteManager.prune(board)
        GameLog.i("Notes", "ızgara okundu: ${board.rows}x${board.cols}, not=${notes.size} (oyunda dolduğu için silinen=$removed)")
        return board
    }

    /**
     * Kullanıcı notlarını adaylara katar:
     *  - Veritabanından (ClueDb) gelen adaylar varsa ve notla çelişiyorsa:
     *    - Kullanıcı yuvayı tam doldurduysa ve (1-2 harfliyse veya TDK sözlüğünde geçerliyse)
     *      aynı ipucunun farklı bir bulmacadaki başka bir cevabı olabilir ya da DB hatalı
     *      eşleşmiş olabilir: not korunur ve kullanıcının kelimesi tek aday yapılır.
     *    - Aksi halde (kısmi tahmin veya sözlükte olmayan 3+ harfli kelime) kullanıcının o
     *      yuvadaki notları (başka tam geçerli kelimenin koruduğu hücreler hariç) silinir,
     *      DB korunur ve uyarı üretilir. Notla uyan DB adayları NOTE_BOOST ile güçlendirilir.
     *  - Veritabanında olmayan 3+ harfli yuvalarda tam yazılmış bir kelime TDK sözlüğünde yoksa
     *    kullanıcının o yuvadaki notları silinir ve uyarı üretilir.
     *  - Diğer durumlarda (TDK) uyanlar süzülüp güçlendirilir, hiç uyan yoksa ve kelime tam
     *    yazılmışsa (ve sözlükte varsa) kullanıcının kelimesi tek aday yapılır, kısmi notta ise
     *    çelişen sözlük adayları silinir.
     * Dönen çift: (analiz notu, uyarı metni).
     */
    private fun applyNotes(st: GameState, board: ParsedBoard): Pair<String, String> {
        noteManager.prune(board)
        noteManager.filterCandidatesByForbiddenAndRejected(st, board, AnalysisFrameHelper::candsText)
        val snap = notes.snapshot()
        if (snap.isEmpty()) return "" to ""
        if (!useNotes) {
            GameLog.i("Notes", "notlar var (${snap.size}) ama analizde KAPALI")
            return "Notların (${snap.size} harf) bu analizde kullanılmadı (kapalı)." to ""
        }
        fun fits(basePat: List<Char>, userPat: List<Char>, w: String): Boolean {
            val u = w.uppercase(TR)
            return u.length == userPat.size && userPat.indices.all {
                userPat[it] == '?' || (if (basePat[it] != '?') boardLetterFits(userPat[it], u[it]) else userPat[it] == u[it])
            }
        }
        // Başka bir yuvada geçerli ve tam yazılmış kelimenin hücreleri, kesişen kısmi/hatalı bir
        // yuva temizlenirken silinmez.
        val protectedCells = HashSet<CellPos>()
        for (s in board.slots) {
            if (st.emptyIn(s) == 0) continue
            val basePat = s.cells.map { st.known[it] ?: '?' }
            val userPat = s.cells.mapIndexed { i, p -> if (basePat[i] != '?') basePat[i] else (snap[p] ?: '?') }
            if (userPat == basePat || userPat.any { it == '?' }) continue
            val w = userPat.joinToString("")
            val valid = s.length < 3 || !tdk.ready || tdk.isWord(w)
            if (valid) for (p in s.cells) if (p in snap) protectedCells.add(p)
        }
        val liveSnap = HashMap(snap)
        fun clearSlotNotes(s: WordSlot): Boolean {
            var removed = false
            for (p in s.cells) {
                if (p in protectedCells) continue
                if (liveSnap.remove(p) != null) {
                    notes.remove(p)
                    removed = true
                }
            }
            return removed
        }
        var touched = 0; var boosted = 0; var added = 0; var cleared = 0
        var conflict = 0; var notInDict = 0
        val conflictNames = ArrayList<String>()
        val notInDictNames = ArrayList<String>()
        for (s in board.slots) {
            if (st.emptyIn(s) == 0) continue
            val basePat = s.cells.map { st.known[it] ?: '?' }
            val userPat = s.cells.mapIndexed { i, p -> if (basePat[i] != '?') basePat[i] else (liveSnap[p] ?: '?') }
            if (userPat == basePat) continue            // bu yuvada not yok
            touched++
            val cur = st.cands[s].orEmpty()
            val hasDb = cur.any { it.fromDb }
            val match = cur.filter { fits(basePat, userPat, it.word) }
            val complete = userPat.none { it == '?' }
            val w = if (complete) userPat.joinToString("") else ""
            val dictBad = complete && s.length >= 3 && tdk.ready && !tdk.isWord(w)
            if (hasDb && match.isNotEmpty()) {
                val mult = if (complete) NOTE_BOOST else 1.0
                st.cands[s] = match.map { Candidate(it.word, it.weight * mult, it.fromDb, fromNote = complete || it.fromNote) }
                boosted++
                GameLog.i("Notes", "${slotName(s)} notla uyan ${match.size}/${cur.size} DB adayı seçildi (desen=${userPat.joinToString("")})")
            } else if (dictBad) {
                val clearedAny = clearSlotNotes(s)
                if (clearedAny) {
                    notInDict++; notInDictNames.add("${slotName(s)} ($w)")
                    GameLog.i("Notes", "${slotName(s)} yazılan kelime sözlükte yok: $w → notları silindi")
                } else {
                    GameLog.i("Notes", "${slotName(s)} yazılan kelime sözlükte yok: $w (notlar başka tam kelimeyle korunduğu için silinmedi)")
                }
            } else if (hasDb && !complete) {
                val clearedAny = clearSlotNotes(s)
                if (clearedAny) {
                    conflict++; conflictNames.add(slotName(s))
                    GameLog.i("Notes", "${slotName(s)} not (${userPat.joinToString("")}) veritabanıyla çelişiyor → kullanıcının notları silindi, DB korunuyor")
                } else {
                    GameLog.i("Notes", "${slotName(s)} not (${userPat.joinToString("")}) veritabanıyla çelişiyor (notlar başka tam kelimeyle korunduğu için silinmedi, DB korunuyor)")
                }
            } else if (match.isNotEmpty()) {
                // Kısmi notla DB-dışı TDK adayları süzülürken ilk-10 sınırında kesilen kelimeleri
                // (ör. SARIK yerine yalnızca BARET kalması) kurtarmak için TDK'yi yeni desenle yeniden sorgula.
                val ckey = if (!complete) gameClues[slotKey(s)]?.first else null
                val clueText = ckey?.let { ocrCache[it] }
                val refined = if (!complete && tdk.ready && !clueText.isNullOrEmpty()) {
                    val exactAt = BooleanArray(s.length) { basePat[it] == '?' && userPat[it] != '?' }
                    tdk.candidates(clueText, s.length, userPat.joinToString(""), exactAt)
                        ?.filter { fits(basePat, userPat, it.word) }
                        ?.takeIf { it.isNotEmpty() }
                } else null
                if (!refined.isNullOrEmpty()) {
                    st.cands[s] = refined
                    boosted++
                    GameLog.i("Notes", "${slotName(s)} kısmi not (${userPat.joinToString("")}) ile TDK yeniden çözdü: ${refined.take(5).joinToString(",") { it.word }}")
                } else {
                    // Kısmi notla süzülen DB-dışı TDK adayını NOTE_BOOST (3.0) ile büyütme; yoksa
                    // Inference bunu kesin/DB kaynak (weight > 1.0) sanıp kesişen yuvadaki harfi ezer.
                    val mult = if (complete) NOTE_BOOST else 1.0
                    st.cands[s] = match.map { Candidate(it.word, it.weight * mult, it.fromDb, fromNote = complete || it.fromNote) }
                    boosted++
                    GameLog.i("Notes", "${slotName(s)} notla uyan ${match.size}/${cur.size} aday süzüldü" +
                        (if (complete) " ve güçlendirildi" else "") + " (desen=${userPat.joinToString("")})")
                }
            } else if (complete) {
                st.cands[s] = listOf(Candidate(w, NOTE_BOOST, fromNote = true))
                added++
                val why = if (hasDb) "sözlükte var → DB adaylarının (${cur.joinToString(",") { it.word }}) yerine tek aday yapıldı"
                else "tek aday yapıldı (ağırlık=${GameLog.f(NOTE_BOOST)})"
                GameLog.i("Notes", "${slotName(s)} senin kelimen ($w) $why")
            } else {
                val ckey = gameClues[slotKey(s)]?.first
                val clueText = ckey?.let { ocrCache[it] }
                val exactAt = BooleanArray(s.length) { basePat[it] == '?' && userPat[it] != '?' }
                val refined = if (tdk.ready && !clueText.isNullOrEmpty())
                    tdk.candidates(clueText, s.length, userPat.joinToString(""), exactAt)
                        ?.filter { fits(basePat, userPat, it.word) }
                        ?.takeIf { it.isNotEmpty() }
                else null
                if (!refined.isNullOrEmpty()) {
                    // Kısmi nottan TDK yeniden çözümü hâlâ DB-dışı TDK adayıdır; NOTE_BOOST (3.0) ile
                    // büyütme, yoksa Inference bunu DB/kesin kaynak (weight > 1.0) sanıp kesişen yuvayı ezer.
                    st.cands[s] = refined
                    boosted++
                    GameLog.i("Notes", "${slotName(s)} kısmi not (${userPat.joinToString("")}) ile TDK yeniden çözdü: ${refined.take(5).joinToString(",") { it.word }}")
                } else if (cur.isNotEmpty()) {
                    // Kesişen başka bir yuvadaki tek hatalı not, mevcut TDK adaylarının çoğunlukla uyuştuğu
                    // güçlü bir çözümü (ör. 4/5 notu tutan KAYMAKAM'ı) tamamen yok etmemeli.
                    val scored = cur.mapNotNull { cand ->
                        if (cand.weight < 0.5) return@mapNotNull null
                        val u = cand.word.uppercase(TR)
                        if (u.length != userPat.size) return@mapNotNull null
                        var agree = 0
                        var disagree = 0
                        for (i in userPat.indices) {
                            if (basePat[i] != '?' || userPat[i] == '?') continue
                            if (userPat[i] == u[i]) agree++ else disagree++
                        }
                        if (agree >= 3 && agree >= disagree * 3) Triple(cand, agree - disagree, agree) else null
                    }
                    if (scored.isNotEmpty()) {
                        val bestMargin = scored.maxOf { it.second }
                        val kept = scored.filter { it.second == bestMargin }.map {
                            Candidate(it.first.word, it.first.weight * 0.5, it.first.fromDb)
                        }
                        st.cands[s] = kept
                        boosted++
                        GameLog.i("Notes", "${slotName(s)} kısmi not (${userPat.joinToString("")}) çoğunlukla uyuşan ${kept.size} aday korundu (${kept.take(3).joinToString(",") { it.word }})")
                    } else {
                        st.cands[s] = emptyList()
                        cleared++
                        GameLog.i("Notes", "${slotName(s)} kısmi not (${userPat.joinToString("")}) DB dışı ${cur.size} adayla çelişti → adaylar silindi")
                    }
                }
            }
        }
        st.cellNotes.clear()
        for ((pos, ch) in notes.snapshot()) {
            if (!st.isFilled(pos)) st.cellNotes[pos] = ch.toString().uppercase(TR)[0]
        }
        val warn = buildString {
            if (conflict > 0) append("⚠ $conflict yuvada veritabanıyla çelişen notun silindi: ${conflictNames.take(4).joinToString(" ")}")
            if (notInDict > 0) {
                if (isNotEmpty()) append("\n")
                append("⚠ $notInDict yuvada sözlükte olmayan kelimen silindi: ${notInDictNames.take(4).joinToString(" ")}")
            }
        }
        GameLog.i("Notes", "not özeti: ${snap.size} harf, $touched yuva | güçlendirilen=$boosted eklenen=$added elenen=$cleared çelişen=$conflict sözlükDışı=$notInDict")
        return warn to warn
    }

    // ---------- ONAY SİSTEMİ ----------
    // Ayar açıkken yeni kelimeler doğrudan veritabanına yazılmaz; telefonda kalıcı bir bekleme listesine
    // (PendingStore) yazılır ve kullanıcı onay ekranında onaylar. Çözülmemiş yuvalar ve bulmacanın
    // ekran görüntüsü de orada saklanır (telefon kapansa bile kaybolmaz).

    private val knownCache = ConcurrentHashMap<String, List<String>>()

    @Volatile private var knownCacheVersion = -1L

    /** Veritabanındaki kayıtlı cevaplar (aynı ipucu + uzunluk için; veritabanı değişmedikçe önbellekten). */
    private fun dbWords(ck: String, len: Int): List<String> {
        val ver = db.size().toLong() * 31L + db.localRevision()
        if (ver != knownCacheVersion) { knownCache.clear(); knownCacheVersion = ver }
        return knownCache.getOrPut("$ck#$len") { db.get(ck, len) }
    }

    /**
     * Tahtadaki yuvaları tarar:
     *  - tamamen dolu ve veritabanında OLMAYAN kelime  -> onay bekleyen kelime
     *  - dolu olmayan ve veritabanında cevabı OLMAYAN yuva -> çözülmemiş yuva (kullanıcı bilirse yazar)
     * Sonucu kalıcı bekleme listesine yazar, ekran görüntüsünü de saklar.
     */
    private suspend fun recordPending(
        bmp: Bitmap,
        board: ParsedBoard,
        known: Map<CellPos, Char>,
        includeRelaxed: Boolean = false,
        relaxedSnapshot: Set<CellPos> = relaxedCells
    ): PendResult {
        val entries = ArrayList<PendingEntry>()
        val boardClues = HashMap<String, String>()
        var words = 0
        var unsolved = 0
        for (s in board.slots) {
            val (ck, clue) = clueFor(bmp, s)
            if (ck == "BLANK" || ck.length < 258 || ck[256] != '@') continue   // ipucu görüntüsü okunamadı: kaydedilemez
            val resolvedKey = resolveClueKey(ck, clue)
            val sid = slotKey(s)
            boardClues[sid] = resolvedKey
            val chars: List<Char?> = s.cells.map { c -> if (c in known && (includeRelaxed || c !in relaxedSnapshot)) known[c] else null }
            val complete = chars.all { it != null }
            val word = if (complete) chars.joinToString("") else ""
            val pattern = chars.joinToString("") { (it ?: '_').toString() }
            // Yazılı ipuçlarında yalnızca metin anahtarı (TXT:...) altındaki kayıtlar kontrol edilir;
            // eski bir görsel kayıtta kalmış alternatif cevap (ör. "acı ünlemi" → AY) metin anahtarında
            // yoksa onay ekranına düşüp metin anahtarı altına da taşınmalıdır.
            val saved = if (ClueDb.isTextKey(resolvedKey)) {
                dbWords(resolvedKey, s.length)
            } else {
                dbWords(ck, s.length)
            }
            if (complete) {
                if (saved.any { it.equals(word, ignoreCase = true) }) continue   // zaten kayıtlı
                words++
            } else {
                if (saved.isNotEmpty()) continue                                  // cevabı zaten kayıtlı: sorma
                unsolved++
            }
            entries.add(PendingEntry(
                sid, resolvedKey, s.length, pattern, word, clue,
                if (s.dir == Dir.ACROSS) "→" else "↓", s.clueCell.r + 1, s.clueCell.c + 1
            ))
        }
        val (_, sid) = pendingStore.recordWithId(board.slots.map { slotKey(it) }, entries, bmp, boardClues)
        GameLog.i("Pending", "onay listesi: yeni kelime=$words çözülmemiş yuva=$unsolved (kayıt sayısı=${entries.size})")
        return PendResult(words, unsolved, sid)
    }

    /**
     * ÖĞREN: Analiz yapmaz, plan çıkarmaz, ipucu çözdürmez, rafı okumaz.
     * Sadece tahtadaki harfleri okur ve tamamen dolu yuvaları veritabanına kaydeder.
     */
    suspend fun learn(rawBmp: Bitmap, ask: AskLetter?, progress: (String) -> Unit = {}): LearnResult {
        GameLog.section("ÖĞREN (GameController)")
        progress("Izgara aranıyor…")
        val (bmp, parsed) = parseWithRawFallback(rawBmp, includeOrangeAsFilled = true)
        val board = syncSignature(bmp, parsed)
        captureClues(bmp, board)

        val confirmMode = PendingStore.confirmEnabled(appCtx)
        val filled = board.cellsOf(CellKind.FILLED)
        // Daha önce gevşek eşleşmeyle okunmuş harfler güvenilmez: öğrenmeden önce yeniden okunur.
        for (p in filled) if (p in relaxedCells) { letterCache.remove(p); relaxedCells.remove(p) }
        val need = filled.filter { it !in letterCache }
        progress("Harfler okunuyor…")
        // Otomatik kayıtta sıkı eşleşme; onay modunda (kullanıcı tek tek doğrulayacağı için)
        // Maç Özeti gibi daha küçük karelerdeki harfler için gevşek eşleşmeye izin verilir.
        // 29 harfin tamamı kayıtlıysa harf tanıma (sorma/ML Kit) asla yapılmaz.
        val effectiveAsk = if (letterDb.isComplete()) null else ask
        val reading = letters.read(bmp, board, need, effectiveAsk, includeRack = false, relaxBoard = confirmMode)
        for (p in need) reading.letters[p]?.let { letterCache[p] = it }

        val known = HashMap<CellPos, Char>()
        for (p in filled) letterCache[p]?.let { known[p] = it }
        GameLog.i("Learn", "tahta (okunan harflerle):\n" + board.dump(known))
        matchTracker.onBoardSize(board.rows, board.cols)
        val isSummaryScreen = AnalysisFrameHelper.finalizeLearnMatchIfNeeded(
            appCtx = appCtx,
            tdk = tdk,
            bmp = bmp,
            board = board,
            filled = filled,
            known = known,
            letterCache = letterCache,
            scoreTracker = scoreTracker,
            matchTracker = matchTracker,
            audit = LearnAuditContext(
                matchSeq = matchSeq,
                turns = matchTurnAudits,
                strategySnapshots = matchStrategySnapshots,
                scoreDrifts = matchScoreDrifts,
                animGuards = matchAnimGuards,
                alreadyDone = matchAuditDone,
                markDone = { matchAuditDone = true }
            )
        )

        if (confirmMode) {
            progress("Onay listesi hazırlanıyor…")
            val pr = recordPending(bmp, board, known, includeRelaxed = true)
            val fullSlots = board.slots.count { s -> s.cells.all { it in known } }
            val unreadCells = filled.count { it !in known }
            GameLog.i("Learn", "ÖĞREN (onay modu): dolu yuva=$fullSlots onay bekleyen=${pr.words} çözülmemiş=${pr.unsolved} okunamayan hücre=$unreadCells")
            GameLog.event(
                "learn_complete",
                buildMap {
                    put("fullSlots", fullSlots)
                    put("totalSlots", board.slots.size)
                    put("pendingWords", pr.words)
                    put("unsolved", pr.unsolved)
                    put("unreadCells", unreadCells)
                    put("summaryScreen", isSummaryScreen)
                    if (AnalysisTrace.lastShotName.isNotEmpty()) put("shot", AnalysisTrace.lastShotName)
                }
            )
            AnalysisFrameHelper.reportLearnSummaryCoverage(isSummaryScreen, fullSlots, board, filled.size)
            return LearnResult(fullSlots, 0, unreadCells, db.size(), true, pr.words, pr.unsolved, pr.sessionId)
        }

        progress("Veritabanına kaydediliyor…")
        val before = db.size()
        var full = 0
        val batch = ArrayList<Pair<String, String>>()
        for (s in board.slots) {
            if (s.cells.all { it in known }) {
                full++
                val word = s.cells.mapNotNull { known[it] }.joinToString("")
                if (word.length != s.cells.size) continue
                val (ck, clue) = clueFor(bmp, s)
                val resolved = resolveClueKey(ck, clue)
                GameLog.d("Learn", "yuva ${slotName(s)} dolu → öğren: \"$word\" ipucu=${ClueDb.shortId(resolved)}")
                batch.add(resolved to word)
            }
        }
        if (batch.isNotEmpty()) db.putAll(batch)
        val after = db.size()
        val unread = filled.count { it !in known }
        GameLog.i("Learn", "ÖĞREN sonucu: dolu yuva=$full yeni kelime=${after - before} okunamayan hücre=$unread toplam kayıt=$after")
        GameLog.event(
            "learn_complete",
            buildMap {
                put("fullSlots", full)
                put("totalSlots", board.slots.size)
                put("pendingWords", 0)
                put("unsolved", board.slots.size - full)
                put("unreadCells", unread)
                put("summaryScreen", isSummaryScreen)
                if (AnalysisTrace.lastShotName.isNotEmpty()) put("shot", AnalysisTrace.lastShotName)
            }
        )
        AnalysisFrameHelper.reportLearnSummaryCoverage(isSummaryScreen, full, board, filled.size)
        return LearnResult(full, after - before, unread, after)
    }

    /**
     * ANALİZ: Önce harfleri okur. 29 harfin tamamı henüz tanınmamışsa ve tanınmayan
     * harf varsa kullanıcıya sorarak harfleri tanır; 29 harf de tanındıktan sonra
     * harf tanıma (sorma/ML Kit) asla yapılmaz. Ardından analiz/plan yapılır.
     * Sadece RAFTAKİ harfler okunamazsa durur. Tahtadaki tanınmayan hücreler yok sayılır.
     * İpuçları: bellek, telefondaki veritabanı ve TDK sözlüğü.
     */
    suspend fun analyze(rawBmp: Bitmap, ask: AskLetter? = null, progress: (String) -> Unit = {}): Analysis {
        runNo++
        AnalysisTrace.nextRun(runNo)
        val frameCtx = pendingFrameCtx
        pendingFrameCtx = null
        val tAll = System.currentTimeMillis()
        GameLog.section("ANALİZ #$runNo (GameController)")
        GameLog.i(
            "Game",
            "analiz başlıyor | ${scoreLabel()} | tur: ${phaseLabel()} | " +
                "rakipSonOynadığı=${scoreTracker.oppLastPlayed} rakipDeğiştirdi(uygulanan)=${scoreTracker.oppSwapApplied} " +
                "bekleyen=${scoreTracker.oppSwapPending} | önbellek: harf=${letterCache.size} " +
                "aday=${candCache.size} ocr=${ocrCache.size} | ${GameLog.mem()}"
        )
        val tGridStart = System.currentTimeMillis()
        progress("Izgara aranıyor…")
        val (bmp, parsed) = parseWithRawFallback(rawBmp)
        val board = syncSignature(bmp, parsed)
        val oppLivePreview = board.oppLiveCells.isNotEmpty()
        matchTracker.onMatchStartedIfNeeded(tAll)
        matchTracker.onBoardSize(board.rows, board.cols)
        val gridMs = System.currentTimeMillis() - tGridStart
        progress(if (oppLivePreview) "Rakip oynuyor — önizleme okunuyor…" else "Harfler okunuyor…")

        captureClues(bmp, board)
        tdkHits = 0
        dbHits = 0
        iconHits = 0
        tdkCacheHits.set(0)
        tdkDebug.clear()

        val tLetterStart = System.currentTimeMillis()
        val stInitial = GameState(board)
        val filledInitial = board.cellsOf(CellKind.FILLED)
        if (oppLivePreview) {
            GameLog.i("Game", "rakip canlı hamle önizleme modu (${board.oppLiveCells.size} taş, dolu=${filledInitial.size}) — durum değiştirilmeden çözülüyor")
            GameLog.event("opp_live_preview", mapOf("liveTiles" to board.oppLiveCells.size, "filled" to filledInitial.size))
            if (filledInitial.isEmpty()) matchTracker.markOppWentFirstIfUnset()
        }
        val cachedHit = filledInitial.filter { it in letterCache }
        val need = filledInitial.filter { it !in letterCache }
        val effectiveAsk = if (letterDb.isComplete() || oppLivePreview) null else ask
        val reading = letters.read(bmp, board, need, effectiveAsk, includeRack = true, relaxBoard = true)
        val ghostDowngraded = letters.lastBlankCells.filterTo(HashSet()) { it !in letterCache }
        val effectiveBoard = if (ghostDowngraded.isNotEmpty()) {
            GameLog.i(
                "Game",
                "hayalet dolu hücre boşaltıldı (${ghostDowngraded.size}): " +
                    ghostDowngraded.joinToString(" ") { "(${it.r + 1},${it.c + 1})" }
            )
            GameLog.event(
                "ghost_cell_downgraded",
                mapOf(
                    "count" to ghostDowngraded.size,
                    "cells" to ghostDowngraded.joinToString(",") { "(${it.r + 1},${it.c + 1})" }
                )
            )
            AnalysisFrameHelper.downgradeBlankFilledCells(board, ghostDowngraded)
        } else {
            board
        }
        val st = if (effectiveBoard === board) stInitial else GameState(effectiveBoard)
        val filled = if (effectiveBoard === board) filledInitial else effectiveBoard.cellsOf(CellKind.FILLED)
        AnalysisFrameHelper.applyOcclusionGuard(
            bmp, effectiveBoard, need.filter { it !in ghostDowngraded }, reading.letters, letters.lastRelaxed, letterCache, relaxedCells, filled, st
        )
        val newlyReadTxt = if (need.isEmpty()) "yok" else need.joinToString(" ") { "(${it.r + 1},${it.c + 1})=${reading.letters[it] ?: '?'}" }
        val relaxedTxt = if (relaxedCells.isEmpty()) "yok" else relaxedCells.sortedWith(compareBy({ it.r }, { it.c })).joinToString(" ") { "(${it.r + 1},${it.c + 1})=${st.known[it] ?: '?'}" }
        GameLog.i("Game", "harf kaynağı: önbellekten=${cachedHit.size} yeniOkunan=${need.size} [$newlyReadTxt] | gevşek=$relaxedTxt")
        GameLog.i("Game", "tahta (okunan harflerle):\n" + board.dump(st.known))

        // Raf tamamen okunamadıysa plan yapılamaz (rakip önizlemede raf boş olsa da bulmaca çözülür).
        if (reading.rack.isEmpty() && !oppLivePreview) {
            if (letters.lastRackAllDraftsOnBoard || effectiveBoard.orangeSkipped > 0) {
                GameLog.i("Game", "raf boş (tüm taşlar tahtada taslak: ${effectiveBoard.orangeSkipped}) → analiz için Onayla gerekli")
                throw BoardReadException(
                    BoardReadReason.RACK_ON_BOARD,
                    "Raftaki harfler tahtaya yerleştirilmiş (Onayla'ya basılmamış) — onaylayıp tekrar dene."
                )
            }
            GameLog.w("Game", "RAF OKUNAMADI: ${letters.lastRackInfo}")
            throw BoardReadException(
                BoardReadReason.RACK_EMPTY,
                "Rafta harf bulunamadı (sıra rakipte olabilir — sıran gelince tekrar dene)."
            )
        }
        val rackUnread = if (oppLivePreview) 0 else letters.lastUnresolvedRack
        val letterMs = System.currentTimeMillis() - tLetterStart
        GameLog.i("Game", "raf: ${reading.rack.joinToString("")} (okunamayan raf karosu=$rackUnread) | tahtada dolu=${filled.size} harfi bilinen=${filled.count { it in st.known }} gevşek okunan=${relaxedCells.size}")

        // Skor takibi: önizleme modunda durum değiştirilmez.
        val tScoreStart = System.currentTimeMillis()
        val scr: ReconciledScores
        val scoreMsg: String
        val newlyWrong: List<Pair<CellPos, Char>>
        if (oppLivePreview) {
            scr = ReconciledScores(null, null)
            scoreMsg = "önizleme"
            newlyWrong = emptyList()
            noteManager.prune(effectiveBoard)
            st.forbidden.clear()
        } else {
            val prevPlanBeforeTrack = scoreTracker.prevPlan
            val shouldReadTimer = autoEndgameRemaining != null ||
                st.emptyCells().size <= ENDGAME_EMPTY_LIMIT ||
                filled.size != (scoreTracker.prevFilled?.size ?: -1)
            scr = AnalysisFrameHelper.readReconciledScores(
                tdk,
                bmp,
                frameCtx?.secondaryBmp?.let { prep(it) },
                effectiveBoard,
                scoreTracker,
                readTimer = shouldReadTimer
            )
            val scrMy = scr.my
            val scrOpp = scr.opp
            val swapPendingBefore = scoreTracker.oppSwapPending
            scoreMsg = scoreTracker.track(
                effectiveBoard,
                st,
                reading.rack,
                rackUnread,
                scrMy,
                scrOpp,
                oppScoreStable = scr.stable,
                turnTimerSec = scr.turnTimerSec
            )
            if (scoreTracker.lastOppAnimGuarded) matchAnimGuards++
            matchScoreDrifts += scoreTracker.lastScoreDriftCount
            scoreTracker.applyPendingOppSwap()
            newlyWrong = noteManager.recordWrongPlacementsFromPlan(
                effectiveBoard, filled.toSet(), reading.rack, prevPlanBeforeTrack, scoreTracker, turns, st
            )
            matchTracker.onTurnObserved(
                filledCount = filled.size,
                lastIPlayed = scoreTracker.lastIPlayed,
                oppCellsNow = scoreTracker.oppCellsNow,
                wrongAdded = maxOf(newlyWrong.size, scoreTracker.lastWrongFromScore),
                oppSwapPending = swapPendingBefore,
                oppSwapApplied = scoreTracker.oppSwapApplied,
                screenMy = scrMy,
                screenOpp = scrOpp
            )
        }
        val scoreMs = System.currentTimeMillis() - tScoreStart
        st.myScore = scoreTracker.myScore
        st.oppScore = scoreTracker.oppScore

        // TDK sözlüğünü yükle (ilk seferde kısa sürer, sonra anında).
        if (!tdk.ready) {
            progress("TDK sözlüğü yükleniyor…")
            tdk.prepare()
            GameLog.i("Game", "TDK sözlüğü hazırlandı: ${tdk.ready} ${tdk.loadError}")
        }

        // İpucu çözümü: sadece henüz bitmemiş yuvalar (4 eşzamanlı görevle OCR önbelleği ısınır).
        val todo = effectiveBoard.slots.filter { st.emptyIn(it) > 0 }.sortedBy { st.emptyIn(it) }
        progress("Raf: ${reading.rack.joinToString("")} — ${todo.size} ipucu kontrol ediliyor")
        GameLog.i("Game", "çözülecek yuva: ${todo.size}/${effectiveBoard.slots.size} (tamamen dolu: ${effectiveBoard.slots.size - todo.size})")

        // Bellek + telefondaki veritabanı + TDK.
        val dbVerNow = db.size().toLong() * 31L + db.localRevision()
        if (dbVerNow != candCacheDbVersion) {
            candCache.clear()
            tdkPatternCache.clear()
            iconPredictCache.clear()
            knownCache.clear()
            candCacheDbVersion = dbVerNow
            knownCacheVersion = dbVerNow
        }
        val clueInputs = todo.map { s ->
            val pattern = s.cells.map { st.known[it] ?: '?' }.joinToString("")
            val (ckey, crop) = clueFor(bmp, s)      // oyun başında yakalanan orijinal ipucu (silikleşmeden)
            Triple(s, pattern, Triple("$ckey#${s.length}", ckey, crop))
        }
        val tClueStart = System.currentTimeMillis()
        val sem = Semaphore(4)
        val localResults = coroutineScope {
            clueInputs.map { (s, pattern, keyAndCrop) ->
                val (key, ckey, crop) = keyAndCrop
                async(Dispatchers.Default) {
                    sem.withPermit {
                        localCands(s, key, ckey, pattern, crop)
                    }
                }
            }.awaitAll()
        }
        val clueMs = System.currentTimeMillis() - tClueStart

        val keyBySlot = clueInputs.associate { (s, _, meta) -> s to meta.first }
        val results = HashMap<WordSlot, List<Candidate>>()
        val unsolved = ArrayList<WordSlot>()
        for (res in localResults) {
            if (res.tdkHit) tdkHits++
            if (res.dbHit) dbHits++
            if (res.iconHit) iconHits++
            res.debugLine?.let { tdkDebug.add(it) }
            if (res.cands != null) {
                results[res.slot] = res.cands
            } else {
                unsolved.add(res.slot)
                results[res.slot] = emptyList()
            }
        }
        GameLog.i("Game", "ipucu çözümü (bellek/veritabanı/TDK): çözülen=${results.size - unsolved.size} çözülemeyen=${unsolved.size} TDK ile çözülen=$tdkHits")
        if (unsolved.isNotEmpty()) {
            GameLog.d("Game", "çözülemeyen ${unsolved.size} ipucu: " + unsolved.joinToString(" ") { slotName(it) })
        }
        if (tdkHits > 0) progress("TDK ile $tdkHits ipucu çözüldü, ${unsolved.size} ipucu çözülemedi")
        for ((s, c) in results) st.cands[s] = c
        val (noteInfo, noteWarn) = applyNotes(st, effectiveBoard)
        val conflictedSlots = AnalysisFrameHelper.resolveDbConflictsWithTdk(
            st,
            clueInputs.associate { (s, pat, meta) -> s to (pat to meta.second) },
            ocrCache,
            tdk
        )
        for (s in conflictedSlots) {
            val cKey = keyBySlot[s] ?: continue
            st.cands[s]?.let { candCache[cKey] = it }
        }
        val dbConflictCount = conflictedSlots.size
        GameLog.i("Game", "yuva adayları (nihai):\n" + effectiveBoard.slots.joinToString("\n") { s ->
            val tail =
                if (st.emptyIn(s) == 0) "(dolu)" else AnalysisFrameHelper.candsText(st.cands[s])
            "  ${slotName(s)} desen=${s.cells.map { st.known[it] ?: '?' }.joinToString("")} boş=${st.emptyIn(s)} → $tail"
        })

        progress("Hamle planlanıyor…")
        if (scr.son4Banner) son4BannerSeen = true
        val effectiveSon4Banner = scr.son4Banner || son4BannerSeen
        // Torba / rakip eli tahmini. Oyunda toplam harf sayısı = boş hücre sayısı.
        // Rakibin eli: son turda oynamadığı harfler (6 - oynadığı - değiştirdiği); sırası gelince
        // eksikleri torbadan rastgele çeker. Torba = benim dışımdaki harfler - rakibin eli.
        val emptyCount = st.emptyCells().size
        val myTiles = reading.rack.size + rackUnread + effectiveBoard.orangeSkipped
        val rest = maxOf(0, emptyCount - myTiles)
        val histKnown = scoreTracker.histKnown
        val timerTurnChanged = !oppLivePreview && FrameStabilizer.isTurnAdvancedByTimer(
            prevTurnTimerSec,
            prevTurnWallMs,
            scr.turnTimerSec,
            tAll
        )
        if (timerTurnChanged && !scoreTracker.turnChanged) {
            GameLog.i("Game", "çift Pas / yeni tur sayaçtan algılandı: öncekiSaat=$prevTurnTimerSec şimdikiSaat=${scr.turnTimerSec}")
        }
        val effectiveTurnChanged = scoreTracker.turnChanged || timerTurnChanged
        val bagEst = bagTracker.observe(
            emptyCount = emptyCount,
            myTiles = myTiles,
            myPlayed = scoreTracker.lastMineCells.size,
            oppPlayed = scoreTracker.oppLastPlayed.coerceAtLeast(0),
            oppSwapped = scoreTracker.oppSwapApplied,
            histKnown = histKnown,
            son4Banner = effectiveSon4Banner,
            orangeSkipped = effectiveBoard.orangeSkipped,
            turnChanged = effectiveTurnChanged
        )
        val oppHeld = bagEst.oppHeld
        val pool = bagEst.pool
        val oppFresh = bagEst.oppFresh
        val bagAfterOppDraw = bagEst.bagAfterOppDraw
        if (bagEst.fairSplitActive && !fairSplitEventSent && !oppLivePreview) {
            fairSplitEventSent = true
            GameLog.i(
                "Game",
                "adil bölüşüm algılandı: mod=${bagEst.mode} benimRezerv=${bagEst.myReserve} " +
                    "rakipRezerv=${bagEst.oppReserve} rakipEl=$oppHeld boş=$emptyCount"
            )
            GameLog.event(
                "bag_fair_split",
                mapOf(
                    "mode" to bagEst.mode,
                    "empty" to emptyCount,
                    "myTiles" to myTiles,
                    "myReserve" to bagEst.myReserve,
                    "oppReserve" to bagEst.oppReserve,
                    "oppHeld" to oppHeld
                )
            )
        }
        GameLog.i(
            "Game",
            "torba/rakip eli tahmini: mod=${bagEst.mode} boşHücre=$emptyCount benimTaş=$myTiles (okunamayan=$rackUnread) " +
                "kalan=$rest geçmiş=$histKnown son4Bildirim=$effectiveSon4Banner → rakipEl=$oppHeld torba=$pool " +
                "kalanTorba=$bagAfterOppDraw yeni=$oppFresh benimRezerv=${bagEst.myReserve} rakipRezerv=${bagEst.oppReserve}"
        )
        if (emptyCount < ENDGAME_EMPTY_LIMIT && !turns.endgame && !effectiveSon4Banner && autoEndgameRemaining == null) {
            GameLog.i("Game", "not: boş hücre ($emptyCount) < $ENDGAME_EMPTY_LIMIT (son4 takibi kapalı → sezgisel mod)")
        }

        val oppMovesAfter = if ((histKnown || myTiles < 6 || effectiveSon4Banner) && rest == 0) 0 else 1
        val prevBag = prevBagAfterOppDraw
        val emptiedBagOnMyPrevTurn = (prevBag != null && prevBag in 1..6 && scoreTracker.lastMineCells.size >= prevBag) ||
            myTiles < 6
        val oppRackCap = if (bagEst.fairSplitActive && bagEst.oppReserve == 0) oppHeld.coerceIn(1, 6) else 6
        val autoEndgameState = resolveAutoEndgame(
            AutoEndgameInput(
                emptyCount = emptyCount,
                rest = rest,
                bagAfterOppDraw = bagAfterOppDraw,
                histKnown = histKnown,
                myTiles = myTiles,
                effectiveSon4Banner = effectiveSon4Banner,
                bannerK = scr.son4Remaining,
                orangeSkipped = effectiveBoard.orangeSkipped,
                turnChanged = effectiveTurnChanged,
                emptiedBagOnMyPrevTurn = emptiedBagOnMyPrevTurn,
                allowMutate = !oppLivePreview,
                hasReserve = bagEst.myReserve > 0 || bagEst.oppReserve > 0
            )
        )
        val autoEndgameEligible = autoEndgameState.eligible
        val autoSeq = autoEndgameState.seq
        val endgameSource = autoEndgameState.source
        val ctx = if (turns.endgame) {
            TurnContext(
                true, turns.myTurnsLeft.coerceAtLeast(1), turns.oppAfterNextMine,
                scoreTracker.myScore, scoreTracker.oppScore, pool, oppRackCap, turns.seqFromMyNext, oppHeld,
                wentFirst = matchTracker.currentWentFirst,
                myReserve = bagEst.myReserve,
                oppReserve = bagEst.oppReserve,
                fairSplitActive = bagEst.fairSplitActive
            )
        } else if (autoEndgameEligible) {
            val seqStr = autoSeq.joinToString("") { if (it) "B" else "R" }
            GameLog.i("Game", "otomatik Son4 aktif ($endgameSource): kalanTorba=0 boş=$emptyCount rakipEl=$oppHeld yeni=$pool sıra=$seqStr")
            TurnContext(
                true, autoSeq.count { it }, autoSeq.count { !it },
                scoreTracker.myScore, scoreTracker.oppScore, pool, oppRackCap, autoSeq, oppHeld,
                wentFirst = matchTracker.currentWentFirst,
                myReserve = bagEst.myReserve,
                oppReserve = bagEst.oppReserve,
                fairSplitActive = bagEst.fairSplitActive
            )
        } else {
            TurnContext(
                false, 99, oppMovesAfter, scoreTracker.myScore, scoreTracker.oppScore, pool, oppRackCap, emptyList(), oppHeld,
                wentFirst = matchTracker.currentWentFirst,
                myReserve = bagEst.myReserve,
                oppReserve = bagEst.oppReserve,
                fairSplitActive = bagEst.fairSplitActive
            )
        }
        val seqLabel = ctx.seq.joinToString("") { if (it) "B" else "R" }
        GameLog.i(
            "Game",
            "TurnContext: endgame=${ctx.endgame} kaynak=$endgameSource benimKalanHamle=${ctx.myMovesLeft} " +
                "sonrasıRakipHamle=${ctx.opponentMovesAfterMe} skor=${ctx.myScore}-${ctx.oppScore} " +
                "torba=${ctx.poolSize} rakipElinde=${ctx.oppHeld} ilkBaşlama=${ctx.wentFirst} sıra=$seqLabel"
        )

        val dynamicOppKnows = scoreTracker.opponentProfile.effectiveOppKnows()
        GameLog.i("Game", "rakip profili: ${scoreTracker.opponentProfile.summary()}")
        val draftCells = if (effectiveBoard.orangeCells.isNotEmpty()) letters.readDraftCells(bmp, effectiveBoard) else emptyMap()
        val knownSnap = if (!oppLivePreview) HashMap(st.known) else emptyMap()
        val relaxedSnap = if (!oppLivePreview) HashSet(relaxedCells) else emptySet()
        var pendingMs = 0L
        var planMs = 0L
        val plan = coroutineScope {
            val pendingJob = if (!oppLivePreview) {
                async(Dispatchers.IO) {
                    val tP = System.currentTimeMillis()
                    learnOrQueueAfterClues(bmp, effectiveBoard, knownSnap, relaxedSnap)
                    pendingMs = System.currentTimeMillis() - tP
                }
            } else null
            val tPlan = System.currentTimeMillis()
            val planned = Planner(
                st,
                cfg = PlannerConfig(oppKnows = dynamicOppKnows),
                isDictWord = if (tdk.ready) tdk::isWord else null,
                hasDictMatch = if (tdk.ready) tdk::hasMatch else null
            ).plan(reading.rack, ctx, effectiveBoard.orangeSkipped, draftCells, effectiveBoard.orangeCells)
            planMs = System.currentTimeMillis() - tPlan
            pendingJob?.await()
            planned
        }
        if (!oppLivePreview) {
            prevBagAfterOppDraw = if (!ctx.endgame) bagAfterOppDraw else null
            if (scr.son4Banner) {
                prevTurnTimerSec = null
                prevTurnWallMs = null
            } else if (scr.turnTimerSec != null) {
                prevTurnTimerSec = scr.turnTimerSec
                prevTurnWallMs = tAll
            }
            lastProjectedFinalScore = computeProjectedFinalScore(effectiveBoard, st.known, emptyCount, plan)
            lastProjectedBoardLetters = if (lastProjectedFinalScore != null) {
                plan.placements.associate { it.cell to it.letter }
            } else {
                emptyMap()
            }
            if (lastProjectedBoardLetters.isNotEmpty() && PendingStore.confirmEnabled(appCtx)) {
                val tProj = System.currentTimeMillis()
                withContext(Dispatchers.IO) {
                    runCatching {
                        recordPending(bmp, effectiveBoard, knownSnap + lastProjectedBoardLetters, relaxedSnapshot = relaxedSnap)
                    }.onSuccess {
                        GameLog.i("Pending", "son el projeksiyonuyla bekleyen kelimeler ön-dolduruldu (+${lastProjectedBoardLetters.size} harf)")
                        GameLog.event("projected_pending_fill", mapOf("cells" to lastProjectedBoardLetters.size))
                    }.onFailure { GameLog.e("Pending", "projeksiyon ön-doldurma hatası", it) }
                }
                pendingMs += System.currentTimeMillis() - tProj
            }
        }
        val autoEndgameUsed = autoEndgameEligible && plan.lines.any { it.startsWith("SON4 KESİN HESAP") }
        GameLog.i("Game", "PLAN (${planMs}ms): $plan\nsatırlar:\n" + plan.lines.joinToString("\n"))
        if (!oppLivePreview) {
            scoreTracker.recordPlan(plan)
            if (plan.placements.isNotEmpty()) {
                val audited = plan.placements
                    .filter { it.p >= 0.60 }
                    .map { TurnAuditPlacement(it.cell, it.letter, (it.p * 100).toInt()) }
                val rackKey = reading.rack.map { it.uppercaseChar() }.sorted().joinToString("")
                if (audited.isNotEmpty()) {
                    val entry = TurnAuditEntry(runNo, audited)
                    if (rackKey == lastAuditedRackKey && matchTurnAudits.isNotEmpty()) {
                        matchTurnAudits[matchTurnAudits.lastIndex] = entry
                    } else {
                        matchTurnAudits.add(entry)
                        lastAuditedRackKey = rackKey
                    }
                }
                val isExactPhase = turns.endgame || autoEndgameEligible ||
                    plan.lines.any { it.startsWith("SON4 KESİN HESAP") || it.startsWith("ÖN-SON4 KESİN HESAP") }
                matchStrategySnapshots.add(
                    TurnStrategySnapshot(
                        runNo = runNo,
                        emptyBefore = emptyCount,
                        filledBefore = filled.toSet(),
                        rack = reading.rack.toList(),
                        plannedCells = plan.placements.map { it.cell },
                        isPreEndgameOrEndgame = isExactPhase
                    )
                )
            }
        }

        noteManager.applyPlanGuesses(effectiveBoard, plan.guesses)
        GameLog.i("Game", "planlı tahta görünümü (*=hamle, n=kullanıcı notu, ~=yeşil tahmin, !=bilgisiz):\n" +
            AnalysisFrameHelper.dumpPlanBoard(effectiveBoard, st.known, plan, notes.snapshot(), solvedNotes.snapshot()))

        val solved = effectiveBoard.slots.count { st.emptyIn(it) == 0 || !st.cands[it].isNullOrEmpty() }
        val missingInfoHeld = plan.held.count { it.reason.contains("bilgi", ignoreCase = true) }
        val note = AnalysisFrameHelper.buildAnalysisNote(
            NoteDisplayContext(
                scoreLabel(), scoreMsg, emptyCount, bagAfterOppDraw, histKnown, myTiles,
                oppHeld, oppFresh, scoreTracker.oppSwapApplied, turns, autoEndgameUsed,
                effectiveBoard.orangeSkipped, reading.rack.size, newlyWrong, noteInfo, rackUnread,
                DEBUG_TDK, tdk.ready, tdk.loadError, tdkDebug, missingInfoHeld, autoEndgameEligible, autoSeq,
                oppLiveTiles = effectiveBoard.oppLiveCells.size,
                fairSplitActive = bagEst.fairSplitActive,
                myReserve = bagEst.myReserve,
                oppReserve = bagEst.oppReserve
            )
        )
        val totalMs = System.currentTimeMillis() - tAll
        val endgameActive = turns.endgame || autoEndgameUsed
        if (!oppLivePreview) {
            matchTracker.onAnalysisCompleted(endgameActive, totalMs)
            matchTracker.onTurnPlan(
                runNo = runNo,
                rack = reading.rack.joinToString(""),
                placedCount = plan.placements.size,
                ev = plan.expectedValue,
                myScore = scoreTracker.myScore,
                oppScore = scoreTracker.oppScore,
                endgameActive = endgameActive
            )
            AnalysisFrameHelper.emitTurnPlanEvent(
                plan,
                TurnPlanSummaryMeta(
                    runNo = runNo,
                    rack = reading.rack.joinToString(""),
                    emptyCount = emptyCount,
                    bagAfterOppDraw = bagAfterOppDraw,
                    myScore = scoreTracker.myScore,
                    oppScore = scoreTracker.oppScore,
                    endgameActive = endgameActive,
                    drafts = effectiveBoard.orangeSkipped,
                    dbConflicts = dbConflictCount,
                    totalMs = totalMs,
                    animBadge = effectiveBoard.hasAnimBadge,
                    ghostDowngraded = ghostDowngraded.size,
                    endgameSource = endgameSource,
                    planMs = planMs,
                    oppKnows = dynamicOppKnows,
                    bagMode = bagEst.mode,
                    myReserve = bagEst.myReserve,
                    oppReserve = bagEst.oppReserve,
                    fairSplit = bagEst.fairSplitActive,
                    turnTimerSec = scr.turnTimerSec
                )
            )
        }
        GameLog.recordSessionAnalysis(totalMs)
        AnalysisFrameHelper.recordAnalysisMetrics(
            runNo = runNo,
            timings = AnalysisTimings(gridMs, letterMs, scoreMs, clueMs, planMs, totalMs, pendingMs),
            frameCtx = frameCtx,
            outcome = AnalysisOutcome(
                solved, effectiveBoard.slots.size, dbHits, tdkHits, iconHits, endgameActive, tdkCacheHits.get()
            ),
            emptyCount = emptyCount,
            myScore = scoreTracker.myScore,
            oppScore = scoreTracker.oppScore,
            planEv = plan.expectedValue,
            endgameEligible = turns.endgame || autoEndgameEligible
        )
        GameLog.i("Game", "ANALİZ tamam: ${totalMs}ms | çözülen yuva=$solved/${effectiveBoard.slots.size} | ${GameLog.mem()}")
        AnalysisTrace.clear()
        val hudBadge = HudBadgeFormatter.build(
            fairSplitActive = bagEst.fairSplitActive,
            myReserve = bagEst.myReserve,
            oppReserve = bagEst.oppReserve,
            plan = plan,
            oppLivePreview = oppLivePreview
        )
        return Analysis(effectiveBoard, reading.rack, plan, note, solved, effectiveBoard.slots.size, noteWarn, hudBadge)
    }

    private data class AutoEndgameInput(
        val emptyCount: Int,
        val rest: Int,
        val bagAfterOppDraw: Int,
        val histKnown: Boolean,
        val myTiles: Int,
        val effectiveSon4Banner: Boolean,
        val bannerK: Int?,
        val orangeSkipped: Int,
        val turnChanged: Boolean,
        val emptiedBagOnMyPrevTurn: Boolean,
        val allowMutate: Boolean,
        val hasReserve: Boolean = false
    )

    private data class AutoEndgameState(
        val eligible: Boolean,
        val seq: List<Boolean>,
        val source: String
    )

    private fun resolveAutoEndgame(input: AutoEndgameInput): AutoEndgameState {
        if (turns.endgame) return AutoEndgameState(false, emptyList(), "manual")
        val eligible = input.orangeSkipped == 0 && input.emptyCount in 1..ENDGAME_EMPTY_LIMIT &&
            (input.rest == 0 || input.effectiveSon4Banner || (!input.hasReserve && input.bagAfterOppDraw == 0))
        if (!eligible) return AutoEndgameState(false, emptyList(), "none")
        if (input.rest == 0) {
            if (input.allowMutate) autoEndgameRemaining = 1
            val src = if (input.bannerK != null) "banner_k=${input.bannerK}" else "last_hand"
            return AutoEndgameState(true, listOf(true), src)
        }
        val (rem, src) = when {
            input.bannerK != null -> input.bannerK to "banner_k=${input.bannerK}"
            autoEndgameRemaining != null && input.turnChanged ->
                ((autoEndgameRemaining ?: 4) - 2).coerceAtLeast(1) to "auto_countdown"
            autoEndgameRemaining != null ->
                (autoEndgameRemaining ?: 4) to "auto_cached"
            else -> when (matchTracker.currentWentFirst) {
                false -> if (input.emptiedBagOnMyPrevTurn) 3 to "auto_even_round" else 5 to "auto_odd_round"
                true -> 4 to "auto_even_round"
                null -> 4 to "auto_default"
            }
        }
        if (input.allowMutate) autoEndgameRemaining = rem
        return AutoEndgameState(true, TurnTracker.seqOfLength(rem), src)
    }

    private suspend fun learnOrQueueAfterClues(
        bmp: Bitmap,
        board: ParsedBoard,
        known: Map<CellPos, Char>,
        relaxedSnapshot: Set<CellPos> = relaxedCells
    ) {
        if (PendingStore.confirmEnabled(appCtx)) {
            runCatching { recordPending(bmp, board, known, relaxedSnapshot = relaxedSnapshot) }
                .onFailure { GameLog.e("Pending", "onay listesi yazılamadı (analiz sürüyor)", it) }
            return
        }
        val beforeLearn = db.size()
        var autoSkippedDict = 0
        val autoBatch = ArrayList<Pair<String, String>>()
        for (s in board.slots) {
            if (s.cells.all { it in known && it !in relaxedSnapshot }) {
                val word = s.cells.mapNotNull { known[it] }.joinToString("")
                if (word.length != s.cells.size) continue
                if (s.length >= 3 && tdk.ready && !tdk.isWord(word)) {
                    autoSkippedDict++
                    GameLog.w("AutoLearn", "yuva ${slotName(s)} sözlükte yok, kaydedilmedi: \"$word\"")
                    continue
                }
                val (ck, clue) = clueFor(bmp, s)
                val resolved = resolveClueKey(ck, clue)
                if (ClueDb.textKey(ocrCache[ck] ?: "") == null) {
                    iconClassifier.registerLearnedExample(BitmapPixelSource(clue), word)
                }
                GameLog.d("AutoLearn", "yuva ${slotName(s)} tamamen dolu → kontrol/kayıt: \"$word\" ipucu=${ClueDb.shortId(resolved)}")
                autoBatch.add(resolved to word)
            }
        }
        if (autoBatch.isNotEmpty()) db.putAll(autoBatch)
        val addedLearn = db.size() - beforeLearn
        if (addedLearn > 0 || autoSkippedDict > 0) {
            GameLog.i("AutoLearn", "otomatik öğrenme özeti: +$addedLearn yeni kelime, sözlük dışı atlanan=$autoSkippedDict (toplam=${db.size()})")
        }
    }

    private data class SlotLocalResult(
        val slot: WordSlot,
        val cands: List<Candidate>?,
        val tdkHit: Boolean = false,
        val dbHit: Boolean = false,
        val iconHit: Boolean = false,
        val debugLine: String? = null
    )

    private fun resolveTdkCandidates(
        s: WordSlot,
        key: String,
        ckey: String,
        pattern: String,
        text: String,
        affix: String?
    ): Pair<List<Candidate>?, String?> {
        val patCacheKey = if (affix.isNullOrEmpty() && text.isNotEmpty()) "$key|$pattern" else null
        val cachedTdk = if (patCacheKey != null) tdkPatternCache[patCacheKey] else null
        if (cachedTdk != null) {
            tdkCacheHits.incrementAndGet()
            return cachedTdk.takeIf { it.isNotEmpty() } to null
        }
        val res = if (!affix.isNullOrEmpty()) {
            val primary = tdk.solvePicAffix(affix, s.length, pattern)
            val fallback = picAffixFallbackCache[ckey]
            if (primary.candidates == null && !fallback.isNullOrEmpty()) tdk.solvePicAffix(fallback, s.length, pattern) else primary
        } else {
            tdk.solve(text, s.length, pattern)
        }
        val t = res.candidates
        val clueDesc = if (!affix.isNullOrEmpty()) "<resim-ek:$affix>" else text.take(60)
        val statusTxt = if (t == null) "TDK ÇÖZEMEDİ (${res.reason})" else "TDK çözdü: " + t.take(5).joinToString(",") { it.word }
        GameLog.i("Clue", "${slotName(s)} desen=$pattern ipucu=${ClueDb.shortId(ckey)} OCR=\"$clueDesc\" → $statusTxt")
        val dbg = if (DEBUG_TDK) "${s.length}h \"$clueDesc\" → ${res.reason}" else null
        if (patCacheKey != null) tdkPatternCache[patCacheKey] = t.orEmpty()
        return t to dbg
    }

    /**
     * Yerel çözüm: 1) bellek  2) telefondaki veritabanı  3) TDK sözlüğü.
     * Durumsuz [SlotLocalResult] döner (eşzamanlı çağrılar için güvenli).
     */
    private suspend fun localCands(s: WordSlot, key: String, ckey: String, pattern: String, crop: Bitmap): SlotLocalResult {
        // Tahtadan okunan harf nokta/çengel kaçırmış olabilir (Ö→O, İ→I…): onları uyumlu say.
        fun fits(w: String) = w.length == pattern.length &&
            w.indices.all { pattern[it] == '?' || boardLetterFits(pattern[it], w[it]) }

        // 1) Bellek: kayıtlı adaylar, tahtadaki yeni harflere göre elenir.
        candCache[key]?.let { c ->
            val f = c.filter { fits(it.word) }
            val ocrTxt = ocrCache[ckey]?.take(50) ?: if (ckey in ocrEmpty) "<resim/boş>" else "<okunmadı>"
            GameLog.d("Clue", "${slotName(s)} desen=$pattern ipucu=${ClueDb.shortId(ckey)} OCR=\"$ocrTxt\": bellekte ${c.size} aday, desene uyan ${f.size} [${f.take(5).joinToString(",") { it.word }}]")
            if (f.isNotEmpty()) return SlotLocalResult(s, f)
        }

        // 2) Telefondaki veritabanı (yazılı ipuçlarında metin anahtarı öncelikli, eski kayıtlar için görsel anahtar yedek)
        fun filterDb(list: List<String>) = list.distinct()
            .filter { fits(it) && (s.length < 3 || !tdk.ready || tdk.isWord(it)) }
        val text = readClueText(ckey, crop)
        val txtKey = ClueDb.textKey(text)
        val txtHit = if (txtKey != null) filterDb(dbWords(txtKey, s.length)) else emptyList()
        // Metin anahtarı bulunsa bile yüksek güvenli eski görsel kayıttaki ek cevapları (ör. AH + AY) birleştir.
        val strictVisExtra = if (txtHit.isNotEmpty()) {
            filterDb(db.get(ckey, s.length, maxVisualRatio = 0.68))
                .filter { w -> txtHit.none { it.equals(w, ignoreCase = true) } }
        } else {
            emptyList()
        }
        val hit = if (txtHit.isNotEmpty()) (txtHit + strictVisExtra) else filterDb(dbWords(ckey, s.length))
        val logKey = txtKey ?: ckey
        val hitSrc = when {
            txtHit.isNotEmpty() && strictVisExtra.isNotEmpty() -> "metin+görsel"
            txtHit.isNotEmpty() -> "metin"
            hit.isNotEmpty() -> "görsel"
            else -> "yok"
        }
        GameLog.d("Clue", "${slotName(s)} desen=$pattern ipucu=${ClueDb.shortId(logKey)} OCR=\"${text.take(50)}\": veritabanı($hitSrc) → ${if (hit.isEmpty()) "bulunamadı" else hit.joinToString(",")}")
        if (hit.isNotEmpty()) {
            val dbg = if (DEBUG_TDK) "${s.length}h → kayıtlı veritabanından: ${hit.take(3).joinToString(",")}" else null
            val dbCands = hit.map { Candidate(it, 1.0, fromDb = true) }
            val merged = if ('_' in text && tdk.ready) {
                val extra = tdk.solve(text, s.length, pattern).candidates.orEmpty()
                    .filter { e -> hit.none { it.equals(e.word, ignoreCase = true) } }
                    .map { Candidate(it.word, it.weight * 0.90, fromDb = true) }
                dbCands + extra
            } else dbCands
            candCache[key] = merged
            return SlotLocalResult(s, merged, dbHit = true, debugLine = dbg)
        }

        // 3) TDK sözlüğü: ipucu yazısı bir kez okunur (OCR), her seferinde güncel desenle aranır.
        //    Güven düşükse / resimli ipucuysa null döner (resimli harf çıkarmada ek deseni denenir).
        if (tdk.ready) {
            val affix = if (text.isEmpty()) picAffixCache[ckey] else null
            val (t, dbg) = resolveTdkCandidates(s, key, ckey, pattern, text, affix)
            if (t != null) return SlotLocalResult(s, t, tdkHit = true, debugLine = dbg)
            val patRes = if (pattern.any { it != '?' }) tdk.solveByPatternOnly(s.length, pattern) else null
            val patCands = patRes?.candidates
            if (patCands != null) {
                GameLog.i("Clue", "${slotName(s)} desen=$pattern ipucu=${ClueDb.shortId(ckey)} → ${patRes.reason}")
                GameLog.event(
                    "pattern_fallback_hit",
                    mapOf("slot" to slotName(s), "pattern" to pattern, "top" to patCands.first().word, "count" to patCands.size)
                )
                return SlotLocalResult(s, patCands, tdkHit = true, debugLine = "${s.length}h → ${patRes.reason}")
            }
            if (text.isEmpty() && affix.isNullOrEmpty() && ckey !in picSubClues) {
                AnalysisFrameHelper.classifyPictureIconCached(
                    iconClassifier, tdk, s, ckey, pattern, crop, DEBUG_TDK, iconPredictCache, iconEventLogged
                )?.let { return SlotLocalResult(s, it.first, iconHit = true, debugLine = it.second) }
            }
            return SlotLocalResult(s, null, debugLine = dbg)
        }

        if (text.isEmpty() && ckey !in picSubClues) {
            AnalysisFrameHelper.classifyPictureIconCached(
                iconClassifier, tdk, s, ckey, pattern, crop, DEBUG_TDK, iconPredictCache, iconEventLogged
            )?.let { return SlotLocalResult(s, it.first, iconHit = true, debugLine = it.second) }
        }
        val dbg = if (DEBUG_TDK) "${s.length}h → sözlük yüklü değil" else null
        return SlotLocalResult(s, null, debugLine = dbg)
    }
}
