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
