package com.example.crossup.logging

/**
 * Yapılandırılmış log seviyesi.
 */
enum class LogLevel(val code: String, val priority: Int, val labelTr: String) {
    DEBUG("D", 0, "Detaylı"),
    INFO("I", 1, "Bilgi"),
    WARN("W", 2, "Uyarı"),
    ERROR("E", 3, "Hata");

    companion object {
        fun fromCode(code: String?): LogLevel =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: DEBUG
    }
}

/**
 * Tek bir bellek içi log satırı.
 */
data class LogEntry(
    val timestampMs: Long,
    val thread: String,
    val level: LogLevel,
    val tag: String,
    val traceId: String,
    val message: String
) {
    fun formatLine(formattedTime: String): String {
        val tracePrefix = if (traceId.isNotEmpty()) "[$traceId] " else ""
        val body = message.replace("\n", "\n        ")
        return "$formattedTime ${level.code} [$thread] $tag: $tracePrefix$body"
    }
}

/**
 * Log ve teşhis paketlerindeki hassas kimlik/belirteç dizgelerini maskeler.
 */
object LogRedactor {
    private val patterns = listOf(
        Regex("ghp_[A-Za-z0-9_]+"),
        Regex("github_pat_[A-Za-z0-9_]+"),
        Regex("gho_[A-Za-z0-9_]+"),
        Regex("(?i)Bearer\\s+[A-Za-z0-9._\\-]+"),
        Regex("(?i)(Authorization\\s*:\\s*)\\S+"),
        Regex("(?i)(token=)[^&\\s]+")
    )

    fun redact(input: String): String {
        var out = input
        out = patterns[0].replace(out, "<REDACTED_TOKEN>")
        out = patterns[1].replace(out, "<REDACTED_TOKEN>")
        out = patterns[2].replace(out, "<REDACTED_TOKEN>")
        out = patterns[3].replace(out, "Bearer <REDACTED>")
        out = patterns[4].replace(out, "$1<REDACTED>")
        out = patterns[5].replace(out, "$1<REDACTED>")
        return out
    }
}

/**
 * Sabit kapasiteli, iş parçacığı güvenli dairesel bellek içi log tamponu.
 * Dosya loglama kapalıyken bile son hatalar ve çökme ekmek kırıntıları için tutulur.
 */
class LogRingBuffer(private val capacity: Int = 1000) {
    private val entries = ArrayDeque<LogEntry>(capacity.coerceAtLeast(16))

    @Synchronized
    fun add(entry: LogEntry) {
        if (capacity <= 0) return
        while (entries.size >= capacity) {
            entries.removeFirst()
        }
        entries.addLast(entry)
    }

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun snapshot(
        minLevel: LogLevel = LogLevel.DEBUG,
        query: String = "",
        limit: Int = capacity
    ): List<LogEntry> {
        val needle = query.trim().lowercase()
        val filtered = entries.filter { e ->
            e.level.priority >= minLevel.priority &&
                (needle.isEmpty() ||
                    e.tag.lowercase().contains(needle) ||
                    e.message.lowercase().contains(needle) ||
                    e.traceId.lowercase().contains(needle))
        }
        return if (filtered.size <= limit) filtered else filtered.takeLast(limit.coerceAtLeast(0))
    }

    @Synchronized
    fun tailFormatted(limit: Int = 100, timeFormatter: (Long) -> String): List<String> {
        val tail = if (entries.size <= limit) entries.toList() else entries.takeLast(limit.coerceAtLeast(0))
        return tail.map { it.formatLine(timeFormatter(it.timestampMs)) }
    }
}

/**
 * İndirilenler/CrossUp metin logunun boyut tabanlı arşivleme politikası.
 */
object LogRotationPolicy {
    const val DOWNLOADS_ROTATE_BYTES: Long = 4L * 1024L * 1024L

