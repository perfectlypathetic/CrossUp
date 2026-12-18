package com.example.crossup

import android.app.Activity
import android.content.ClipData
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.BaseColumns
import android.provider.MediaStore
import com.example.crossup.logging.AnalysisTrace
import com.example.crossup.logging.EventRingBuffer
import com.example.crossup.logging.LogEntry
import com.example.crossup.logging.LogLevel
import com.example.crossup.logging.LogRedactor
import com.example.crossup.logging.LogRingBuffer
import com.example.crossup.logging.LogRotationPolicy
import com.example.crossup.logging.SessionAnalysisSample
import com.example.crossup.logging.SessionHealthAccumulator
import com.example.crossup.logging.StructuredEvent
import com.example.crossup.logging.StructuredEventSerializer
import com.example.crossup.logging.TelemetryStore
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * CrossUp günlüğü (log).
 *
 * Oyun boyunca her şeyi bir dosyaya yazar: buton basışları, ekran yakalama, ızgara okuma,
 * harf tanıma, ipucu çözme, skor takibi, plan hesabı, hatalar, çökmeler.
 *
 * TEK dosya kullanılır (crossup_log.txt). Uygulama kapanıp açılsa da aynı dosyaya EKLENİR.
 * Yeni dosya ancak "Eski logları sil" tuşuna basınca açılır.
 *
 * Dosya iki yere yazılır:
 *  1) Uygulamanın kendi klasörüne (filesDir/logs) - her zaman çalışır.
 *  2) Telefonun İndirilenler/CrossUp klasörüne - dosya yöneticisinden görebilirsin.
 *
 * Ekran görüntüleri de (Analiz / Harfleri tanı / Öğren basışlarında) aynı klasöre JPEG olarak kaydedilir.
 *
 * VARSAYILAN: KAPALI. Ana ekrandaki "Log kaydı" anahtarıyla açılır; kapatana kadar açık kalır
 * (telefon yeniden başlasa bile hatırlanır). Kapalıyken hiçbir dosya oluşturulmaz, ekran görüntüsü kaydedilmez.
 *
 * Hiçbir log çağrısı uygulamayı çökertmez; hata olursa sessizce yutulur.
 * Yazma işi ayrı bir iş parçacığında yapıldığı için oyunu yavaşlatmaz.
 */
object GameLog {
    private const val SUB = "CrossUp"
    private const val DIR = "CrossUp"
    private const val ROTATE_BYTES = 15L * 1024 * 1024
    private const val LOG_NAME = "crossup_log.txt"   // tek ve sabit log dosyası
    private const val PREV_LOG_NAME = "crossup_log.prev.txt"
    private const val EVENTS_NAME = "events.jsonl"
    private const val PREV_EVENTS_NAME = "events.prev.jsonl"
    private const val EVENTS_DL_NAME = "crossup_events.jsonl"
    private const val EVENTS_ROTATE_BYTES = 2L * 1024 * 1024
    private const val CRASH_FILE = "last_crash.txt"
    private const val MAX_SHOTS = 400

