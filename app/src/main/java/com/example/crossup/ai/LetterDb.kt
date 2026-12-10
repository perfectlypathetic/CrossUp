package com.example.crossup.ai

import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import com.example.crossup.GameLog
import com.example.crossup.data.CrossUpDatabase
import com.example.crossup.data.LetterEntity
import com.example.crossup.di.AppContainer
import com.example.crossup.parser.FrameStabilizer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/** Harf görüntüsünün parmak izi: 16x16 mürekkep maskesi + en/boy oranı. */
class Fp(val bits: String, val aspect: Float)

object LetterFp {
    private const val N = 16

    /**
     * Kırpılmış harf görüntüsünden parmak izi çıkarır. Harf yoksa null.
     * Kırpmanın kenarına değen koyu parçalar (ok üçgeni, hücre çizgisi, komşu hücre) silinir;
     * küçük lekeler harf sayılmaz.
     */
    fun of(bmp: Bitmap): Fp? {
        val w = bmp.width; val h = bmp.height
        val ink = inkMask(bmp) ?: return null

        var x0 = w; var y0 = h; var x1 = -1; var y1 = -1; var cnt = 0
        for (y in 0 until h) for (x in 0 until w) {
            if (ink[y * w + x]) {
                cnt++
                if (x < x0) x0 = x
                if (x > x1) x1 = x
                if (y < y0) y0 = y
                if (y > y1) y1 = y
            }
        }
        if (cnt < 30 || x1 - x0 < 5 || y1 - y0 < 6) return null
        if ((y1 - y0 + 1) < h * 0.3) return null        // harf kırpmanın en az %30'u kadar uzun olmalı

        val bw = x1 - x0 + 1; val bh = y1 - y0 + 1
        val sb = StringBuilder(N * N)
        for (j in 0 until N) for (i in 0 until N) {
            val sx0 = x0 + i * bw / N
            val sx1 = maxOf(sx0 + 1, x0 + (i + 1) * bw / N)
            val sy0 = y0 + j * bh / N
            val sy1 = maxOf(sy0 + 1, y0 + (j + 1) * bh / N)
            var on = 0; var tot = 0
            for (y in sy0 until sy1) for (x in sx0 until sx1) {
                tot++
                if (ink[y * w + x]) on++
            }
            sb.append(if (on * 2 > tot) '1' else '0')
        }
        return Fp(sb.toString(), bw.toFloat() / bh)
    }

    /**
     * Kırpmada yeşil "+1 / +2" rozeti varsa (harfin bir köşesini kapatıyorsa),
     * harfin 16x16 parmak izi ızgarasında rozetin kapattığı bitleri işaretleyen maskeyi döner.
     * Rozet yoksa null.
     */
    fun badgeOcclusionMask(bmp: Bitmap): BooleanArray? =
        buildOcclusionMask(bmp, minCount = 15) { r, g, b -> g > 70 && g > r + 25 && g > b + 20 }

    /**
     * Kırpmada rakip balonu / durum balonu (doygun mavi/mor/mercan kaplama) varsa,
     * harfin 16x16 parmak izi ızgarasında örtülen bitleri işaretleyen maskeyi döner.
     */
    fun balloonOcclusionMask(bmp: Bitmap): BooleanArray? =
        buildOcclusionMask(bmp, minCount = 20) { r, g, b -> FrameStabilizer.isBalloonOverlayColor(r, g, b) }

