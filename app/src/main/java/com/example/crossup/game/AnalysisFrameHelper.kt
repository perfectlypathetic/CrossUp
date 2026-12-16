package com.example.crossup.game

import android.content.Context
import android.graphics.Bitmap
import com.example.crossup.GameLog
import com.example.crossup.ai.IconClassifier
import com.example.crossup.ai.TdkMatcher
import com.example.crossup.logging.AnalysisTrace
import com.example.crossup.logging.PerfSample
import com.example.crossup.logging.SessionAnalysisSample
import com.example.crossup.logging.TelemetryStore
import com.example.crossup.parser.BitmapPixelSource
import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.FrameStabilizer
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.WordSlot

internal data class AnalysisTimings(
    val gridMs: Long,
    val letterMs: Long,
    val scoreMs: Long,
    val clueMs: Long,
    val planMs: Long,
    val totalMs: Long,
    val pendingMs: Long = 0L
)

internal data class AnalysisOutcome(
    val solvedSlots: Int,
    val totalSlots: Int,
    val dbHits: Int,
    val tdkHits: Int,
    val iconHits: Int,
    val endgameUsed: Boolean,
    val tdkCacheHits: Int = 0
)

internal data class LearnAuditContext(
    val matchSeq: Int,
    val turns: List<TurnAuditEntry>,
    val strategySnapshots: List<TurnStrategySnapshot>,
    val scoreDrifts: Int,
    val animGuards: Int,
    val alreadyDone: Boolean,
    val markDone: () -> Unit
)

internal data class TurnPlanSummaryMeta(
    val runNo: Int,
    val rack: String,
    val emptyCount: Int,
    val bagAfterOppDraw: Int,
    val myScore: Int,
    val oppScore: Int,
    val endgameActive: Boolean,
    val drafts: Int,
    val dbConflicts: Int,
    val totalMs: Long,
    val animBadge: Boolean = false,
    val ghostDowngraded: Int = 0,
    val endgameSource: String = "",
    val planMs: Long = 0L,
    val oppKnows: Double = 0.85,
    val bagMode: String = "",
    val myReserve: Int = 0,
    val oppReserve: Int = 0,
    val fairSplit: Boolean = false,
    val turnTimerSec: Int? = null
)

internal data class CaptureFrameContext(
    val secondaryBmp: Bitmap?,
    val stabilityRetries: Int,
    val frameStable: Boolean
)

internal data class ReconciledScores(
    val my: Int?,
    val opp: Int?,
    val stable: Boolean = true,
    val son4Banner: Boolean = false,
    val son4Remaining: Int? = null,
    val turnTimerSec: Int? = null
)

internal data class NoteDisplayContext(
    val scoreLabel: String,
    val scoreMsg: String,
    val emptyCount: Int,
    val bagAfterOppDraw: Int,
    val histKnown: Boolean,
    val myTiles: Int,
    val oppHeld: Int,
    val oppFresh: Int,
    val oppSwapApplied: Int,
    val turns: TurnTracker,
    val autoEndgameUsed: Boolean,
    val orangeSkipped: Int,
    val rackSize: Int,
    val newlyWrong: List<Pair<CellPos, Char>>,
    val noteInfo: String,
    val rackUnread: Int,
    val debugTdk: Boolean,
    val tdkReady: Boolean,
    val tdkLoadError: String,
    val tdkDebug: List<String>,
    val heldDueToMissingInfo: Int = 0,
    val autoEndgameEligible: Boolean = false,
    val autoEndgameSeq: List<Boolean> = emptyList(),
    val oppLiveTiles: Int = 0,
    val fairSplitActive: Boolean = false,
    val myReserve: Int = 0,
    val oppReserve: Int = 0
)

/**
 * Kare kararlılığı, geçici örtme koruması, ikon tahmini ve telemetri kaydını
 * [GameController]'dan ayırarak ana denetleyiciyi yalın tutar.
 */
internal object AnalysisFrameHelper {