    fun shouldRotate(currentBytes: Long, maxBytes: Long = DOWNLOADS_ROTATE_BYTES): Boolean =
        currentBytes >= maxBytes

    fun archiveName(sessionStamp: String): String = "crossup_log_$sessionStamp.txt"
}

/**
 * Oturum içi gecikme yüzdelik özeti (ms) hesaplayıcısı.
 */
object SessionLatencySummary {
    fun percentiles(samplesMs: List<Long>): Pair<Long, Long> {
        if (samplesMs.isEmpty()) return 0L to 0L
        val sorted = samplesMs.sorted()
        val p50 = sorted[((sorted.size * 50 + 99) / 100 - 1).coerceIn(0, sorted.lastIndex)]
        val p95 = sorted[((sorted.size * 95 + 99) / 100 - 1).coerceIn(0, sorted.lastIndex)]
        return p50 to p95
    }
}

/**
 * Yapılandırılmış JSONL teşhis olayı biçimlendiricisi (saf Kotlin, hassas veri maskelemeli).
 */
object StructuredEventSerializer {
    fun formatJsonLine(
        timestampMs: Long,
        type: String,
        traceId: String,
        fields: Map<String, Any?>,
        sessionId: String = "",
        matchNo: Int = 0,
        seq: Long = 0L,
        schemaVersion: Int = 2,
        serviceRun: Int = 0
    ): String {
        val sb = StringBuilder(160)
        sb.append("{\"ts\":").append(timestampMs)
        sb.append(",\"v\":").append(schemaVersion)
        if (seq > 0L) sb.append(",\"seq\":").append(seq)
        sb.append(",\"type\":\"").append(escape(type)).append("\"")
        if (sessionId.isNotEmpty() && "session" !in fields) {
            sb.append(",\"session\":\"").append(escape(sessionId)).append("\"")
        }
        if (serviceRun > 0 && "runId" !in fields) {
            sb.append(",\"runId\":").append(serviceRun)
        }
        if (matchNo > 0 && "match" !in fields && "matchNo" !in fields) {
            sb.append(",\"matchNo\":").append(matchNo)
        }
        if (sessionId.isNotEmpty() && matchNo > 0 && "matchUid" !in fields) {
            sb.append(",\"matchUid\":\"").append(escape(sessionId)).append("-M").append(matchNo).append("\"")
        }
        if (traceId.isNotEmpty()) {
            sb.append(",\"trace\":\"").append(escape(traceId)).append("\"")
        }
        for ((k, v) in fields) {
            sb.append(",\"").append(escape(k)).append("\":")
            when (v) {
                null -> sb.append("null")
                is Boolean, is Number -> sb.append(v.toString())
                else -> sb.append("\"").append(escape(v.toString())).append("\"")
            }
        }
        sb.append("}")
        return LogRedactor.redact(sb.toString())
    }

    private fun escape(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }
}

/**
 * Tek bir analiz turunun aşama sürelerini ve çözüm çıktılarını taşıyan parametre nesnesi.
 */
data class SessionAnalysisSample(
    val gridMs: Long,
    val letterMs: Long,
    val scoreMs: Long,
    val clueMs: Long,
    val planMs: Long,
    val totalMs: Long,
    val dbHits: Int,
    val tdkHits: Int,
    val iconHits: Int,
    val unsolvedSlots: Int,
    val endgameEligible: Boolean,
    val endgameExact: Boolean,
    val tdkCacheHits: Int = 0
)

/**
 * Oturum boyu aşama gecikmelerini, ipucu başarı oranlarını, gruplanmış uyarıları ve
 * maç denetim doğruluğunu biriktirip özetleyen saf Kotlin toplayıcısı.
 */
class SessionHealthAccumulator {
    private val gridSamples = ArrayList<Long>()
    private val letterSamples = ArrayList<Long>()
    private val scoreSamples = ArrayList<Long>()
    private val clueSamples = ArrayList<Long>()
    private val planSamples = ArrayList<Long>()
    private val totalSamples = ArrayList<Long>()
    private val matchDurationsMs = ArrayList<Long>()

