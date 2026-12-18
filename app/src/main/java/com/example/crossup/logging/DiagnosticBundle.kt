package com.example.crossup.logging

import android.app.Activity
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import com.example.crossup.BuildConfig
import com.example.crossup.GameLog
import com.example.crossup.ai.CloudSync
import com.example.crossup.ai.GitHubSync
import com.example.crossup.di.AppContainer
import com.example.crossup.game.MatchHistoryStore
import com.example.crossup.security.AppIntegrityChecker
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Tek tıkla paylaşılabilen sıkıştırılmış teşhis paketi (.zip) oluşturur:
 * - crossup_log.txt + varsa crossup_log.prev.txt (veya bellek tamponu)
 * - varsa last_crash.txt
 * - telemetry.json (opt-in performans/çökme metrikleri)
 * - integrity.json (imza ve Play Integrity hazırlık raporu)
 * - summary.txt (cihaz, sürüm ve veritabanı özeti)
 */
object DiagnosticBundle {
    private const val DIR = "CrossUp"
    private val exec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "DiagBundle").apply { isDaemon = true }
    }

    internal fun buildZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream(8192)
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    fun shareBundle(act: Activity, extraSummary: String, onMsg: (String) -> Unit) {
        val ctx = act.applicationContext
        exec.execute {
            val result = runCatching { createAndInsertZip(ctx, extraSummary) }
            Handler(Looper.getMainLooper()).post {
                val pair = result.getOrNull()
                if (pair == null) {
                    val err = result.exceptionOrNull()?.message ?: "bilinmeyen hata"
                    onMsg("Teşhis paketi oluşturulamadı: $err")
                    return@post
                }
                val (uri, fileName, kb) = pair
                runCatching {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = ClipData.newRawUri("diag", uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(send, "Teşhis paketini paylaş")
                    chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    act.startActivity(chooser)
                    onMsg("Teşhis paketi paylaşıldı: $fileName ($kb KB)")
                }.onFailure { ex ->
                    onMsg("Paket İndirilenler/$DIR/$fileName konumuna kaydedildi ($kb KB), paylaşım açılamadı: ${ex.message}")
                }
            }
        }
    }

    private fun createAndInsertZip(ctx: Context, extraSummary: String): Triple<android.net.Uri, String, Long> {
        GameLog.flush()
        val entries = LinkedHashMap<String, ByteArray>()
        val logsDir = File(ctx.filesDir, "logs")
        val mainLog = File(logsDir, "crossup_log.txt")
        if (mainLog.exists() && mainLog.length() > 0L) {
            entries["crossup_log.txt"] = mainLog.readBytes()
        } else {
            val tail = GameLog.recentFormatted(300).joinToString("\n")
            entries["crossup_log.txt"] = tail.toByteArray(Charsets.UTF_8)
        }
        val prevLog = File(logsDir, "crossup_log.prev.txt")
        if (prevLog.exists() && prevLog.length() > 0L) {
            entries["crossup_log.prev.txt"] = prevLog.readBytes()
        }
        val crashFile = File(logsDir, "last_crash.txt")
        if (crashFile.exists() && crashFile.length() > 0L) {
            entries["last_crash.txt"] = crashFile.readBytes()
        }
        val eventsFile = File(logsDir, "events.jsonl")
        var eventsText = ""
        if (eventsFile.exists() && eventsFile.length() > 0L) {
            val eventBytes = eventsFile.readBytes()
            eventsText = eventBytes.toString(Charsets.UTF_8)
            entries["events.jsonl"] = eventBytes
            entries["events_summary.txt"] = buildEventsSummary(eventsText).toByteArray(Charsets.UTF_8)
        }
        val prevEventsFile = File(logsDir, "events.prev.jsonl")
        if (prevEventsFile.exists() && prevEventsFile.length() > 0L) {
            entries["events.prev.jsonl"] = prevEventsFile.readBytes()
        }
        val matchJson = MatchHistoryStore.exportJson(ctx)
        if (matchJson.isNotBlank()) {
            entries["match_history.json"] = matchJson.toByteArray(Charsets.UTF_8)
        }
        entries["telemetry.json"] = TelemetryStore.exportJson(ctx).toByteArray(Charsets.UTF_8)
        entries["integrity.json"] = AppIntegrityChecker.check(ctx).toJson().toByteArray(Charsets.UTF_8)
        entries["sync_status.txt"] = buildSyncStatus(ctx).toByteArray(Charsets.UTF_8)
        val digestText = GameLog.sessionDigest()
        entries["session_digest.txt"] = digestText.toByteArray(Charsets.UTF_8)
        val summaryText = buildSummary(ctx, extraSummary)
        entries["summary.txt"] = summaryText.toByteArray(Charsets.UTF_8)
        entries["report.md"] = buildMarkdownReport(summaryText, digestText, eventsText).toByteArray(Charsets.UTF_8)

        val zipBytes = buildZipBytes(entries)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "crossup_diag_$stamp.zip"
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$DIR")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
            ?: error("MediaStore URI alınamadı")
        ctx.contentResolver.openOutputStream(uri)?.use { out ->
            out.write(zipBytes)
            out.flush()
        } ?: error("MediaStore çıkış akışı açılamadı")
        return Triple(uri, name, (zipBytes.size / 1024L).coerceAtLeast(1L))
    }

    private fun buildSummary(ctx: Context, extraSummary: String): String = buildString {
        appendLine("CrossUp Teşhis Paketi")
        appendLine("Sürüm: v${BuildConfig.BUILD_NUMBER} (${BuildConfig.VERSION_NAME})")
        appendLine("Cihaz: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("Log durumu: ${GameLog.statusLine()}")
        appendLine("Log seviyesi: ${GameLog.getMinLevel(ctx).labelTr}")
        appendLine("Telemetri: ${TelemetryStore.summaryLine(ctx)}")
        val matchSummary = MatchHistoryStore.summaryLine(ctx)
        if (matchSummary.isNotEmpty()) appendLine("Maç geçmişi: $matchSummary")
        appendLine(AppIntegrityChecker.check(ctx).summaryLabel())
        if (extraSummary.isNotBlank()) {
            appendLine("---")
            appendLine(extraSummary.trim())
        }
    }

    private fun buildSyncStatus(ctx: Context): String = buildString {
        val c = AppContainer.from(ctx)
        val embedder = c.iconEmbedder
        appendLine(
            "Yerel veritabanı: ${c.clueDb.peekSize()} kelime, ${c.letterDb.peekSize()} harf şablonu, " +
                "${c.pendingStore.peekSessionCount()} bekleyen oturum (${c.pendingStore.peekItemCount()} yuva)"
        )
        appendLine("GitHub eşitleme etkin: ${GitHubSync.isEnabled(ctx)}")
        appendLine("GitHub yedekleme aralığı: ${GitHubSync.getBackupInterval(ctx).labelTr}")
        appendLine("GitHub token tanımlı: ${GitHubSync.hasToken(ctx)}")
        appendLine("GitHub son durum: ${GitHubSync.lastMessage(ctx).ifBlank { "henüz yok" }}")
        appendLine("Bulut bağlı: ${CloudSync.uri(ctx) != null}")
        appendLine("Bulut son durum: ${CloudSync.lastMessage(ctx).ifBlank { "henüz yok" }}")
        appendLine("Görsel AI: ${embedder.peekStatusSummary()}")
        if (embedder.isReady) {
            appendLine("Görsel AI öğrenilen sayı: ${embedder.learnedCount}")
        }
        val st = StartupMetrics.latest
        if (st != null) {
            appendLine("Açılış ön-ısıtma: toplam=${st.totalMs}ms (tdk=${st.tdkMs}ms db=${st.dbMs}ms görselAI=${st.visionMs}ms)")
        }
    }

    private fun readJsonString(s: String, startQuote: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var i = startQuote + 1
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                sb.append(s[i + 1])
                i += 2
            } else if (c == '"') {
                return sb.toString() to (i + 1)
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString() to s.length
    }

    private fun parseFlatJsonObject(line: String): Map<String, String> {
        val out = HashMap<String, String>()
        var i = line.indexOf('{') + 1
        var active = i > 0
        while (active && i < line.length) {
            while (i < line.length && (line[i].isWhitespace() || line[i] == ',')) i++
            if (i >= line.length || line[i] == '}') {
                active = false
            } else if (line[i] != '"') {
                i++
            } else {
                val (key, afterKey) = readJsonString(line, i)
                i = afterKey
                while (i < line.length && line[i] != ':') i++
                if (i >= line.length) {
                    active = false
                } else {
                    i++
                    while (i < line.length && line[i].isWhitespace()) i++
                    i = parseJsonValue(line, i, key, out)
                }
            }
        }
        return out
    }

    private fun parseJsonValue(
        line: String,
        pos: Int,
        key: String,
        out: MutableMap<String, String>
    ): Int {
        if (pos >= line.length) return line.length
        if (line[pos] == '"') {
            val (v, afterVal) = readJsonString(line, pos)
            out[key] = v
            return afterVal
        }
        var end = pos
        while (end < line.length && line[end] != ',' && line[end] != '}') end++
        out[key] = line.substring(pos, end).trim()
        return end
    }

    private class EventSummaryAccumulator {
        var matches = 0
        var wins = 0
        var drifts = 0
        var oppWrongGuesses = 0
        var animGuards = 0
        var ghostCells = 0
        var modalOverlays = 0
        var preEndgames = 0
        var preEndgameTimeouts = 0
        var oppLiveGuards = 0
        var oppLivePreviews = 0
        var learnModalRetries = 0
        var learnLowCoverage = 0
        var patternFallbacks = 0
        var dbConflictFallbacks = 0
        var openingRolloutSwitches = 0
        var scoreReconciled = 0
        var strategyMissedPts = 0
        var strategyTrueMissedPts = 0
        var defensiveTradeoffs = 0
        var defenseGaps = 0
        var reviewEdited = 0
        var reviewManual = 0
        var endgamePasses = 0
        var staleStatusDropped = 0
        var summaryScoreGuarded = 0
        var fairSplits = 0
        var oppWrongReverted = 0
        var projectedPendingFills = 0
        val durations = ArrayList<Long>()
        val turn1Durations = ArrayList<Long>()
        val laterDurations = ArrayList<Long>()
        val matchDurations = ArrayList<Long>()
        val matchLines = ArrayList<String>()

        fun record(obj: Map<String, String>) {
            val type = obj["type"].orEmpty()
            if (recordCounterEvent(type, obj)) return
            formatSummaryDetail(type, obj)?.let { line ->
                when (type) {
                    "pre_endgame_decision" -> {
                        preEndgames++
                        if (obj["timedOut"] == "true") preEndgameTimeouts++
                    }
                    "match_strategy_audit" -> {
                        val missed = obj["missedPts"]?.toIntOrNull() ?: 0
                        strategyMissedPts += missed
                        strategyTrueMissedPts += obj["trueMissedPts"]?.toIntOrNull() ?: missed
                        defensiveTradeoffs += obj["defensiveTradeoffs"]?.toIntOrNull() ?: 0
                        defenseGaps += obj["defenseGaps"]?.toIntOrNull() ?: 0
                    }
                    "match_end" -> {
                        matches++
                        if (obj["outcome"] == "WIN") wins++
                        val complete = obj["complete"] != "false"
                        val dur = obj["durationMs"]?.toLongOrNull() ?: 0L
                        if (complete && dur > 0L) matchDurations.add(dur)
                    }
                }
                matchLines.add(line)
            }
        }

        private fun recordCounterEvent(type: String, obj: Map<String, String>): Boolean = when (type) {
            "turn_plan" -> {
                obj["durationMs"]?.toLongOrNull()?.takeIf { it >= 0L }?.let { ms ->
                    durations.add(ms)
                    if (obj["empty"] == "42") turn1Durations.add(ms) else laterDurations.add(ms)
                }
                if (obj["mode"] == "SON4" && obj["placed"] == "0" && obj["swap"] == "0") endgamePasses++
                true
            }
            "score_drift" -> { drifts++; true }
            "opp_wrong_guess" -> { oppWrongGuesses++; true }
            "score_animation_guarded" -> { animGuards++; true }
            "score_reconciled" -> { scoreReconciled++; true }
            "ghost_cell_downgraded" -> { ghostCells += obj["count"]?.toIntOrNull() ?: 1; true }
            "modal_overlay_detected" -> { modalOverlays++; true }
            "opp_live_guarded" -> { oppLiveGuards++; true }
            "opp_live_preview" -> { oppLivePreviews++; true }
            else -> recordSecondaryCounterEvent(type, obj)
        }

        private fun recordSecondaryCounterEvent(type: String, obj: Map<String, String>): Boolean = when (type) {
            "learn_modal_retry" -> { learnModalRetries++; true }
            "learn_low_coverage" -> { learnLowCoverage++; true }
            "pattern_fallback_hit" -> { patternFallbacks++; true }
            "db_conflict_fallback" -> { dbConflictFallbacks++; true }
            "opening_rollout_switch" -> { openingRolloutSwitches++; true }
            "review_saved" -> {
                reviewEdited += obj["edited"]?.toIntOrNull() ?: 0
                reviewManual += obj["manual"]?.toIntOrNull() ?: 0
                true
            }
            "stale_status_dropped" -> { staleStatusDropped++; true }
            "summary_score_guarded" -> { summaryScoreGuarded++; true }
            "bag_fair_split" -> { fairSplits++; true }
            "opp_wrong_reverted" -> { oppWrongReverted++; true }
            "projected_pending_fill" -> { projectedPendingFills++; true }
            else -> false
        }
    }

    private fun str(obj: Map<String, String>, key: String, def: String = "0"): String =
        obj[key] ?: def

    private fun formatSummaryDetail(type: String, obj: Map<String, String>): String? = when (type) {
        "match_strategy_audit" -> {
            "  Strateji #${str(obj, "match")}: ${str(obj, "playedPts")}/${str(obj, "optimalPts")} " +
                "(%${str(obj, "efficiencyPct")}), kaçırılan=+${str(obj, "missedPts")}"
        }
        "pre_endgame_decision" -> {
            "Ön-Son4 [${str(obj, "trace", "")}]: boş=${str(obj, "empty")} torba=${str(obj, "bag")} " +
                "seçim=${str(obj, "chosenN")}h ort=${str(obj, "chosenFinal", "")} " +
                "kazanma=%${str(obj, "winPct")} dal=${str(obj, "evaluatedMoves")}/${str(obj, "totalMoves")} " +
                "zamanAşımı=${obj["timedOut"] == "true"}"
        }
        "match_end" -> {
            val durMs = obj["durationMs"]?.toLongOrNull() ?: 0L
            val durPart = if (durMs > 0L) ", süre=${com.example.crossup.game.formatMatchDuration(durMs)}" else ""
            "Maç #${str(obj, "matchNo")}: ${str(obj, "myScore")}-${str(obj, "oppScore")} " +
                "(${str(obj, "outcome", "")}, tur=${str(obj, "turns")}$durPart, " +
                "yanlış=${str(obj, "wrong")}, ort=${str(obj, "avgMs")}ms)"
        }
        "match_audit" -> {
            "  Denetim #${str(obj, "match")}: ${str(obj, "correct")}/${str(obj, "recommended")} " +
                "(%${str(obj, "accuracyPct")}), sapma=${str(obj, "drifts")}, animKoruma=${str(obj, "animGuards")}"
        }
        else -> null
    }

    internal fun buildEventsSummary(jsonl: String): String = buildString {
        val acc = EventSummaryAccumulator()
        for (rawLine in jsonl.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("{")) acc.record(parseFlatJsonObject(line))
        }
        val (p50, p95) = SessionLatencySummary.percentiles(acc.durations)
        val (t1p50, t1p95) = SessionLatencySummary.percentiles(acc.turn1Durations)
        val (ltp50, ltp95) = SessionLatencySummary.percentiles(acc.laterDurations)
        appendLine("CrossUp Yapılandırılmış Olay Özeti")
        val matchDurPart = if (acc.matchDurations.isNotEmpty()) {
            val minD = com.example.crossup.game.formatMatchDuration(acc.matchDurations.min())
            val avgD = com.example.crossup.game.formatMatchDuration(acc.matchDurations.sum() / acc.matchDurations.size)
            val maxD = com.example.crossup.game.formatMatchDuration(acc.matchDurations.max())
            " | Süre(min/ort/maks)=$minD/$avgD/$maxD"
        } else {
            ""
        }
        appendLine("Maçlar: ${acc.matches} (galibiyet=${acc.wins})$matchDurPart | Plan analizleri: ${acc.durations.size} (P50=${p50}ms, P95=${p95}ms)")
        if (acc.turn1Durations.isNotEmpty() || acc.laterDurations.isNotEmpty()) {
            appendLine(
                "Gecikme: ilkTur(n=${acc.turn1Durations.size}, P50=${t1p50}ms, P95=${t1p95}ms) | " +
                    "sonraki(n=${acc.laterDurations.size}, P50=${ltp50}ms, P95=${ltp95}ms)"
            )
        }
        val stratTxt = if (acc.defensiveTradeoffs > 0) {
            "+${acc.strategyMissedPts}(gerçek=+${acc.strategyTrueMissedPts},savunma=${acc.defensiveTradeoffs})"
        } else {
            "+${acc.strategyMissedPts}"
        }
        appendLine(
            "Anomaliler: skorSapması=${acc.drifts}, rakipYanlış=${acc.oppWrongGuesses}(geri=${acc.oppWrongReverted}), " +
                "animKoruma=${acc.animGuards}, skorUzlaşma=${acc.scoreReconciled}, hayaletBoş=${acc.ghostCells}, " +
                "pencere=${acc.modalOverlays}, ogrenTekrar=${acc.learnModalRetries}, " +
                "önSon4=${acc.preEndgames}(zamanAşımı=${acc.preEndgameTimeouts}), " +
                "adilBölüşüm=${acc.fairSplits}, önDoldurma=${acc.projectedPendingFills}, " +
                "dbÇelişki=${acc.dbConflictFallbacks}, açılışDeğişim=${acc.openingRolloutSwitches}, " +
                "stratejiKaçan=$stratTxt, rakipCanlı=${acc.oppLiveGuards}, " +
                "rakipÖnizleme=${acc.oppLivePreviews}, onayDüzen=${acc.reviewEdited}, " +
                "onayElle=${acc.reviewManual}, son4Pas=${acc.endgamePasses}, " +
                "ogrenDüşükKapsam=${acc.learnLowCoverage}, desenYedeği=${acc.patternFallbacks}, " +
                "eskiDurum=${acc.staleStatusDropped}, özetSkorKoruma=${acc.summaryScoreGuarded}"
        )
        if (acc.matchLines.isNotEmpty()) {
            appendLine("---")
            for (ml in acc.matchLines) appendLine(ml)
        }
    }

    internal fun buildMarkdownReport(
        summaryText: String,
        digestText: String,
        jsonl: String
    ): String = buildString {
        val acc = EventSummaryAccumulator()
        val matchEnds = ArrayList<Map<String, String>>()
        val audits = HashMap<String, Map<String, String>>()
        val strategies = HashMap<String, Map<String, String>>()
        for (rawLine in jsonl.lineSequence()) {
            val line = rawLine.trim()
            if (!line.startsWith("{")) continue
            val obj = parseFlatJsonObject(line)
            acc.record(obj)
            when (obj["type"]) {
                "match_end" -> matchEnds.add(obj)
                "match_audit" -> audits[obj["matchUid"] ?: str(obj, "match")] = obj
                "match_strategy_audit" -> strategies[obj["matchUid"] ?: str(obj, "match")] = obj
            }
        }
        val (p50, p95) = SessionLatencySummary.percentiles(acc.durations)
        val (t1p50, t1p95) = SessionLatencySummary.percentiles(acc.turn1Durations)
        val (ltp50, ltp95) = SessionLatencySummary.percentiles(acc.laterDurations)
        appendLine("# CrossUp Teşhis Raporu")
        appendLine()
        appendLine("## Sistem ve Özet")
        appendLine("```text")
        appendLine(summaryText.trim())
        appendLine("```")
        appendLine()
        if (digestText.isNotBlank()) {
            appendLine("## Oturum Sağlığı")
            appendLine("```text")
            appendLine(digestText.trim())
            appendLine("```")
            appendLine()
        }
        appendLine("## Performans ve Anomaliler")
        appendLine("- Maç: **${acc.matches}** (Galibiyet: **${acc.wins}**)")
        appendLine("- Plan analizleri: **${acc.durations.size}** (P50=${p50}ms, P95=${p95}ms)")
        if (acc.turn1Durations.isNotEmpty() || acc.laterDurations.isNotEmpty()) {
            appendLine(
                "- Faz gecikmesi: İlk tur (n=${acc.turn1Durations.size}) P50=${t1p50}ms, P95=${t1p95}ms | " +
                    "Sonraki turlar (n=${acc.laterDurations.size}) P50=${ltp50}ms, P95=${ltp95}ms"
            )
        }
        appendLine(
            "- Anomaliler: skorSapması=${acc.drifts}, animKoruma=${acc.animGuards}, " +
                "dbÇelişki=${acc.dbConflictFallbacks}, pencere=${acc.modalOverlays}, " +
                "eskiDurum=${acc.staleStatusDropped}, özetSkorKoruma=${acc.summaryScoreGuarded}, " +
                "stratejiKaçan=+${acc.strategyMissedPts} (gerçek=+${acc.strategyTrueMissedPts}, " +
                "savunma=${acc.defensiveTradeoffs}, savunmaAçığı=${acc.defenseGaps})"
        )
        if (matchEnds.isNotEmpty()) {
            appendMatchTable(matchEnds, audits, strategies)
        }
    }

    private fun StringBuilder.appendMatchTable(
        matchEnds: List<Map<String, String>>,
        audits: Map<String, Map<String, String>>,
        strategies: Map<String, Map<String, String>>
    ) {
        appendLine()
        appendLine("## Maç Tablosu")
        appendLine("| Maç | Skor | Sonuç | İlk | Doğruluk | Strateji | Sapma/Anim |")
        appendLine("| --- | --- | --- | --- | --- | --- | --- |")
        for (m in matchEnds) {
            val no = str(m, "matchNo")
            val uid = m["matchUid"] ?: no
            val a = audits[uid] ?: audits[no]
            val s = strategies[uid] ?: strategies[no]
            val accCell = a?.let {
                "%${str(it, "accuracyPct")} (${str(it, "correct")}/${str(it, "recommended")})"
            } ?: "-"
            val stratCell = s?.let { formatStrategyCell(it) } ?: "-"
            val anomCell = a?.let { "${str(it, "drifts")}/${str(it, "animGuards")}" } ?: "-"
            appendLine(
                "| #$no | ${str(m, "myScore")}-${str(m, "oppScore")} | ${str(m, "outcome", "-")} | " +
                    "${str(m, "wentFirst", "-")} | $accCell | $stratCell | $anomCell |"
            )
        }
    }

    private fun formatStrategyCell(s: Map<String, String>): String {
        val def = str(s, "defensiveTradeoffs", "0").toIntOrNull() ?: 0
        val tru = str(s, "trueMissedPts", str(s, "missedPts"))
        return if (def > 0) "%${str(s, "efficiencyPct")} (-${str(s, "missedPts")}p, gerçek=-${tru}p)"
        else "%${str(s, "efficiencyPct")} (-${str(s, "missedPts")}p)"
    }
}
