package com.example.crossup.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Looper
import com.example.crossup.GameLog
import com.example.crossup.data.CrossUpDatabase
import com.example.crossup.data.PendingItemEntity
import com.example.crossup.data.PendingSessionEntity
import com.example.crossup.di.AppContainer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Onay bekleyen kelimelerin ve yarım kalmış bulmacaların KALICI deposu.
 *
 * Her şey telefonun dosyalarına yazılır (servisi kapatsan, uygulama kapansa, şarj bitse de kaybolmaz):
 *   files/pending/pending.json        -> bekleyen kelimeler / yuvalar
 *   files/pending/clue_*.png          -> ipucu resimleri (ekranda göstermek için)
 *   files/pending/shot_*.jpg          -> bulmacanın tam ekran görüntüsü
 * Bulmaca bitip (veya "Bitir" denip) iş tamamlanınca ekran görüntüsü ve ipucu resimleri SİLİNİR.
 */

/** Onay listesindeki bir yuva. word dolu = tahtadan okunmuş kelime (onay bekliyor); boş = çözülmemiş yuva. */
data class PendingItem(
    val id: String,
    var key: String,          // ClueDb parmak izi (kaydederken kullanılır)
    val length: Int,
    var pattern: String,      // tahtada görünen harfler, bilinmeyen '_'
    var word: String,         // tahtadan okunan tam kelime ("" = bilinmiyor)
    val arrow: String,        // → veya ↓
    val row: Int,             // ipucu hücresinin satırı (1'den başlar)
    val col: Int,             // ipucu hücresinin sütunu (1'den başlar)
    val clueFile: String,     // ipucu resminin dosya adı
    var typed: String = "",   // kullanıcının yarım bıraktığı yazı (kaybolmasın diye saklanır)
    var checked: Boolean = true
)

class PendingSession(
    val id: String,
    val createdAt: Long,
    var updatedAt: Long,
    var slotIds: List<String>,
    var shotFile: String,
    val items: MutableList<PendingItem> = ArrayList(),
    val dismissed: MutableSet<String> = HashSet(),
    val clueKeys: MutableMap<String, String> = HashMap()
)

/** Analiz/Öğren sırasında tahtadan çıkan bir aday kayıt. */
class PendingEntry(
    val id: String,
    val key: String,
    val length: Int,
    val pattern: String,
    val word: String,
    val clue: Bitmap,
    val arrow: String,
    val row: Int,
    val col: Int
)

