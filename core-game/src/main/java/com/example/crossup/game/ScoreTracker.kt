package com.example.crossup.game

import com.example.crossup.logging.CoreLog
import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.Dir
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.WordSlot

fun slotName(s: WordSlot) =
    "${if (s.dir == Dir.ACROSS) "→" else "↓"}(${s.clueCell.r + 1},${s.clueCell.c + 1})×${s.length}"

/**
 * İki analiz arasındaki tahta ve raf farkından puanları, hamle sahipliğini ve
 * rakibin elindeki/değiştirdiği taş sayısını takip eder (saf Kotlin).
 */
class ScoreTracker {
    var myScore = 0
        private set
    var oppScore = 0
        private set
    var prevFilled: Set<CellPos>? = null
        private set
    var prevRack = ""
        private set
    var prevPlan: Plan? = null
        private set
    var lastWasMidTurnDraft = false
        private set
    var prevScreenMyScore: Int? = null
        private set
    var prevScreenOppScore: Int? = null
        private set
    private var prevMyScreenFresh = false
    private var prevOppScreenFresh = false

    // ---------- Rakibin eli takibi ----------
    // KURAL: oynayan kişiye harfler hemen tamamlanmaz. Rakip oynadıktan sonra elinde (6 - oynadığı)
    // harf KALIR; sırası tekrar gelince eksikler torbadan rastgele verilir.
    /** Rakibin son turda tahtaya koyduğu harf sayısı. -1 = bilinmiyor (ilk analiz). */
    var oppLastPlayed = -1
        private set
    /** Kullanıcının "Rkp değiştirdi" tuşuyla bildirdiği, bir sonraki Analiz'de kullanılacak sayı. */
    var oppSwapPending = 0
        private set
    /** Son turda rakibin değiştirdiği harf sayısı (Analiz'de uygulanmış hali). */
    var oppSwapApplied = 0
        private set
    /** Bu analizde yeni bir tur algılandı mı (tahtaya harf eklendi veya raf değişti). */
    var turnChanged = false
        private set
    /** Bu analizde rakibin tahtaya koyduğu harf sayısı (rakip harf koyduysa değiştirmiş olamaz: ya koyar ya değiştirir). */
    var oppCellsNow = 0
        private set
    /** Bu analizde benim tahtaya yerleştirdiğim doğrulanan hücreler (plan dışına çıkılıp çıkılmadığını anlamak için). */
    var lastMineCells: Set<CellPos> = emptySet()
        private set
    /** Bu analizde benim gerçekten hamle yaptığım algılandı mı (rakip ilk oynadıysa false). */
    var lastIPlayed = false
        private set

    /** Ekran skoru hesaplanandan küçük geldiğinde tahmin edilen yanlış harf cezası (1..5). */
    var lastWrongFromScore = 0
        private set

    /** Rakip ekran skoru hesaplanandan küçük geldiğinde tahmin edilen rakip yanlış harf cezası. */
    var lastOppWrongFromScore = 0
        private set

    /** Rakibin 6/6 harfli kesin hesabı mid-animasyon düşük ekran skoruna karşı korundu mu. */
    var lastOppAnimGuarded = false
        private set

    /** Bu analizde ekran skoru ile hesaplanan skor arasında sapma (eşitleme) sayısı. */
    var lastScoreDriftCount = 0
        private set

    /** Kullanıcının önceki plandan farklı yerleştirdiği hamleler (ör. M→(5,3) yerine M→(5,7)). */
    var lastPlanDeviations: List<String> = emptyList()
        private set

    val opponentProfile = OpponentProfile()

    val histKnown: Boolean
        get() = oppLastPlayed >= 0 || oppSwapApplied > 0

    /**
     * Rakip son turunda harf değiştirdiyse (tahtada görünmez) her basışta +1; 6'dan sonra sıfırlanır.
     * KURAL: harf değiştirmek o turun hamlesidir; rakip değiştirdiyse harf koymamıştır, sıra bana geçmiştir.
     */
    fun addOppSwap(): String {
        oppSwapPending = if (oppSwapPending >= 6) 0 else oppSwapPending + 1
        CoreLog.i("Game", "BUTON etkisi: rakip harf değiştirdi → bekleyen değişim=$oppSwapPending (bir sonraki Analiz'de uygulanır)")
        return if (oppSwapPending == 0) "Rakip harf değiştirmedi olarak işaretlendi."
        else "Rakip son turda $oppSwapPending harf değiştirdi (hamlesi buydu, harf koymadı). (Şimdi Analiz'e bas.)"
    }

    fun scoreLabel(): String = "Skor: ben $myScore – rakip $oppScore"

    /** Elle skor düzeltme (rakibin yanlış harfleri gibi görünmeyen şeyler için). */
    fun adjustScore(me: Boolean, delta: Int): String {
        if (me) myScore += delta else oppScore += delta
        CoreLog.i("Score", "elle skor düzeltme: ${if (me) "ben" else "rakip"} ${if (delta > 0) "+" else ""}$delta → ${scoreLabel()}")
        return scoreLabel()
    }

