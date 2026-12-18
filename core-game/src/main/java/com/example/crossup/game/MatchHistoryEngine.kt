package com.example.crossup.game

import com.example.crossup.parser.CellPos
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
    val complete: Boolean = true,
    val durationMs: Long = 0L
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
 * Toplu maç istatistikleri (kazanma oranı, ilk/ikinci başlama kırılımı ve maç süreleri).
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
    val incompleteCount: Int = 0,
    val durationCount: Int = 0,
    val minDurationMs: Long = 0L,
    val maxDurationMs: Long = 0L,
    val avgDurationMs: Long = 0L
) {
    val winRatePct: Int
        get() = if (total == 0) 0 else (wins * 100) / total
}

/** Milisaniye cinsinden maç süresini kısa Türkçe biçimde gösterir (`45sn`, `2dk 14sn`, `1sa 05dk`). */
fun formatMatchDuration(durationMs: Long): String {
    if (durationMs <= 0L) return "-"
    val totalSec = ((durationMs + 500L) / 1000L).coerceAtLeast(1L)
    val hours = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return when {
        hours > 0L -> String.format(Locale.US, "%dsa %02ddk", hours, mins)
        mins > 0L -> String.format(Locale.US, "%ddk %02dsn", mins, secs)
        else -> "${secs}sn"
    }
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
        var durCount = 0
        var minDur = Long.MAX_VALUE
        var maxDur = 0L
        var sumDur = 0L
        for (r in completed) {
            sumMy += r.myScore
            sumOpp += r.oppScore
            if (r.durationMs > 0L) {
                durCount++
                if (r.durationMs < minDur) minDur = r.durationMs
                if (r.durationMs > maxDur) maxDur = r.durationMs
                sumDur += r.durationMs
            }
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
            incompleteCount = incomplete,
            durationCount = durCount,
            minDurationMs = if (durCount > 0) minDur else 0L,
            maxDurationMs = maxDur,
            avgDurationMs = if (durCount > 0) sumDur / durCount else 0L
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
                .append(",\"durMs\":").append(r.durationMs)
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
                        complete = kv["complete"]?.toBooleanStrictOrNull() ?: true,
                        durationMs = kv["durMs"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    )
                )
                if (records.size > maxRecords) records.removeFirst()
            }
        }
    }

    @Synchronized
    fun mergeFromJson(raw: String): Int {
        val temp = MatchHistoryEngine(maxRecords)
        temp.loadFromJson(raw)
        if (temp.records.isEmpty()) return 0
        var added = 0
        for (incoming in temp.records) {
            val dup = records.any { cur ->
                cur.myScore == incoming.myScore &&
                    cur.oppScore == incoming.oppScore &&
                    kotlin.math.abs(cur.timestampMs - incoming.timestampMs) <= 2_000L
            }
            if (!dup) {
                records.addLast(incoming)
                added++
            }
        }
        if (added > 0) {
            val sorted = records.sortedBy { it.timestampMs }
            records.clear()
            val keepFrom = (sorted.size - maxRecords).coerceAtLeast(0)
            for (i in keepFrom until sorted.size) records.addLast(sorted[i])
        }
        return added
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

data class TurnAuditPlacement(
    val cell: CellPos,
    val letter: Char,
    val probPct: Int
)

data class TurnAuditEntry(
    val runNo: Int,
    val placements: List<TurnAuditPlacement>
)

data class WrongRecommendation(
    val runNo: Int,
    val cell: CellPos,
    val predicted: Char,
    val probPct: Int,
    val actual: Char
)

data class MatchAuditReport(
    val totalRecommended: Int,
    val correctRecommended: Int,
    val wrongRecommendations: List<WrongRecommendation>,
    val scoreDrifts: Int,
    val animGuards: Int
) {
    val accuracyPct: Int
        get() = if (totalRecommended == 0) 100 else (correctRecommended * 100) / totalRecommended

    fun formatLogBlock(matchNo: Int): String = buildString {
        append("M#").append(matchNo).append(" Denetim: önerilen=")
            .append(correctRecommended).append('/').append(totalRecommended)
            .append(" (%").append(accuracyPct).append(')')
            .append(" hatalı=").append(wrongRecommendations.size)
            .append(" skorSapması=").append(scoreDrifts)
            .append(" animKoruma=").append(animGuards)
        for (w in wrongRecommendations) {
            append("\n  YANLIŞ A#").append(w.runNo).append(" (")
                .append(w.cell.r + 1).append(',').append(w.cell.c + 1)
                .append("): öneri=").append(w.predicted).append(" (%").append(w.probPct)
                .append(") gerçek=").append(w.actual)
        }
    }
}

/**
 * Maç boyunca önerilen hamleleri oyun sonu doğrulanmış tahtayla karşılaştırarak
 * tahmin doğruluğu ve hata raporu üretir (saf Kotlin).
 */
object MatchAuditEvaluator {
    fun evaluate(
        turns: List<TurnAuditEntry>,
        truthBoard: Map<CellPos, Char>,
        scoreDrifts: Int = 0,
        animGuards: Int = 0
    ): MatchAuditReport {
        var total = 0
        var correct = 0
        val wrong = ArrayList<WrongRecommendation>()
        for (t in turns) {
            for (p in t.placements) {
                val actual = truthBoard[p.cell] ?: continue
                total++
                if (actual.uppercaseChar() == p.letter.uppercaseChar()) {
                    correct++
                } else {
                    wrong.add(
                        WrongRecommendation(
                            t.runNo,
                            p.cell,
                            p.letter.uppercaseChar(),
                            p.probPct,
                            actual.uppercaseChar()
                        )
                    )
                }
            }
        }
        return MatchAuditReport(total, correct, wrong, scoreDrifts, animGuards)
    }
}