    private fun buildOcclusionMask(
        bmp: Bitmap,
        minCount: Int,
        matcher: (r: Int, g: Int, b: Int) -> Boolean
    ): BooleanArray? {
        val w = bmp.width; val h = bmp.height
        if (w < 8 || h < 8) return null
        val occBox = findMatchedBox(bmp, w, h, minCount, matcher) ?: return null
        val ink = inkMask(bmp) ?: return null
        val inkBox = findInkBox(ink, w, h) ?: return null
        val bw = inkBox[2] - inkBox[0] + 1
        val bh = inkBox[3] - inkBox[1] + 1
        val mask = BooleanArray(N * N)
        var occ = 0
        for (j in 0 until N) for (i in 0 until N) {
            val sx0 = inkBox[0] + i * bw / N
            val sx1 = maxOf(sx0 + 1, inkBox[0] + (i + 1) * bw / N)
            val sy0 = inkBox[1] + j * bh / N
            val sy1 = maxOf(sy0 + 1, inkBox[1] + (j + 1) * bh / N)
            if (sx1 > occBox[0] && sx0 <= occBox[2] && sy1 > occBox[1] && sy0 <= occBox[3]) {
                mask[j * N + i] = true
                occ++
            }
        }
        return if (occ > 0) mask else null
    }

