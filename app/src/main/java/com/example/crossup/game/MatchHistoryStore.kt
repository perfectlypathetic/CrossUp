package com.example.crossup.game

import android.content.Context
import com.example.crossup.GameLog
import com.example.crossup.ai.AtomicJsonFile
import com.example.crossup.logging.AnalysisTrace
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Reaktif arayüz akışı için maç geçmişi anlık görünümü.
 */
data class MatchHistorySnapshot(
    val summaryLine: String,
    val stats: MatchStats,
    val recent: List<MatchRecord>
)

/**
 * Cihaz içi maç geçmişi deposu (atomik JSON dosyası + reaktif StateFlow yayını).
 */
object MatchHistoryStore {
    private const val FILE_NAME = "match_history.json"
    private const val DEFAULT_RECENT_LIMIT = 15
    private val engine = MatchHistoryEngine(maxRecords = 100)
    private val _snapshot = MutableStateFlow<MatchHistorySnapshot?>(null)
    val snapshotFlow: StateFlow<MatchHistorySnapshot?> = _snapshot.asStateFlow()

    @Volatile
    private var loaded = false

    private fun store(ctx: Context): AtomicJsonFile =
        AtomicJsonFile(File(ctx.applicationContext.filesDir, FILE_NAME), "MatchHistory")

    @Synchronized
    private fun ensureLoaded(ctx: Context) {
        if (loaded) return
        loaded = true
        val raw = store(ctx).read { it }.value ?: return
        runCatching { engine.loadFromJson(raw) }
            .onFailure { GameLog.w("Match", "maç geçmişi okunamadı: ${it.message}") }
    }

    private fun publishSnapshot(limit: Int = DEFAULT_RECENT_LIMIT) {
        _snapshot.value = MatchHistorySnapshot(
            summaryLine = engine.summaryLine(),
            stats = engine.stats(),
            recent = engine.recent(limit)
        )
    }

    /** Veriyi diskten yükleyip reaktif [StateFlow] akışını başlatır. */
    fun observe(ctx: Context, recentLimit: Int = DEFAULT_RECENT_LIMIT): StateFlow<MatchHistorySnapshot?> {
        ensureLoaded(ctx)
        if (_snapshot.value == null) publishSnapshot(recentLimit)
        return snapshotFlow
    }

    fun record(ctx: Context, entry: MatchRecord) {
        ensureLoaded(ctx)
        engine.record(entry)
        val json = engine.toJson()
        runCatching { store(ctx).write(json) }
            .onFailure { GameLog.w("Match", "maç geçmişi yazılamadı: ${it.message}") }
        publishSnapshot()
    }

    fun stats(ctx: Context): MatchStats {
        ensureLoaded(ctx)
        return engine.stats()
    }

    fun recent(ctx: Context, limit: Int = 5): List<MatchRecord> {
        ensureLoaded(ctx)
        return engine.recent(limit)
    }

    fun summaryLine(ctx: Context): String {
        ensureLoaded(ctx)
        return engine.summaryLine()
    }

    fun exportJson(ctx: Context): String {
        ensureLoaded(ctx)
        return engine.toJson()
    }

    fun localRevision(ctx: Context): Long {
        ensureLoaded(ctx)
        val rec = engine.recent(1).firstOrNull()
        val s = engine.stats()
        return (s.total + s.incompleteCount).toLong() * 1_000_003L + (rec?.timestampMs ?: 0L)
    }

    fun mergeJson(ctx: Context, raw: String): Int {
        ensureLoaded(ctx)
        val added = engine.mergeFromJson(raw)
        if (added > 0) {
            runCatching { store(ctx).write(engine.toJson()) }
                .onFailure { GameLog.w("Match", "birleştirilen maç geçmişi yazılamadı: ${it.message}") }
            publishSnapshot()
            GameLog.i("Match", "maç geçmişi birleştirildi: +$added maç")
        }
        return added
    }
}

/**
 * Tek bir aktif oyunun maç oturum metriklerini izler ve maç bittiğinde [MatchHistoryStore]'a yazar.
 */
internal class MatchSessionTracker {
    private var wentFirst: Boolean? = null
    private var firstConfirmed = false
    private var wrongCount = 0
    private var endgameCount = 0
    private var analysisCount = 0
    private var totalMs = 0L
    private var matchStartMs = 0L
    private var recorded = false
    private var lastRows = 9
    private var lastCols = 7
    private val turnSummaries = ArrayList<String>()
    private var summaryTurnSeq = ""

    fun reset() {
        wentFirst = null
        firstConfirmed = false
        wrongCount = 0
        endgameCount = 0
        analysisCount = 0
        totalMs = 0L
        matchStartMs = 0L
        recorded = false
        turnSummaries.clear()
        summaryTurnSeq = ""
    }

    fun onMatchStartedIfNeeded(nowMs: Long = System.currentTimeMillis()) {
        if (matchStartMs == 0L && nowMs > 0L) matchStartMs = nowMs
    }

    fun onBoardSize(rows: Int, cols: Int) {
        if (rows > 0) lastRows = rows
        if (cols > 0) lastCols = cols
    }

    val currentWentFirst: Boolean? get() = wentFirst