    private var dbHits = 0
    private var tdkHits = 0
    private var iconHits = 0
    private var unsolvedSlots = 0
    private var endgameEligible = 0
    private var endgameExact = 0
    private var preEndgameActivations = 0
    private var learnCalls = 0
    private var learnFullSlots = 0
    private var learnTotalSlots = 0
    private var startupDbMs = 0L
    private var cloudSyncCount = 0
    private var cloudSyncSkippedBySha = 0
    private var auditRecommended = 0
    private var auditCorrect = 0
    private var scoreDrifts = 0
    private var animGuards = 0
    private var rackEmptyCount = 0
    private var rackOnBoardCount = 0
    private var planDeviations = 0
    private var dbConflictFallbacks = 0
    private var oppLiveGuards = 0
    private var githubSyncCount = 0
    private var ghostCellsDowngraded = 0
    private var preEndgameTimeouts = 0
    private var modalOverlays = 0
    private var patternFallbacks = 0
    private var learnLowCoverageCount = 0
    private var strategyMissedPts = 0
    private var strategyAuditedMatches = 0
    private var defenseGaps = 0
    private var exactEnumPlans = 0
    private var oppLivePreviews = 0
    private var learnModalRetries = 0
    private var reviewEdited = 0
    private var reviewManual = 0
    private var endgamePasses = 0
    private var oppWrongGuesses = 0
    private var openingRolloutSwitches = 0
    private var scoreReconciledCount = 0
    private var maxTotalMs = 0L
    private var slowAnalysisCount = 0
    private var staleStatusDropped = 0
    private var summaryScoreGuarded = 0
    private var fairSplitDetections = 0
    private var oppWrongReverted = 0
    private var projectedPendingFills = 0
    private var tdkCacheHits = 0
    private var droppedLogLines = 0L
    private val warningBuckets = HashMap<String, Int>()

    @Synchronized
    fun recordAnalysisSample(sample: SessionAnalysisSample) {
        gridSamples.add(sample.gridMs)
        letterSamples.add(sample.letterMs)
        scoreSamples.add(sample.scoreMs)
        clueSamples.add(sample.clueMs)
        planSamples.add(sample.planMs)
        totalSamples.add(sample.totalMs)
        if (sample.totalMs > maxTotalMs) maxTotalMs = sample.totalMs
        if (sample.totalMs >= SLOW_ANALYSIS_MS) slowAnalysisCount++
        dbHits += sample.dbHits
        tdkHits += sample.tdkHits
        iconHits += sample.iconHits
        tdkCacheHits += sample.tdkCacheHits
        unsolvedSlots += sample.unsolvedSlots
        if (sample.endgameEligible) {
            endgameEligible++
            if (sample.endgameExact) endgameExact++
        }
    }

    @Synchronized
    fun recordWarning(tag: String, msg: String) {
        val key = "$tag:${normalizeWarningReason(msg)}"
        warningBuckets[key] = (warningBuckets[key] ?: 0) + 1
    }

    @Synchronized
    fun recordEventCounter(type: String) {
        when (type) {
            "score_drift" -> scoreDrifts++
            "score_animation_guarded" -> animGuards++
            "rack_empty" -> rackEmptyCount++
            "rack_on_board" -> rackOnBoardCount++
            "plan_deviation" -> planDeviations++
            "pre_endgame_decision" -> preEndgameActivations++
            "db_conflict_fallback" -> dbConflictFallbacks++
            "opp_live_guarded" -> oppLiveGuards++
            "github_sync_complete" -> githubSyncCount++
            "ghost_cell_downgraded" -> ghostCellsDowngraded++
            "modal_overlay_detected" -> modalOverlays++
            "pattern_fallback_hit" -> patternFallbacks++
            "learn_low_coverage" -> learnLowCoverageCount++
            "opp_live_preview" -> oppLivePreviews++
            "learn_modal_retry" -> learnModalRetries++
            "opp_wrong_guess" -> oppWrongGuesses++
            "opening_rollout_switch" -> openingRolloutSwitches++
            "score_reconciled" -> scoreReconciledCount++
            "stale_status_dropped" -> staleStatusDropped++
            "summary_score_guarded" -> summaryScoreGuarded++
            "bag_fair_split" -> fairSplitDetections++
            "opp_wrong_reverted" -> oppWrongReverted++
            "projected_pending_fill" -> projectedPendingFills++
        }
    }