    private fun findMatchedBox(
        bmp: Bitmap,
        w: Int,
        h: Int,
        minCount: Int,
        matcher: (r: Int, g: Int, b: Int) -> Boolean
    ): IntArray? {
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        var gx0 = w; var gy0 = h; var gx1 = -1; var gy1 = -1; var hitCnt = 0
        for (y in 0 until h) for (x in 0 until w) {
            val p = px[y * w + x]
            if (matcher((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)) {
                hitCnt++
                if (x < gx0) gx0 = x
                if (x > gx1) gx1 = x
                if (y < gy0) gy0 = y
                if (y > gy1) gy1 = y
            }
        }
        if (hitCnt < minCount) return null
        val pad = maxOf(2, minOf(w, h) / 30)
        return intArrayOf(
            (gx0 - pad).coerceAtLeast(0),
            (gy0 - pad).coerceAtLeast(0),
            (gx1 + pad).coerceAtMost(w - 1),
            (gy1 + pad).coerceAtMost(h - 1)
        )
    }

    private fun findInkBox(ink: BooleanArray, w: Int, h: Int): IntArray? {
        var x0 = w; var y0 = h; var x1 = -1; var y1 = -1; var cnt = 0
        for (y in 0 until h) for (x in 0 until w) {
            if (!ink[y * w + x]) continue
            cnt++
            if (x < x0) x0 = x
            if (x > x1) x1 = x
            if (y < y0) y0 = y
            if (y > y1) y1 = y
        }
        return if (cnt >= 30 && x1 - x0 >= 5 && y1 - y0 >= 6) intArrayOf(x0, y0, x1, y1) else null
    }

    /**
     * Koyu mürekkep maskesi; kenara değen parçalar (ok üçgeni, hücre çizgisi, komşu hücre) silinmiş.
     * Kontrast yoksa (harf yok) null.
     */
    private fun inkMask(bmp: Bitmap): BooleanArray? {
        val w = bmp.width; val h = bmp.height
        if (w < 8 || h < 8) return null
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val lum = IntArray(w * h)
        val hist = IntArray(256)
        val greenBadge = BooleanArray(w * h)
        var mn = 255; var mx = 0; var sum = 0L; var greenTilePx = 0
        var mnNoBadge = 255; var sumNoBadge = 0L; var cntNoBadge = 0
        for (i in px.indices) {
            val p = px[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val l = (r * 30 + g * 59 + b * 11) / 100
            lum[i] = l
            hist[l]++
            if (l < mn) mn = l
            if (l > mx) mx = l
            sum += l
            val isGreenDom = g > r + 20 && g > b + 10
            if (isGreenDom) {
                greenBadge[i] = true
            } else {
                if (l < mnNoBadge) mnNoBadge = l
                sumNoBadge += l
                cntNoBadge++
            }
            if (g > r + 35 && g > b + 20 && g in 100..215 && r < 120) greenTilePx++
        }
        val ink: BooleanArray
        if (greenTilePx * 4 >= px.size && mx >= 220) {
            // Maç Özeti'ndeki yeşil karo üzerinde beyaz harf: parlak mürekkep modu.
            val p50Target = px.size / 2
            var acc = 0; var bg = 134
            for (v in 0..255) {
                acc += hist[v]
                if (acc >= p50Target) { bg = v; break }
            }
            if (mx - bg < 50) return null
            val thr = bg + (mx - bg) * 0.5
            ink = BooleanArray(w * h) { lum[it] > thr }
        } else {
            // Arka plan parlaklığını (90. yüzdelik) kullan; 'M' gibi kalın harfler soluk rafta
            // ortalamayı aşağı çekip gerçek kontrastı maskelemesin.
            // Yeşil "+1"/"+"5 puan rozetleri koyu mürekkep sayılmaz (harf mürekkebi nötr koyu/siyahtır).
            val p90Target = (px.size * 9) / 10
            var acc = 0; var bg = 255
            for (v in 0..255) {
                acc += hist[v]
                if (acc >= p90Target) { bg = v; break }
            }
            val effMn = if (cntNoBadge > 0) mnNoBadge else mn
            val mean = if (cntNoBadge > 0) sumNoBadge.toDouble() / cntNoBadge else sum.toDouble() / px.size
            // Maç Özeti'ndeki silik gri harfler (#BBBBBB) beyaz arka planda ~68 kontrast verir.
            val minContrast = if (bg >= 235) 45 else 60
            if (bg - effMn < minContrast) return null      // kontrast yok: harf yok
            val thr = effMn + (mean - effMn) * 0.5         // koyu mürekkep eşiği
            ink = BooleanArray(w * h) { !greenBadge[it] && lum[it] < thr }
        }

        // Kenara değen mürekkep parçalarını sil (kenardan başlayıp yayılarak).
        val stack = IntArray(w * h)
        var sp = 0
        fun seed(i: Int) {
            if (ink[i]) { ink[i] = false; stack[sp++] = i }
        }
        for (x in 0 until w) { seed(x); seed((h - 1) * w + x) }
        for (y in 0 until h) { seed(y * w); seed(y * w + w - 1) }
        while (sp > 0) {
            val i = stack[--sp]
            val x = i % w; val y = i / w
            if (x > 0) seed(i - 1)
            if (x < w - 1) seed(i + 1)
            if (y > 0) seed(i - w)
            if (y < h - 1) seed(i + w)
        }
        return ink
    }

    /** Harfin üstünde/altında ayrı duran küçük işaretler (Ö/Ü/İ noktaları, Ğ şapkası, Ç/Ş çengeli). */
    class Marks(val above: Int, val below: Int, val roomAbove: Boolean)

    /**
     * Geniş kırpılmış harf görüntüsünde ana gövdenin (en büyük parça) üstünde ve altında ayrı duran
     * küçük parçaları sayar. Parmak izi dar kırpıldığı için noktalar çoğu zaman kesilir; Ö'nün O,
     * İ'nin I sanılmasını bu kontrol düzeltir. Harf bulunamazsa null.
     */
    fun marks(bmp: Bitmap): Marks? {
        val w = bmp.width; val h = bmp.height
        val ink = inkMask(bmp) ?: return null
        val label = IntArray(w * h)
        val cnt = ArrayList<Int>(); val bx0 = ArrayList<Int>(); val by0 = ArrayList<Int>()
        val bx1 = ArrayList<Int>(); val by1 = ArrayList<Int>()
        val stack = IntArray(w * h)
        for (start in 0 until w * h) {
            if (!ink[start] || label[start] != 0) continue
            val id = cnt.size + 1
            var n = 0; var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
            var sp = 0
            label[start] = id; stack[sp++] = start
            while (sp > 0) {
                val i = stack[--sp]
                val x = i % w; val y = i / w
                n++
                if (x < x0) x0 = x
                if (x > x1) x1 = x
                if (y < y0) y0 = y
                if (y > y1) y1 = y
                if (x > 0 && ink[i - 1] && label[i - 1] == 0) { label[i - 1] = id; stack[sp++] = i - 1 }
                if (x < w - 1 && ink[i + 1] && label[i + 1] == 0) { label[i + 1] = id; stack[sp++] = i + 1 }
                if (y > 0 && ink[i - w] && label[i - w] == 0) { label[i - w] = id; stack[sp++] = i - w }
                if (y < h - 1 && ink[i + w] && label[i + w] == 0) { label[i + w] = id; stack[sp++] = i + w }
            }
            cnt.add(n); bx0.add(x0); by0.add(y0); bx1.add(x1); by1.add(y1)
        }
        if (cnt.isEmpty()) return null
        val m = cnt.indices.maxByOrNull { cnt[it] } ?: return null
        if (cnt[m] < 30) return null
        val mw = bx1[m] - bx0[m] + 1
        val mh = by1[m] - by0[m] + 1
        if (mh < h * 0.25) return null
        val slack = maxOf(mw * 0.2, mh * 0.15)
        val minN = maxOf(4, (cnt[m] * 0.01).toInt())
        var above = 0; var below = 0
        for (k in cnt.indices) {
            if (k == m) continue
            if (cnt[k] < minN || cnt[k] > cnt[m] * 0.35) continue      // leke ya da ikinci büyük parça
            if (bx1[k] < bx0[m] - slack || bx0[k] > bx1[m] + slack) continue
            if (by1[k] < by0[m] + mh * 0.05) above++
            else if (by0[k] > by1[m] - mh * 0.05) below++
        }
        return Marks(above, below, by0[m] >= mh * 0.25)
    }

    /**
     * Şablonla bulunan harfi işaretlere göre düzeltir: O+nokta→Ö, U+nokta→Ü, I+nokta→İ, G+şapka→Ğ,
     * C+çengel→Ç, S+çengel→Ş. Üstte yer olduğu hâlde nokta yoksa Ö/Ü/İ/Ğ temel harfe döner.
     */
    fun fixDiacritic(ch: Char, mk: Marks?): Char {
        if (mk == null) return ch
        return when (ch) {
            'O' -> if (mk.above > 0) 'Ö' else ch
            'U' -> if (mk.above > 0) 'Ü' else ch
            'I' -> if (mk.above > 0) 'İ' else ch
            'G' -> if (mk.above > 0) 'Ğ' else ch
            'C' -> if (mk.below > 0) 'Ç' else ch
            'S' -> if (mk.below > 0) 'Ş' else ch
            'Ö' -> if (mk.above == 0 && mk.roomAbove) 'O' else ch
            'Ü' -> if (mk.above == 0 && mk.roomAbove) 'U' else ch
            'İ' -> if (mk.above == 0 && mk.roomAbove) 'I' else ch
            'Ğ' -> if (mk.above == 0 && mk.roomAbove) 'G' else ch
            else -> ch
        }
    }
}

/**
 * Harf şablonları: parmak izi -> harf. Telefonda kalıcı saklanır.
 * Aynı harf için birden fazla şablon tutulabilir (raf ve tahta boyutları farklı olabilir).
 */
class LetterDb private constructor(
    ctx: Context,
    database: CrossUpDatabase
) {
    private class T(val fp: Fp, val ch: Char)

    private val dir = ctx.filesDir
    private val dao = database.letterDao()
    private val metaDao = database.syncMetaDao()
    private val storage = AtomicJsonFile(File(dir, "letters.json"), "LetterDb")
    private val list = ArrayList<T>()

    @Volatile
    private var loaded = false

    @Volatile
    private var cachedSize = 0

    companion object {
        /** Bu farktan (256 bit + en/boy cezası) büyükse eşleşme sayılmaz. */
        const val MAX_DIST = 22
        /** En iyi harf ile ikinci en iyi FARKLI harf arasında en az bu fark olmalı. */
        const val MARGIN = 8

        internal fun create(ctx: Context, database: CrossUpDatabase): LetterDb =
            LetterDb(ctx.applicationContext, database)

        fun get(ctx: Context): LetterDb = AppContainer.from(ctx).letterDb

        fun dist(a: Fp, b: Fp): Int {
            var d = 0
            val n = minOf(a.bits.length, b.bits.length)
            for (i in 0 until n) if (a.bits[i] != b.bits[i]) d++
            return d + (abs(a.aspect - b.aspect) * 40f).toInt()
        }
    }

    /** Arka plan iş parçacığında Room/JSON şablonlarını tembel olarak yükler. */
    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        val dbRes = runCatching { dao.getAll() }
        if (dbRes.isFailure) {
            GameLog.e("LetterDb", "Room okuma hatası (thread=${Thread.currentThread().name})", dbRes.exceptionOrNull())
            if (Looper.myLooper() == Looper.getMainLooper()) return
        }
        val rows = dbRes.getOrDefault(emptyList())
        if (rows.isNotEmpty()) {
            for (r in rows) {
                if (r.letter.isNotEmpty()) list.add(T(Fp(r.bits, r.aspect), r.letter[0]))
            }
            val pruned = pruneConflictingDuplicates()
            cachedSize = list.size
            if (pruned > 0) save()
            loaded = true
            GameLog.i("LetterDb", "yüklendi (Room): ${list.size} harf şablonu (${counts()})")
        } else {
            val loadedJson = storage.read { text ->
                val a = JSONArray(text)
                val parsed = ArrayList<T>(a.length())
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    parsed.add(T(Fp(o.getString("b"), o.getDouble("a").toFloat()), o.getString("c")[0]))
                }
                parsed
            }
            loadedJson.value?.let { list.addAll(it) }
            val pruned = pruneConflictingDuplicates()
            cachedSize = list.size
            if (list.isNotEmpty()) {
                save()
                runCatching {
                    if (storage.file.exists()) {
                        storage.file.renameTo(File(dir, "letters.json.migrated"))
                    }
                }
            } else if (pruned > 0) {
                save()
            }
            loaded = true
            GameLog.i(
                "LetterDb",
                "yüklendi (JSON→Room): ${list.size} harf şablonu " +
                    "(ana dosya ok=${loadedJson.primaryOk}, yedekten=${loadedJson.fromBackup}) (${counts()})"
            )
        }
    }