    fun reset() {
        myScore = 0; oppScore = 0
        prevFilled = null; prevPlan = null; prevRack = ""; lastWasMidTurnDraft = false
        prevScreenMyScore = null; prevScreenOppScore = null
        prevMyScreenFresh = false; prevOppScreenFresh = false
        oppLastPlayed = -1; oppSwapPending = 0; oppSwapApplied = 0
        turnChanged = false; oppCellsNow = 0; lastMineCells = emptySet(); lastIPlayed = false
        lastWrongFromScore = 0; lastOppWrongFromScore = 0; lastOppAnimGuarded = false
        lastScoreDriftCount = 0
        lastPlanDeviations = emptyList()
        opponentProfile.reset()
    }

    fun applyPendingOppSwap() {
        if (oppSwapPending > 0) {
            if (oppCellsNow > 0) {
                // Rakip tahtaya harf koyduysa aynı turda harf değiştirmiş olamaz (hamle ya biri ya diğeri).
                CoreLog.w("Game", "rakip $oppCellsNow harf koymuş; 'harf değiştirdi' işareti ($oppSwapPending) yok sayıldı")
                oppSwapApplied = 0
            } else {
                // Rakibin hamlesi harf değiştirmekti: tahtaya harf koymadı, sıra bana geçti.
                oppSwapApplied = oppSwapPending
                oppLastPlayed = 0
                opponentProfile.observeTurn(0, 0, 0)
                turnChanged = true
            }
            oppSwapPending = 0
        } else if (turnChanged) {
            oppSwapApplied = 0
        }
        CoreLog.d("Game", "rakip değiştirme: uygulanan=$oppSwapApplied bekleyen=$oppSwapPending turnChanged=$turnChanged")
    }

    fun estimateOppHeld(): Int =
        if (histKnown) (6 - maxOf(0, oppLastPlayed) - oppSwapApplied).coerceIn(0, 6) else 0

    fun recordPlan(plan: Plan) {
        if (!lastWasMidTurnDraft) prevPlan = plan
    }

    private data class SafeScreenScores(
        val scrMy: Int?,
        val scrOpp: Int?,
        val oppScoredZero: Boolean
    )

    private fun validateScreenScores(
        filledNow: Set<CellPos>,
        pf: Set<CellPos>?,
        scrMy: Int?,
        scrOpp: Int?,
        psm: Int?,
        pso: Int?
    ): SafeScreenScores {
        val newCountEst = if (pf == null) filledNow.size else filledNow.count { it !in pf }
        val maxPossibleGain = if (newCountEst > 0) {
            newCountEst * 3 + ((newCountEst + 5) / 6) * BONUS_6_LETTERS + 6
        } else {
            30
        }
        val baseMy = if (pf == null) 0 else minOf(myScore, psm ?: myScore)
        val baseOpp = if (pf == null) 0 else minOf(oppScore, pso ?: oppScore)
        val scrMyJumpBad = scrMy != null && scrMy > baseMy + maxPossibleGain
        val scrOppJumpBad = scrOpp != null && scrOpp > baseOpp + maxPossibleGain
        if (scrMyJumpBad) {
            CoreLog.w("Score", "benim ekran skoru imkansız sıçrama (OCR hatası?): ekran=$scrMy > taban=$baseMy + üstSınır=$maxPossibleGain → yoksayıldı")
        }
        if (scrOppJumpBad) {
            CoreLog.w("Score", "rakip ekran skoru imkansız sıçrama (OCR hatası?): ekran=$scrOpp > taban=$baseOpp + üstSınır=$maxPossibleGain → yoksayıldı")
        }
        val safeScrMy = if (scrMyJumpBad) null else scrMy
        val safeScrOpp = if (scrOppJumpBad) null else scrOpp
        val oppScoredZero = safeScrOpp != null && pso != null && safeScrOpp == pso
        return SafeScreenScores(safeScrMy, safeScrOpp, oppScoredZero)
    }