    @Synchronized
    fun recordDroppedLogLines(count: Long) {
        droppedLogLines += count.coerceAtLeast(0L)
    }

    @Synchronized
    fun recordReviewCounts(edited: Int, manual: Int) {
        reviewEdited += edited.coerceAtLeast(0)
        reviewManual += manual.coerceAtLeast(0)
    }

    @Synchronized
    fun recordEndgamePass() {
        endgamePasses++
    }

    @Synchronized
    fun recordStrategyAudit(missedPts: Int, defGaps: Int = 0) {
        strategyAuditedMatches++
        strategyMissedPts += missedPts.coerceAtLeast(0)
        defenseGaps += defGaps.coerceAtLeast(0)
    }

    @Synchronized
    fun recordExactEnumPlan() {
        exactEnumPlans++
    }

    @Synchronized
    fun recordPreEndgameTimeout() {
        preEndgameTimeouts++
    }

    @Synchronized
    fun ensureStartupDbFromLatest() {
        if (startupDbMs == 0L) {
            StartupMetrics.latest?.dbMs?.let { if (it > 0L) startupDbMs = it }
        }
    }

    @Synchronized
    fun recordLearnSample(fullSlots: Int, totalSlots: Int) {
        learnCalls++
        learnFullSlots += fullSlots.coerceAtLeast(0)
        learnTotalSlots += totalSlots.coerceAtLeast(0)
    }

    @Synchronized
    fun recordStartupDb(loadMs: Long) {
        startupDbMs = loadMs.coerceAtLeast(0L)
    }

    @Synchronized
    fun recordCloudSync(skippedBySha: Boolean) {
        cloudSyncCount++
        if (skippedBySha) cloudSyncSkippedBySha++
    }

    @Synchronized
    fun recordMatchDuration(durationMs: Long) {
        if (durationMs > 0L) matchDurationsMs.add(durationMs)
    }

    @Synchronized
    fun recordMatchAudit(recommended: Int, correct: Int) {
        auditRecommended += recommended
        auditCorrect += correct
    }