    /** Teşhis: hangi harften kaç şablon var. */
    @Synchronized
    fun counts(): String {
        ensureLoaded()
        val m = java.util.TreeMap<Char, Int>()
        for (t in list) m[t.ch] = (m[t.ch] ?: 0) + 1
        return m.entries.joinToString(" ") { "${it.key}:${it.value}" }
    }

    /** Teşhis: bu parmak izine en yakın 3 FARKLI harf ve mesafeleri. */
    @Synchronized
    fun explain(fp: Fp): String {
        ensureLoaded()
        if (list.isEmpty()) return "şablon yok"
        val per = HashMap<Char, Int>()
        for (t in list) {
            val d = dist(fp, t.fp)
            val old = per[t.ch]
            if (old == null || d < old) per[t.ch] = d
        }
        return per.entries.sortedBy { it.value }.take(3).joinToString(" ") { "${it.key}=${it.value}" }
    }

    /** Eşleşen harfi döner; emin değilse null. */
    @Synchronized
    fun match(fp: Fp, maxDist: Int = MAX_DIST, margin: Int = MARGIN): Char? {
        ensureLoaded()
        if (list.isEmpty()) return null
        val per = HashMap<Char, Int>()
        for (t in list) {
            val d = dist(fp, t.fp)
            val old = per[t.ch]
            if (old == null || d < old) per[t.ch] = d
        }
        val sorted = per.entries.sortedBy { it.value }
        val best = sorted[0]
        val second = sorted.getOrNull(1)?.value ?: Int.MAX_VALUE
        return if (best.value <= maxDist && second - best.value >= margin) best.key else null
    }