    fun candsText(c: List<Candidate>?): String =
        if (c.isNullOrEmpty()) "ADAY YOK"
        else c.take(6).joinToString(",") { it.word + "(" + GameLog.f(it.weight) + ")" } +
            (if (c.size > 6) " …+${c.size - 6}" else "")

    fun mergeWithCanonical(can: ParsedBoard, cur: ParsedBoard): ParsedBoard {
        val mergedKinds = List(can.rows) { r ->
            List(can.cols) { c ->
                when {
                    can.kinds[r][c] == CellKind.CLUE -> CellKind.CLUE
                    cur.kinds[r][c] == CellKind.CLUE -> CellKind.FILLED
                    else -> cur.kinds[r][c]
                }
            }
        }
        return ParsedBoard(can.rows, can.cols, mergedKinds, cur.cellRects, can.slots, cur.orangeSkipped, cur.orangeCells, cur.oppLiveCells, cur.hasAnimBadge)
    }

    fun downgradeBlankFilledCells(board: ParsedBoard, blankCells: Set<CellPos>): ParsedBoard {
        if (blankCells.isEmpty()) return board
        val newKinds = List(board.rows) { r ->
            List(board.cols) { c ->
                val p = CellPos(r, c)
                if (p in blankCells && board.kinds[r][c] == CellKind.FILLED) CellKind.EMPTY
                else board.kinds[r][c]
            }
        }
        return ParsedBoard(
            board.rows, board.cols, newKinds, board.cellRects, board.slots,
            board.orangeSkipped, board.orangeCells, board.oppLiveCells, board.hasAnimBadge
        )
    }

    fun buildAnalysisNote(d: NoteDisplayContext): String = buildString {
        if (d.oppLiveTiles > 0) {
            append("⏳ Rakip oynuyor (${d.oppLiveTiles} taş) — bulmaca önizlemesi (sıran gelince tekrar Analiz'e bas).\n")
        }
        append(d.scoreLabel)
        if (d.scoreMsg.isNotEmpty()) append(" (${d.scoreMsg})")
        append("\nBoş hücre: ${d.emptyCount} · torba ≈ ${d.bagAfterOppDraw}")
        if (d.fairSplitActive && (d.myReserve > 0 || d.oppReserve > 0)) {
            append(" (adil bölüşüm: rezerv ben=${d.myReserve}, rakip=${d.oppReserve})")
        }
        if (d.histKnown || d.myTiles < 6) {
            append(" · rakip elinde ≈ ${d.oppHeld} harf tutuyor, sırası gelince ≈ ${d.oppFresh} yeni harf çeker")
            if (d.oppSwapApplied > 0) append(" (rakip ${d.oppSwapApplied} harf değiştirmiş)")
        } else {
            append(" · rakip eli bilinmiyor (ilk analiz; bir sonraki turdan itibaren takip edilir)")
        }
        appendTurnPhaseNote(this, d)
        if (d.orangeSkipped > 0) {
            append("\nTahtada ${d.orangeSkipped} taslak harfin var — kalan ${d.rackSize} harf (6'lı bonus dahil) planlandı.")
        }
        if (d.newlyWrong.isNotEmpty()) {
            append("\nYanlış çıkan harf elendi: ")
            append(d.newlyWrong.joinToString(" ") { "${it.second}@(${it.first.r + 1},${it.first.c + 1})" })
        }
        if (d.noteInfo.isNotEmpty()) append("\n").append(d.noteInfo)
        if (d.rackUnread > 0) {
            if (isNotEmpty()) append("\n")
            append("Rafta ${d.rackUnread} karo okunamadı, kalan ${d.rackSize} harfle planlandı.")
        }
        if (d.turns.endgame && !d.turns.nextIsMine && !d.turns.finished) append(" (rakibin hamlesini bekle)")
        if (d.debugTdk) {
            if (isNotEmpty()) append("\n")
            append("[TDK teşhis] sözlük: ")
            if (d.tdkReady) append("yüklü")
            else append("YÜKLÜ DEĞİL (${d.tdkLoadError.ifEmpty { "sebep bilinmiyor" }})")
            for (line in d.tdkDebug.take(8)) append("\n").append(line)
            if (d.tdkDebug.size > 8) append("\n… +${d.tdkDebug.size - 8} ipucu daha")
        }
    }