    private fun handleNewCells(
        board: ParsedBoard,
        st: GameState,
        filledNow: Set<CellPos>,
        newCells: List<CellPos>,
        rackNow: String,
        rackUnread: Int,
        oldPlan: Plan?,
        safe: SafeScreenScores,
        psm: Int?,
        pso: Int?,
        oppScoreStable: Boolean
    ): String {
        val safeScrMy = safe.scrMy
        val safeScrOpp = safe.scrOpp
        val oppScoredZero = safe.oppScoredZero
        val iPlayed = detectWhetherIPlayed(newCells, rackNow, oldPlan, safeScrMy, psm, oppScoredZero)
        lastIPlayed = iPlayed
        val mine = HashSet<CellPos>()
        val mineLetters = ArrayList<Char>()
        if (iPlayed) {
            collectPlannedMineCells(oldPlan, newCells, st, mine, mineLetters)
            val myScoredOnScreen = safeScrMy != null && psm != null && safeScrMy > psm
            if ((mine.isNotEmpty() || oppScoredZero || myScoredOnScreen) && rackUnread == 0 && prevRack.isNotEmpty() && mine.size < 6) {
                collectRackDiffCells(newCells, rackNow, st, mine, mineLetters)
                collectRedrawnCells(newCells, st, oppScoredZero, safeScrOpp, mine, mineLetters)
            }
        }
        val opp = newCells.filterTo(HashSet()) { it !in mine }
        val myBaseline = if (prevMyScreenFresh && psm != null) psm else myScore
        val oppBaseline = if (prevOppScreenFresh && pso != null) pso else oppScore
        val myScreenReliable = safeScrMy != null && safeScrMy >= myBaseline
        val oppScreenReliable = safeScrOpp != null && !board.hasAnimBadge && oppScoreStable && safeScrOpp >= oppBaseline
        val plannedCells = oldPlan?.placements?.map { it.cell }?.toSet().orEmpty()
        if (iPlayed && mine.size < 6 && rackUnread == 0 && prevRack.isNotEmpty() && myScreenReliable) {
            val actMy = safeScrMy!! - myBaseline
            val actOpp = if (oppScreenReliable) safeScrOpp!! - oppBaseline else null
            reconcileRedrawnMineCells(
                ReconcileInput(board, st, filledNow, mine, opp, plannedCells, prevRack, actMy, actOpp)
            )
        }
        if (iPlayed && mine.isNotEmpty() && opp.isNotEmpty() && myScreenReliable) {
            val actMy = safeScrMy!! - myBaseline
            val actOpp = if (oppScreenReliable) safeScrOpp!! - oppBaseline else null
            reconcileSameLetterSwaps(
                ReconcileInput(board, st, filledNow, mine, opp, plannedCells, prevRack, actMy, actOpp)
            )
        }
        lastMineCells = mine
        logOwnership(st, mine, opp)
        val deltas = calcDeltas(board, st, filledNow, mine, opp, logCompleted = true)
        val prevMy = myScore
        val prevOpp = oppScore
        myScore += deltas.dMine
        oppScore += deltas.dOpp
        syncScoresWithScreen(
            mineCount = mine.size,
            oppCount = opp.size,
            oppFinLetters = deltas.finOppCount,
            prevOpp = prevOpp,
            safeScrMy = safeScrMy,
            psm = psm,
            safeScrOpp = safeScrOpp,
            pso = pso,
            oppScoreStable = oppScoreStable,
            animBadgeVisible = board.hasAnimBadge
        )
        val shownMine = myScore - prevMy
        val shownOpp = oppScore - prevOpp
        recordPlanDeviations(iPlayed, oldPlan, mine, st, shownMine, deltas.dMine)
        CoreLog.i(
            "Score",
            "SKOR GÜNCELLENDİ: ben ${fmtSigned(shownMine)} (hesap=+${deltas.dMine}, harf=${mine.size}, bitiren harf=${deltas.finMineCount}), " +
                "rakip ${fmtSigned(shownOpp)} (hesap=+${deltas.dOpp}, harf=${opp.size}, bitiren harf=${deltas.finOppCount}) → " +
                "ben=$myScore rakip=$oppScore | rakibin son turda koyduğu harf=${opp.size}"
        )
        oppLastPlayed = opp.size
        oppCellsNow = opp.size
        if (opp.isNotEmpty()) {
            opponentProfile.observeTurn(opp.size, deltas.finOppCount, shownOpp.coerceAtLeast(0), lastOppWrongFromScore)
        }
        turnChanged = true
        return "son hamleler: ben ${fmtSigned(shownMine)}, rakip ${fmtSigned(shownOpp)}"
    }

    private fun fmtSigned(d: Int): String = if (d >= 0) "+$d" else "$d"

    private fun detectWhetherIPlayed(
        newCells: List<CellPos>,
        rackNow: String,
        oldPlan: Plan?,
        safeScrMy: Int?,
        psm: Int?,
        oppScoredZero: Boolean
    ): Boolean {
        val myScoredOnScreen = safeScrMy != null && psm != null && safeScrMy > psm
        val myScoredZero = safeScrMy != null && psm != null && safeScrMy == psm
        val rackChanged = rackNow != prevRack
        val hasOldPlan = oldPlan != null && oldPlan.placements.isNotEmpty()
        val byScreen = (oppScoredZero || myScoredOnScreen) && (newCells.size <= 6 || myScoredOnScreen)
        val iPlayed = !myScoredZero && rackChanged && (hasOldPlan || byScreen)
        CoreLog.i(
            "Score",
            "ben oynadım mı=$iPlayed (önceki plan yerleştirme=${oldPlan?.placements?.size ?: 0}, raf değişti=$rackChanged, " +
                "ekranRakipSıfırFark=$oppScoredZero, ekranBenSıfırFark=$myScoredZero, ekranBenArtış=$myScoredOnScreen)"
        )
        return iPlayed
    }

    private fun logOwnership(st: GameState, mine: Set<CellPos>, opp: Set<CellPos>) {
        val mineTxt = mine.joinToString(" ") { "(${it.r + 1},${it.c + 1})=${st.known[it] ?: '?'}" }
        val oppTxt = opp.joinToString(" ") { "(${it.r + 1},${it.c + 1})=${st.known[it] ?: '?'}" }
        CoreLog.i("Score", "hücre sahipliği: benim=[$mineTxt] rakibin=[$oppTxt]")
    }

    private fun collectPlannedMineCells(
        oldPlan: Plan?,
        newCells: List<CellPos>,
        st: GameState,
        mine: MutableSet<CellPos>,
        mineLetters: MutableList<Char>
    ) {
        if (oldPlan == null) return
        for (pl in oldPlan.placements) {
            if (pl.cell !in newCells) continue
            val k = st.known[pl.cell]
            if (k == null || k.uppercaseChar() == pl.letter.uppercaseChar()) {
                mine.add(pl.cell)
                mineLetters.add(k?.uppercaseChar() ?: pl.letter.uppercaseChar())
            }
        }
    }