class PendingStore private constructor(
    ctx: Context,
    database: CrossUpDatabase
) {
    private val dir = ctx.filesDir.let { File(it, "pending").also { d -> d.mkdirs() } }
    private val dao = database.pendingDao()
    private val storage = AtomicJsonFile(File(dir, "pending.json"), TAG)
    private val sessions = ArrayList<PendingSession>()

    @Volatile
    private var loaded = false

    @Volatile
    private var cachedSessionCount = 0

    @Volatile
    private var cachedItemCount = 0

    companion object {
        private const val TAG = "Pending"
        private const val PREF = "p"
        private const val KEY_CONFIRM = "confirmWords"
        /** İki bulmacanın aynı sayılması için yuva düzeninin en az bu kadarı örtüşmeli. */
        private const val MATCH_RATIO = 0.8

        internal fun create(ctx: Context, database: CrossUpDatabase): PendingStore =
            PendingStore(ctx.applicationContext, database)

        fun get(ctx: Context): PendingStore = AppContainer.from(ctx).pendingStore

        /** Ayar: yeni kelimeler kaydedilmeden önce onay istensin mi? (varsayılan: evet) */
        fun confirmEnabled(ctx: Context): Boolean =
            ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY_CONFIRM, true)

        fun setConfirmEnabled(ctx: Context, on: Boolean) {
            ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_CONFIRM, on).apply()
            GameLog.i(TAG, "kelime onayı ayarı: ${if (on) "AÇIK" else "KAPALI"}")
        }

        private fun safe(id: String) = id.map { if (it.isLetterOrDigit()) it else '_' }.joinToString("")
    }

    /** Arka plan iş parçacığında Room/JSON bekleyen oturumları tembel olarak yükler. */
    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        val dbRes = runCatching { dao.getAllSessions() }
        if (dbRes.isFailure) {
            GameLog.e(TAG, "Room okuma hatası (thread=${Thread.currentThread().name})", dbRes.exceptionOrNull())
            if (Looper.myLooper() == Looper.getMainLooper()) return
        }
        val dbSessions = dbRes.getOrDefault(emptyList())
        if (dbSessions.isNotEmpty()) {
            loadFromRoom(dbSessions, runCatching { dao.getAllItems() }.getOrDefault(emptyList()))
            updateCounts()
            loaded = true
            GameLog.i(TAG, "yüklendi (Room): $cachedSessionCount bekleyen bulmaca, $cachedItemCount yuva")
        } else {
            val loadedJson = storage.read { text -> load(text); true }
            if (sessions.isNotEmpty()) {
                persistAllToRoom()
                runCatching {
                    if (storage.file.exists()) {
                        storage.file.renameTo(File(dir, "pending.json.migrated"))
                    }
                }
            }
            updateCounts()
            loaded = true
            GameLog.i(
                TAG,
                "yüklendi (JSON→Room): $cachedSessionCount bekleyen bulmaca, $cachedItemCount yuva " +
                    "(ana dosya ok=${loadedJson.primaryOk}, yedekten=${loadedJson.fromBackup})"
            )
        }
    }

    private fun updateCounts() {
        cachedSessionCount = sessions.size
        cachedItemCount = sessions.sumOf { it.items.size }
    }

    // ---------- okuma ----------

    fun peekSessionCount(): Int = cachedSessionCount
    fun peekItemCount(): Int = cachedItemCount

    @Synchronized fun sessionCount(): Int {
        ensureLoaded()
        return sessions.size
    }

    @Synchronized fun itemCount(): Int {
        ensureLoaded()
        return sessions.sumOf { it.items.size }
    }

    /** Kopya döner (başka iş parçacığı değiştirse de güvenle gezilir). Eskiden yeniye sıralı. */
    @Synchronized
    fun snapshot(): List<PendingSession> {
        ensureLoaded()
        return sessions.sortedBy { it.createdAt }.map { copyOf(it) }
    }

    fun shotFile(s: PendingSession): File = File(dir, s.shotFile)

    fun clueBitmap(it: PendingItem): Bitmap? =
        runCatching { BitmapFactory.decodeFile(File(dir, it.clueFile).absolutePath) }.getOrNull()

    private fun copyOf(s: PendingSession) = PendingSession(
        s.id, s.createdAt, s.updatedAt, s.slotIds.toList(), s.shotFile,
        s.items.map { it.copy() }.toMutableList(), s.dismissed.toMutableSet(), s.clueKeys.toMutableMap()
    )

    // ---------- yazma ----------

    /**
     * Tahtadan çıkan adayları bu bulmacanın bekleme kaydına yazar (yoksa yeni kayıt açar).
     * Aynı bulmaca tekrar analiz edilince kayıt güncellenir; ekran görüntüsü en son hâliyle yenilenir.
     * Aday kalmadıysa (hepsi zaten kayıtlıysa) o bulmacanın kaydı silinir.
     * Geriye kayıttaki yuva sayısı döner.
     */
    @Synchronized
    fun record(
        slotIds: List<String>,
        entriesIn: List<PendingEntry>,
        shot: Bitmap?,
        boardClues: Map<String, String> = emptyMap()
    ): Int = recordWithId(slotIds, entriesIn, shot, boardClues).first

    @Synchronized
    fun recordWithId(
        slotIds: List<String>,
        entriesIn: List<PendingEntry>,
        shot: Bitmap?,
        boardClues: Map<String, String> = emptyMap()
    ): Pair<Int, String?> {
        ensureLoaded()
        val m = findMatch(slotIds, entriesIn, boardClues)
        val entries = if (m == null) entriesIn else entriesIn.filter { it.id !in m.dismissed }
        if (entries.isEmpty()) {
            if (m != null) removeSession(m)
            return 0 to null
        }
        val now = System.currentTimeMillis()
        val s = m ?: PendingSession(now.toString(), now, now, slotIds, "").also { sessions.add(it) }
        val old = s.items.associateBy { it.id }
        val fresh = ArrayList<PendingItem>()
        for (e in entries) {
            val ex = old[e.id]
            if (ex != null) {
                ex.key = e.key
                val mergedPattern = if (ex.pattern.length == e.pattern.length) {
                    buildString(e.pattern.length) {
                        for (i in e.pattern.indices) {
                            val ch = if (e.pattern[i] != '_') e.pattern[i] else ex.pattern[i]
                            append(ch)
                        }
                    }
                } else {
                    e.pattern
                }
                ex.pattern = mergedPattern
                if (e.word.isNotEmpty()) {
                    ex.word = e.word
                } else if (ex.word.isEmpty() && mergedPattern.length == e.length && '_' !in mergedPattern) {
                    ex.word = mergedPattern
                }
                if (!File(dir, ex.clueFile).exists()) writeClue(ex.clueFile, e.clue)
                fresh.add(ex)
            } else {
                val cf = "clue_${s.id}_${safe(e.id)}.png"
                writeClue(cf, e.clue)
                fresh.add(PendingItem(e.id, e.key, e.length, e.pattern, e.word, e.arrow, e.row, e.col, cf))
            }
        }
        val keepIds = fresh.map { it.id }.toSet()
        for (o in s.items) if (o.id !in keepIds) File(dir, o.clueFile).delete()
        s.items.clear(); s.items.addAll(fresh)
        s.slotIds = slotIds
        if (boardClues.isNotEmpty()) {
            for ((k, v) in boardClues) s.clueKeys.putIfAbsent(k, v)
        }
        s.updatedAt = now
        if (shot != null) {
            s.shotFile = "shot_${s.id}.jpg"
            writeShot(s.shotFile, shot)
        }
        updateCounts()
        saveSessionToRoom(s)
        GameLog.i(TAG, "kayıt güncellendi: bulmaca=${s.id} yuva=${fresh.size} (kelime=${fresh.count { it.word.isNotEmpty() }}, çözülmemiş=${fresh.count { it.word.isEmpty() }})")
        return fresh.size to s.id
    }

    /**
     * Hiç okunmuş kelimesi olmayan ve kullanıcının elle taslak yazmadığı (ör. hükmen biten)
     * eski boş oturumları temizler.
     */
    @Synchronized
    fun pruneOrphanEmptySessions(keepSessionId: String? = null): Int {
        ensureLoaded()
        val victims = sessions.filter { s ->
            s.id != keepSessionId && s.items.all { it.word.isEmpty() && it.typed.isBlank() }
        }
        if (victims.isEmpty()) return 0
        for (v in victims) removeSession(v)
        GameLog.i(TAG, "eski boş bekleyen oturum temizlendi: ${victims.size} (${victims.joinToString(",") { it.id }})")
        return victims.size
    }

    /** Bir yuvayı listeden çıkarır (kaydedildi veya atıldı). dismiss=true ise aynı bulmacada tekrar sorulmaz. */
    @Synchronized
    fun removeItem(sessionId: String, itemId: String, dismiss: Boolean) {
        ensureLoaded()
        val s = sessions.firstOrNull { it.id == sessionId } ?: return
        val it = s.items.firstOrNull { x -> x.id == itemId } ?: return
        File(dir, it.clueFile).delete()
        s.items.remove(it)
        if (dismiss) s.dismissed.add(itemId)
        GameLog.d(TAG, "öğe çıkarıldı: bulmaca=$sessionId yuva=$itemId atıldı=$dismiss kalan=${s.items.size}")
        updateCounts()
        if (s.items.isEmpty()) removeSession(s) else saveSessionToRoom(s)
    }

    /** Bulmacanın kaydını, ekran görüntüsünü ve ipucu resimlerini tamamen siler. */
    @Synchronized
    fun finishSession(sessionId: String) {
        ensureLoaded()
        val s = sessions.firstOrNull { it.id == sessionId } ?: return
        GameLog.i(TAG, "bulmaca oturumu kapatılıyor: $sessionId (kalan=${s.items.size})")
        removeSession(s)
    }

    /** Kullanıcının yarım bıraktığı yazıları saklar (ekran kapansa kaybolmasın). */
    @Synchronized
    fun updateDrafts(sessionId: String, drafts: List<Triple<String, String, Boolean>>) {
        ensureLoaded()
        val s = sessions.firstOrNull { it.id == sessionId } ?: return
        for ((id, typed, checked) in drafts) {
            val it = s.items.firstOrNull { x -> x.id == id } ?: continue
            it.typed = typed; it.checked = checked
        }
        saveSessionToRoom(s)
    }

    // ---------- iç işler ----------

    private fun findMatch(
        slotIds: List<String>,
        entriesIn: List<PendingEntry>,
        boardClues: Map<String, String>
    ): PendingSession? {
        val mine = slotIds.toSet()
        var best: PendingSession? = null
        var bestRatio = 0.0
        for (s in sessions) {
            val theirs = s.slotIds.toSet()
            val denom = maxOf(1, maxOf(mine.size, theirs.size))
            val ratio = mine.intersect(theirs).size.toDouble() / denom
            if (ratio < MATCH_RATIO || ratio <= bestRatio) continue
            if (!cluesCompatible(s, entriesIn, boardClues)) continue
            best = s; bestRatio = ratio
        }
        return best
    }

    /** İki bulmacanın yuva düzeni benzese bile ipuçları farklıysa aynı bulmaca sayılmaz. */
    private fun cluesCompatible(
        s: PendingSession,
        entriesIn: List<PendingEntry>,
        boardClues: Map<String, String>
    ): Boolean {
        var same = 0
        var diff = 0
        if (s.clueKeys.isNotEmpty() && boardClues.isNotEmpty()) {
            for ((id, kNew) in boardClues) {
                val kOld = s.clueKeys[id] ?: continue
                if (ClueDb.sameKey(kOld, kNew)) same++ else diff++
            }
        } else {
            val oldItems = s.items.associateBy { it.id }
            for (e in entriesIn) {
                val ex = oldItems[e.id] ?: continue
                if (ClueDb.sameKey(ex.key, e.key)) same++ else diff++
            }
        }
        return !(same < 2 && diff >= 2)
    }

    private fun removeSession(s: PendingSession) {
        for (it in s.items) File(dir, it.clueFile).delete()
        if (s.shotFile.isNotEmpty()) File(dir, s.shotFile).delete()
        sessions.remove(s)
        updateCounts()
        runCatching { dao.deleteSession(s.id) }
            .onFailure { GameLog.e(TAG, "oturum Room'dan silinemedi", it) }
        GameLog.i(TAG, "bulmaca kaydı silindi: ${s.id} (ekran görüntüsü ve ipucu resimleri de silindi)")
    }

    /** Bekleyen tüm bulmaca kayıtlarını ve geçici görselleri siler. */
    @Synchronized
    fun clear() {
        ensureLoaded()
        sessions.clear()
        updateCounts()
        runCatching { dao.deleteAllSessions() }
            .onFailure { GameLog.e(TAG, "bekleyen onaylar Room'dan silinemedi", it) }
        runCatching { dir.listFiles()?.forEach { it.delete() } }
        GameLog.i(TAG, "bekleyen onaylar sıfırlandı")
    }

    private fun writeClue(name: String, bmp: Bitmap) {
        runCatching {
            FileOutputStream(File(dir, name)).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }.onFailure { GameLog.e(TAG, "ipucu resmi yazılamadı", it) }
    }

    private fun writeShot(name: String, bmp: Bitmap) {
        runCatching {
            FileOutputStream(File(dir, name)).use { bmp.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        }.onFailure { GameLog.e(TAG, "ekran görüntüsü yazılamadı", it) }
    }

    private fun load(text: String) {
        val root = JSONObject(text)
        val arr = root.getJSONArray("sessions")
        val loaded = ArrayList<PendingSession>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val slotIds = o.getJSONArray("slotIds").let { a -> (0 until a.length()).map { a.getString(it) } }
            val s = PendingSession(
                o.getString("id"), o.getLong("created"), o.getLong("updated"),
                slotIds, o.optString("shot", "")
            )
            o.optJSONArray("dismissed")?.let { a -> for (j in 0 until a.length()) s.dismissed.add(a.getString(j)) }
            o.optJSONObject("clueKeys")?.let { obj ->
                for (k in obj.keys()) s.clueKeys[k] = obj.getString(k)
            }
            val items = o.getJSONArray("items")
            for (j in 0 until items.length()) {
                val x = items.getJSONObject(j)
                s.items.add(PendingItem(
                    x.getString("id"), x.getString("key"), x.getInt("len"), x.getString("pattern"),
                    x.getString("word"), x.getString("arrow"), x.getInt("row"), x.getInt("col"),
                    x.getString("clue"), x.optString("typed", ""), x.optBoolean("checked", true)
                ))
            }
            loaded.add(s)
        }
        sessions.clear(); sessions.addAll(loaded)
    }

    private fun toSessionEntity(s: PendingSession) = PendingSessionEntity(
        id = s.id,
        createdAt = s.createdAt,
        updatedAt = s.updatedAt,
        slotIdsJson = JSONArray(s.slotIds).toString(),
        shotFile = s.shotFile,
        dismissedJson = JSONArray(s.dismissed.toList()).toString(),
        clueKeysJson = JSONObject(s.clueKeys as Map<*, *>).toString()
    )

    private fun toItemEntities(s: PendingSession): List<PendingItemEntity> =
        s.items.map { it ->
            PendingItemEntity(
                sessionId = s.id,
                id = it.id,
                clueKey = it.key,
                length = it.length,
                pattern = it.pattern,
                word = it.word,
                arrow = it.arrow,
                row = it.row,
                col = it.col,
                clueFile = it.clueFile,
                typed = it.typed,
                checked = it.checked
            )
        }

    private fun loadFromRoom(sessionRows: List<PendingSessionEntity>, itemRows: List<PendingItemEntity>) {
        val itemsBySession = itemRows.groupBy { it.sessionId }
        val loaded = ArrayList<PendingSession>(sessionRows.size)
        for (sr in sessionRows) {
            val slotArr = runCatching { JSONArray(sr.slotIdsJson) }.getOrNull() ?: JSONArray()
            val slotIds = (0 until slotArr.length()).map { slotArr.getString(it) }
            val s = PendingSession(sr.id, sr.createdAt, sr.updatedAt, slotIds, sr.shotFile)
            val disArr = runCatching { JSONArray(sr.dismissedJson) }.getOrNull() ?: JSONArray()
            for (i in 0 until disArr.length()) s.dismissed.add(disArr.getString(i))
            val ckObj = runCatching { JSONObject(sr.clueKeysJson) }.getOrNull()
            if (ckObj != null) {
                for (k in ckObj.keys()) s.clueKeys[k] = ckObj.getString(k)
            }
            for (ir in itemsBySession[sr.id].orEmpty()) {
                s.items.add(
                    PendingItem(
                        ir.id, ir.clueKey, ir.length, ir.pattern, ir.word,
                        ir.arrow, ir.row, ir.col, ir.clueFile, ir.typed, ir.checked
                    )
                )
            }
            loaded.add(s)
        }
        sessions.clear()
        sessions.addAll(loaded)
    }

    private fun saveSessionToRoom(s: PendingSession) {
        runCatching { dao.saveSession(toSessionEntity(s), toItemEntities(s)) }
            .onFailure { GameLog.e(TAG, "bekleme oturumu Room'a yazılamadı", it) }
    }

    private fun persistAllToRoom() {
        runCatching {
            val sRows = sessions.map { toSessionEntity(it) }
            val iRows = sessions.flatMap { toItemEntities(it) }
            dao.replaceAll(sRows, iRows)
        }.onFailure { GameLog.e(TAG, "bekleme listesi Room'a aktarılamadı", it) }
    }
}
