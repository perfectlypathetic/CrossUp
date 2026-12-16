package com.example.crossup.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

class LogSupportAndTelemetryTest {

    @Test
    fun redactorMasksGitHubTokensAndBearerHeaders() {
        val raw = "Authorization: Bearer secret_jwt.123 | ghp_AbCdEf123456 | github_pat_xyz987 | token=mysecret&x=1"
        val clean = LogRedactor.redact(raw)
        assertFalse(clean.contains("secret_jwt"))
        assertFalse(clean.contains("ghp_AbCdEf"))
        assertFalse(clean.contains("github_pat_xyz"))
        assertFalse(clean.contains("mysecret"))
        assertTrue(clean.contains("<REDACTED>"))
        assertTrue(clean.contains("<REDACTED_TOKEN>"))
    }

    @Test
    fun ringBufferWrapsAndFiltersByLevelAndQuery() {
        val ring = LogRingBuffer(capacity = 3)
        ring.add(LogEntry(1L, "main", LogLevel.DEBUG, "Grid", "A#1", "dbg 1"))
        ring.add(LogEntry(2L, "main", LogLevel.INFO, "Clue", "A#1", "solved word"))
        ring.add(LogEntry(3L, "main", LogLevel.WARN, "Score", "A#2", "jump ignored"))
        ring.add(LogEntry(4L, "main", LogLevel.ERROR, "Crash", "A#2", "boom"))

        assertEquals(3, ring.size())
        val warns = ring.snapshot(minLevel = LogLevel.WARN)
        assertEquals(2, warns.size)
        assertEquals(LogLevel.WARN, warns[0].level)
        assertEquals(LogLevel.ERROR, warns[1].level)

        val traceMatches = ring.snapshot(minLevel = LogLevel.DEBUG, query = "A#2")
        assertEquals(2, traceMatches.size)
    }

    @Test
    fun telemetryEngineComputesPercentilesAndRoundTripsJson() {
        val engine = TelemetryEngine(maxSamples = 50, maxCrashes = 10)
        val totals = listOf(120L, 250L, 180L, 900L, 210L)
        for (ms in totals) {
            engine.recordAnalysis(
                PerfSample(
                    timestampMs = 1000L + ms,
                    gridMs = 30L,
                    letterMs = 40L,
                    scoreMs = 20L,
                    clueMs = 50L,
                    planMs = 15L,
                    totalMs = ms,
                    stabilityRetries = if (ms == 900L) 2 else 0,
                    stable = ms != 900L,
                    solvedSlots = 8,
                    totalSlots = 10,
                    dbHits = 3,
                    tdkHits = 4,
                    iconHits = 1,
                    endgameUsed = ms == 900L,
                    pendingMs = 15L
                )
            )
        }
        engine.recordCrash(
            CrashRecord(
                timestampMs = 5000L,
                versionName = "2.0.1",
                buildNumber = 1,
                apiLevel = 34,
                thread = "DefaultDispatcher",
                exceptionClass = "java.lang.IllegalStateException",
                topFrame = "GameController.analyze:615"
            )
        )

        val snap = engine.snapshot(enabled = true)
        assertEquals(5, snap.totalAnalyses)
        assertEquals(1, snap.unstableCaptures)
        assertEquals(2, snap.totalStabilityRetries)
        assertEquals(5, snap.iconHits)
        assertEquals(1, snap.endgameActivations)
        assertEquals(210L, snap.totalLatency.p50Ms)
        assertEquals(900L, snap.totalLatency.p95Ms)
        assertEquals(900L, snap.totalLatency.maxMs)
        assertEquals(1, snap.recentCrashes.size)

        val json = engine.toJson(enabled = true)
        val restored = TelemetryEngine()
        restored.loadFromJson(json)
        val snap2 = restored.snapshot(enabled = true)
        assertEquals(snap.totalAnalyses, snap2.totalAnalyses)
        assertEquals(snap.unstableCaptures, snap2.unstableCaptures)
        assertEquals(snap.totalLatency.p95Ms, snap2.totalLatency.p95Ms)
        assertEquals("java.lang.IllegalStateException", snap2.recentCrashes.first().exceptionClass)

        val eventLine = StructuredEventSerializer.formatJsonLine(
            timestampMs = 12345L,
            type = "analysis_complete",
            traceId = "A#3",
            fields = mapOf("totalMs" to 900, "token" to "ghp_secret123", "ok" to true)
        )
        assertTrue(eventLine.contains("\"type\":\"analysis_complete\""))
        assertTrue(eventLine.contains("\"trace\":\"A#3\""))
        assertFalse(eventLine.contains("ghp_secret123"))
        assertTrue(eventLine.contains("<REDACTED_TOKEN>"))
    }