    /** Biraz gevşek eşleşme (tahtadaki harfler için): eşik ve fark şartı daha esnek. */
    fun matchRelaxed(fp: Fp): Char? = match(fp, 40, 3)

    /**
     * Rozet vb. ile kısmen kapanmış harf eşleştirme: occluded[i] == true olan bitler yoksayılır,
     * görünür bitlerdeki Hamming mesafesi 256 bite ölçeklenir (en/boy cezası uygulanmaz).
     */
    @Synchronized
    fun matchMasked(fp: Fp, occluded: BooleanArray, maxDist: Int = 20, margin: Int = 6): Char? {
        ensureLoaded()
        if (list.isEmpty()) return null
        var visible = 0
        val n = minOf(fp.bits.length, occluded.size)
        for (i in 0 until n) if (!occluded[i]) visible++
        if (visible < 128) return null
        val per = HashMap<Char, Int>()
        for (t in list) {
            val m = minOf(n, t.fp.bits.length)
            var d = 0
            for (i in 0 until m) if (!occluded[i] && fp.bits[i] != t.fp.bits[i]) d++
            val scaled = d * 256 / visible
            val old = per[t.ch]
            if (old == null || scaled < old) per[t.ch] = scaled
        }
        val sorted = per.entries.sortedBy { it.value }
        val best = sorted[0]
        val second = sorted.getOrNull(1)?.value ?: Int.MAX_VALUE
        return if (best.value <= maxDist && second - best.value >= margin) best.key else null
    }