    @Synchronized
    fun formatDigest(matches: Int, analyses: Int, warns: Int, errors: Int): String {
        val (p50, p95) = SessionLatencySummary.percentiles(totalSamples)
        val sb = StringBuilder()
        sb.append("oturum bitti: maç=").append(matches)
            .append(" analiz=").append(analyses)
            .append(" P50=").append(p50).append("ms")
            .append(" P95=").append(p95).append("ms")
        if (maxTotalMs > 0L) sb.append(" MAX=").append(maxTotalMs).append("ms")
        if (slowAnalysisCount > 0) sb.append(" yavaş=").append(slowAnalysisCount)
        if (matchDurationsMs.isNotEmpty()) {
            val minD = matchDurationsMs.min()
            val maxD = matchDurationsMs.max()
            val avgD = matchDurationsMs.sum() / matchDurationsMs.size
            sb.append(" maçSüresi=").append(com.example.crossup.game.formatMatchDuration(minD))
                .append('/').append(com.example.crossup.game.formatMatchDuration(avgD))
                .append('/').append(com.example.crossup.game.formatMatchDuration(maxD))
        }
        sb.append(" uyarı=").append(warns)
            .append(" hata=").append(errors)
        if (totalSamples.isNotEmpty()) {
            val (g50, g95) = SessionLatencySummary.percentiles(gridSamples)
            val (l50, l95) = SessionLatencySummary.percentiles(letterSamples)
            val (s50, s95) = SessionLatencySummary.percentiles(scoreSamples)
            val (c50, c95) = SessionLatencySummary.percentiles(clueSamples)
            val (pl50, pl95) = SessionLatencySummary.percentiles(planSamples)
            sb.append("\naşamalar(P50/P95): ızgara=").append(g50).append('/').append(g95)
                .append("ms harf=").append(l50).append('/').append(l95)
                .append("ms skor=").append(s50).append('/').append(s95)
                .append("ms ipucu=").append(c50).append('/').append(c95)
                .append("ms plan=").append(pl50).append('/').append(pl95).append("ms")
            val auditPct = if (auditRecommended == 0) 100 else (auditCorrect * 100) / auditRecommended
            val auditTxt = if (auditRecommended > 0) " denetim=$auditCorrect/$auditRecommended (%$auditPct)" else ""
            sb.append("\nipucu/oyun: db=").append(dbHits)
                .append(" tdk=").append(tdkHits)
                .append(" ikon=").append(iconHits)
                .append(" çözülemedi=").append(unsolvedSlots)
                .append(" son4Kesin=").append(endgameExact).append('/').append(endgameEligible)
                .append(" onSon4=").append(preEndgameActivations)
                .append(auditTxt)
            if (patternFallbacks > 0) sb.append(" desenYedeği=").append(patternFallbacks)
            if (tdkCacheHits > 0) sb.append(" tdkÖnbellek=").append(tdkCacheHits)
            if (exactEnumPlans > 0) sb.append(" kesinTarama=").append(exactEnumPlans)
            if (strategyAuditedMatches > 0) {
                sb.append(" stratejiKaçan=+").append(strategyMissedPts)
                if (defenseGaps > 0) sb.append(" savunmaAçığı=").append(defenseGaps)
            }
        }
        if (learnCalls > 0) {
            val learnPct = if (learnTotalSlots == 0) 0 else (learnFullSlots * 100) / learnTotalSlots
            sb.append("\nogren: cagri=").append(learnCalls)
                .append(" doluYuva=").append(learnFullSlots).append('/').append(learnTotalSlots)
                .append(" (%").append(learnPct).append(')')
        }
        if (startupDbMs > 0L || cloudSyncCount > 0 || githubSyncCount > 0) {
            sb.append("\nsistem: dbYukleme=").append(startupDbMs).append("ms")
            if (cloudSyncCount > 0) {
                sb.append(" bulut=").append(cloudSyncSkippedBySha).append('/').append(cloudSyncCount).append(" hizliAtlama")
            }
            if (githubSyncCount > 0) {
                sb.append(" github=").append(githubSyncCount)
            }
        }
        val topWarns = warningBuckets.entries
            .sortedByDescending { it.value }
            .take(4)
            .joinToString(", ") { "${it.key}×${it.value}" }
        val hasEventStats = listOf(
            scoreDrifts, animGuards, rackEmptyCount, rackOnBoardCount, planDeviations,
            dbConflictFallbacks, oppLiveGuards, oppLivePreviews, ghostCellsDowngraded,
            preEndgameTimeouts, modalOverlays, learnModalRetries, patternFallbacks,
            learnLowCoverageCount, reviewEdited, reviewManual, endgamePasses,
            oppWrongGuesses, oppWrongReverted, openingRolloutSwitches, scoreReconciledCount,
            staleStatusDropped, summaryScoreGuarded, fairSplitDetections, projectedPendingFills
        ).any { it > 0 } || droppedLogLines > 0L
        if (hasEventStats || topWarns.isNotEmpty()) {
            sb.append("\nolaylar: skorSapması=").append(scoreDrifts)
                .append(" rakipYanlış=").append(oppWrongGuesses)
                .append(" rakipYanlışGeri=").append(oppWrongReverted)
                .append(" animKoruma=").append(animGuards)
                .append(" skorUzlaşma=").append(scoreReconciledCount)
                .append(" planDışı=").append(planDeviations)
                .append(" rafBoş=").append(rackEmptyCount)
                .append(" tahtaTaslak=").append(rackOnBoardCount)
                .append(" dbÇelişkiYedek=").append(dbConflictFallbacks)
                .append(" açılışDeğişim=").append(openingRolloutSwitches)
                .append(" adilBölüşüm=").append(fairSplitDetections)
                .append(" önDoldurma=").append(projectedPendingFills)
                .append(" rakipCanlıKoruma=").append(oppLiveGuards)
                .append(" rakipÖnizleme=").append(oppLivePreviews)
                .append(" hayaletBoş=").append(ghostCellsDowngraded)
                .append(" onSon4ZamanAşımı=").append(preEndgameTimeouts)
                .append(" pencere=").append(modalOverlays)
                .append(" ogrenTekrar=").append(learnModalRetries)
                .append(" ogrenDüşükKapsam=").append(learnLowCoverageCount)
                .append(" onayDüzen=").append(reviewEdited)
                .append(" onayElle=").append(reviewManual)
                .append(" son4Pas=").append(endgamePasses)
                .append(" eskiDurum=").append(staleStatusDropped)
                .append(" özetSkorKoruma=").append(summaryScoreGuarded)
                .append(" düşenLog=").append(droppedLogLines)
            if (topWarns.isNotEmpty()) sb.append(" | uyarılar=[").append(topWarns).append(']')
        }
        return sb.toString()
    }