    private fun collectRackDiffCells(
        newCells: List<CellPos>,
        rackNow: String,
        st: GameState,
        mine: MutableSet<CellPos>,
        mineLetters: MutableList<Char>
    ) {
        val need = HashMap<Char, Int>()
        for (ch in prevRack) need[ch] = (need[ch] ?: 0) + 1
        for (ch in rackNow) decrementChar(need, ch)
        for (ch in mineLetters) decrementChar(need, ch)
        for ((ch, count) in need) {
            var rem = count
            for (c in newCells) {
                if (rem <= 0 || mine.size >= 6) break
                if (c in mine || st.known[c]?.uppercaseChar() != ch) continue
                mine.add(c); mineLetters.add(ch); rem--
                CoreLog.i("Score", "plan dışı kendi harfim raf farkından eşlendi: $ch→(${c.r + 1},${c.c + 1})")
            }
        }
    }

    private fun collectRedrawnCells(
        newCells: List<CellPos>,
        st: GameState,
        oppScoredZero: Boolean,
        safeScrOpp: Int?,
        mine: MutableSet<CellPos>,
        mineLetters: MutableList<Char>
    ) {
        if (mine.size >= 6) return
        val remCells = newCells.filter { it !in mine }
        if (remCells.isEmpty() || remCells.size > 6 - mine.size) return
        val remPool = remainingRackPool(prevRack, mine, st).toMutableMap()
        val temp = HashMap(remPool)
        val allFit = remCells.all { c ->
            val ch = st.known[c]?.uppercaseChar() ?: return@all false
            decrementChar(temp, ch)
        }
        val allowRedrawn = oppScoredZero || (safeScrOpp == null && newCells.size == 6 && prevRack.length == 6 && allFit)
        if (!allowRedrawn) return
        for (c in remCells) {
            if (mine.size >= 6) break
            val ch = st.known[c]?.uppercaseChar() ?: continue
            if (decrementChar(remPool, ch)) {
                mine.add(c); mineLetters.add(ch)
                CoreLog.i("Score", "plan dışı kendi harfim (aynı harf torbadan yeniden çekilmiş) eşlendi: $ch→(${c.r + 1},${c.c + 1})")
            }
        }
    }

    private fun decrementChar(map: MutableMap<Char, Int>, ch: Char): Boolean {
        val v = map[ch] ?: 0
        if (v <= 0) return false
        if (v == 1) map.remove(ch) else map[ch] = v - 1
        return true
    }

    private fun shouldSyncSide(screen: Int?, prevScreen: Int?, calc: Int, tileCount: Int): Boolean {
        if (screen == null || screen == calc) return false
        if (prevScreen != null && screen > prevScreen) return true
        return tileCount > 0 && screen >= (prevScreen ?: 0) && screen < calc
    }

    private fun syncScoresWithScreen(
        mineCount: Int,
        oppCount: Int,
        oppFinLetters: Int,
        prevOpp: Int,
        safeScrMy: Int?,
        psm: Int?,
        safeScrOpp: Int?,
        pso: Int?,
        oppScoreStable: Boolean,
        animBadgeVisible: Boolean
    ) {
        val myRegressed = safeScrMy != null && psm != null && safeScrMy < psm
        val oppRegressed = safeScrOpp != null && pso != null && safeScrOpp < pso
        if (myRegressed || oppRegressed) {
            CoreLog.w("Score", "ekran skoru geriledi (bildirim örtmesi?): ekran=${safeScrMy ?: "?"}-${safeScrOpp ?: "?"} < önceki=${psm ?: "?"}-${pso ?: "?"} → eşitleme atlandı")
            return
        }
        if (shouldSyncSide(safeScrMy, psm, myScore, mineCount)) {
            syncMySide(safeScrMy!!, mineCount)
        }
        if (shouldSyncSide(safeScrOpp, pso, oppScore, oppCount)) {
            syncOppSide(safeScrOpp!!, oppCount, oppFinLetters, prevOpp, oppScoreStable, animBadgeVisible)
        }
        if ((safeScrMy != null && safeScrMy != myScore) || (safeScrOpp != null && safeScrOpp != oppScore)) {
            CoreLog.d("Score", "ekran skoru eşitlenmedi: benim(tahmin=$myScore,ekran=${safeScrMy ?: "?"}) rakip(tahmin=$oppScore,ekran=${safeScrOpp ?: "?"})")
        }
    }

    private fun syncMySide(screenMy: Int, mineCount: Int) {
        val diff = myScore - screenMy
        if (mineCount > 0 && screenMy < myScore && diff in 1..maxOf(1, 6 - mineCount)) {
            lastWrongFromScore = diff
        }
        lastScoreDriftCount++
        CoreLog.i("Score", "benim skor ekran skoruyla eşitlendi: tahmin=$myScore → ekran=$screenMy")
        CoreLog.event(
            "score_drift",
            mapOf("side" to "me", "calc" to myScore, "screen" to screenMy, "action" to "synced", "wrongEst" to lastWrongFromScore)
        )
        myScore = screenMy
    }

