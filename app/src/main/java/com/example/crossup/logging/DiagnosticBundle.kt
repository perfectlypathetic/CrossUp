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
        if (eventsFile.exists() && eventsFile.length() > 0L) {
            val eventBytes = eventsFile.readBytes()
            entries["events.jsonl"] = eventBytes
            entries["events_summary.txt"] = buildEventsSummary(eventBytes.toString(Charsets.UTF_8))
                .toByteArray(Charsets.UTF_8)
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
        entries["session_digest.txt"] = GameLog.sessionDigest().toByteArray(Charsets.UTF_8)
        entries["summary.txt"] = buildSummary(ctx, extraSummary).toByteArray(Charsets.UTF_8)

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
        while (i in 1 until line.length) {
            while (i < line.length && (line[i].isWhitespace() || line[i] == ',')) i++
            if (i >= line.length || line[i] == '}') break
            if (line[i] != '"') { i++; continue }
            val (key, afterKey) = readJsonString(line, i)
            i = afterKey
            while (i < line.length && line[i] != ':') i++
            if (i >= line.length) break
            i++
            while (i < line.length && line[i].isWhitespace()) i++
            if (i >= line.length) break
            if (line[i] == '"') {
                val (v, afterVal) = readJsonString(line, i)
                out[key] = v
                i = afterVal
            } else {
                val start = i
                while (i < line.length && line[i] != ',' && line[i] != '}') i++
                out[key] = line.substring(start, i).trim()
            }
        }
        return out
    }

    internal fun buildEventsSummary(jsonl: String): String = buildString {
        var matches = 0
        var wins = 0
        var drifts = 0
        var animGuards = 0
        var ghostCells = 0
        var modalOverlays = 0
        var preEndgames = 0
        var oppLiveGuards = 0
        var learnLowCoverage = 0
        var patternFallbacks = 0
        val durations = ArrayList<Long>()
        val matchLines = ArrayList<String>()
        for (rawLine in jsonl.lineSequence()) {
            val line = rawLine.trim()
            val obj = if (line.startsWith("{")) parseFlatJsonObject(line) else emptyMap()
            when (obj["type"].orEmpty()) {
                "turn_plan" -> {
                    val ms = obj["durationMs"]?.toLongOrNull() ?: -1L
                    if (ms >= 0L) durations.add(ms)
                }
                "score_drift" -> drifts++
                "score_animation_guarded" -> animGuards++
                "ghost_cell_downgraded" -> ghostCells += obj["count"]?.toIntOrNull() ?: 1
                "modal_overlay_detected" -> modalOverlays++
                "opp_live_guarded" -> oppLiveGuards++
                "learn_low_coverage" -> learnLowCoverage++
                "pattern_fallback_hit" -> patternFallbacks++
                "match_strategy_audit" -> {
                    matchLines.add(
                        "  Strateji #${obj["match"]?.toIntOrNull() ?: 0}: " +
                            "${obj["playedPts"]?.toIntOrNull() ?: 0}/${obj["optimalPts"]?.toIntOrNull() ?: 0} " +
                            "(%${obj["efficiencyPct"]?.toIntOrNull() ?: 0}), kaçırılan=+${obj["missedPts"]?.toIntOrNull() ?: 0}"
                    )
                }
                "pre_endgame_decision" -> {
                    preEndgames++
                    matchLines.add(
                        "Ön-Son4 [${obj["trace"].orEmpty()}]: boş=${obj["empty"]?.toIntOrNull() ?: 0} " +
                            "torba=${obj["bag"]?.toIntOrNull() ?: 0} seçim=${obj["chosenN"]?.toIntOrNull() ?: 0}h " +
                            "ort=${obj["chosenFinal"].orEmpty()} kazanma=%${obj["winPct"]?.toIntOrNull() ?: 0} " +
                            "dal=${obj["evaluatedMoves"]?.toIntOrNull() ?: 0}/${obj["totalMoves"]?.toIntOrNull() ?: 0} " +
                            "zamanAşımı=${obj["timedOut"] == "true"}"
                    )
                }
                "match_end" -> {
                    matches++
                    val out = obj["outcome"].orEmpty()
                    if (out == "WIN") wins++
                    matchLines.add(
                        "Maç #${obj["matchNo"]?.toIntOrNull() ?: 0}: ${obj["myScore"]?.toIntOrNull() ?: 0}-" +
                            "${obj["oppScore"]?.toIntOrNull() ?: 0} ($out, tur=${obj["turns"]?.toIntOrNull() ?: 0}, " +
                            "yanlış=${obj["wrong"]?.toIntOrNull() ?: 0}, ort=${obj["avgMs"]?.toIntOrNull() ?: 0}ms)"
                    )
                }
                "match_audit" -> {
                    matchLines.add(
                        "  Denetim #${obj["match"]?.toIntOrNull() ?: 0}: ${obj["correct"]?.toIntOrNull() ?: 0}/" +
                            "${obj["recommended"]?.toIntOrNull() ?: 0} (%${obj["accuracyPct"]?.toIntOrNull() ?: 0}), " +
                            "sapma=${obj["drifts"]?.toIntOrNull() ?: 0}, animKoruma=${obj["animGuards"]?.toIntOrNull() ?: 0}"
                    )
                }
            }
        }
        val (p50, p95) = SessionLatencySummary.percentiles(durations)
        appendLine("CrossUp Yapılandırılmış Olay Özeti")
        appendLine("Maçlar: $matches (galibiyet=$wins) | Plan analizleri: ${durations.size} (P50=${p50}ms, P95=${p95}ms)")
        appendLine(
            "Anomaliler: skorSapması=$drifts, animKoruma=$animGuards, hayaletBoş=$ghostCells, " +
                "pencere=$modalOverlays, önSon4=$preEndgames, rakipCanlı=$oppLiveGuards, " +
                "ogrenDüşükKapsam=$learnLowCoverage, desenYedeği=$patternFallbacks"
        )
        if (matchLines.isNotEmpty()) {
            appendLine("---")
            for (ml in matchLines) appendLine(ml)
        }
    }
}