    private fun appendTurnPhaseNote(sb: StringBuilder, d: NoteDisplayContext) {
        if (d.turns.endgame) sb.append("\n").append(d.turns.label)
        else if (d.autoEndgameUsed) {
            val seqStr = d.autoEndgameSeq.joinToString("") { if (it) "B" else "R" }
            val detail = if (seqStr.isNotEmpty()) "${d.autoEndgameSeq.size} tur: $seqStr" else "torba boş"
            sb.append("\n⚡ Otomatik Son 4 kesin hesap ($detail)")
        } else if (d.autoEndgameEligible) {
            sb.append("\n⚡ Son 4 fazı aktif (belirsiz hücreler nedeniyle sezgisel mod)")
        } else if (d.emptyCount < ENDGAME_EMPTY_LIMIT) {
            sb.append("\n⚡ Son 4 tur (<$ENDGAME_EMPTY_LIMIT boş): ⚙ menüsünden Son4 (Ben/Rakip) seçerek kesin hesap aç.")
        }
        if (d.emptyCount in 6..14 && d.heldDueToMissingInfo > 0 && d.orangeSkipped == 0) {
            sb.append("\n💡 ${d.heldDueToMissingInfo} harf bilgi eksikliği nedeniyle bekliyor — ")
            sb.append("bilinmeyen hücreye ✏ Not girerek +6 bonusu kurtarabilirsin.")
        }
    }

    fun applyOcclusionGuard(
        bmp: Bitmap,
        board: ParsedBoard,
        need: List<CellPos>,
        readMap: Map<CellPos, Char>,
        lastRelaxed: Set<CellPos>,
        letterCache: MutableMap<CellPos, Char>,
        relaxedCells: MutableSet<CellPos>,
        filled: List<CellPos>,
        st: GameState
    ) {
        val pxSrc = BitmapPixelSource(bmp)
        relaxedCells.addAll(lastRelaxed)
        val transientKnown = HashMap<CellPos, Char>()
        for (p in need) {
            val ch = readMap[p] ?: continue
            val occ = FrameStabilizer.detectTransientOcclusion(pxSrc, board.cellRects[p.r][p.c])
            if (occ.occluded && p in lastRelaxed) {
                relaxedCells.add(p)
                transientKnown[p] = ch
                GameLog.i(
                    "Frame",
                    "geçici örtme (${occ.kind}, %${(occ.fraction * 100).toInt()}) " +
                        "hücre(${p.r + 1},${p.c + 1})=$ch → kalıcı önbelleğe alınmadı"
                )
            } else {
                letterCache[p] = ch
            }
        }
        for (p in filled) {
            (letterCache[p] ?: transientKnown[p])?.let { st.known[p] = it }
        }
    }

    suspend fun readReconciledScores(
        tdk: TdkMatcher,
        primaryBmp: Bitmap,
        secondaryBmp: Bitmap?,
        board: ParsedBoard,
        scoreTracker: ScoreTracker,
        readTimer: Boolean = false
    ): ReconciledScores {
        val primary = tdk.readScreenScoresDetailed(primaryBmp, board, readTimer = readTimer)
        if (secondaryBmp == null) {
            return ReconciledScores(
                my = primary.my,
                opp = primary.opp,
                stable = !primary.bannerBlocked,
                son4Banner = primary.son4Banner,
                son4Remaining = primary.son4Remaining,
                turnTimerSec = primary.turnTimerSec
            )
        }
        val secondary = tdk.readScreenScoresDetailed(secondaryBmp, board)
        val consensus = FrameStabilizer.reconcileScores(
            primary = primary.my to primary.opp,
            secondary = secondary.my to secondary.opp,
            prevMy = scoreTracker.myScore,
            prevOpp = scoreTracker.oppScore
        )
        if (consensus.note.isNotEmpty()) {
            GameLog.i("Frame", "skor çoklu-kare doğrulama: ${consensus.note} (kararlı=${consensus.stable})")
        }
        return ReconciledScores(
            my = consensus.myScore,
            opp = consensus.oppScore,
            stable = consensus.stable,
            son4Banner = primary.son4Banner || secondary.son4Banner,
            son4Remaining = primary.son4Remaining ?: secondary.son4Remaining,
            turnTimerSec = primary.turnTimerSec
        )
    }