    private fun syncOppSide(
        screenOpp: Int,
        oppCount: Int,
        oppFinLetters: Int,
        prevOpp: Int,
        oppScoreStable: Boolean,
        animBadgeVisible: Boolean
    ) {
        val isSingleTurnOpp = oppCount in 1..6
        val missingOnlyWordBonuses = oppFinLetters > 0 &&
            (oppScore - screenOpp) in 1..oppFinLetters &&
            (screenOpp - prevOpp) >= oppCount
        val animGuard = screenOpp < oppScore &&
            screenOpp >= prevOpp &&
            isSingleTurnOpp &&
            (oppCount == 6 || !oppScoreStable || animBadgeVisible || missingOnlyWordBonuses)
        if (animGuard) {
            lastOppAnimGuarded = true
            CoreLog.i(
                "Score",
                "rakip ekran skoru animasyon halinde (ekran=$screenOpp < kesinHesap=$oppScore, " +
                    "harf=$oppCount/6, bitiren=$oppFinLetters, rozet=$animBadgeVisible, kararlı=$oppScoreStable) → hesap korundu"
            )
            CoreLog.event(
                "score_animation_guarded",
                mapOf(
                    "calc" to oppScore,
                    "screen" to screenOpp,
                    "oppTiles" to oppCount,
                    "oppFin" to oppFinLetters,
                    "animBadge" to animBadgeVisible,
                    "stable" to oppScoreStable
                )
            )
            return
        }
        val canBeOppWrong = !animGuard && oppCount in 1..6 && oppFinLetters == 0
        val oppWrongPenalty = canBeOppWrong &&
            screenOpp in prevOpp until oppScore &&
            (oppScore - screenOpp) in 1..maxOf(2, 6 - oppCount)
        if (oppWrongPenalty) {
            val est = oppScore - screenOpp
            lastOppWrongFromScore = est
            CoreLog.i("Score", "rakip yanlış harf cezası (-$est): hesap=$oppScore → ekran=$screenOpp")
            CoreLog.event(
                "opp_wrong_guess",
                mapOf("calc" to oppScore, "screen" to screenOpp, "wrongEst" to est, "oppTiles" to oppCount)
            )
            oppScore = screenOpp
            return
        }
        lastScoreDriftCount++
        CoreLog.i("Score", "rakip skoru ekran skoruyla eşitlendi: tahmin=$oppScore → ekran=$screenOpp")
        CoreLog.event(
            "score_drift",
            mapOf("side" to "opp", "calc" to oppScore, "screen" to screenOpp, "action" to "synced")
        )
        oppScore = screenOpp
    }

    private fun handleRackOnlyChange(board: ParsedBoard, rackNow: String, oldPlan: Plan?): Boolean {
        val isSubRack = board.orangeSkipped > 0 && rackNow.length + board.orangeSkipped <= prevRack.length && run {
            val counts = HashMap<Char, Int>()
            for (ch in prevRack) counts[ch] = (counts[ch] ?: 0) + 1
            rackNow.all { ch -> decrementChar(counts, ch) }
        }
        return when {
            isSubRack -> {
                CoreLog.i("Score", "tahtada ${board.orangeSkipped} onaylanmamış turuncu taş var → raf farkı aynı tur içi yerleştirme, tur değişmedi")
                true
            }
            oldPlan != null && oldPlan.swap.isNotEmpty() -> {
                CoreLog.i("Score", "tahtaya yeni harf yok, rafım değişti ve planım HARF DEĞİŞTİRMEKTİ → kendi değiştirmem (hamlem bitti, sıra rakipte)")
                false
            }
            else -> {
                CoreLog.i("Score", "tahtaya yeni harf yok ama rafım değişti → rakip harf koymadı (pas/değiştirme)")
                oppLastPlayed = 0
                turnChanged = true
                false
            }
        }
    }

    private fun syncWhenBoardUnchanged(safeScrMy: Int?, psm: Int?, safeScrOpp: Int?, pso: Int?) {
        val myRegressed = safeScrMy != null && psm != null && safeScrMy < psm
        val oppRegressed = safeScrOpp != null && pso != null && safeScrOpp < pso
        if (myRegressed || oppRegressed) return
        if (safeScrMy != null && safeScrMy > myScore) {
            CoreLog.i("Score", "benim skor ekran skoruyla eşitlendi (tahta değişmedi): tahmin=$myScore → ekran=$safeScrMy")
            myScore = safeScrMy
        }
        if (safeScrOpp != null && safeScrOpp > oppScore) {
            CoreLog.i("Score", "rakip skoru ekran skoruyla eşitlendi (tahta değişmedi): tahmin=$oppScore → ekran=$safeScrOpp")
            oppScore = safeScrOpp
        }
    }

