package com.example.crossup.game

import android.graphics.Bitmap
import com.example.crossup.GameLog
import com.example.crossup.ai.IconClassifier
import com.example.crossup.ai.TdkMatcher
import com.example.crossup.logging.PerfSample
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
    val totalMs: Long
)

internal data class AnalysisOutcome(
    val solvedSlots: Int,
    val totalSlots: Int,
    val dbHits: Int,
    val tdkHits: Int,
    val iconHits: Int,
    val endgameUsed: Boolean
)

internal data class CaptureFrameContext(
    val secondaryBmp: Bitmap?,
    val stabilityRetries: Int,
    val frameStable: Boolean
)

/**
 * Kare kararlılığı, geçici örtme koruması, ikon tahmini ve telemetri kaydını
 * [GameController]'dan ayırarak ana denetleyiciyi yalın tutar.
 */
internal object AnalysisFrameHelper {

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
        scoreTracker: ScoreTracker
    ): Pair<Int?, Int?> {
        val primary = tdk.readScreenScores(primaryBmp, board)
        if (secondaryBmp == null) return primary
        val secondary = tdk.readScreenScores(secondaryBmp, board)
        val consensus = FrameStabilizer.reconcileScores(
            primary = primary,
            secondary = secondary,
            prevMy = scoreTracker.myScore,
            prevOpp = scoreTracker.oppScore
        )
        if (consensus.note.isNotEmpty()) {
            GameLog.i("Frame", "skor çoklu-kare doğrulama: ${consensus.note} (kararlı=${consensus.stable})")
        }
        return consensus.myScore to consensus.oppScore
    }

    fun classifyPictureIcon(
        iconClassifier: IconClassifier,
        tdk: TdkMatcher,
        s: WordSlot,
        ckey: String,
        pattern: String,
        crop: Bitmap,
        debugEnabled: Boolean
    ): Pair<List<Candidate>, String?>? {
        val preds = iconClassifier.classify(
            src = BitmapPixelSource(crop),
            targetLength = s.length,
            pattern = pattern,
            isDictWord = if (tdk.ready) tdk::isWord else null
        )
        if (preds.isEmpty()) return null
        val cands = preds.map { Candidate(it.word, it.confidence) }
        val summary = preds.joinToString(",") { "${it.word}(${GameLog.f(it.confidence)})" }
        val slotLabel = "${if (s.dir == com.example.crossup.parser.Dir.ACROSS) "→" else "↓"}(${s.clueCell.r + 1},${s.clueCell.c + 1})"
        GameLog.i("Clue", "$slotLabel desen=$pattern ipucu=${com.example.crossup.ai.ClueDb.shortId(ckey)} → İkon: $summary")
        val dbg = if (debugEnabled) "${s.length}h <ikon> → $summary" else null
        return cands to dbg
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
}