    @Suppress("LongParameterList")
    fun classifyPictureIcon(
        iconClassifier: IconClassifier,
        tdk: TdkMatcher,
        s: WordSlot,
        ckey: String,
        pattern: String,
        crop: Bitmap,
        debugEnabled: Boolean,
        emitEvent: Boolean = true
    ): Pair<List<Candidate>, String?>? {
        val preds = iconClassifier.classify(
            src = BitmapPixelSource(crop),
            targetLength = s.length,
            pattern = pattern,
            isDictWord = if (tdk.ready) tdk::isWord else null,
            includeBuiltInProtos = false
        )
        if (preds.isEmpty()) return null
        val cands = preds.map { Candidate(it.word, it.confidence) }
        val summary = preds.joinToString(",") { "${it.word}(${GameLog.f(it.confidence)}/${it.source})" }
        val slotLabel = "${if (s.dir == com.example.crossup.parser.Dir.ACROSS) "→" else "↓"}(${s.clueCell.r + 1},${s.clueCell.c + 1})"
        if (emitEvent) {
            GameLog.i("Clue", "$slotLabel desen=$pattern ipucu=${com.example.crossup.ai.ClueDb.shortId(ckey)} → İkon: $summary")
            GameLog.event(
                "icon_predict",
                mapOf(
                    "slot" to slotLabel,
                    "top" to preds.first().word,
                    "conf" to GameLog.f(preds.first().confidence),
                    "source" to preds.first().source,
                    "count" to preds.size
                )
            )
        }
        val dbg = if (debugEnabled) "${s.length}h <ikon> → $summary" else null
        return cands to dbg
    }

    @Suppress("LongParameterList")
    fun classifyPictureIconCached(
        iconClassifier: IconClassifier,
        tdk: TdkMatcher,
        s: WordSlot,
        ckey: String,
        pattern: String,
        crop: Bitmap,
        debugEnabled: Boolean,
        cache: MutableMap<String, Pair<List<Candidate>, String?>>,
        loggedSet: MutableSet<String>
    ): Pair<List<Candidate>, String?>? {
        val cacheKey = "$ckey|${s.length}|$pattern"
        cache[cacheKey]?.let { return it.takeIf { p -> p.first.isNotEmpty() } }
        val slotLabel = "${if (s.dir == com.example.crossup.parser.Dir.ACROSS) "→" else "↓"}(${s.clueCell.r + 1},${s.clueCell.c + 1})"
        val emitEvent = loggedSet.add("$slotLabel|$ckey")
        val res = classifyPictureIcon(iconClassifier, tdk, s, ckey, pattern, crop, debugEnabled, emitEvent)
        cache[cacheKey] = res ?: (emptyList<Candidate>() to null)
        return res
    }

    fun logMatchAudit(
        matchNo: Int,
        turns: List<TurnAuditEntry>,
        truthBoard: Map<CellPos, Char>,
        scoreDrifts: Int,
        animGuards: Int
    ): MatchAuditReport? {
        if (turns.isEmpty() || truthBoard.isEmpty()) return null
        val audit = MatchAuditEvaluator.evaluate(turns, truthBoard, scoreDrifts, animGuards)
        if (audit.totalRecommended == 0) return null
        GameLog.section("MAÇ DENETİMİ M#$matchNo")
        GameLog.i("Audit", audit.formatLogBlock(matchNo))
        GameLog.recordSessionAudit(audit.totalRecommended, audit.correctRecommended)
        GameLog.event(
            "match_audit",
            mapOf(
                "match" to matchNo,
                "recommended" to audit.totalRecommended,
                "correct" to audit.correctRecommended,
                "accuracyPct" to audit.accuracyPct,
                "wrong" to audit.wrongRecommendations.size,
                "drifts" to audit.scoreDrifts,
                "animGuards" to audit.animGuards
            )
        )
        return audit
    }