    /**
     * En yakın şablonun harfi. Fark şartı yok; sadece mesafe sınırı var.
     * Raf karoları her zaman harftir, bu yüzden raf için kullanılır.
     */
    @Synchronized
    fun nearest(fp: Fp, maxDist: Int): Char? {
        ensureLoaded()
        var bestCh: Char? = null
        var best = Int.MAX_VALUE
        for (t in list) {
            val d = dist(fp, t.fp)
            if (d < best) { best = d; bestCh = t.ch }
        }
        return if (bestCh != null && best <= maxDist) bestCh else null
    }

    /** 29 harfin hepsi kayıtlı mı? (Öyleyse artık kullanıcıya harf sorulmaz.) */
    fun isComplete(): Boolean = hasAll(TR_ALPHABET)

    /** Verilen alfabenin TÜM harfleri için en az bir şablon kayıtlı mı? */
    @Synchronized
    fun hasAll(alphabet: String): Boolean {
        ensureLoaded()
        val have = HashSet<Char>()
        for (t in list) have.add(t.ch)
        return alphabet.all { it in have }
    }

    /** Doğrulanmış harfi şablon olarak kaydeder (çok benzer şablon varsa eklemez). */
    @Synchronized
    fun learn(fp: Fp, ch: Char) {
        ensureLoaded()
        val added = add(fp, ch)
        if (added) {
            cachedSize = list.size
            save()
        }
        GameLog.i("LetterDb", "öğrenildi: '$ch' ${if (added) "YENİ şablon eklendi" else "(çok benzer şablon zaten var, eklenmedi)"} | toplam=${list.size}")
    }

    private fun add(fp: Fp, ch: Char): Boolean {
        if (list.any { it.ch == ch && dist(it.fp, fp) <= 4 }) return false
        list.add(T(fp, ch))
        return true
    }

    /** Kilitsiz önbellek şablon sayısı (UI bloklamaz). */
    fun peekSize(): Int = cachedSize

    @Synchronized
    fun size(): Int {
        ensureLoaded()
        return list.size
    }

    /** Yerel değişiklik sürüm sayacını döner (artımlı senkronizasyon için). */
    @Synchronized
    fun localRevision(): Long {
        ensureLoaded()
        return runCatching { metaDao.get("letters")?.revision ?: 0L }.getOrDefault(0L)
    }

