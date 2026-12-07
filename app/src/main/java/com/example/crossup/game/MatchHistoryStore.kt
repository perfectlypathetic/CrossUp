package com.example.crossup.game

import android.content.Context
import com.example.crossup.GameLog
import com.example.crossup.ai.AtomicJsonFile
import com.example.crossup.logging.AnalysisTrace
import java.io.File
import java.util.Locale

enum class MatchOutcome { WIN, LOSS, DRAW }

/**
 * Tek bir tamamlanmış CrossUp maçının özet kaydı.
 */
data class MatchRecord(
    val timestampMs: Long,
    val myScore: Int,
    val oppScore: Int,
    val wentFirst: Boolean?,
    val myTurns: Int,
    val wrongPlacements: Int,
    val endgameActivations: Int,
    val avgAnalysisMs: Long,
    val rows: Int,
    val cols: Int,
    val complete: Boolean = true
) {
    val outcome: MatchOutcome
        get() = when {
            myScore > oppScore -> MatchOutcome.WIN
            myScore < oppScore -> MatchOutcome.LOSS
            else -> MatchOutcome.DRAW
        }

    val diff: Int get() = myScore - oppScore
}

/**
 * Toplu maç istatistikleri (kazanma oranı, ilk/ikinci başlama kırılımı).
 */
data class MatchStats(
    val total: Int,
    val wins: Int,
    val losses: Int,
    val draws: Int,
    val avgMyScore: Double,
    val avgOppScore: Double,
    val firstTotal: Int,
    val firstWins: Int,
    val secondTotal: Int,
    val secondWins: Int,
    val cleanSecondLosses: Int,
    val incompleteCount: Int = 0
) {
    val winRatePct: Int
        get() = if (total == 0) 0 else (wins * 100) / total
}

/**
 * Saf Kotlin maç geçmişi motoru (Android SDK bağımsız; JVM testlerinde doğrudan koşar).
 */
class MatchHistoryEngine(private val maxRecords: Int = 100) {
    private val records = ArrayDeque<MatchRecord>()

    @Synchronized
    fun record(entry: MatchRecord) {
        while (records.size >= maxRecords) records.removeFirst()
        records.addLast(entry)
    }

    @Synchronized
    fun recent(limit: Int = 10): List<MatchRecord> =
        if (limit <= 0) emptyList() else records.toList().takeLast(limit).reversed()

    @Synchronized
    fun clear() {
        records.clear()
    }

    @Synchronized
    fun stats(): MatchStats {
        val completed = records.filter { it.complete }
        val incomplete = records.size - completed.size
        if (completed.isEmpty()) {
            return MatchStats(0, 0, 0, 0, 0.0, 0.0, 0, 0, 0, 0, 0, incomplete)
        }
        var w = 0
        var l = 0
        var d = 0
        var sumMy = 0L
        var sumOpp = 0L
        var firstTot = 0
        var firstWin = 0
        var secondTot = 0
        var secondWin = 0
        var cleanSecondLoss = 0
        for (r in completed) {
            sumMy += r.myScore
            sumOpp += r.oppScore
            when (r.outcome) {
                MatchOutcome.WIN -> w++
                MatchOutcome.LOSS -> l++
                MatchOutcome.DRAW -> d++
            }
            when (r.wentFirst) {
                true -> {
                    firstTot++
                    if (r.outcome == MatchOutcome.WIN) firstWin++
                }
                false -> {
                    secondTot++
                    if (r.outcome == MatchOutcome.WIN) secondWin++
                    if (r.outcome == MatchOutcome.LOSS && r.wrongPlacements == 0) cleanSecondLoss++
                }
                null -> Unit
            }
        }
        val n = completed.size.toDouble()
        return MatchStats(
            total = completed.size,
            wins = w,
            losses = l,
            draws = d,
            avgMyScore = sumMy / n,
            avgOppScore = sumOpp / n,
            firstTotal = firstTot,
            firstWins = firstWin,
            secondTotal = secondTot,
            secondWins = secondWin,
            cleanSecondLosses = cleanSecondLoss,
            incompleteCount = incomplete
        )
    }

    @Synchronized
    fun summaryLine(): String {
        val s = stats()
        if (s.total == 0 && s.incompleteCount == 0) return ""
        if (s.total == 0) return "${s.incompleteCount} yarım maç"
        val firstTxt = if (s.firstTotal > 0) "1.başlama ${s.firstWins}/${s.firstTotal}" else "1.başlama -"
        val secondTxt = if (s.secondTotal > 0) "2.başlama ${s.secondWins}/${s.secondTotal}" else "2.başlama -"
        val incTxt = if (s.incompleteCount > 0) " · ${s.incompleteCount} yarım" else ""
        return String.format(
            Locale.US,
            "%d maç: %dG %dM %dB (%%%d) · Ort %.1f–%.1f · %s | %s%s",
            s.total, s.wins, s.losses, s.draws, s.winRatePct, s.avgMyScore, s.avgOppScore, firstTxt, secondTxt, incTxt
        )
    }