    fun logMatchStrategyAudit(
        matchNo: Int,
        board: ParsedBoard?,
        snapshots: List<TurnStrategySnapshot>,
        truthBoard: Map<CellPos, Char>
    ): MatchStrategyReport? {
        if (board == null || snapshots.isEmpty() || truthBoard.isEmpty()) return null
        val report = MatchStrategyAuditor.evaluate(board, snapshots, truthBoard)
        if (report.turnsEvaluated == 0) return null
        GameLog.section("STRATEJİ DENETİMİ M#$matchNo")
        GameLog.i("Audit", report.formatLogBlock(matchNo))
        GameLog.event(
            "match_strategy_audit",
            mapOf(
                "match" to matchNo,
                "turns" to report.turnsEvaluated,
                "playedPts" to report.totalPlayedPts,
                "optimalPts" to report.totalOptimalPts,
                "missedPts" to report.totalMissedPts,
                "trueMissedPts" to report.trueMissedPts,
                "defensiveTradeoffs" to report.defensiveTradeoffCount,
                "defenseGaps" to report.defenseGapCount,
                "missedDefenseRisk" to GameLog.f(report.totalMissedDefenseRisk),
                "efficiencyPct" to report.efficiencyPct,
                "gaps" to report.gaps.joinToString(",") { g ->
                    val tag = when {
                        g.defenseOnlyGap -> "defGap"
                        g.defensiveTradeoff -> "def"
                        else -> "miss"
                    }
                    val cells = g.bestCells.joinToString("+") { "(${it.r + 1},${it.c + 1})" }
                    if (cells.isEmpty()) "A#${g.runNo}:${g.playedPts}/${g.bestPts}:$tag"
                    else "A#${g.runNo}:${g.playedPts}/${g.bestPts}:$tag[$cells]"
                }
            )
        )
        return report
    }

    internal fun guardSummaryScore(screenScore: Int?, trackedScore: Int, side: String): Int {
        if (screenScore == null) return trackedScore
        if (trackedScore >= 6 && screenScore < trackedScore - 5) {
            GameLog.w(
                "Learn",
                "Maç Özeti $side skoru tutarsız (ekran=$screenScore < takip=$trackedScore) → takip korundu"
            )
            GameLog.event(
                "summary_score_guarded",
                mapOf("side" to side, "screen" to screenScore, "tracked" to trackedScore)
            )
            return trackedScore
        }
        return screenScore
    }