    /** Kayıtlı tüm harf şablonlarını hem bellekten hem diskten siler. */
    @Synchronized
    fun clear() {
        ensureLoaded()
        list.clear()
        cachedSize = 0
        runCatching {
            dao.deleteAll()
            metaDao.bumpRevision("letters")
        }.onFailure { GameLog.e("LetterDb", "Room sıfırlama hatası", it) }
        storage.deleteAll()
        GameLog.i("LetterDb", "harf şablonları sıfırlandı")
    }

    /** Bulut eşitleme için tüm şablonları JSON olarak verir. */
    @Synchronized
    fun snapshot(): JSONArray {
        ensureLoaded()
        return toJsonArray()
    }

    /**
     * Yanlış etiketlenmiş kopya şablonları temizler: farklı iki harfin neredeyse özdeş
     * (mesafe <= 8) şablonu varsa ve birinin tek şablonu varken diğerinin kendine ait
     * ayrı bir şablonu daha (mesafe > MAX_DIST) varsa, çakışan fazlalık şablon silinir.
     */
    private fun pruneConflictingDuplicates(): Int {
        var removed = 0
        while (true) {
            val counts = HashMap<Char, Int>()
            for (t in list) counts[t.ch] = (counts[t.ch] ?: 0) + 1
            var dropIdx = -1
            var dropCh = ' '
            var keepCh = ' '
            var dropDist = 0
            outer@ for (i in list.indices) {
                val ti = list[i]
                if ((counts[ti.ch] ?: 0) <= 1) continue
                for (j in list.indices) {
                    if (i == j) continue
                    val tj = list[j]
                    if (tj.ch == ti.ch || (counts[tj.ch] ?: 0) != 1) continue
                    val d = dist(ti.fp, tj.fp)
                    if (d <= 8) {
                        val hasDistinctOwn = list.any { it !== ti && it.ch == ti.ch && dist(it.fp, tj.fp) > MAX_DIST }
                        if (hasDistinctOwn) {
                            dropIdx = i; dropCh = ti.ch; keepCh = tj.ch; dropDist = d
                            break@outer
                        }
                    }
                }
            }
            if (dropIdx < 0) break
            list.removeAt(dropIdx)
            removed++
            GameLog.w("LetterDb", "çakışan hatalı şablon temizlendi: '$dropCh' (tek şablonlu '$keepCh' ile mesafe=$dropDist)")
        }
        return removed
    }

    /** JSON'daki şablonları birleştirerek ekler. Yeni eklenen şablon sayısını döner. */
    @Synchronized
    fun mergeJson(a: JSONArray): Int {
        ensureLoaded()
        val before = list.size
        var added = 0
        for (i in 0 until a.length()) {
            runCatching {
                val o = a.getJSONObject(i)
                val fp = Fp(o.getString("b"), o.getDouble("a").toFloat())
                if (add(fp, o.getString("c")[0])) added++
            }
        }
        val pruned = pruneConflictingDuplicates()
        cachedSize = list.size
        if (added > 0 || pruned > 0) save()
        val netAdded = (list.size - before).coerceAtLeast(0)
        GameLog.i("LetterDb", "buluttan birleştirme: +$netAdded şablon (toplam ${list.size})")
        return netAdded
    }

    private fun toJsonArray(): JSONArray {
        val a = JSONArray()
        for (t in list) a.put(JSONObject().put("b", t.fp.bits).put("a", t.fp.aspect.toDouble()).put("c", t.ch.toString()))
        return a
    }

    private fun save() {
        runCatching {
            val now = System.currentTimeMillis()
            val entities = list.map { t ->
                LetterEntity(
                    bits = t.fp.bits,
                    aspect = t.fp.aspect,
                    letter = t.ch.toString(),
                    updatedAt = now
                )
            }
            dao.replaceAll(entities)
            metaDao.bumpRevision("letters", now)
        }.onFailure { GameLog.e("LetterDb", "Room kaydetme hatası", it) }
    }
}