    /**
     * İki analiz arasında tahtaya eklenen hücrelerden puanları günceller.
     * Raf değiştiyse ve önceki planımdaki hücreler dolduysa onlar benimdir; kalanlar rakibindir.
     * Rakibin yanlış koyduğu (geri giden) harfler görünmez, gerekirse elle düzelt.
     */
    fun track(
        board: ParsedBoard,
        st: GameState,
        rack: List<Char>,
        rackUnread: Int = 0,
        scrMy: Int? = null,
        scrOpp: Int? = null,
        oppScoreStable: Boolean = true
    ): String {
        val filledNow: Set<CellPos> = board.cellsOf(CellKind.FILLED).toSet()
        val pf = prevFilled
        val oldPlan = prevPlan
        val rackNow = rack.map { it.uppercaseChar() }.sorted().joinToString("")
        var msg = ""
        turnChanged = false; oppCellsNow = 0; lastMineCells = emptySet()
        lastIPlayed = false; lastWrongFromScore = 0; lastOppWrongFromScore = 0
        lastOppAnimGuarded = false; lastScoreDriftCount = 0
        lastPlanDeviations = emptyList()
        val psm = prevScreenMyScore
        val pso = prevScreenOppScore
        val safe = validateScreenScores(filledNow, pf, scrMy, scrOpp, psm, pso)
        CoreLog.i(
            "Score",
            "skor takibi: önceki doluluk=${pf?.size ?: "yok (ilk analiz)"} şimdi=${filledNow.size} raf=$rackNow " +
                "önceki raf=${prevRack.ifEmpty { "yok" }} önceki plan=${oldPlan ?: "yok"} | " +
                "ekranSkor=${safe.scrMy ?: "?"}-${safe.scrOpp ?: "?"} (önceki=${psm ?: "?"}-${pso ?: "?"})"
        )
        if (pf == null) {
            applyInitialScores(filledNow, safe.scrMy, safe.scrOpp)
        }
        var keepPrevRack = false
        if (pf != null) {
            val missingCells = pf.filter { it !in filledNow }
            if (missingCells.isNotEmpty()) {
                CoreLog.w("Score", "önceki analizde dolu olup şimdi BOŞ görünen hücreler (${missingCells.size}): ${missingCells.joinToString(" ") { "(${it.r + 1},${it.c + 1})" }}")
            }
            val newCells = filledNow.filter { it !in pf }
            CoreLog.i("Score", "yeni dolan hücreler (${newCells.size}): ${newCells.joinToString(" ") { "(${it.r + 1},${it.c + 1})=${st.known[it] ?: '?'}" }}")
            if (newCells.isNotEmpty()) {
                msg = handleNewCells(board, st, filledNow, newCells, rackNow, rackUnread, oldPlan, safe, psm, pso, oppScoreStable)
            } else if (prevRack.isNotEmpty() && rackNow != prevRack) {
                keepPrevRack = handleRackOnlyChange(board, rackNow, oldPlan)
            } else {
                syncWhenBoardUnchanged(safe.scrMy, psm, safe.scrOpp, pso)
            }
        }
        updatePrevScreenScores(filledNow, safe.scrMy, psm, safe.scrOpp, pso, lastOppAnimGuarded)
        CoreLog.i("Score", "takip sonucu: turnChanged=$turnChanged skor ben=$myScore rakip=$oppScore rakipSonOynadığı=$oppLastPlayed")
        prevFilled = filledNow
        lastWasMidTurnDraft = keepPrevRack
        if (!keepPrevRack) { prevRack = rackNow; prevPlan = null }
        return msg
    }

    private fun applyInitialScores(filledNow: Set<CellPos>, scrMy: Int?, scrOpp: Int?) {
        if (filledNow.isEmpty()) {
            myScore = 0
            oppScore = 0
        } else {
            if (scrMy != null) myScore = scrMy
            if (scrOpp != null) oppScore = scrOpp
        }
    }

    private fun updatePrevScreenScores(
        filledNow: Set<CellPos>,
        safeScrMy: Int?,
        psm: Int?,
        safeScrOpp: Int?,
        pso: Int?,
        animGuarded: Boolean
    ) {
        val myRegressed = safeScrMy != null && psm != null && safeScrMy < psm
        val oppRegressed = safeScrOpp != null && pso != null && safeScrOpp < pso
        if (filledNow.isEmpty()) {
            prevScreenMyScore = 0
            prevScreenOppScore = 0
            prevMyScreenFresh = true
            prevOppScreenFresh = true
        } else if (!myRegressed && !oppRegressed) {
            prevMyScreenFresh = safeScrMy != null && safeScrMy >= (prevScreenMyScore ?: 0)
            prevOppScreenFresh = safeScrOpp != null && !animGuarded && safeScrOpp >= (prevScreenOppScore ?: 0)
            if (safeScrMy != null && safeScrMy >= (prevScreenMyScore ?: 0)) prevScreenMyScore = safeScrMy
            if (safeScrOpp != null && safeScrOpp >= (prevScreenOppScore ?: 0)) prevScreenOppScore = safeScrOpp
        } else {
            prevMyScreenFresh = false
            prevOppScreenFresh = false
        }
    }

    private data class DeltaBreakdown(
        val dMine: Int,
        val dOpp: Int,
        val finMineCount: Int,
        val finOppCount: Int
    )