    suspend fun finalizeLearnMatchIfNeeded(
        appCtx: Context,
        tdk: TdkMatcher,
        bmp: Bitmap,
        board: ParsedBoard,
        filled: List<CellPos>,
        known: Map<CellPos, Char>,
        letterCache: Map<CellPos, Char>,
        scoreTracker: ScoreTracker,
        matchTracker: MatchSessionTracker,
        audit: LearnAuditContext
    ): Boolean {
        val summaryBars = com.example.crossup.parser.MatchSummaryReader.read(BitmapPixelSource(bmp))
        if (summaryBars.isSummaryScreen) {
            matchTracker.onSummaryTurnOwners(summaryBars.turnOwners)
            summaryBars.wentFirst?.let { wf ->
                matchTracker.overrideWentFirst(wf)
                GameLog.i("Learn", "Maç Özeti tur çubuğu okundu: hamle=${summaryBars.moveCount} ilkBaşlama=$wf")
            }
        }
        if (board.cellsOf(CellKind.EMPTY).isEmpty() || summaryBars.isSummaryScreen) {
            val scr = readReconciledScores(tdk, bmp, null, board, scoreTracker)
            val myFin = guardSummaryScore(scr.my, scoreTracker.myScore, "ben")
            val oppFin = guardSummaryScore(scr.opp, scoreTracker.oppScore, "rakip")
            val fullSlotsNow = board.slots.count { s -> s.cells.all { it in known } }
            val boardComplete = board.cellsOf(CellKind.EMPTY).isEmpty() &&
                fullSlotsNow == board.slots.size &&
                filled.all { it in known }
            matchTracker.maybeRecord(
                appCtx,
                myFin,
                oppFin,
                complete = boardComplete
            )
            if (!audit.alreadyDone && (audit.turns.isNotEmpty() || audit.strategySnapshots.isNotEmpty())) {
                audit.markDone()
                val mergedTruth = HashMap(letterCache).apply { putAll(known) }
                val auditRes = if (audit.turns.isNotEmpty()) {
                    logMatchAudit(audit.matchSeq, audit.turns, mergedTruth, audit.scoreDrifts, audit.animGuards)
                } else null
                val stratRes = logMatchStrategyAudit(audit.matchSeq, board, audit.strategySnapshots, mergedTruth)
                val accStr = auditRes?.let { "%${it.accuracyPct}" } ?: "-"
                val effStr = stratRes?.let { "%${it.efficiencyPct} (-${it.totalMissedPts}p)" } ?: "-"
                val outcomeStr = when {
                    myFin > oppFin -> "GALİBİYET"
                    myFin < oppFin -> "MAĞLUBİYET"
                    else -> "BERABERLİK"
                }
                GameLog.i(
                    "Audit",
                    "MatchDigest M#${audit.matchSeq}: $myFin-$oppFin ($outcomeStr) ilk=${matchTracker.currentWentFirst} " +
                        "doğruluk=$accStr strateji=$effStr sapma=${audit.scoreDrifts} anim=${audit.animGuards}"
                )
            }
        }
        return summaryBars.isSummaryScreen
    }

    fun reportLearnSummaryCoverage(
        isSummaryScreen: Boolean,
        fullSlots: Int,
        board: ParsedBoard,
        filledCount: Int
    ) {
        if (!isSummaryScreen || board.slots.isEmpty()) return
        if (fullSlots * 100 >= board.slots.size * 70) return
        val emptyCount = board.cellsOf(CellKind.EMPTY).size
        GameLog.w(
            "Learn",
            "Maç Özeti düşük kapsam uyarısı: doluYuva=$fullSlots/${board.slots.size} " +
                "(doluHücre=$filledCount boşHücre=$emptyCount)"
        )
        GameLog.event(
            "learn_low_coverage",
            mapOf(
                "fullSlots" to fullSlots,
                "totalSlots" to board.slots.size,
                "filledCells" to filledCount,
                "emptyCells" to emptyCount
            )
        )
    }

    fun recordAnalysisMetrics(
        runNo: Int,
        timings: AnalysisTimings,
        frameCtx: CaptureFrameContext?,
        outcome: AnalysisOutcome,
        emptyCount: Int,
        myScore: Int,
        oppScore: Int,
        planEv: Double,
        endgameEligible: Boolean = false
    ) {
        recordTelemetry(timings, frameCtx, outcome)
        GameLog.recordSessionAnalysisDetail(
            SessionAnalysisSample(
                gridMs = timings.gridMs,
                letterMs = timings.letterMs,
                scoreMs = timings.scoreMs,
                clueMs = timings.clueMs,
                planMs = timings.planMs,
                totalMs = timings.totalMs,
                dbHits = outcome.dbHits,
                tdkHits = outcome.tdkHits,
                iconHits = outcome.iconHits,
                unsolvedSlots = (outcome.totalSlots - outcome.solvedSlots).coerceAtLeast(0),
                endgameEligible = endgameEligible,
                endgameExact = outcome.endgameUsed,
                tdkCacheHits = outcome.tdkCacheHits
            )
        )
        GameLog.i(
            "Perf",
            "analiz süreleri: ızgara=${timings.gridMs}ms harf=${timings.letterMs}ms " +
                "skor=${timings.scoreMs}ms ipucu=${timings.clueMs}ms onay=${timings.pendingMs}ms " +
                "plan=${timings.planMs}ms toplam=${timings.totalMs}ms ikon=${outcome.iconHits}"
        )
        GameLog.event(
            "analysis_complete",
            mapOf(
                "run" to runNo,
                "totalMs" to timings.totalMs,
                "clueMs" to timings.clueMs,
                "pendingMs" to timings.pendingMs,
                "planMs" to timings.planMs,
                "solved" to outcome.solvedSlots,
                "slots" to outcome.totalSlots,
                "empty" to emptyCount,
                "myScore" to myScore,
                "oppScore" to oppScore,
                "endgame" to outcome.endgameUsed,
                "ev" to GameLog.f(planEv)
            )
        )
    }