    @Test
    fun diagnosticBundleBuildsValidZipArchive() {
        val bytes = DiagnosticBundle.buildZipBytes(
            mapOf(
                "crossup_log.txt" to "line1\nline2\n".toByteArray(),
                "telemetry.json" to "{\"enabled\":true}".toByteArray(),
                "summary.txt" to "CrossUp".toByteArray()
            )
        )
        val names = ArrayList<String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                names.add(entry.name)
                zis.closeEntry()
            }
        }
        assertEquals(listOf("crossup_log.txt", "telemetry.json", "summary.txt"), names)
    }

    @Test
    fun analysisTraceTracksMatchAndRunPrefixes() {
        AnalysisTrace.resetMatch()
        try {
            assertEquals("A#1", AnalysisTrace.nextRun(1))
            assertEquals("A#1", AnalysisTrace.tagPrefix)
            AnalysisTrace.nextMatch(2)
            assertEquals("M#2 A#3", AnalysisTrace.nextRun(3))
            assertEquals("M#2 A#3", AnalysisTrace.tagPrefix)
            AnalysisTrace.clear()
            assertEquals("", AnalysisTrace.currentId)
            assertEquals("M#2", AnalysisTrace.tagPrefix)
        } finally {
            AnalysisTrace.resetMatch()
        }
        assertEquals("", AnalysisTrace.tagPrefix)
    }

    @Test
    fun logRotationPolicyChecksFourMegabyteThreshold() {
        val limit = 4L * 1024L * 1024L
        assertFalse(LogRotationPolicy.shouldRotate(limit - 1))
        assertTrue(LogRotationPolicy.shouldRotate(limit))
        assertEquals("crossup_log_20261207_120000.txt", LogRotationPolicy.archiveName("20261207_120000"))
    }

    @Test
    fun sessionLatencySummaryComputesPercentilesAndHandlesEmpty() {
        assertEquals(0L to 0L, SessionLatencySummary.percentiles(emptyList()))
        val samples = listOf(900L, 120L, 250L, 180L, 210L)
        assertEquals(210L to 900L, SessionLatencySummary.percentiles(samples))
    }

    @Test
    fun sessionHealthAccumulatorAggregatesStagesWarningsAndAudit() {
        val acc = SessionHealthAccumulator()
        acc.recordAnalysisSample(
            SessionAnalysisSample(
                gridMs = 80L, letterMs = 150L, scoreMs = 90L, clueMs = 300L, planMs = 20L, totalMs = 700L,
                dbHits = 4, tdkHits = 5, iconHits = 1, unsolvedSlots = 2,
                endgameEligible = true, endgameExact = true
            )
        )
        acc.recordAnalysisSample(
            SessionAnalysisSample(
                gridMs = 100L, letterMs = 200L, scoreMs = 120L, clueMs = 500L, planMs = 40L, totalMs = 1100L,
                dbHits = 3, tdkHits = 4, iconHits = 0, unsolvedSlots = 3,
                endgameEligible = true, endgameExact = false
            )
        )
        acc.recordWarning("Inference", "[M#5 A#23] hücre çelişkisi @(8,6): x vs y")
        acc.recordWarning("Inference", "[M#5 A#24] hücre çelişkisi @(3,3): a vs b")
        acc.recordWarning("LetterReader", "[M#2 A#7] raf#1 karosundan harf çıkarılamadı")
        acc.recordEventCounter("score_animation_guarded")
        acc.recordEventCounter("rack_on_board")
        acc.recordEventCounter("plan_deviation")
        acc.recordEventCounter("pre_endgame_decision")
        acc.recordEventCounter("ghost_cell_downgraded")
        acc.recordEventCounter("modal_overlay_detected")
        acc.recordPreEndgameTimeout()
        acc.recordLearnSample(fullSlots = 22, totalSlots = 24)
        acc.recordStartupDb(18L)
        acc.recordCloudSync(skippedBySha = true)
        acc.recordMatchAudit(recommended = 135, correct = 134)

        val digest = acc.formatDigest(matches = 5, analyses = 2, warns = 3, errors = 0)
        assertTrue(digest.contains("aşamalar(P50/P95):"))
        assertTrue(digest.contains("db=7 tdk=9 ikon=1 çözülemedi=5 son4Kesin=1/2 onSon4=1 denetim=134/135 (%99)"))
        assertTrue(digest.contains("ogren: cagri=1 doluYuva=22/24 (%91)"))
        assertTrue(digest.contains("sistem: dbYukleme=18ms bulut=1/1 hizliAtlama"))
        assertTrue(digest.contains("animKoruma=1"))
        assertTrue(digest.contains("planDışı=1"))
        assertTrue(digest.contains("tahtaTaslak=1"))
        assertTrue(digest.contains("hayaletBoş=1"))
        assertTrue(digest.contains("onSon4ZamanAşımı=1"))
        assertTrue(digest.contains("pencere=1"))
        assertTrue(digest.contains("Inference:hücre çelişkisi @(#,#)×2"))

        val map = acc.toEventMap(matches = 5, analyses = 2, warns = 3, errors = 0)
        assertEquals(134, map["auditCorrect"])
        assertEquals(135, map["auditRecommended"])
        assertEquals(1, map["endgameExact"])
        assertEquals(2, map["endgameEligible"])
        assertEquals(1, map["preEndgameActivations"])
        assertEquals(22, map["learnFullSlots"])
        assertEquals(24, map["learnTotalSlots"])
        assertEquals(18L, map["startupDbMs"])
        assertEquals(1, map["cloudSyncSkippedBySha"])
        assertEquals(1, map["planDeviations"])
        assertEquals(1, map["ghostCellsDowngraded"])
        assertEquals(1, map["preEndgameTimeouts"])
        assertEquals(1, map["modalOverlays"])

        acc.reset()
        val cleared = acc.formatDigest(matches = 0, analyses = 0, warns = 0, errors = 0)
        assertFalse(cleared.contains("aşamalar"))

        val ring = LogRingBuffer()
        for (i in 1..450) {
            ring.add(LogEntry(i.toLong(), "t", LogLevel.DEBUG, "Test", "", "msg$i"))
        }
        assertEquals(450, ring.size())
    }

    @Test
    fun sessionHealthAndDiagnosticSummaryTrackNewStrategyAndLearnEvents() {
        val acc = SessionHealthAccumulator()
        acc.recordAnalysisSample(
            SessionAnalysisSample(
                gridMs = 50L, letterMs = 80L, scoreMs = 40L, clueMs = 100L, planMs = 20L, totalMs = 300L,
                dbHits = 2, tdkHits = 3, iconHits = 0, unsolvedSlots = 1,
                endgameEligible = false, endgameExact = false
            )
        )
        acc.recordEventCounter("opp_live_guarded")
        acc.recordEventCounter("learn_low_coverage")
        acc.recordEventCounter("pattern_fallback_hit")
        acc.recordStrategyAudit(missedPts = 3)

        val digest = acc.formatDigest(matches = 1, analyses = 1, warns = 0, errors = 0)
        assertTrue(digest.contains("desenYedeği=1"))
        assertTrue(digest.contains("stratejiKaçan=+3"))
        assertTrue(digest.contains("rakipCanlıKoruma=1"))
        assertTrue(digest.contains("ogrenDüşükKapsam=1"))

        val map = acc.toEventMap(matches = 1, analyses = 1, warns = 0, errors = 0)
        assertEquals(1, map["oppLiveGuards"])
        assertEquals(1, map["learnLowCoverage"])
        assertEquals(1, map["patternFallbacks"])
        assertEquals(3, map["strategyMissedPts"])
        assertEquals(1, map["strategyAuditedMatches"])

        val jsonl = listOf(
            """{"ts":1,"type":"opp_live_guarded","retry":true}""",
            """{"ts":2,"type":"learn_low_coverage","fullSlots":5,"totalSlots":24}""",
            """{"ts":3,"type":"pattern_fallback_hit","top":"MARANGOZ"}""",
            """{"ts":4,"type":"match_strategy_audit","match":3,"playedPts":52,"optimalPts":55,"missedPts":3,"efficiencyPct":94}"""
        ).joinToString("\n")
        val summary = DiagnosticBundle.buildEventsSummary(jsonl)
        assertTrue(summary.contains("rakipCanlı=1"))
        assertTrue(summary.contains("ogrenDüşükKapsam=1"))
        assertTrue(summary.contains("desenYedeği=1"))
        assertTrue(summary.contains("Strateji #3: 52/55 (%94), kaçırılan=+3"))
    }

    @Test
    fun eventRingBufferAndNewSessionCountersTrackOppWrongAndSessionMetadata() {
        val ring = EventRingBuffer(capacity = 16)
        ring.add(StructuredEvent(10L, "turn_plan", "M#1 A#1", 1, mapOf("ev" to "12.00")))
        ring.add(StructuredEvent(20L, "opp_wrong_guess", "M#2 A#3", 2, mapOf("wrongEst" to 2)))
        assertEquals(2, ring.size())
        assertEquals(1, ring.snapshot(matchNo = 2).size)

        val line = StructuredEventSerializer.formatJsonLine(
            timestampMs = 999L,
            type = "opp_wrong_guess",
            traceId = "M#2 A#3",
            fields = mapOf("wrongEst" to 1),
            sessionId = "20261215_030000",
            matchNo = 2
        )
        assertTrue(line.contains("\"session\":\"20261215_030000\""))
        assertTrue(line.contains("\"matchNo\":2"))

        val acc = SessionHealthAccumulator()
        acc.recordAnalysisSample(
            SessionAnalysisSample(10L, 10L, 10L, 10L, 10L, 50L, 1, 1, 0, 0, false, false)
        )
        acc.recordEventCounter("opp_wrong_guess")
        acc.recordEventCounter("opening_rollout_switch")
        acc.recordEventCounter("score_reconciled")
        val digest = acc.formatDigest(matches = 1, analyses = 1, warns = 0, errors = 0)
        assertTrue(digest.contains("rakipYanlış=1"))
        assertTrue(digest.contains("açılışDeğişim=1"))
        assertTrue(digest.contains("skorUzlaşma=1"))

        val summary = DiagnosticBundle.buildEventsSummary(
            listOf(
                """{"ts":1,"type":"opp_wrong_guess","wrongEst":2}""",
                """{"ts":2,"type":"opening_rollout_switch"}""",
                """{"ts":3,"type":"db_conflict_fallback"}"""
            ).joinToString("\n")
        )
        assertTrue(summary.contains("rakipYanlış=1"))
        assertTrue(summary.contains("açılışDeğişim=1"))
        assertTrue(summary.contains("dbÇelişki=1"))
    }

    @Test
    fun structuredEventsIncludeSchemaVersionSeqShotAndMarkdownReport() {
        AnalysisTrace.resetMatch()
        try {
            AnalysisTrace.nextMatch(3)
            AnalysisTrace.nextRun(12)
            AnalysisTrace.setLastShot("crossup_shot_test_12_analiz.jpg")
            assertEquals("crossup_shot_test_12_analiz.jpg", AnalysisTrace.lastShotName)

            val jsonLine = StructuredEventSerializer.formatJsonLine(
                timestampMs = 1000L,
                type = "turn_plan",
                traceId = AnalysisTrace.currentId,
                fields = mapOf("shot" to AnalysisTrace.lastShotName),
                sessionId = "20261215_120000",
                matchNo = AnalysisTrace.currentMatchNo,
                seq = 7L
            )
            assertTrue(jsonLine.contains("\"v\":2"))
            assertTrue(jsonLine.contains("\"seq\":7"))
            assertTrue(jsonLine.contains("\"shot\":\"crossup_shot_test_12_analiz.jpg\""))
        } finally {
            AnalysisTrace.resetMatch()
        }

        val acc = SessionHealthAccumulator()
        acc.recordAnalysisSample(
            SessionAnalysisSample(50L, 60L, 40L, 100L, 20L, 2800L, 2, 3, 0, 1, false, false)
        )
        acc.recordEventCounter("stale_status_dropped")
        acc.recordEventCounter("summary_score_guarded")
        acc.recordDroppedLogLines(4L)
        val digest = acc.formatDigest(matches = 1, analyses = 1, warns = 0, errors = 0)
        assertTrue(digest.contains("MAX=2800ms"))
        assertTrue(digest.contains("yavaş=1"))
        assertTrue(digest.contains("eskiDurum=1"))
        assertTrue(digest.contains("özetSkorKoruma=1"))
        assertTrue(digest.contains("düşenLog=4"))

        val md = DiagnosticBundle.buildMarkdownReport(
            summaryText = "CrossUp v329",
            digestText = digest,
            jsonl = listOf(
                """{"ts":1,"v":2,"seq":1,"type":"match_end","matchNo":1,"myScore":61,"oppScore":55,"outcome":"WIN","wentFirst":false}""",
                """{"ts":2,"v":2,"seq":2,"type":"match_audit","match":1,"recommended":19,"correct":19,"accuracyPct":100,"drifts":0,"animGuards":2}""",
                """{"ts":3,"v":2,"seq":3,"type":"match_strategy_audit","match":1,"efficiencyPct":100,"missedPts":0}"""
            ).joinToString("\n")
        )
        assertTrue(md.contains("# CrossUp Teşhis Raporu"))
        assertTrue(md.contains("| #1 | 61-55 | WIN | false | %100 (19/19) | %100 (-0p) | 0/2 |"))
    }

    @Test
    fun monotonicMatchTraceAndPhaseLatencySplitWorkAcrossRuns() {
        AnalysisTrace.resetMatch()
        try {
            val run1 = AnalysisTrace.startServiceRun()
            val run2 = AnalysisTrace.startServiceRun()
            assertTrue(run2 > run1)
            val m1 = AnalysisTrace.allocateNextMatchNo()
            val m2 = AnalysisTrace.allocateNextMatchNo()
            assertTrue(m2 == m1 + 1)

            val line = StructuredEventSerializer.formatJsonLine(
                timestampMs = 5000L,
                type = "match_end",
                traceId = "M#$m2",
                fields = mapOf("myScore" to 60, "oppScore" to 40, "outcome" to "WIN"),
                sessionId = "20261215_170000",
                matchNo = m2,
                seq = 1L,
                serviceRun = run2
            )
            assertTrue(line.contains("\"runId\":$run2"))
            assertTrue(line.contains("\"matchUid\":\"20261215_170000-M$m2\""))
        } finally {
            AnalysisTrace.resetMatch()
        }

        val jsonl = listOf(
            """{"ts":1,"type":"turn_plan","empty":42,"durationMs":2100}""",
            """{"ts":2,"type":"turn_plan","empty":20,"durationMs":450}""",
            """{"ts":3,"type":"match_end","matchNo":1,"matchUid":"s-M1","myScore":60,"oppScore":45,"outcome":"WIN","wentFirst":true}""",
            """{"ts":4,"type":"match_strategy_audit","match":1,"matchUid":"s-M1","efficiencyPct":98,"missedPts":1,"trueMissedPts":0,"defensiveTradeoffs":1}"""
        ).joinToString("\n")
        val summary = DiagnosticBundle.buildEventsSummary(jsonl)
        assertTrue(summary.contains("Gecikme: ilkTur(n=1, P50=2100ms, P95=2100ms) | sonraki(n=1, P50=450ms, P95=450ms)"))
        assertTrue(summary.contains("stratejiKaçan=+1(gerçek=+0,savunma=1)"))
        val md = DiagnosticBundle.buildMarkdownReport("CrossUp", "", jsonl)
        assertTrue(md.contains("Faz gecikmesi: İlk tur (n=1) P50=2100ms"))
        assertTrue(md.contains("%98 (-1p, gerçek=-0p)"))

        val acc2 = SessionHealthAccumulator()
        acc2.recordAnalysisSample(
            SessionAnalysisSample(40L, 50L, 30L, 60L, 10L, 200L, 2, 1, 0, 0, false, false, tdkCacheHits = 5)
        )
        acc2.recordEventCounter("bag_fair_split")
        acc2.recordEventCounter("opp_wrong_reverted")
        acc2.recordEventCounter("projected_pending_fill")
        val dig2 = acc2.formatDigest(matches = 1, analyses = 1, warns = 0, errors = 0)
        assertTrue(dig2.contains("tdkÖnbellek=5"))
        assertTrue(dig2.contains("adilBölüşüm=1"))
        assertTrue(dig2.contains("rakipYanlışGeri=1"))
        assertTrue(dig2.contains("önDoldurma=1"))

        val sum2 = DiagnosticBundle.buildEventsSummary(
            listOf(
                """{"ts":1,"type":"bag_fair_split","mode":"fair_split"}""",
                """{"ts":2,"type":"opp_wrong_reverted","reverted":1}""",
                """{"ts":3,"type":"projected_pending_fill","cells":2}"""
            ).joinToString("\n")
        )
        assertTrue(sum2.contains("adilBölüşüm=1"))
        assertTrue(sum2.contains("geri=1"))
        assertTrue(sum2.contains("önDoldurma=1"))
    }
}