    private fun calcDeltas(
        board: ParsedBoard,
        st: GameState,
        filledNow: Set<CellPos>,
        mine: Set<CellPos>,
        opp: Set<CellPos>,
        logCompleted: Boolean
    ): DeltaBreakdown {
        var finMineCount = 0
        var finOppCount = 0
        for (slot in board.slots) {
            var mineInSlot = 0
            var oppInSlot = 0
            var complete = true
            for (c in slot.cells) {
                if (c !in filledNow) complete = false
                if (c in mine) mineInSlot++
                if (c in opp) oppInSlot++
            }
            if (complete && (mineInSlot > 0 || oppInSlot > 0)) {
                if (oppInSlot > 0) finOppCount += oppInSlot else finMineCount += mineInSlot
                if (logCompleted) {
                    val w = slot.cells.map { st.known[it] ?: '?' }.joinToString("")
                    val who = if (oppInSlot > 0) "rakip" else "ben"
                    val cnt = if (oppInSlot > 0) oppInSlot else mineInSlot
                    CoreLog.i("Score", "yuva TAMAMLANDI ${slotName(slot)} kelime=\"$w\" → $who bitirdi (yeni=$cnt harf x +$FINISH_LETTER_POINTS)")
                }
            }
        }
        var dMine = mine.size + finMineCount * (FINISH_LETTER_POINTS - 1)
        var dOpp = opp.size + finOppCount * (FINISH_LETTER_POINTS - 1)
        if (mine.size >= 6) dMine += BONUS_6_LETTERS else if (mine.size >= 5) dMine += BONUS_5_LETTERS
        if (opp.size >= 6) dOpp += BONUS_6_LETTERS else if (opp.size >= 5) dOpp += BONUS_5_LETTERS
        return DeltaBreakdown(dMine, dOpp, finMineCount, finOppCount)
    }

    private class ReconcileInput(
        val board: ParsedBoard,
        val st: GameState,
        val filledNow: Set<CellPos>,
        val mine: MutableSet<CellPos>,
        val opp: MutableSet<CellPos>,
        val plannedCells: Set<CellPos>,
        val prevRack: String,
        val actualMyDelta: Int,
        val actualOppDelta: Int?
    )

    private fun reconcileRedrawnMineCells(inp: ReconcileInput) {
        val base = calcDeltas(inp.board, inp.st, inp.filledNow, inp.mine, inp.opp, logCompleted = false)
        val curMyErr = kotlin.math.abs(base.dMine - inp.actualMyDelta)
        val curOppErr = inp.actualOppDelta?.let { kotlin.math.abs(base.dOpp - it) } ?: 0
        val curErr = curMyErr + curOppErr
        val oppReliable = inp.actualOppDelta != null
        if (curMyErr < 2 && (!oppReliable || curErr < 2)) return

        val remPool = remainingRackPool(inp.prevRack, inp.mine, inp.st)
        val candidates = inp.opp.filter { c ->
            val ch = inp.st.known[c]?.uppercaseChar()
            ch != null && (remPool[ch] ?: 0) > 0
        }
        if (candidates.isEmpty()) return

        val (bestPick, bestErr) = findBestRedrawnPick(inp, candidates, remPool, curErr)
        val bestMyErr = if (bestPick.isEmpty()) curMyErr else {
            val pickSet = bestPick.toSet()
            val d = calcDeltas(inp.board, inp.st, inp.filledNow, inp.mine + pickSet, inp.opp - pickSet, logCompleted = false)
            kotlin.math.abs(d.dMine - inp.actualMyDelta)
        }
        val accept = bestPick.isNotEmpty() &&
            bestMyErr <= curMyErr &&
            (oppReliable || bestMyErr < curMyErr) &&
            (bestErr <= 1 || curErr - bestErr >= 4)
        if (accept) {
            inp.mine.addAll(bestPick)
            inp.opp.removeAll(bestPick.toSet())
            val joined = bestPick.joinToString(" ") { "${inp.st.known[it] ?: '?'}@(${it.r + 1},${it.c + 1})" }
            CoreLog.i("Score", "ekran skoru farkıyla sahiplik düzeltildi (torbadan aynı harf): $joined (hata $curErr → $bestErr)")
            CoreLog.event(
                "score_reconciled",
                mapOf("moved" to joined, "errBefore" to curErr, "errAfter" to bestErr, "myDelta" to inp.actualMyDelta, "oppDelta" to (inp.actualOppDelta ?: -1))
            )
        }
    }

    private fun remainingRackPool(prevRack: String, mine: Set<CellPos>, st: GameState): Map<Char, Int> {
        val remPool = HashMap<Char, Int>()
        for (ch in prevRack) remPool[ch] = (remPool[ch] ?: 0) + 1
        for (c in mine) {
            val ch = st.known[c]?.uppercaseChar() ?: continue
            val v = remPool[ch] ?: 0
            if (v > 1) remPool[ch] = v - 1 else remPool.remove(ch)
        }
        return remPool
    }