    fun recordTelemetry(
        timings: AnalysisTimings,
        frameCtx: CaptureFrameContext?,
        outcome: AnalysisOutcome
    ) {
        TelemetryStore.recordAnalysis(
            PerfSample(
                timestampMs = System.currentTimeMillis(),
                gridMs = timings.gridMs,
                letterMs = timings.letterMs,
                scoreMs = timings.scoreMs,
                clueMs = timings.clueMs,
                planMs = timings.planMs,
                totalMs = timings.totalMs,
                pendingMs = timings.pendingMs,
                stabilityRetries = frameCtx?.stabilityRetries ?: 0,
                stable = frameCtx?.frameStable ?: true,
                solvedSlots = outcome.solvedSlots,
                totalSlots = outcome.totalSlots,
                dbHits = outcome.dbHits,
                tdkHits = outcome.tdkHits,
                iconHits = outcome.iconHits,
                endgameUsed = outcome.endgameUsed
            )
        )
    }

    fun dumpPlanBoard(
        board: ParsedBoard,
        known: Map<CellPos, Char>,
        plan: Plan,
        userNotes: Map<CellPos, Char>,
        solved: Map<CellPos, Char>
    ): String {
        val planned = plan.placements.associate { it.cell to it.letter }
        val unk = plan.unknownCells.toSet()
        val sb = StringBuilder()
        sb.append("    ")
        for (c in 0 until board.cols) sb.append(" ").append(c + 1).append(" ")
        for (r in 0 until board.rows) {
            sb.append("\n").append("r${r + 1}".padEnd(4))
            for (c in 0 until board.cols) {
                val p = CellPos(r, c)
                when (board.kinds[r][c]) {
                    CellKind.CLUE -> sb.append("[#]")
                    CellKind.FILLED -> sb.append(" ").append(known[p] ?: '?').append(" ")
                    CellKind.EMPTY -> when {
                        p in planned -> sb.append("*").append(planned[p]).append(" ")
                        p in userNotes -> sb.append("n").append(userNotes[p]).append(" ")
                        p in solved -> sb.append("~").append(solved[p]).append(" ")
                        p in unk -> sb.append(" ! ")
                        else -> sb.append(" . ")
                    }
                }
            }
        }
        return sb.toString()
    }

    fun resolveDbConflictsWithTdk(
        st: GameState,
        clueBySlot: Map<WordSlot, Pair<String, String>>,
        ocrCache: Map<String, String>,
        tdk: TdkMatcher
    ): Set<WordSlot> {
        val conflictSlots = Inference(st).findDbConflictSlots(st.cands)
        if (conflictSlots.isEmpty()) return emptySet()
        val resolved = LinkedHashSet<WordSlot>(conflictSlots.size)
        for (s in conflictSlots) {
            if (resolveSingleDbConflict(st, s, clueBySlot[s], ocrCache, tdk)) resolved.add(s)
        }
        return resolved
    }