    private val exec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GameLogWriter").apply { isDaemon = true }
    }

    // ---- Sadece yazıcı iş parçacığında kullanılan durum ----
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private var ready = false
    private var sessionName = ""
    private var internalFile: File? = null
    private var internalOut: OutputStream? = null
    private var eventsFile: File? = null
    private var eventsOut: OutputStream? = null
    private var eventsBytes = 0L
    private var dlUri: Uri? = null
    private var dlOut: OutputStream? = null
    private var dlEventsUri: Uri? = null
    private var dlEventsOut: OutputStream? = null
    private var dlEventsBytes = 0L
    private var dlErr = ""
    private var bytes = 0L
    private var dlBytes = 0L
    private var capped = false
    private var shotsSaved = 0
    private var unflushedLines = 0
    private val pre = ArrayList<String>()

    // ---- Her yerden okunabilen ----
    @Volatile private var app: Context? = null
    @Volatile private var sessionStamp = ""
    @Volatile private var currentName = ""
    @Volatile private var currentBytes = 0L
    @Volatile private var crashHooked = false
    private val shotSeq = AtomicInteger(0)
    private val eventSeq = AtomicLong(0L)
    private val droppedLines = AtomicLong(0L)
    private val sessionAnalyses = AtomicInteger(0)
    private val sessionMatches = AtomicInteger(0)
    private val sessionWarns = AtomicInteger(0)
    private val sessionErrors = AtomicInteger(0)
    private val sessionDurations = ArrayList<Long>()
    private val sessionHealth = SessionHealthAccumulator()

    @Volatile var enabled = false
        private set

    @Volatile var minLevel = LogLevel.DEBUG
        private set
    private val ring = LogRingBuffer(4000)
    private val eventRing = EventRingBuffer(500)
    private const val PREFS = "crossup_log"
    private const val KEY_ON = "enabled"
    private const val KEY_LEVEL = "min_level"

    /** Kayıtlı ayarı okur (uygulama açılırken). */
    private fun loadSetting(a: Context) {
        val prefs = runCatching { a.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }.getOrNull()
        enabled = prefs?.getBoolean(KEY_ON, false) ?: false
        minLevel = LogLevel.fromCode(prefs?.getString(KEY_LEVEL, LogLevel.DEBUG.code))
    }

    fun getMinLevel(ctx: Context): LogLevel {
        loadSetting(ctx.applicationContext)
        return minLevel
    }

    fun setMinLevel(ctx: Context, level: LogLevel) {
        minLevel = level
        runCatching {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_LEVEL, level.code).apply()
        }
    }

    fun recentEntries(
        limit: Int = 500,
        minLevel: LogLevel = LogLevel.DEBUG,
        query: String = ""
    ): List<LogEntry> = ring.snapshot(minLevel, query, limit)

    fun recentFormatted(limit: Int = 100): List<String> =
        ring.tailFormatted(limit) { ts -> synchronized(fmt) { fmt.format(Date(ts)) } }

    fun recentEvents(limit: Int = 200): List<StructuredEvent> = eventRing.snapshot(limit = limit)

    fun isEnabled(ctx: Context): Boolean {
        loadSetting(ctx.applicationContext)
        return enabled
    }

    /** Oturum sonu performans ve hata özetini loglar, sayaçları sıfırlar. */
    fun recordSessionAnalysis(durationMs: Long) {
        sessionAnalyses.incrementAndGet()
        synchronized(sessionDurations) { sessionDurations.add(durationMs) }
    }

    fun recordSessionAnalysisDetail(sample: SessionAnalysisSample) {
        sessionHealth.recordAnalysisSample(sample)
    }

    fun recordSessionAudit(recommended: Int, correct: Int) {
        sessionHealth.recordMatchAudit(recommended, correct)
    }

    fun recordSessionMatch(durationMs: Long = 0L) {
        sessionMatches.incrementAndGet()
        if (durationMs > 0L) sessionHealth.recordMatchDuration(durationMs)
    }

    fun sessionDigest(): String {
        sessionHealth.ensureStartupDbFromLatest()
        return sessionHealth.formatDigest(
            sessionMatches.get(),
            sessionAnalyses.get(),
            sessionWarns.get(),
            sessionErrors.get()
        )
    }

    fun logSessionSummary() {
        val aCnt = sessionAnalyses.getAndSet(0)
        val mCnt = sessionMatches.getAndSet(0)
        val wCnt = sessionWarns.getAndSet(0)
        val eCnt = sessionErrors.getAndSet(0)
        synchronized(sessionDurations) { sessionDurations.clear() }
        if (aCnt == 0 && mCnt == 0 && wCnt == 0 && eCnt == 0) return
        sessionHealth.ensureStartupDbFromLatest()
        val dropped = droppedLines.getAndSet(0L)
        if (dropped > 0L) sessionHealth.recordDroppedLogLines(dropped)
        val digest = sessionHealth.formatDigest(mCnt, aCnt, wCnt, eCnt)
        val eventMap = sessionHealth.toEventMap(mCnt, aCnt, wCnt, eCnt)
        sessionHealth.reset()
        section("OTURUM ÖZETİ")
        i("Session", digest)
        event("session_summary", eventMap)
        flush()
    }

    /** Menüdeki anahtar: log kaydını açar/kapatır ve seçimi hatırlar. */
    fun setEnabled(ctx: Context, on: Boolean) {
        try {
            val a = ctx.applicationContext
            app = a
            try { a.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply() } catch (ex: Throwable) { }
            enabled = on
            if (on) {
                hookCrash()
                exec.execute { startSession(a) }
            } else {
                exec.execute {
                    if (ready) direct("I", "GameLog", "log kaydı kullanıcı tarafından kapatıldı")
                    flushStreams()
                    try { internalOut?.close() } catch (ex: Throwable) { }
                    try { dlOut?.close() } catch (ex: Throwable) { }
                    try { dlEventsOut?.close() } catch (ex: Throwable) { }
                    try { eventsOut?.close() } catch (ex: Throwable) { }
                    internalOut = null; dlOut = null; dlUri = null
                    dlEventsOut = null; dlEventsUri = null; dlEventsBytes = 0L
                    eventsOut = null; eventsBytes = 0L
                    ready = false
                    unflushedLines = 0
                    pre.clear()
                }
            }
        } catch (ex: Throwable) {
        }
    }

    // ------------------------------------------------------------------ genel kullanım

    fun d(tag: String, msg: String) = log("D", tag, msg, null)
    fun i(tag: String, msg: String) = log("I", tag, msg, null)
    fun w(tag: String, msg: String) = log("W", tag, msg, null)
    fun e(tag: String, msg: String, t: Throwable? = null) = log("E", tag, msg, t)

    /** Log dosyasında kolay bulunsun diye başlık satırı. */
    fun section(title: String) = log("I", "====", "========== $title ==========", null)

    /** Ondalık sayıyı noktalı yazar (telefon dili ne olursa olsun). */
    fun f(d: Double, n: Int = 2): String =
        try { String.format(Locale.US, "%." + n + "f", d) } catch (ex: Throwable) { d.toString() }

    fun mem(): String {
        val r = Runtime.getRuntime()
        val used = (r.totalMemory() - r.freeMemory()) / 1048576
        return "bellek ${used}MB/${r.maxMemory() / 1048576}MB"
    }

    /** Log dosyasını açar (varsa sonuna ekler). Zaten açıksa dokunmaz. forceNew artık kullanılmıyor, uyumluluk için duruyor. */
    fun init(ctx: Context, forceNew: Boolean = false) {
        runCatching {
            val a = ctx.applicationContext
            app = a
            loadSetting(a)
            hookCrash()
            exec.execute { initEventsFile(a) }
            if (!enabled) return          // kapalıyken metin log dosyası açılmaz
            exec.execute { startSession(a) }
        }
    }

    /** Yapılandırılmış JSONL teşhis olayı yazar (dosya logu kapalıyken bile kritik yaşam döngüsü olaylarını korur). */
    fun event(type: String, fields: Map<String, Any?> = emptyMap()) {
        runCatching {
            sessionHealth.recordEventCounter(type)
            recordHealthMetricForEvent(type, fields)
            val ts = System.currentTimeMillis()
            val trace = AnalysisTrace.currentId
            val matchNo = AnalysisTrace.currentMatchNo
            val sess = sessionStamp
            eventRing.add(StructuredEvent(ts, type, trace, matchNo, HashMap(fields)))
            val line = StructuredEventSerializer.formatJsonLine(
                ts, type, trace, fields,
                sessionId = sess,
                matchNo = matchNo,
                seq = eventSeq.incrementAndGet(),
                serviceRun = AnalysisTrace.currentServiceRun
            )
            exec.execute {
                runCatching {
                    val a = app ?: return@runCatching
                    if (eventsOut == null) initEventsFile(a)
                    val b = (line + "\n").toByteArray(Charsets.UTF_8)
                    if (eventsBytes + b.size > EVENTS_ROTATE_BYTES) {
                        rotateEventsFile()
                    }
                    eventsOut?.write(b)
                    eventsOut?.flush()
                    eventsBytes += b.size
                    if (enabled) writeDownloadsEventBytes(a, b)
                    if (type == "match_end" || type == "session_summary") {
                        flushStreams()
                        unflushedLines = 0
                    }
                }
            }
        }
    }

    private fun recordHealthMetricForEvent(type: String, fields: Map<String, Any?>) {
        when (type) {
            "startup_db_loaded" -> (fields["loadMs"] as? Number)?.toLong()?.let { sessionHealth.recordStartupDb(it) }
            "cloud_sync_complete" -> sessionHealth.recordCloudSync(fields["skippedBySha"] == true)
            "learn_complete" -> {
                val full = (fields["fullSlots"] as? Number)?.toInt() ?: 0
                val tot = (fields["totalSlots"] as? Number)?.toInt() ?: 0
                sessionHealth.recordLearnSample(full, tot)
            }
            "pre_endgame_decision" -> if (fields["timedOut"] == true) sessionHealth.recordPreEndgameTimeout()
            "match_strategy_audit" -> {
                val missed = (fields["missedPts"] as? Number)?.toInt() ?: 0
                val defGaps = (fields["defenseGaps"] as? Number)?.toInt() ?: 0
                sessionHealth.recordStrategyAudit(missed, defGaps)
            }
            "review_saved" -> {
                val edited = (fields["edited"] as? Number)?.toInt() ?: 0
                val manual = (fields["manual"] as? Number)?.toInt() ?: 0
                sessionHealth.recordReviewCounts(edited, manual)
            }
            "turn_plan" -> {
                val placed = (fields["placed"] as? Number)?.toInt() ?: -1
                val swap = (fields["swap"] as? Number)?.toInt() ?: -1
                if (fields["mode"] == "SON4" && placed == 0 && swap == 0) sessionHealth.recordEndgamePass()
                if (fields["solverPath"] == "EXACT_ENUM") sessionHealth.recordExactEnumPlan()
            }
        }
    }

    /** Ekranda göstermek için kısa durum satırı. */
    fun statusLine(): String {
        val hasCrash = app?.let { File(File(it.filesDir, "logs"), CRASH_FILE).exists() } == true
        val crashNote = if (hasCrash) " · son çökme raporu mevcut" else ""
        val dropped = droppedLines.get()
        val dropNote = if (dropped > 0L) " · atlananLog=$dropped" else ""
        if (!enabled) return "Log kaydı: kapalı (son ${ring.size()} olay bellekte$crashNote$dropNote)"
        if (currentName.isEmpty()) return "Log: henüz başlamadı (seviye: ${minLevel.labelTr}$crashNote$dropNote)"
        return "Log: $currentName (${currentBytes / 1024} KB · ${minLevel.labelTr}$crashNote$dropNote)\nKonum: İndirilenler/$DIR"
    }

    /** Bekleyen satırların yazılmasını ve akışların diske boşaltılmasını (en fazla 1,5 sn) bekler. */
    fun flush() {
        try {
            exec.submit(Runnable { flushStreams() }).get(1500, TimeUnit.MILLISECONDS)
        } catch (ex: Throwable) {
        }
    }

    // ------------------------------------------------------------------ ekran görüntüsü

    /** Ekran görüntüsünü İndirilenler/CrossUp klasörüne JPEG olarak kaydeder. Dosya adını döner. */
    fun saveShot(bmp: Bitmap, label: String): String {
        if (!enabled || bmp.isRecycled) return ""
        val a = app ?: return ""
        val copy = runCatching { bmp.copy(bmp.config ?: Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return ""
        val n = shotSeq.incrementAndGet()
        val safe = label.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' }.take(20)
        val name = "crossup_shot_${sessionStamp}_${n}_$safe.jpg"
        AnalysisTrace.setLastShot(name)
        val trace = AnalysisTrace.tagPrefix
        try {
            exec.execute {
                try {
                    if (shotsSaved >= MAX_SHOTS) {
                        direct("W", "Shot", "ekran görüntüsü atlandı (en fazla $MAX_SHOTS): $name", trace)
                        return@execute
                    }
                    val u = insertDownload(a, name, "image/jpeg")
                    if (u == null) {
                        direct("W", "Shot", "ekran görüntüsü kaydedilemedi (MediaStore): $name", trace)
                        return@execute
                    }
                    a.contentResolver.openOutputStream(u)?.use { copy.compress(Bitmap.CompressFormat.JPEG, 75, it) }
                    shotsSaved++
                    direct("I", "Shot", "ekran görüntüsü kaydedildi: İndirilenler/$DIR/$name (${copy.width}x${copy.height})", trace)
                } catch (ex: Throwable) {
                    direct("E", "Shot", "ekran görüntüsü hatası: ${ex.message}", trace)
                } finally {
                    runCatching { copy.recycle() }
                }
            }
        } catch (ex: Throwable) {
            runCatching { copy.recycle() }
        }
        return name
    }

    // ------------------------------------------------------------------ paylaş / temizle

    /** En yeni (dolu) log dosyasını paylaşma penceresiyle açar. Mesajı onMsg'ye verir. */
    fun share(act: Activity, onMsg: (String) -> Unit) {
        val a = act.applicationContext
        try {
            exec.execute {
                val res: Pair<Uri?, String> = try {
                    pickExport(a)
                } catch (ex: Throwable) {
                    Pair(null, "Log hazırlanamadı: ${ex.message ?: ex.javaClass.simpleName}")
                }
                Handler(Looper.getMainLooper()).post {
                    val uri = res.first
                    if (uri == null) {
                        onMsg(res.second)
                    } else {
                        try {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                clipData = ClipData.newRawUri("log", uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            val chooser = Intent.createChooser(send, "Logu paylaş")
                            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            act.startActivity(chooser)
                            onMsg(res.second)
                        } catch (ex: Throwable) {
                            onMsg(res.second + "\nPaylaşım penceresi açılamadı (${ex.message}). Dosyayı İndirilenler/$DIR klasöründen elle gönderebilirsin.")
                        }
                    }
                }
            }
        } catch (ex: Throwable) {
            onMsg("Log paylaşılamadı: ${ex.message}")
        }
    }

    /** Log dosyasını ve ekran görüntülerini siler, ardından boş yeni bir log dosyası açar. */
    fun clearOld(ctx: Context, onDone: (String) -> Unit) {
        val a = ctx.applicationContext
        try {
            exec.execute {
                val msg: String = try {
                    try { internalOut?.close() } catch (ex: Throwable) { }
                    try { dlOut?.close() } catch (ex: Throwable) { }
                    try { dlEventsOut?.close() } catch (ex: Throwable) { }
                    try { eventsOut?.close() } catch (ex: Throwable) { }
                    internalOut = null; dlOut = null; dlUri = null
                    dlEventsOut = null; dlEventsUri = null; dlEventsBytes = 0L
                    eventsOut = null; eventsBytes = 0L
                    ready = false
                    var n = 0
                    File(a.filesDir, "logs").listFiles()?.forEach { if (it.delete()) n++ }
                    var m = 0
                    for ((id, _) in queryOwn(a, null)) {
                        val u = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                        try { if (a.contentResolver.delete(u, null, null) > 0) m++ } catch (ex: Throwable) { }
                    }
                    shotsSaved = 0
                    if (enabled) {
                        startSession(a)
                        direct("I", "GameLog", "loglar silindi, yeni log dosyası açıldı")
                    }
                    "Loglar silindi (uygulama içi: $n, İndirilenler/$DIR: $m dosya)." +
                        (if (enabled) " Yeni boş log dosyası açıldı." else "")
                } catch (ex: Throwable) {
                    try { if (enabled) startSession(a) } catch (x: Throwable) { }
                    "Silme hatası: ${ex.message ?: ex.javaClass.simpleName}"
                }
                Handler(Looper.getMainLooper()).post { onDone(msg) }
            }
        } catch (ex: Throwable) {
            onDone("Silinemedi: ${ex.message}")
        }
    }

    // ------------------------------------------------------------------ iç işler

    private fun log(level: String, tag: String, msg: String, t: Throwable?) {
        val lvl = LogLevel.fromCode(level)
        runCatching {
            val ts = System.currentTimeMillis()
            val th = Thread.currentThread().name
            val rawText = if (t == null) msg else msg + "\n" + android.util.Log.getStackTraceString(t)
            val text = LogRedactor.redact(rawText)
            val trace = AnalysisTrace.tagPrefix
            if (lvl == LogLevel.WARN) {
                sessionWarns.incrementAndGet()
                sessionHealth.recordWarning(tag, text)
            } else if (lvl == LogLevel.ERROR) {
                sessionErrors.incrementAndGet()
            }
            if (enabled || lvl.priority >= LogLevel.INFO.priority) {
                ring.add(LogEntry(ts, th, lvl, tag, trace, text))
            }
            if (!enabled) return
            runCatching {
                when (level) {
                    "E" -> android.util.Log.e("$SUB/$tag", text)
                    "W" -> android.util.Log.w("$SUB/$tag", text)
                    else -> android.util.Log.d("$SUB/$tag", text)
                }
            }
            if (lvl.priority < minLevel.priority) return
            val formatted = if (trace.isNotEmpty()) "[$trace] $text" else text
            exec.execute { write(ts, th, level, tag, formatted) }
        }
    }

    /** Yazıcı iş parçacığının kendi içinden doğrudan satır yazar. */
    private fun direct(level: String, tag: String, text: String, trace: String = "") {
        val ts = System.currentTimeMillis()
        val clean = LogRedactor.redact(text)
        ring.add(LogEntry(ts, "GameLogWriter", LogLevel.fromCode(level), tag, trace, clean))
        val formatted = if (trace.isNotEmpty()) "[$trace] $clean" else clean
        write(ts, "GameLogWriter", level, tag, formatted)
    }

    private fun write(ts: Long, th: String, level: String, tag: String, text: String) {
        runCatching {
            val tsStr = synchronized(fmt) { fmt.format(Date(ts)) }
            val line = "$tsStr $level [$th] $tag: ${text.replace("\n", "\n        ")}\n"
            if (!ready) {
                if (enabled) {
                    if (pre.size < 3000) pre.add(line) else droppedLines.incrementAndGet()
                }
                return
            }
            val urgent = level == "E" || level == "W" || tag == "===="
            append(line, urgent)
        }
    }

    private fun append(line: String, urgent: Boolean = false) {
        if (capped) {
            droppedLines.incrementAndGet()
            return
        }
        val b = line.toByteArray(Charsets.UTF_8)
        if (bytes + b.size > ROTATE_BYTES) {
            rotateInternalLog()
        }
        bytes += b.size
        currentBytes = bytes
        raw(b)
        unflushedLines++
        if (urgent || unflushedLines >= 12) {
            flushStreams()
            unflushedLines = 0
        }
    }

    private fun rotateInternalLog() {
        val f = internalFile ?: return
        val prev = File(f.parentFile, PREV_LOG_NAME)
        flushStreams()
        runCatching { internalOut?.close() }
        runCatching {
            if (prev.exists()) prev.delete()
            f.renameTo(prev)
        }
        internalOut = runCatching { FileOutputStream(f, false) }.getOrNull()
        bytes = 0L
        currentBytes = 0L
        val notice = "--- Log dosyası 15 MB sınırında döndürüldü ($PREV_LOG_NAME) ---\n".toByteArray(Charsets.UTF_8)
        bytes += notice.size
        currentBytes = bytes
        raw(notice)
    }

    private fun flushStreams() {
        try { internalOut?.flush() } catch (ex: Throwable) { }
        try { dlOut?.flush() } catch (ex: Throwable) { }
        try { dlEventsOut?.flush() } catch (ex: Throwable) { }
        try { eventsOut?.flush() } catch (ex: Throwable) { }
    }

    private fun initEventsFile(a: Context) {
        if (eventsOut != null) return
        runCatching {
            val dir = File(a.filesDir, "logs")
            dir.mkdirs()
            val f = File(dir, EVENTS_NAME)
            eventsFile = f
            eventsBytes = f.length()
            eventsOut = FileOutputStream(f, true)
        }
    }

    private fun rotateEventsFile() {
        val f = eventsFile ?: return
        val prev = File(f.parentFile, PREV_EVENTS_NAME)
        runCatching { eventsOut?.close() }
        runCatching {
            if (prev.exists()) prev.delete()
            f.renameTo(prev)
        }
        eventsOut = runCatching { FileOutputStream(f, false) }.getOrNull()
        eventsBytes = 0L
    }

    private fun queryDisplaySize(a: Context, uri: Uri): Long = runCatching {
        a.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        } ?: 0L
    }.getOrDefault(0L)

    private fun openDownloadsLog(a: Context): String? {
        var archivedFrom: String? = null
        try {
            var existing = findOwnLogEntry(a)
            if (existing != null) {
                val oldUri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, existing.first)
                val existingBytes = queryDisplaySize(a, oldUri)
                if (LogRotationPolicy.shouldRotate(existingBytes)) {
                    val archName = LogRotationPolicy.archiveName(sessionStamp)
                    val renamed = runCatching {
                        val cv = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, archName) }
                        a.contentResolver.update(oldUri, cv, null, null) > 0
                    }.getOrDefault(false)
                    if (renamed) {
                        archivedFrom = "$archName (${existingBytes / 1024} KB)"
                        existing = null
                    }
                }
            }
            val u: Uri? = if (existing != null) {
                ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, existing.first)
            } else {
                insertDownload(a, sessionName, "text/plain")
            }
            if (u != null) {
                dlUri = u
                queryDisplayName(a, u)?.takeIf { it.isNotBlank() }?.let { realName ->
                    currentName = realName
                }
                dlBytes = if (existing != null) queryDisplaySize(a, u) else 0L
                dlOut = a.contentResolver.openOutputStream(u, if (existing != null) "wa" else "w")
                if (dlOut == null) dlErr = "akış açılamadı"
            } else {
                dlErr = "MediaStore kayıt vermedi"
            }
        } catch (ex: Throwable) {
            dlErr = ex.message ?: ex.javaClass.simpleName
            dlOut = null
        }
        return archivedFrom
    }

    private fun queryDisplayName(a: Context, uri: Uri): String? = runCatching {
        a.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun raw(b: ByteArray) {
        runCatching { internalOut?.write(b) }
        runCatching {
            val out = dlOut ?: return@runCatching
            if (LogRotationPolicy.shouldRotate(dlBytes + b.size)) {
                runCatching { out.flush() }
                runCatching { out.close() }
                dlOut = null
                val a = app
                val oldUri = dlUri
                if (a != null && oldUri != null) {
                    val archName = LogRotationPolicy.archiveName(
                        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    )
                    runCatching {
                        val cv = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, archName) }
                        a.contentResolver.update(oldUri, cv, null, null)
                    }
                    val newUri = insertDownload(a, sessionName, "text/plain")
                    if (newUri != null) {
                        dlUri = newUri
                        dlBytes = 0L
                        dlOut = a.contentResolver.openOutputStream(newUri, "w")
                    }
                }
            }
            dlOut?.write(b)
            dlBytes += b.size
        }
    }

    private fun startSession(a: Context) {
        try {
            if (ready && (internalOut != null || dlOut != null)) return
            sessionStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            sessionName = LOG_NAME
            currentName = sessionName
            capped = false; shotsSaved = 0; unflushedLines = 0
            dlErr = ""
            bytes = 0L; currentBytes = 0L
            var appended = false

            initEventsFile(a)

            // 1) Uygulama içi kopya (varsa sonuna eklenir)
            try {
                val dir = File(a.filesDir, "logs")
                dir.mkdirs()
                val f = File(dir, sessionName)
                internalFile = f
                bytes = f.length()
                appended = bytes > 0
                internalOut = FileOutputStream(f, true)
            } catch (ex: Throwable) {
                internalOut = null
            }
            currentBytes = bytes

            // 2) İndirilenler/CrossUp kopyası (4 MB sınırında arşivlenir; aksi halde sonuna eklenir)
            val archivedNote = openDownloadsLog(a)

            ready = true
            append((if (appended) "\n\n" else "") + header(a), true)
            if (archivedNote != null) {
                direct("I", "GameLog", "önceki İndirilenler logu 4 MB sınırını aştığı için arşivlendi → $archivedNote")
            }
            for (l in pre) append(l, false)
            pre.clear()
            flushStreams()
            val startLine = StructuredEventSerializer.formatJsonLine(
                System.currentTimeMillis(),
                "session_start",
                "",
                mapOf("version" to BuildConfig.BUILD_NUMBER, "logFile" to currentName, "appended" to appended),
                sessionId = sessionStamp
            )
            runCatching {
                val b = (startLine + "\n").toByteArray(Charsets.UTF_8)
                eventsOut?.write(b)
                eventsOut?.flush()
                eventsBytes += b.size
                writeDownloadsEventBytes(a, b)
            }
        } catch (ex: Throwable) {
        }
    }

    private fun header(a: Context): String {
        val dm = a.resources.displayMetrics
        val sb = StringBuilder()
        sb.append("==================== CROSSUP LOG ====================\n")
        sb.append("Dosya       : ").append(currentName.ifEmpty { sessionName }).append(" (tek dosya, her açılışta sona eklenir)\n")
        sb.append("Açılış      : ").append(sessionStamp).append("\n")
        sb.append("Sürüm       : v").append(BuildConfig.BUILD_NUMBER).append(" (repo=").append(BuildConfig.GH_REPO).append(")\n")
        sb.append("Cihaz       : ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
            .append(" | Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        sb.append("Ekran       : ").append(dm.widthPixels).append("x").append(dm.heightPixels)
            .append(" dpi=").append(dm.densityDpi).append(" yoğunluk=").append(dm.density).append("\n")
        sb.append("Dil/Saat    : ").append(Locale.getDefault()).append(" | ").append(java.util.TimeZone.getDefault().id).append("\n")
        sb.append("Bellek      : ").append(mem()).append("\n")
        sb.append("Uygulama içi: ").append(internalFile?.absolutePath ?: "YAZILAMADI").append("\n")
        val dlLabel = if (dlOut != null) "İndirilenler/$DIR/${currentName.ifEmpty { sessionName }}" else "YAZILAMADI ($dlErr)"
        sb.append("İndirilenler: ").append(dlLabel).append("\n")
        sb.append("Saat biçimi : AA-GG SS:DD:ss.mmm SEVİYE [iş parçacığı] ETİKET: mesaj  (D=ayrıntı I=bilgi W=uyarı E=hata)\n")
        sb.append("Not         : Tahta çizimlerinde satır/sütun 1'den başlar, ekranda gösterilen (satır,sütun) ile aynıdır.\n")
        sb.append("=====================================================\n")
        return sb.toString()
    }

    private fun insertDownload(a: Context, name: String, mime: String): Uri? {
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + DIR)
        }
        return a.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
    }

    /** Uygulamanın kendi oluşturduğu İndirilenler dosyalarını listeler: (id, ad). nameEq doluysa o ada göre. */
    private fun queryOwn(a: Context, nameEq: String?): List<Pair<Long, String>> {
        val out = ArrayList<Pair<Long, String>>()
        val proj = arrayOf(BaseColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
        val dirPrefix = Environment.DIRECTORY_DOWNLOADS + "/" + DIR + "%"
        val sel: String
        val args: Array<String>
        if (nameEq != null) {
            sel = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? AND " + MediaStore.MediaColumns.DISPLAY_NAME + "=?"
            args = arrayOf(dirPrefix, nameEq)
        } else {
            sel = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?"
            args = arrayOf(dirPrefix)
        }
        a.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, proj, sel, args, null)?.use { c ->
            while (c.moveToNext()) out.add(Pair(c.getLong(0), c.getString(1) ?: ""))
        }
        return out
    }

    /**
     * İndirilenler/CrossUp içinde mevcut log dosyasını bulur.
     * MediaStore daha önce `crossup_log (1).txt` gibi bir ad ürettiyse ona eklemeye devam eder; yeni kopya açmaz.
     */
    private fun findOwnLogEntry(a: Context): Pair<Long, String>? {
        queryOwn(a, sessionName).maxByOrNull { it.first }?.let { return it }
        val pat = Regex("^crossup_log(?: \\(\\d+\\))?\\.txt$")
        return queryOwn(a, null).filter { pat.matches(it.second) }.maxByOrNull { it.first }
    }

    private fun writeDownloadsEventBytes(a: Context, bytesToWrite: ByteArray) {
        runCatching {
            if (dlEventsOut == null || dlEventsBytes + bytesToWrite.size > EVENTS_ROTATE_BYTES) {
                if (dlEventsOut != null && dlEventsBytes + bytesToWrite.size > EVENTS_ROTATE_BYTES) {
                    runCatching { dlEventsOut?.close() }
                    dlEventsOut = null
                    dlEventsUri?.let { oldUri ->
                        val arch = "crossup_events_${sessionStamp.ifEmpty { "prev" }}.jsonl"
                        runCatching {
                            val cv = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, arch) }
                            a.contentResolver.update(oldUri, cv, null, null)
                        }
                    }
                    dlEventsUri = null
                    dlEventsBytes = 0L
                }
                val existing = queryOwn(a, EVENTS_DL_NAME).maxByOrNull { it.first }
                    ?: queryOwn(a, null).filter {
                        Regex("^crossup_events(?: \\(\\d+\\))?\\.jsonl(?:\\.txt)?$").matches(it.second)
                    }.maxByOrNull { it.first }
                val uri = if (existing != null) {
                    ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, existing.first)
                } else {
                    insertDownload(a, EVENTS_DL_NAME, "text/plain")
                }
                if (uri != null) {
                    dlEventsUri = uri
                    dlEventsBytes = if (existing != null) queryDisplaySize(a, uri) else 0L
                    dlEventsOut = a.contentResolver.openOutputStream(uri, if (existing != null) "wa" else "w")
                }
            }
            dlEventsOut?.write(bytesToWrite)
            dlEventsOut?.flush()
            dlEventsBytes += bytesToWrite.size
        }
    }

    /** Paylaşılacak log dosyasının adresini bulur (yoksa İndirilenler'e kopyalar). Yazıcı iş parçacığında çalışır. */
    private fun pickExport(a: Context): Pair<Uri?, String> {
        flushStreams()
        val dir = File(a.filesDir, "logs")
        val cur = internalFile
        val target: File = if (cur != null && cur.exists() && cur.length() > 0) {
            cur   // her zaman şu anki oturumun dosyası
        } else {
            dir.listFiles()?.filter { it.isFile && it.length() > 0 }
                ?.maxByOrNull { it.lastModified() }
                ?: return Pair(null, "Paylaşılacak log dosyası yok.")
        }
        val name = target.name
        val kb = target.length() / 1024
        direct("I", "GameLog", "paylaşım istendi: $name ($kb KB)")
        flushStreams()

        if (target == internalFile && dlUri != null && dlOut != null) {
            return Pair(dlUri, "Log paylaşılıyor: $name ($kb KB)")
        }
        val found = if (name == sessionName) findOwnLogEntry(a) else queryOwn(a, name).firstOrNull()
        if (found != null) {
            val u = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, found.first)
            return Pair(u, "Log paylaşılıyor: $name ($kb KB)")
        }
        val u = insertDownload(a, name, "text/plain")
            ?: return Pair(null, "İndirilenler'e kopya oluşturulamadı.")
        a.contentResolver.openOutputStream(u)?.use { out ->
            target.inputStream().use { it.copyTo(out) }
        }
        return Pair(u, "Log İndirilenler/$DIR klasörüne kopyalandı ve paylaşılıyor: $name ($kb KB)")
    }

    private fun hookCrash() {
        if (crashHooked) return
        crashHooked = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, ex ->
            runCatching {
                val trace = LogRedactor.redact(android.util.Log.getStackTraceString(ex))
                app?.let { a ->
                    TelemetryStore.recordCrash(a, t.name, ex)
                    val dir = File(a.filesDir, "logs").apply { mkdirs() }
                    val dump = buildString {
                        appendLine("CrossUp Çökme Raporu | ${Date()} | iş parçacığı=${t.name}")
                        appendLine("Sürüm: v${BuildConfig.BUILD_NUMBER} (${BuildConfig.VERSION_NAME})")
                        appendLine("--- Son olaylar ---")
                        for (line in recentFormatted(100)) appendLine(line)
                        appendLine("--- Yığın izi ---")
                        appendLine(trace)
                    }
                    File(dir, CRASH_FILE).writeText(dump, Charsets.UTF_8)
                }
                if (enabled) {
                    log("E", "CRASH", "ÇÖKME! iş parçacığı=${t.name}", ex)
                    exec.submit(Runnable { flushStreams() }).get(2, TimeUnit.SECONDS)
                }
            }
            prev?.uncaughtException(t, ex)
        }
    }
}