    @Synchronized
    fun toEventMap(matches: Int, analyses: Int, warns: Int, errors: Int): Map<String, Any?> {
        val (p50, p95) = SessionLatencySummary.percentiles(totalSamples)
        return linkedMapOf(
            "matches" to matches,
            "analyses" to analyses,
            "p50Ms" to p50,
            "p95Ms" to p95,
            "warns" to warns,
            "errors" to errors,
            "dbHits" to dbHits,
            "tdkHits" to tdkHits,
            "iconHits" to iconHits,
            "unsolvedSlots" to unsolvedSlots,
            "endgameEligible" to endgameEligible,
            "endgameExact" to endgameExact,
            "preEndgameActivations" to preEndgameActivations,
            "learnCalls" to learnCalls,
            "learnFullSlots" to learnFullSlots,
            "learnTotalSlots" to learnTotalSlots,
            "startupDbMs" to startupDbMs,
            "cloudSyncCount" to cloudSyncCount,
            "cloudSyncSkippedBySha" to cloudSyncSkippedBySha,
            "auditRecommended" to auditRecommended,
            "auditCorrect" to auditCorrect,
            "scoreDrifts" to scoreDrifts,
            "animGuards" to animGuards,
            "rackEmpty" to rackEmptyCount,
            "rackOnBoard" to rackOnBoardCount,
            "planDeviations" to planDeviations,
            "dbConflictFallbacks" to dbConflictFallbacks,
            "oppLiveGuards" to oppLiveGuards,
            "githubSyncCount" to githubSyncCount,
            "ghostCellsDowngraded" to ghostCellsDowngraded,
            "preEndgameTimeouts" to preEndgameTimeouts,
            "modalOverlays" to modalOverlays,
            "patternFallbacks" to patternFallbacks,
            "learnLowCoverage" to learnLowCoverageCount,
            "strategyMissedPts" to strategyMissedPts,
            "strategyAuditedMatches" to strategyAuditedMatches,
            "oppLivePreviews" to oppLivePreviews,
            "learnModalRetries" to learnModalRetries,
            "reviewEdited" to reviewEdited,
            "reviewManual" to reviewManual,
            "endgamePasses" to endgamePasses,
            "oppWrongGuesses" to oppWrongGuesses,
            "openingRolloutSwitches" to openingRolloutSwitches,
            "scoreReconciled" to scoreReconciledCount,
            "maxMs" to maxTotalMs,
            "slowAnalyses" to slowAnalysisCount,
            "staleStatusDropped" to staleStatusDropped,
            "summaryScoreGuarded" to summaryScoreGuarded,
            "fairSplitDetections" to fairSplitDetections,
            "oppWrongReverted" to oppWrongReverted,
            "projectedPendingFills" to projectedPendingFills,
            "tdkCacheHits" to tdkCacheHits,
            "droppedLogLines" to droppedLogLines,
            "defenseGaps" to defenseGaps,
            "exactEnumPlans" to exactEnumPlans,
            "matchDurationCount" to matchDurationsMs.size,
            "matchDurationMinMs" to (matchDurationsMs.minOrNull() ?: 0L),
            "matchDurationAvgMs" to if (matchDurationsMs.isEmpty()) 0L else matchDurationsMs.sum() / matchDurationsMs.size,
            "matchDurationMaxMs" to (matchDurationsMs.maxOrNull() ?: 0L)
        )
    }