    @Synchronized
    fun toJson(): String {
        val sb = StringBuilder(512)
        sb.append("{\n  \"matches\": [\n")
        records.forEachIndexed { idx, r ->
            sb.append("    {\"ts\":").append(r.timestampMs)
                .append(",\"my\":").append(r.myScore)
                .append(",\"opp\":").append(r.oppScore)
                .append(",\"first\":").append(r.wentFirst?.toString() ?: "null")
                .append(",\"turns\":").append(r.myTurns)
                .append(",\"wrong\":").append(r.wrongPlacements)
                .append(",\"endgame\":").append(r.endgameActivations)
                .append(",\"avgMs\":").append(r.avgAnalysisMs)
                .append(",\"rows\":").append(r.rows)
                .append(",\"cols\":").append(r.cols)
                .append(",\"complete\":").append(r.complete)
                .append("}")
            if (idx + 1 < records.size) sb.append(",")
            sb.append("\n")
        }
        sb.append("  ]\n}")
        return sb.toString()
    }

    @Synchronized
    fun loadFromJson(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return
        records.clear()
        val rxObj = Regex("\\{([^{}]+)\\}")
        for (m in rxObj.findAll(trimmed)) {
            val kv = parseFlatObject(m.groupValues[1])
            val my = kv["my"]?.toIntOrNull()
            val opp = kv["opp"]?.toIntOrNull()
            if (my != null && opp != null) {
                val first = when (kv["first"]) {
                    "true" -> true
                    "false" -> false
                    else -> null
                }
                records.addLast(
                    MatchRecord(
                        timestampMs = kv["ts"]?.toLongOrNull() ?: 0L,
                        myScore = my,
                        oppScore = opp,
                        wentFirst = first,
                        myTurns = kv["turns"]?.toIntOrNull() ?: 0,
                        wrongPlacements = kv["wrong"]?.toIntOrNull() ?: 0,
                        endgameActivations = kv["endgame"]?.toIntOrNull() ?: 0,
                        avgAnalysisMs = kv["avgMs"]?.toLongOrNull() ?: 0L,
                        rows = kv["rows"]?.toIntOrNull() ?: 9,
                        cols = kv["cols"]?.toIntOrNull() ?: 7,
                        complete = kv["complete"]?.toBooleanStrictOrNull() ?: true
                    )
                )
                if (records.size > maxRecords) records.removeFirst()
            }
        }
    }

    private fun parseFlatObject(body: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (part in body.split(',')) {
            val idx = part.indexOf(':')
            if (idx <= 0) continue
            val k = part.substring(0, idx).trim().trim('"')
            val v = part.substring(idx + 1).trim().trim('"')
            out[k] = v
        }
        return out
    }
}

/**
 * Cihaz içi maç geçmişi deposu (atomik JSON dosyası).
 */
object MatchHistoryStore {
    private const val FILE_NAME = "match_history.json"
    private val engine = MatchHistoryEngine(maxRecords = 100)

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

    fun record(ctx: Context, entry: MatchRecord) {
        ensureLoaded(ctx)
        engine.record(entry)
        val json = engine.toJson()
        runCatching { store(ctx).write(json) }
            .onFailure { GameLog.w("Match", "maç geçmişi yazılamadı: ${it.message}") }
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
        recorded = false
        turnSummaries.clear()
        summaryTurnSeq = ""
    }

    fun onBoardSize(rows: Int, cols: Int) {
        if (rows > 0) lastRows = rows
        if (cols > 0) lastCols = cols
    }

    fun overrideWentFirst(first: Boolean) {
        wentFirst = first
        firstConfirmed = true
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
        analysisCount++
        totalMs += durationMs
        if (endgameActive) endgameCount++
    }

    fun maybeRecord(ctx: Context, myScore: Int, oppScore: Int, complete: Boolean = true) {
        if (recorded || (myScore == 0 && oppScore == 0)) return
        if (!complete && analysisCount == 0) return
        recorded = true
        val avgMs = if (analysisCount > 0) totalMs / analysisCount else 0L
        val rec = MatchRecord(
            timestampMs = System.currentTimeMillis(),
            myScore = myScore,
            oppScore = oppScore,
            wentFirst = wentFirst,
            myTurns = analysisCount,
            wrongPlacements = wrongCount,
            endgameActivations = endgameCount,
            avgAnalysisMs = avgMs,
            rows = lastRows,
            cols = lastCols,
            complete = complete
        )
        MatchHistoryStore.record(ctx, rec)
        GameLog.recordSessionMatch()
        val matchId = AnalysisTrace.currentMatchNo
        val matchLabel = if (matchId > 0) "M#$matchId" else ""
        val turnHistory = turnSummaries.joinToString(" | ")
        GameLog.section(if (matchLabel.isNotEmpty()) "MAÇ ÖZETİ $matchLabel" else "MAÇ ÖZETİ")
        GameLog.i(
            "Match",
            buildString {
                append("maç kaydedildi: ben=$myScore rakip=$oppScore ilkBaşlama=$wentFirst ")
                append("tur=$analysisCount yanlış=$wrongCount son4=$endgameCount tamam=$complete")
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
        if (turnHistory.isNotEmpty()) eventFields["turnHistory"] = turnHistory
        if (summaryTurnSeq.isNotEmpty()) eventFields["turnSeq"] = summaryTurnSeq
        GameLog.event("match_end", eventFields)
    }
}