    private fun reconcileSameLetterSwaps(inp: ReconcileInput) {
        val base = calcDeltas(inp.board, inp.st, inp.filledNow, inp.mine, inp.opp, logCompleted = false)
        val curMyErr = kotlin.math.abs(base.dMine - inp.actualMyDelta)
        val curOppErr = inp.actualOppDelta?.let { kotlin.math.abs(base.dOpp - it) } ?: 0
        val curErr = curMyErr + curOppErr
        val oppReliable = inp.actualOppDelta != null
        if (curMyErr < 2 && (!oppReliable || curErr < 2)) return

        var bestSwap: Pair<CellPos, CellPos>? = null
        var bestErr = curErr
        var bestMyErr = curMyErr
        var bestOppErr = curOppErr
        for (mCell in inp.mine) {
            val mCh = inp.st.known[mCell]?.uppercaseChar() ?: continue
            for (oCell in inp.opp) {
                val oCh = inp.st.known[oCell]?.uppercaseChar() ?: continue
                if (mCh != oCh) continue
                val trialMine = inp.mine - mCell + oCell
                val trialOpp = inp.opp - oCell + mCell
                val d = calcDeltas(inp.board, inp.st, inp.filledNow, trialMine, trialOpp, logCompleted = false)
                val myErr = kotlin.math.abs(d.dMine - inp.actualMyDelta)
                val oppErr = inp.actualOppDelta?.let { kotlin.math.abs(d.dOpp - it) } ?: 0
                val err = myErr + oppErr
                if (err < bestErr || (err == bestErr && myErr < bestMyErr)) {
                    bestErr = err
                    bestMyErr = myErr
                    bestOppErr = oppErr
                    bestSwap = mCell to oCell
                }
            }
        }
        val swap = bestSwap ?: return
        val movesPlannedCell = swap.first in inp.plannedCells
        val strictOk = if (movesPlannedCell && curMyErr == 0) {
            oppReliable && bestMyErr == 0 && bestOppErr == 0 && curOppErr >= 2
        } else {
            bestErr < curErr &&
                bestMyErr <= curMyErr &&
                (oppReliable || bestMyErr < curMyErr) &&
                (bestErr <= 1 || curErr - bestErr >= 2)
        }
        if (strictOk) {
            inp.mine.remove(swap.first)
            inp.mine.add(swap.second)
            inp.opp.remove(swap.second)
            inp.opp.add(swap.first)
            val ch = inp.st.known[swap.second]?.uppercaseChar() ?: '?'
            val desc = "$ch@(${swap.first.r + 1},${swap.first.c + 1})↔(${swap.second.r + 1},${swap.second.c + 1})"
            CoreLog.i("Score", "ekran skoru farkıyla aynı-harf sahiplik takası: $desc (hata $curErr → $bestErr)")
            CoreLog.event(
                "score_reconciled",
                mapOf("swapped" to desc, "errBefore" to curErr, "errAfter" to bestErr, "myDelta" to inp.actualMyDelta, "oppDelta" to (inp.actualOppDelta ?: -1))
            )
        }
    }

    private fun recordPlanDeviations(
        iPlayed: Boolean,
        oldPlan: Plan?,
        mine: Set<CellPos>,
        st: GameState,
        shownMine: Int,
        calcMine: Int
    ) {
        if (!iPlayed || oldPlan == null || oldPlan.placements.isEmpty()) return
        val plannedCells = oldPlan.placements.map { it.cell }.toSet()
        val offPlan = mine.filter { it !in plannedCells }
        if (offPlan.isEmpty()) return
        val skipped = oldPlan.placements.filter { it.cell !in mine }
        val actualTxt = offPlan.joinToString(" ") { "${st.known[it] ?: '?'}@(${it.r + 1},${it.c + 1})" }
        val plannedTxt = skipped.joinToString(" ") { "${it.letter}@(${it.cell.r + 1},${it.cell.c + 1})" }
        lastPlanDeviations = offPlan.map { "${st.known[it] ?: '?'}→(${it.r + 1},${it.c + 1})" }
        CoreLog.i("Score", "plan dışı hamle: oynanan=[$actualTxt] önerilen=[$plannedTxt] (puan=$shownMine hesap=$calcMine)")
        CoreLog.event(
            "plan_deviation",
            mapOf("planned" to plannedTxt, "actual" to actualTxt, "myDelta" to shownMine, "calcDelta" to calcMine)
        )
    }

    private fun findBestRedrawnPick(
        inp: ReconcileInput,
        candidates: List<CellPos>,
        remPool: Map<Char, Int>,
        curErr: Int
    ): Pair<List<CellPos>, Int> {
        val maxPick = minOf(2, 6 - inp.mine.size, candidates.size)
        var bestPick: List<CellPos> = emptyList()
        var bestErr = curErr

        fun trySubset(pick: List<CellPos>) {
            val pickSet = pick.toSet()
            val d = calcDeltas(inp.board, inp.st, inp.filledNow, inp.mine + pickSet, inp.opp - pickSet, logCompleted = false)
            val myErr = kotlin.math.abs(d.dMine - inp.actualMyDelta)
            val oppErr = inp.actualOppDelta?.let { kotlin.math.abs(d.dOpp - it) } ?: 0
            val err = myErr + oppErr
            if (err < bestErr) {
                bestErr = err
                bestPick = pick
            }
        }

        for (i in candidates.indices) {
            trySubset(listOf(candidates[i]))
            if (maxPick < 2) continue
            val c1 = inp.st.known[candidates[i]]?.uppercaseChar() ?: continue
            for (j in i + 1 until candidates.size) {
                val c2 = inp.st.known[candidates[j]]?.uppercaseChar() ?: continue
                if (c1 != c2 || (remPool[c1] ?: 0) >= 2) {
                    trySubset(listOf(candidates[i], candidates[j]))
                }
            }
        }
        return bestPick to bestErr
    }
}