    fun overrideWentFirst(first: Boolean) {
        wentFirst = first
        firstConfirmed = true
    }

    fun markOppWentFirstIfUnset() {
        if (!firstConfirmed) {
            wentFirst = false
            firstConfirmed = true
        }
    }

    fun onSummaryTurnOwners(owners: List<Boolean>) {
        if (owners.isNotEmpty()) {
            summaryTurnSeq = owners.joinToString("") { if (it) "B" else "R" }
        }
    }

    fun onTurnPlan(
        runNo: Int,
        rack: String,
        placedCount: Int,
        ev: Double,
        myScore: Int,
        oppScore: Int,
        endgameActive: Boolean
    ) {
        val tag = if (endgameActive) ",Son4" else ""
        turnSummaries.add("A#$runNo:$rack(${placedCount}h,EV=${GameLog.f(ev)},$myScore-$oppScore$tag)")
    }

    fun onTurnObserved(
        filledCount: Int,
        lastIPlayed: Boolean,
        oppCellsNow: Int,
        wrongAdded: Int,
        oppSwapPending: Int = 0,
        oppSwapApplied: Int = 0,
        screenMy: Int? = null,
        screenOpp: Int? = null
    ) {
        if (!firstConfirmed) {
            when {
                !lastIPlayed && (oppCellsNow > 0 || oppSwapApplied > 0) -> {
                    wentFirst = false
                    firstConfirmed = true
                }
                lastIPlayed -> {
                    wentFirst = true
                    firstConfirmed = true
                }
                wentFirst == null -> {
                    wentFirst = when {
                        filledCount == 0 && oppSwapPending == 0 -> true
                        filledCount in 1..6 && (screenMy ?: 0) == 0 && (screenOpp ?: 1) > 0 -> {
                            firstConfirmed = true
                            false
                        }
                        else -> null
                    }
                }
            }
        }
        wrongCount += wrongAdded
    }

    fun onAnalysisCompleted(endgameActive: Boolean, durationMs: Long) {
        if (matchStartMs == 0L) {
            matchStartMs = (System.currentTimeMillis() - durationMs.coerceAtLeast(0L)).coerceAtLeast(1L)
        }
        analysisCount++
        totalMs += durationMs
        if (endgameActive) endgameCount++
    }

    fun maybeRecord(ctx: Context, myScore: Int, oppScore: Int, complete: Boolean = true) {
        if (recorded || analysisCount == 0 || (myScore == 0 && oppScore == 0)) return
        recorded = true
        val now = System.currentTimeMillis()
        val avgMs = if (analysisCount > 0) totalMs / analysisCount else 0L
        val matchDurationMs = if (matchStartMs > 0L) (now - matchStartMs).coerceAtLeast(0L) else 0L
        val rec = MatchRecord(
            timestampMs = now,
            myScore = myScore,
            oppScore = oppScore,
            wentFirst = wentFirst,
            myTurns = analysisCount,
            wrongPlacements = wrongCount,
            endgameActivations = endgameCount,
            avgAnalysisMs = avgMs,
            rows = lastRows,
            cols = lastCols,
            complete = complete,
            durationMs = matchDurationMs
        )
        MatchHistoryStore.record(ctx, rec)
        GameLog.recordSessionMatch(if (complete) matchDurationMs else 0L)
        val matchId = AnalysisTrace.currentMatchNo
        val matchLabel = if (matchId > 0) "M#$matchId" else ""
        val turnHistory = turnSummaries.joinToString(" | ")
        GameLog.section(if (matchLabel.isNotEmpty()) "MAÇ ÖZETİ $matchLabel" else "MAÇ ÖZETİ")
        GameLog.i(
            "Match",
            buildString {
                append("maç kaydedildi: ben=$myScore rakip=$oppScore ilkBaşlama=$wentFirst ")
                append("tur=$analysisCount yanlış=$wrongCount son4=$endgameCount tamam=$complete")
                if (matchDurationMs > 0L) append(" süre=${formatMatchDuration(matchDurationMs)}")
                if (summaryTurnSeq.isNotEmpty()) append(" sıra=$summaryTurnSeq")
                if (turnSummaries.isNotEmpty()) {
                    append("\n  turlar: ").append(turnHistory)
                }
            }
        )
        val eventFields = LinkedHashMap<String, Any?>()
        if (matchId > 0) eventFields["matchNo"] = matchId
        eventFields["myScore"] = myScore
        eventFields["oppScore"] = oppScore
        eventFields["outcome"] = rec.outcome.name
        eventFields["complete"] = complete
        eventFields["wentFirst"] = wentFirst
        eventFields["turns"] = analysisCount
        eventFields["wrong"] = wrongCount
        eventFields["endgame"] = endgameCount
        eventFields["avgMs"] = avgMs
        if (matchDurationMs > 0L) {
            eventFields["durationMs"] = matchDurationMs
            eventFields["durationSec"] = (matchDurationMs + 500L) / 1000L
        }
        if (turnHistory.isNotEmpty()) eventFields["turnHistory"] = turnHistory
        if (summaryTurnSeq.isNotEmpty()) eventFields["turnSeq"] = summaryTurnSeq
        GameLog.event("match_end", eventFields)
    }
}