    @Synchronized
    fun reset() {
        gridSamples.clear(); letterSamples.clear(); scoreSamples.clear()
        clueSamples.clear(); planSamples.clear(); totalSamples.clear()
        matchDurationsMs.clear()
        dbHits = 0; tdkHits = 0; iconHits = 0; tdkCacheHits = 0; unsolvedSlots = 0
        endgameEligible = 0; endgameExact = 0; preEndgameActivations = 0
        learnCalls = 0; learnFullSlots = 0; learnTotalSlots = 0
        startupDbMs = 0L; cloudSyncCount = 0; cloudSyncSkippedBySha = 0
        auditRecommended = 0; auditCorrect = 0
        scoreDrifts = 0; animGuards = 0; rackEmptyCount = 0; rackOnBoardCount = 0; planDeviations = 0
        dbConflictFallbacks = 0; oppLiveGuards = 0; oppLivePreviews = 0; githubSyncCount = 0
        ghostCellsDowngraded = 0; preEndgameTimeouts = 0; modalOverlays = 0; learnModalRetries = 0
        patternFallbacks = 0; learnLowCoverageCount = 0; strategyMissedPts = 0; strategyAuditedMatches = 0
        defenseGaps = 0; exactEnumPlans = 0
        reviewEdited = 0; reviewManual = 0; endgamePasses = 0
        oppWrongGuesses = 0; oppWrongReverted = 0; openingRolloutSwitches = 0; scoreReconciledCount = 0
        maxTotalMs = 0L; slowAnalysisCount = 0; staleStatusDropped = 0; summaryScoreGuarded = 0
        fairSplitDetections = 0; projectedPendingFills = 0; droppedLogLines = 0L
        warningBuckets.clear()
    }

    companion object {
        private const val SLOW_ANALYSIS_MS = 2500L
        internal fun normalizeWarningReason(msg: String): String {
            val noTrace = msg.replace(Regex("^\\[[^\\]]+]\\s*"), "")
            val head = noTrace.substringBefore('\n').substringBefore(':').trim()
            val normalized = head
                .replace(Regex("@\\(\\d+,\\d+\\)"), "@(#,#)")
                .replace(Regex("raf#\\d+"), "raf#")
                .replace(Regex("\\b\\d+\\b"), "#")
                .trim()
            return normalized.take(44)
        }
    }
}

/**
 * Uygulama açılış ön-ısıtma fazlarının süre ölçümü (ms).
 */
data class StartupTimingSnapshot(
    val totalMs: Long,
    val tdkMs: Long,
    val dbMs: Long,
    val visionMs: Long
)

/**
 * Son açılış ön-ısıtma sürelerini bellek içinde tutar (Teşhis paketi ve log özetleri için).
 */
object StartupMetrics {
    @Volatile
    var latest: StartupTimingSnapshot? = null
}