    private fun resolveSingleDbConflict(
        st: GameState,
        s: WordSlot,
        meta: Pair<String, String>?,
        ocrCache: Map<String, String>,
        tdk: TdkMatcher
    ): Boolean {
        val orig = st.cands[s].orEmpty()
        if (orig.isEmpty() || meta == null) return false
        val (pat, ckey) = meta
        val ocrText = ocrCache[ckey] ?: ""
        val demoted = orig.map { c ->
            if (c.fromDb) Candidate(c.word, minOf(c.weight, 0.60), fromDb = false, fromNote = c.fromNote) else c
        }.toMutableList()
        var added = 0
        if (tdk.ready && ocrText.isNotBlank()) {
            val extra = tdk.candidates(ocrText, s.length, pat).orEmpty()
            for (e in extra) {
                if (demoted.none { it.word.equals(e.word, ignoreCase = true) }) {
                    demoted.add(Candidate(e.word, minOf(0.75, e.weight), fromDb = false))
                    added++
                }
            }
        }
        if (tdk.ready && added == 0 && pat.any { it != '?' }) {
            val patExtra = tdk.solveByPatternOnly(s.length, pat).candidates.orEmpty().take(12)
            for (e in patExtra) {
                if (demoted.none { it.word.equals(e.word, ignoreCase = true) }) {
                    demoted.add(Candidate(e.word, 0.22, fromDb = false))
                    added++
                }
            }
        }
        st.cands[s] = demoted
        GameLog.w(
            "Clue",
            "DB çelişkisi TDK yedeği ${slotName(s)}: eski=[${orig.take(3).joinToString(",") { it.word }}] " +
                "OCR=\"${ocrText.take(40)}\" eklenenTdk=$added"
        )
        GameLog.event(
            "db_conflict_fallback",
            mapOf("slot" to slotName(s), "ocr" to ocrText.take(40), "tdkCount" to added)
        )
        return true
    }

    fun emitTurnPlanEvent(plan: Plan, meta: TurnPlanSummaryMeta) {
        val planMode = when {
            meta.endgameActive -> "SON4"
            plan.lines.firstOrNull()?.startsWith("ÖN-SON4") == true -> "ONSON4"
            else -> "HEUR"
        }
        val placementsCompact = plan.placements.joinToString(" ") {
            "${it.letter}@(${it.cell.r + 1},${it.cell.c + 1})"
        }
        val fields = LinkedHashMap<String, Any?>(20)
        fields["run"] = meta.runNo
        fields["rack"] = meta.rack
        fields["empty"] = meta.emptyCount
        fields["bag"] = meta.bagAfterOppDraw
        fields["my"] = meta.myScore
        fields["opp"] = meta.oppScore
        fields["scoreDiff"] = meta.myScore - meta.oppScore
        fields["mode"] = planMode
        fields["placed"] = plan.placements.size
        fields["placements"] = placementsCompact
        fields["swap"] = plan.swap.size
        fields["ev"] = GameLog.f(plan.expectedValue)
        fields["drafts"] = meta.drafts
        fields["dbConflicts"] = meta.dbConflicts
        fields["animBadge"] = meta.animBadge
        fields["ghostDowngraded"] = meta.ghostDowngraded
        fields["durationMs"] = meta.totalMs
        fields["planMs"] = meta.planMs
        fields["riskBefore"] = GameLog.f(plan.riskBefore)
        fields["riskAfter"] = GameLog.f(plan.riskAfter)
        fields["riskMul"] = GameLog.f(plan.riskMul)
        fields["oppKnows"] = GameLog.f(meta.oppKnows)
        if (plan.solverPath.isNotEmpty()) fields["solverPath"] = plan.solverPath
        plan.evBreakdown?.let { bd ->
            fields["letterPts"] = GameLog.f(bd.letterPts)
            fields["finishBonus"] = GameLog.f(bd.finishBonus)
            fields["rackBonus"] = GameLog.f(bd.rackBonus)
            fields["riskDelta"] = GameLog.f(bd.riskDelta)
        }
        if (meta.endgameSource.isNotEmpty()) fields["endgameSource"] = meta.endgameSource
        if (meta.bagMode.isNotEmpty()) fields["bagMode"] = meta.bagMode
        if (meta.fairSplit) {
            fields["fairSplit"] = true
            fields["myReserve"] = meta.myReserve
            fields["oppReserve"] = meta.oppReserve
        }
        meta.turnTimerSec?.let { fields["timer"] = it }
        if (AnalysisTrace.lastShotName.isNotEmpty()) fields["shot"] = AnalysisTrace.lastShotName
        GameLog.event("turn_plan", fields)
    }
}
