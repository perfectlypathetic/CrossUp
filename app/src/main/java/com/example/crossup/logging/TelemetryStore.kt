package com.example.crossup.logging

import android.content.Context
import android.os.Build
import com.example.crossup.BuildConfig
import com.example.crossup.ai.AtomicJsonFile
import java.io.File
import java.util.Locale
import kotlin.math.ceil

/**
 * Tek bir analiz turunun performans ve kararlılık ölçümü.
 */
data class PerfSample(
    val timestampMs: Long,
    val gridMs: Long,
    val letterMs: Long,
    val scoreMs: Long,
    val clueMs: Long,
    val planMs: Long,
    val totalMs: Long,
    val stabilityRetries: Int,
    val stable: Boolean,
    val solvedSlots: Int,
    val totalSlots: Int,
    val dbHits: Int,
    val tdkHits: Int,
    val iconHits: Int,
    val endgameUsed: Boolean,
    val pendingMs: Long = 0L
)

/**
 * Yerel çökme özeti kaydı (hiçbir ağ çağrısı yapılmaz; yalnızca kullanıcı isterse teşhis paketiyle paylaşılır).
 */
data class CrashRecord(
    val timestampMs: Long,
    val versionName: String,
    val buildNumber: Int,
    val apiLevel: Int,
    val thread: String,
    val exceptionClass: String,
    val topFrame: String
)

/**
 * Gecikme yüzdelik istatistikleri (ms).
 */
data class LatencyStats(
    val count: Int,
    val p50Ms: Long,
    val p95Ms: Long,
    val maxMs: Long
)

/**
 * Telemetri anlık özeti.
 */
data class TelemetrySnapshot(
    val enabled: Boolean,
    val totalAnalyses: Int,
    val unstableCaptures: Int,
    val totalStabilityRetries: Int,
    val dbHits: Int,
    val tdkHits: Int,
    val iconHits: Int,
    val endgameActivations: Int,
    val totalSolvedSlots: Int,
    val totalSlots: Int,
    val totalLatency: LatencyStats,
    val gridLatency: LatencyStats,
    val letterLatency: LatencyStats,
    val scoreLatency: LatencyStats,
    val clueLatency: LatencyStats,
    val planLatency: LatencyStats,
    val recentCrashes: List<CrashRecord>
)

/**
 * Saf Kotlin telemetri motoru (Android SDK bağımsız; JVM testlerinde doğrudan koşar).
 */
class TelemetryEngine(
    private val maxSamples: Int = 100,
    private val maxCrashes: Int = 20
) {
    private val samples = ArrayDeque<PerfSample>()
    private val crashes = ArrayDeque<CrashRecord>()
    private var totalAnalyses = 0
    private var unstableCaptures = 0
    private var totalStabilityRetries = 0
    private var totalDbHits = 0
    private var totalTdkHits = 0
    private var totalIconHits = 0
    private var endgameActivations = 0
    private var totalSolvedSlots = 0
    private var totalSlots = 0

    @Synchronized
    fun recordAnalysis(sample: PerfSample) {
        totalAnalyses++
        if (!sample.stable) unstableCaptures++
        totalStabilityRetries += sample.stabilityRetries.coerceAtLeast(0)
        totalDbHits += sample.dbHits.coerceAtLeast(0)
        totalTdkHits += sample.tdkHits.coerceAtLeast(0)
        totalIconHits += sample.iconHits.coerceAtLeast(0)
        if (sample.endgameUsed) endgameActivations++
        totalSolvedSlots += sample.solvedSlots.coerceAtLeast(0)
        totalSlots += sample.totalSlots.coerceAtLeast(0)

        while (samples.size >= maxSamples) samples.removeFirst()
        samples.addLast(sample)
    }

    @Synchronized
    fun recordCrash(crash: CrashRecord) {
        while (crashes.size >= maxCrashes) crashes.removeFirst()
        crashes.addLast(crash)
    }

    @Synchronized
    fun reset() {
        samples.clear()
        crashes.clear()
        totalAnalyses = 0
        unstableCaptures = 0
        totalStabilityRetries = 0
        totalDbHits = 0
        totalTdkHits = 0
        totalIconHits = 0
        endgameActivations = 0
        totalSolvedSlots = 0
        totalSlots = 0
    }

    @Synchronized
    fun snapshot(enabled: Boolean): TelemetrySnapshot = TelemetrySnapshot(
        enabled = enabled,
        totalAnalyses = totalAnalyses,
        unstableCaptures = unstableCaptures,
        totalStabilityRetries = totalStabilityRetries,
        dbHits = totalDbHits,
        tdkHits = totalTdkHits,
        iconHits = totalIconHits,
        endgameActivations = endgameActivations,
        totalSolvedSlots = totalSolvedSlots,
        totalSlots = totalSlots,
        totalLatency = computeStats(samples.map { it.totalMs }),
        gridLatency = computeStats(samples.map { it.gridMs }),
        letterLatency = computeStats(samples.map { it.letterMs }),
        scoreLatency = computeStats(samples.map { it.scoreMs }),
        clueLatency = computeStats(samples.map { it.clueMs }),
        planLatency = computeStats(samples.map { it.planMs }),
        recentCrashes = crashes.toList()
    )

    @Synchronized
    fun toJson(enabled: Boolean): String {
        val snap = snapshot(enabled)
        val sb = StringBuilder(1024)
        sb.append("{\n")
        sb.append("  \"enabled\": ").append(snap.enabled).append(",\n")
        sb.append("  \"totalAnalyses\": ").append(snap.totalAnalyses).append(",\n")
        sb.append("  \"unstableCaptures\": ").append(snap.unstableCaptures).append(",\n")
        sb.append("  \"totalStabilityRetries\": ").append(snap.totalStabilityRetries).append(",\n")
        sb.append("  \"dbHits\": ").append(snap.dbHits).append(",\n")
        sb.append("  \"tdkHits\": ").append(snap.tdkHits).append(",\n")
        sb.append("  \"iconHits\": ").append(snap.iconHits).append(",\n")
        sb.append("  \"endgameActivations\": ").append(snap.endgameActivations).append(",\n")
        sb.append("  \"totalSolvedSlots\": ").append(snap.totalSolvedSlots).append(",\n")
        sb.append("  \"totalSlots\": ").append(snap.totalSlots).append(",\n")
        appendLatencyJson(sb, "totalLatency", snap.totalLatency)
        appendLatencyJson(sb, "gridLatency", snap.gridLatency)
        appendLatencyJson(sb, "letterLatency", snap.letterLatency)
        appendLatencyJson(sb, "scoreLatency", snap.scoreLatency)
        appendLatencyJson(sb, "clueLatency", snap.clueLatency)
        appendLatencyJson(sb, "planLatency", snap.planLatency)
        sb.append("  \"samples\": [\n")
        samples.forEachIndexed { idx, s ->
            sb.append("    {\"ts\":").append(s.timestampMs)
                .append(",\"grid\":").append(s.gridMs)
                .append(",\"letter\":").append(s.letterMs)
                .append(",\"score\":").append(s.scoreMs)
                .append(",\"clue\":").append(s.clueMs)
                .append(",\"pending\":").append(s.pendingMs)
                .append(",\"plan\":").append(s.planMs)
                .append(",\"total\":").append(s.totalMs)
                .append(",\"retries\":").append(s.stabilityRetries)
                .append(",\"stable\":").append(s.stable)
                .append(",\"solved\":").append(s.solvedSlots)
                .append(",\"slots\":").append(s.totalSlots)
                .append(",\"db\":").append(s.dbHits)
                .append(",\"tdk\":").append(s.tdkHits)
                .append(",\"icon\":").append(s.iconHits)
                .append(",\"endgame\":").append(s.endgameUsed)
                .append("}")
            if (idx + 1 < samples.size) sb.append(",")
            sb.append("\n")
        }
        sb.append("  ],\n")
        sb.append("  \"recentCrashes\": [\n")
        crashes.forEachIndexed { idx, c ->
            sb.append("    {\"ts\":").append(c.timestampMs)
                .append(",\"ver\":\"").append(escapeJson(c.versionName)).append("\"")
                .append(",\"build\":").append(c.buildNumber)
                .append(",\"api\":").append(c.apiLevel)
                .append(",\"thread\":\"").append(escapeJson(c.thread)).append("\"")
                .append(",\"exc\":\"").append(escapeJson(c.exceptionClass)).append("\"")
                .append(",\"frame\":\"").append(escapeJson(c.topFrame)).append("\"")
                .append("}")
            if (idx + 1 < crashes.size) sb.append(",")
            sb.append("\n")
        }
        sb.append("  ]\n")
        sb.append("}")
        return sb.toString()
    }

    @Synchronized
    fun loadFromJson(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return
        val parsed = MiniJsonReader(trimmed).parseObject() ?: return
        reset()
        totalAnalyses = parsed.int("totalAnalyses")
        unstableCaptures = parsed.int("unstableCaptures")
        totalStabilityRetries = parsed.int("totalStabilityRetries")
        totalDbHits = parsed.int("dbHits")
        totalTdkHits = parsed.int("tdkHits")
        totalIconHits = parsed.int("iconHits")
        endgameActivations = parsed.int("endgameActivations")
        totalSolvedSlots = parsed.int("totalSolvedSlots")
        totalSlots = parsed.int("totalSlots")
        for (obj in parsed.objList("samples")) {
            val s = PerfSample(
                timestampMs = obj.long("ts"),
                gridMs = obj.long("grid"),
                letterMs = obj.long("letter"),
                scoreMs = obj.long("score"),
                clueMs = obj.long("clue"),
                planMs = obj.long("plan"),
                totalMs = obj.long("total"),
                stabilityRetries = obj.int("retries"),
                stable = obj.bool("stable", true),
                solvedSlots = obj.int("solved"),
                totalSlots = obj.int("slots"),
                dbHits = obj.int("db"),
                tdkHits = obj.int("tdk"),
                iconHits = obj.int("icon"),
                endgameUsed = obj.bool("endgame", false),
                pendingMs = obj.long("pending")
            )
            while (samples.size >= maxSamples) samples.removeFirst()
            samples.addLast(s)
        }
        for (obj in parsed.objList("recentCrashes")) {
            val c = CrashRecord(
                timestampMs = obj.long("ts"),
                versionName = obj.str("ver"),
                buildNumber = obj.int("build"),
                apiLevel = obj.int("api"),
                thread = obj.str("thread"),
                exceptionClass = obj.str("exc"),
                topFrame = obj.str("frame")
            )
            while (crashes.size >= maxCrashes) crashes.removeFirst()
            crashes.addLast(c)
        }
    }

    private fun computeStats(values: List<Long>): LatencyStats {
        if (values.isEmpty()) return LatencyStats(0, 0L, 0L, 0L)
        val sorted = values.sorted()
        return LatencyStats(
            count = sorted.size,
            p50Ms = percentile(sorted, 0.50),
            p95Ms = percentile(sorted, 0.95),
            maxMs = sorted.last()
        )
    }

    private fun appendLatencyJson(sb: StringBuilder, key: String, stats: LatencyStats) {
        sb.append("  \"").append(key).append("\": {\"count\": ").append(stats.count)
            .append(", \"p50Ms\": ").append(stats.p50Ms)
            .append(", \"p95Ms\": ").append(stats.p95Ms)
            .append(", \"maxMs\": ").append(stats.maxMs).append("},\n")
    }

    private fun escapeJson(s: String): String = buildString(s.length) {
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

    companion object {
        fun percentile(sorted: List<Long>, p: Double): Long {
            if (sorted.isEmpty()) return 0L
            val idx = (ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
            return sorted[idx]
        }
    }
}

/** Minimal pure-Kotlin JSON okuması (org.json gerektirmez). */
private class MiniJsonReader(private val src: String) {
    private var pos = 0

    fun parseObject(): JsonMap? = runCatching {
        skipWs()
        if (pos >= src.length || src[pos] != '{') return null
        JsonMap(readObject())
    }.getOrNull()

    private fun skipWs() {
        while (pos < src.length && src[pos].isWhitespace()) pos++
    }

    private fun readValue(): Any? {
        skipWs()
        if (pos >= src.length) return null
        return when (src[pos]) {
            '{' -> readObject()
            '[' -> readArray()
            '"' -> readString()
            't', 'f' -> readBool()
            'n' -> {
                pos += 4
                null
            }
            else -> readNumber()
        }
    }

    private fun readObject(): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        pos++
        skipWs()
        var done = pos < src.length && src[pos] == '}'
        if (done) pos++
        while (!done && pos < src.length) {
            skipWs()
            val key = readString()
            skipWs()
            if (pos < src.length && src[pos] == ':') pos++
            map[key] = readValue()
            skipWs()
            done = pos >= src.length || src[pos++] == '}'
        }
        return map
    }

    private fun readArray(): List<Any?> {
        val list = ArrayList<Any?>()
        pos++
        skipWs()
        var done = pos < src.length && src[pos] == ']'
        if (done) pos++
        while (!done && pos < src.length) {
            list.add(readValue())
            skipWs()
            done = pos >= src.length || src[pos++] == ']'
        }
        return list
    }

    private fun readString(): String {
        if (pos < src.length && src[pos] == '"') pos++
        val sb = StringBuilder()
        while (pos < src.length) {
            val c = src[pos++]
            if (c == '"') return sb.toString()
            if (c == '\\' && pos < src.length) {
                val esc = src[pos++]
                sb.append(
                    when (esc) {
                        '"', '\\', '/' -> esc
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        else -> esc
                    }
                )
            } else {
                sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun readBool(): Boolean = if (src.startsWith("true", pos)) {
        pos += 4
        true
    } else {
        pos += 5
        false
    }

    private fun readNumber(): Long {
        val start = pos
        if (src[pos] == '-') pos++
        while (pos < src.length && (src[pos].isDigit() || src[pos] == '.')) pos++
        val raw = src.substring(start, pos)
        return raw.toLongOrNull() ?: raw.toDoubleOrNull()?.toLong() ?: 0L
    }
}

private class JsonMap(private val raw: Map<String, Any?>) {
    fun int(k: String): Int = (raw[k] as? Number)?.toInt() ?: 0
    fun long(k: String): Long = (raw[k] as? Number)?.toLong() ?: 0L
    fun bool(k: String, default: Boolean): Boolean = (raw[k] as? Boolean) ?: default
    fun str(k: String): String = (raw[k] as? String) ?: ""

    @Suppress("UNCHECKED_CAST")
    fun objList(k: String): List<JsonMap> {
        val list = raw[k] as? List<*> ?: return emptyList()
        return list.mapNotNull { (it as? Map<String, Any?>)?.let(::JsonMap) }
    }
}

/**
 * İsteğe bağlı (opt-in) yerel performans ve çökme telemetri deposu.
 * Varsayılan olarak KAPALIDIR; hiçbir veriyi internete göndermez.
 */
object TelemetryStore {
    private const val PREFS = "crossup_telemetry"
    private const val KEY_OPT_IN = "opt_in_enabled"
    private val engine = TelemetryEngine()

    @Volatile
    private var enabled = false

    @Volatile
    private var appCtx: Context? = null

    fun init(ctx: Context) {
        val a = ctx.applicationContext
        appCtx = a
        enabled = runCatching {
            a.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_OPT_IN, false)
        }.getOrDefault(false)
        if (enabled) {
            loadPersisted(a)
        }
    }

    fun isEnabled(ctx: Context): Boolean {
        val a = ctx.applicationContext
        enabled = runCatching {
            a.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_OPT_IN, false)
        }.getOrDefault(false)
        return enabled
    }

    fun setEnabled(ctx: Context, on: Boolean) {
        val a = ctx.applicationContext
        appCtx = a
        enabled = on
        runCatching {
            a.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_OPT_IN, on).apply()
        }
        if (on) {
            loadPersisted(a)
            persist(a)
        }
    }

    fun recordAnalysis(sample: PerfSample) {
        if (!enabled) return
        engine.recordAnalysis(sample)
        appCtx?.let(::persist)
    }

    fun recordCrash(ctx: Context, threadName: String, ex: Throwable) {
        if (!isEnabled(ctx)) return
        val topFrame = ex.stackTrace.firstOrNull()?.let { "${it.className}.${it.methodName}:${it.lineNumber}" } ?: ""
        engine.recordCrash(
            CrashRecord(
                timestampMs = System.currentTimeMillis(),
                versionName = BuildConfig.VERSION_NAME,
                buildNumber = BuildConfig.BUILD_NUMBER,
                apiLevel = Build.VERSION.SDK_INT,
                thread = threadName,
                exceptionClass = ex.javaClass.name,
                topFrame = topFrame
            )
        )
        persist(ctx.applicationContext)
    }

    fun snapshot(ctx: Context): TelemetrySnapshot {
        val on = isEnabled(ctx)
        if (on) loadIfEmpty(ctx.applicationContext)
        return engine.snapshot(on)
    }

    fun exportJson(ctx: Context): String {
        val on = isEnabled(ctx)
        if (on) loadIfEmpty(ctx.applicationContext)
        return engine.toJson(on)
    }

    fun summaryLine(ctx: Context): String {
        val snap = snapshot(ctx)
        if (!snap.enabled) return "Telemetri: kapalı (isteğe bağlı performans/çökme ölçümü)"
        if (snap.totalAnalyses == 0 && snap.recentCrashes.isEmpty()) {
            return "Telemetri: açık · henüz analiz kaydı yok"
        }
        val pct = if (snap.totalSlots > 0) (snap.totalSolvedSlots * 100) / snap.totalSlots else 0
        return String.format(
            Locale.US,
            "Telemetri: %d analiz · P50 %dms / P95 %dms · çözüm %%%d · kararsız=%d · çökme=%d",
            snap.totalAnalyses,
            snap.totalLatency.p50Ms,
            snap.totalLatency.p95Ms,
            pct,
            snap.unstableCaptures,
            snap.recentCrashes.size
        )
    }

    fun clear(ctx: Context) {
        engine.reset()
        metricsFile(ctx.applicationContext).delete()
    }

    private fun metricsFile(a: Context): File = File(File(a.filesDir, "telemetry"), "metrics.json")

    private fun loadIfEmpty(a: Context) {
        if (engine.snapshot(true).totalAnalyses == 0 && metricsFile(a).exists()) {
            loadPersisted(a)
        }
    }

    private fun loadPersisted(a: Context) {
        val file = metricsFile(a)
        if (!file.exists()) return
        runCatching {
            val res = AtomicJsonFile(file, "TelemetryStore").read { it }
            res.value?.let { engine.loadFromJson(it) }
        }
    }

    private fun persist(a: Context) {
        runCatching {
            AtomicJsonFile(metricsFile(a), "TelemetryStore").write(engine.toJson(enabled))
        }
    }
}
