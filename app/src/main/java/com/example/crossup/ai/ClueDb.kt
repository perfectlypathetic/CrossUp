package com.example.crossup.ai

import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import com.example.crossup.GameLog
import com.example.crossup.data.ClueEntity
import com.example.crossup.data.CrossUpDatabase
import com.example.crossup.di.AppContainer
import com.example.crossup.game.TR
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Sözlük yönetimi ekranında gösterilen tek bir öğrenilmiş ipucu-kelime kaydı. */
data class ClueRecord(
    val clueKey: String,
    val word: String,
    val isText: Boolean,
    val displayClue: String
)

/**
 * İpucu görüntüsü parmak izi -> cevap kelimeler. Telefonda kalıcı saklanır.
 * - Tek örnek (singleton): uygulama ve servis aynı veriyi kullanır.
 * - Güvenli yazma: önce .tmp'ye yaz, eskiyi .bak yap, sonra yerine koy.
 * - Bozuk dosya silinmez, "clues3.corrupt.*.json" adıyla saklanır.
 *
 * SÜRÜM 3 (parmak izi yenilendi):
 * Eski parmak izi (v2) bütün hücreyi 16x16'ya küçültüyordu. Yazılı ipuçlarında yazı hücrenin ortasında
 * küçük bir leke olduğu için FARKLI ipuçları (ör. "DEMİR SİMGESİ" ile "MİDE YARASI") aynı veya çok
 * yakın parmak izi veriyordu. Sonuç: yanlış ipucuna ait cevaplar birbirine karışıyordu
 * (tek harflilerde S,D,M gibi). Yeni parmak izi sadece YAZININ/RESMİN kapladığı kutuyu alır
 * (yazının hücre içindeki yeri önemsizleşir) ve en/boy oranını da içerir.
 * Eski (v2) kayıtlar bilerek yüklenmez; dosyası silinmeden "clues.v2-eski.json" adıyla saklanır.
 *
 * YENİ (v3 + "#" eki): Ölçüm gösterdi ki 256 bitlik parmak izi, kırpma 1-2 piksel kaysa bile
 * (tek bir sapma piksel mürekkep kutusunu değiştirir, bütün bitler kayar) aynı resmi farklı resimden
 * ayıramıyordu. Bu yüzden anahtarın sonuna "#<400 hane>" eklenir: 20x20 yumuşak (bulanık) mürekkep haritası.
 * Uç noktalar kırpılarak (yüzde 2-98) hesaplanır, karşılaştırırken ±2 hücre kaydırma payı vardır.
 * Eski kayıtlar (eki olmayan) bozulmaz; eski yöntemle eşleşmeye devam eder ve aynı ipucu tekrar öğrenilince
 * yeni parmak iziyle yükseltilir.
 */
class ClueDb private constructor(
    ctx: Context,
    database: CrossUpDatabase
) {
    private val dir = ctx.filesDir
    private val dao = database.clueDao()
    private val metaDao = database.syncMetaDao()
    private val storage = AtomicJsonFile(File(dir, "clues3.json"), TAG)
    private val map = HashMap<String, MutableSet<String>>()
    private val foldedTextIndex = HashMap<String, MutableSet<String>>()

    @Volatile
    private var loaded = false

    @Volatile
    private var cachedWordCount = 0

    /** Son içe aktarmada atlanan eski biçimli (v2) kayıt sayısı. */
    @Volatile var lastSkipped: Int = 0
        private set

    companion object {
        private const val N = 16
        private const val BITS = N * N
        private const val BIG = Int.MAX_VALUE / 4
        private const val BLANK = "BLANK"
        private const val TAG = "ClueDb"

        /**
         * Bu farka kadar (256 bit + en/boy cezası) aynı ipucu sayılır.
         * ÖLÇÜM (bulut dosyasındaki 212 kayıt): aynı resmin iki görünümü arasındaki fark 11-24 (ALA 19, N 23, SAÇ 24...),
         * farklı ipuçları arasındaki en küçük fark 31. Eski sınırlar (21 ve 18) aynı resmi kaçırıyordu; bu yüzden
         * resim her çıktığında yeniden "bilinmiyor" oluyordu.
         */
        const val MAX_DIST = 27
        /** 1-2 harflik cevaplarda hata çok pahalı: biraz daha sıkı, ama ölçülen en büyük aynı-resim farkının (N=23) üstünde. */
        const val MAX_DIST_SHORT = 26
        /** Yeni parmak izi ızgarası (DG x DG) ve uzunluğu. */
        private const val DG = 20

        /** İki ipucu anahtarının aynı ipucuna ait olup olmadığını kontrol eder (metin veya 256-bit görsel parmak izi). */
        fun sameKey(a: String, b: String): Boolean {
            if (a == b) return true
            if (a.startsWith("TXT:") || b.startsWith("TXT:")) return false
            if (a.length < BITS + 2 || b.length < BITS + 2 || a[BITS] != '@' || b[BITS] != '@') return false
            var diff = 0
            for (i in 0 until BITS) {
                if (a[i] != b[i]) {
                    diff++
                    if (diff > MAX_DIST) return false
                }
            }
            return true
        }
        private const val DLEN = DG * DG
        private const val SHIFT = 2
        private const val BIGD = 1e9

        /**
         * Yeni parmak izi mesafesi (0 = aynı, 1 = tamamen farklı) bu sınıra kadar aynı ipucu sayılır.
         * ÖLÇÜM (örnek ekran, 22 ipucu, 1-2 piksel kayma/boyut değişimi + gece ışığı/karartma):
         * aynı resim en çok 0.155, farklı ipuçları en az 0.229. Sınır ikisinin arasında.
         */
        const val DESC_LIMIT = 0.175
        /** 1-2 harflik cevaplarda daha sıkı. */
        const val DESC_LIMIT_SHORT = 0.17
        /** Kayıt sırasında sınırın bu kadarı içindeki anahtar "aynı ipucu" sayılıp birleştirilir. */
        const val MERGE_RATIO = 0.37
        /** En yakın iki farklı kayıt arasında oran farkı en az bu kadar olmalı, yoksa (ve cevapları farklıysa) belirsizdir. */
        const val AMBIGUOUS_RATIO = 0.2

        internal fun create(ctx: Context, database: CrossUpDatabase): ClueDb =
            ClueDb(ctx.applicationContext, database)

        fun get(ctx: Context): ClueDb = AppContainer.from(ctx).clueDb

        fun isTextKey(k: String) = isText(k)
        fun isVisualKey(k: String) = isVisual(k)

        private fun isText(k: String) = k.startsWith("TXT:") && k.length > 4
        private fun isVisual(k: String) = k.length > BITS + 1 && k[BITS] == '@'
        private fun isValid(k: String) = isText(k) || isVisual(k)

        /** Anahtarın en/boy sayısı ("@" ile "#" arası). */
        private fun aspectOf(k: String): Int? {
            if (!isVisual(k)) return null
            val e = k.indexOf('#').let { if (it < 0) k.length else it }
            return k.substring(BITS + 1, e).toIntOrNull()
        }

        /** Yeni parmak izi (400 hane); eski biçimli anahtarlarda yok. */
        private fun descOf(k: String): String? {
            if (!isVisual(k)) return null
            val i = k.indexOf('#')
            return if (i >= 0 && k.length - i - 1 == DLEN) k.substring(i + 1) else null
        }

        private fun decode(d: String) = IntArray(DLEN) { (d[it] - '0').coerceIn(0, 9) }

        /** OCR nokta/çengel (ı/ö/ü/ş/ç/ğ/â/î/û/ì…) ve boşluk farklarını tolere eden katlanmış metin anahtarı. */
        private fun foldText(k: String): String {
            val sb = StringBuilder(k.length)
            for (i in 4 until k.length) {
                when (val c = k[i]) {
                    ' ', '\u0307' -> continue
                    'ı', 'î', 'ì', 'í', 'ï' -> sb.append('i')
                    'ö', 'ò', 'ó', 'ô' -> sb.append('o')
                    'ü', 'û', 'ù', 'ú' -> sb.append('u')
                    'ş' -> sb.append('s')
                    'ç' -> sb.append('c')
                    'ğ' -> sb.append('g')
                    'â', 'à', 'á', 'ä' -> sb.append('a')
                    'è', 'é', 'ê', 'ë' -> sb.append('e')
                    'ñ' -> sb.append('n')
                    else -> sb.append(c)
                }
            }
            return sb.toString()
        }

        /** Log için kısa ipucu kimliği: parmak izinin özeti + en/boy veya metin özeti. */
        fun shortId(k: String): String = when {
            k.startsWith("TXT:") -> "txt:" + k.removePrefix("TXT:").take(24)
            !isValid(k) -> k
            else -> Integer.toHexString(k.hashCode()) + "@" + (aspectOf(k) ?: 0)
        }

        /** Kullanıcı arayüzünde gösterilecek okunaklı ipucu etiketi. */
        fun displayClue(k: String): String = when {
            isText(k) -> k.removePrefix("TXT:")
            isVisual(k) -> "Görsel ipucu (#${shortId(k)})"
            else -> shortId(k)
        }

        /** Yazılı ipucu metninden normalize edilmiş veritabanı anahtarı üretir; anlamlı yazı (<3 harf) veya resimli ek çıkarma (b- / -ak) yoksa null. */
        fun textKey(text: String): String? {
            // Resimli harf çıkarma ipuçları ("B- -AK", "Y-", "-Ğ") görsel anahtarla saklanmalı;
            // farklı resimlerde aynı ekler (b- ... -ak) çakışabilir.
            if (Regex("(?:^|\\s)-\\p{L}|\\p{L}-(?:\\s|$)").containsMatchIn(text)) return null
            val norm = text.lowercase(java.util.Locale("tr", "TR"))
                .replace(Regex("[^\\p{L}\\p{Nd}_]+"), " ")
                .trim()
            // Rakam içeren resimli ipuçları (ör. sudoku "7 3 8...") metin anahtarı olmamalı.
            val letterCount = norm.count { it.isLetter() }
            return if (letterCount >= 3) "TXT:$norm" else null
        }
    }

    /** Arka plan iş parçacığında Room/JSON verisini tembel olarak yükler. Ana iş parçacığında Room sorgusu bloklanırsa yüklenmiş sayılmaz. */
    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        // Eski (v2) dosyayı yükleme; sadece yan tarafa al.
        runCatching {
            val old = File(dir, "clues.json")
            if (old.exists()) {
                val target = File(dir, "clues.v2-eski.json")
                if (!target.exists()) old.renameTo(target) else old.delete()
            }
            File(dir, "clues.json.bak").let { if (it.exists()) it.delete() }
        }

        val dbRes = runCatching { dao.getAll() }
        if (dbRes.isFailure) {
            GameLog.e(TAG, "Room okuma hatası (thread=${Thread.currentThread().name})", dbRes.exceptionOrNull())
            if (Looper.myLooper() == Looper.getMainLooper()) return
        }
        val rows = dbRes.getOrDefault(emptyList())
        if (rows.isNotEmpty()) {
            for (row in rows) {
                val set = map.getOrPut(row.clueKey) { HashSet() }
                if (set.add(row.word)) cachedWordCount++
                indexTextKey(row.clueKey)
            }
            loaded = true
            GameLog.i(TAG, "yüklendi (Room): ${map.size} ipucu kaydı, $cachedWordCount kelime")
        } else {
            val loadedJson = storage.read { parse(it) }
            loadedJson.value?.let { imported ->
                for ((k, words) in imported) {
                    val set = map.getOrPut(k) { HashSet() }
                    for (w in words) if (set.add(w)) cachedWordCount++
                    indexTextKey(k)
                }
                if (map.isNotEmpty()) {
                    persistAllToRoom(System.currentTimeMillis())
                    runCatching {
                        if (storage.file.exists()) {
                            storage.file.renameTo(File(dir, "clues3.json.migrated"))
                        }
                    }
                }
            }
            loaded = true
            GameLog.i(
                TAG,
                "yüklendi (JSON→Room): ${map.size} ipucu kaydı, $cachedWordCount kelime " +
                    "(ana dosya ok=${loadedJson.primaryOk}, yedekten=${loadedJson.fromBackup}, atlanan eski kayıt=$lastSkipped)"
            )
        }
    }

    private fun indexTextKey(k: String) {
        if (isText(k)) foldedTextIndex.getOrPut(foldText(k)) { HashSet() }.add(k)
    }

    private fun unindexTextKey(k: String) {
        if (!isText(k)) return
        val f = foldText(k)
        val bucket = foldedTextIndex[f] ?: return
        bucket.remove(k)
        if (bucket.isEmpty()) foldedTextIndex.remove(f)
    }

    private fun recountWords() {
        cachedWordCount = map.values.sumOf { it.size }
    }

    private fun parse(text: String): HashMap<String, MutableSet<String>> = parseObj(JSONObject(text))

    /** Geçerli (v3) anahtarları okur; eski biçimli anahtarlar atlanır ve sayılır. */
    private fun parseObj(o: JSONObject): HashMap<String, MutableSet<String>> {
        val r = HashMap<String, MutableSet<String>>()
        var skipped = 0
        for (k in o.keys()) {
            if (!isValid(k)) { skipped++; continue }
            val a = o.getJSONArray(k)
            r[k] = (0 until a.length()).map { a.getString(it) }.toMutableSet()
        }
        lastSkipped = skipped
        return r
    }

    /**
     * Parmak izi = "<256 bit>@<en/boy*100>".
     * 1) Arka plan rengi (kenarların ortancası) bulunur, ondan belirgin farklı pikseller "mürekkep" sayılır.
     * 2) Hücre çizgisi gibi kenara değen parçalar silinir (yazı/resim kalır).
     * 3) Mürekkebin kapladığı en küçük kutu 16x16'ya bölünür; ortalamadan yoğun bloklar 1 olur.
     * Hiç mürekkep yoksa "BLANK" döner (kaydedilmez, aranmaz).
     */
    fun key(clue: Bitmap): String {
        val w = clue.width
        val h = clue.height
        if (w < 12 || h < 12) return BLANK
        val px = IntArray(w * h)
        clue.getPixels(px, 0, w, 0, 0, w, h)

        val m = (minOf(w, h) * 6 / 100).coerceAtLeast(2)
        val x0 = m; val x1 = w - m          // [x0, x1)
        val y0 = m; val y1 = h - m
        val iw = x1 - x0; val ih = y1 - y0
        if (iw < 8 || ih < 8) return BLANK

        // Arka plan: iç kutunun kenar piksellerinin kanal bazında ortancası.
        val rs = ArrayList<Int>(); val gs = ArrayList<Int>(); val bs = ArrayList<Int>()
        fun addBorder(x: Int, y: Int) {
            val p = px[y * w + x]
            rs.add((p shr 16) and 0xFF); gs.add((p shr 8) and 0xFF); bs.add(p and 0xFF)
        }
        for (x in x0 until x1) { addBorder(x, y0); addBorder(x, y1 - 1) }
        for (y in y0 until y1) { addBorder(x0, y); addBorder(x1 - 1, y) }
        rs.sort(); gs.sort(); bs.sort()
        val br = rs[rs.size / 2]; val bg = gs[gs.size / 2]; val bb = bs[bs.size / 2]

        // Mürekkep maskesi (iç kutu).
        val ink = BooleanArray(iw * ih)
        var inkCount = 0
        for (y in 0 until ih) for (x in 0 until iw) {
            val p = px[(y + y0) * w + (x + x0)]
            val d = abs(((p shr 16) and 0xFF) - br) + abs(((p shr 8) and 0xFF) - bg) + abs((p and 0xFF) - bb)
            if (d > 90) { ink[y * iw + x] = true; inkCount++ }
        }
        if (inkCount < 20) return BLANK

        // Kenara değen parçaları sil (bölünmüş hücrenin ayırıcı çizgisi, komşu hücre kenarı...).
        val cleaned = ink.copyOf()
        val stack = IntArray(iw * ih)
        var sp = 0
        fun seed(i: Int) { if (cleaned[i]) { cleaned[i] = false; stack[sp++] = i } }
        for (x in 0 until iw) { seed(x); seed((ih - 1) * iw + x) }
        for (y in 0 until ih) { seed(y * iw); seed(y * iw + iw - 1) }
        while (sp > 0) {
            val i = stack[--sp]
            val x = i % iw; val y = i / iw
            if (x > 0) seed(i - 1)
            if (x < iw - 1) seed(i + 1)
            if (y > 0) seed(i - iw)
            if (y < ih - 1) seed(i + iw)
        }
        var cleanCount = 0
        for (b in cleaned) if (b) cleanCount++
        // Resimli ipucunda her şey kenara bağlı olabilir: o zaman temizlenmemiş maskeyi kullan.
        val use = if (cleanCount >= 20 && cleanCount * 4 >= inkCount) cleaned else ink

        var bx0 = iw; var by0 = ih; var bx1 = -1; var by1 = -1
        for (y in 0 until ih) for (x in 0 until iw) {
            if (use[y * iw + x]) {
                if (x < bx0) bx0 = x
                if (x > bx1) bx1 = x
                if (y < by0) by0 = y
                if (y > by1) by1 = y
            }
        }
        if (bx1 < bx0 || by1 < by0) return BLANK
        val bw = bx1 - bx0 + 1
        val bh = by1 - by0 + 1

        val cov = DoubleArray(BITS)
        for (j in 0 until N) {
            val sy0 = by0 + j * bh / N
            val sy1 = maxOf(sy0 + 1, by0 + (j + 1) * bh / N)
            for (i in 0 until N) {
                val sx0 = bx0 + i * bw / N
                val sx1 = maxOf(sx0 + 1, bx0 + (i + 1) * bw / N)
                var on = 0; var tot = 0
                for (y in sy0 until minOf(sy1, ih)) for (x in sx0 until minOf(sx1, iw)) {
                    tot++
                    if (use[y * iw + x]) on++
                }
                cov[j * N + i] = if (tot > 0) on.toDouble() / tot else 0.0
            }
        }
        val mean = cov.average()
        val bits = String(CharArray(BITS) { if (cov[it] > mean) '1' else '0' })
        val aspect = ((bw.toDouble() / bh) * 100).roundToInt().coerceIn(1, 9999)
        val oldKey = "$bits@$aspect"
        val desc = descriptor(px, w, x0, y0, iw, ih, br, bg, bb)
        return if (desc != null) "$oldKey#$desc" else oldKey
    }

    /** Histogramdan yüzdelik (numpy "linear" ile aynı). */
    private fun percentile(hist: IntArray, n: Int, q: Double): Double {
        val p = q * (n - 1)
        val lo = p.toInt()
        val frac = p - lo
        fun at(r: Int): Int {
            var c = 0
            for (i in hist.indices) { c += hist[i]; if (c > r) return i }
            return hist.size - 1
        }
        val a = at(lo)
        val b = at(minOf(lo + 1, n - 1))
        return a + (b - a) * frac
    }

    /**
     * YENİ PARMAK İZİ: kaymaya/boyuta dayanıklı 20x20 yumuşak mürekkep haritası ("0".."9" ile 400 hane).
     * 1) Arka plandan farkı (brightness'a göre ölçeklenmiş) "mürekkep yoğunluğu" yapılır.
     * 2) Yoğun piksellerin kutusu yüzde 2-98 ile kırpılarak bulunur (tek tük aykırı piksel kutuyu bozamaz).
     * 3) Kutu 20x20'ye alan ortalamasıyla küçültülür, hafifçe bulanıklaştırılır.
     */
    private fun descriptor(px: IntArray, w: Int, x0: Int, y0: Int, iw: Int, ih: Int, br: Int, bg: Int, bb: Int): String? {
        val n = iw * ih
        val d = IntArray(n)
        val hist = IntArray(766)
        for (y in 0 until ih) for (x in 0 until iw) {
            val p = px[(y + y0) * w + (x + x0)]
            val v = abs(((p shr 16) and 0xFF) - br) + abs(((p shr 8) and 0xFF) - bg) + abs((p and 0xFF) - bb)
            d[y * iw + x] = v
            hist[v]++
        }
        val scale = maxOf(percentile(hist, n, 0.97), 60.0)
        val soft = FloatArray(n) { minOf(d[it] / scale, 1.0).toFloat() }

        val xh = IntArray(iw)
        val yh = IntArray(ih)
        var cnt = 0
        for (y in 0 until ih) for (x in 0 until iw) {
            if (soft[y * iw + x] > 0.35f) { xh[x]++; yh[y]++; cnt++ }
        }
        if (cnt < 20) return null
        val bx0 = percentile(xh, cnt, 0.02).toInt()
        val bx1 = minOf(percentile(xh, cnt, 0.98).toInt() + 1, iw)
        val by0 = percentile(yh, cnt, 0.02).toInt()
        val by1 = minOf(percentile(yh, cnt, 0.98).toInt() + 1, ih)
        val sw = bx1 - bx0
        val sh = by1 - by0
        if (sw < 2 || sh < 2) return null

        // Alan ortalamasıyla DG x DG'ye küçült (kesirli piksel ağırlıklarıyla).
        val out = DoubleArray(DLEN)
        for (j in 0 until DG) {
            val ys = by0 + j * sh.toDouble() / DG
            val ye = by0 + (j + 1) * sh.toDouble() / DG
            for (i in 0 until DG) {
                val xs = bx0 + i * sw.toDouble() / DG
                val xe = bx0 + (i + 1) * sw.toDouble() / DG
                var tot = 0.0
                var ws = 0.0
                for (yy in floor(ys).toInt() until ceil(ye).toInt()) {
                    if (yy >= ih) continue
                    val wy = minOf(yy + 1.0, ye) - maxOf(yy.toDouble(), ys)
                    if (wy <= 0.0) continue
                    for (xx in floor(xs).toInt() until ceil(xe).toInt()) {
                        if (xx >= iw) continue
                        val wx = minOf(xx + 1.0, xe) - maxOf(xx.toDouble(), xs)
                        if (wx <= 0.0) continue
                        tot += soft[yy * iw + xx] * wy * wx
                        ws += wy * wx
                    }
                }
                out[j * DG + i] = if (ws > 0.0) tot / ws else 0.0
            }
        }

        // Hafif bulanıklık (yatay sonra dikey), kenarlar uzatılır.
        fun at(src: DoubleArray, yy: Int, xx: Int) = src[yy.coerceIn(0, DG - 1) * DG + xx.coerceIn(0, DG - 1)]
        val k0 = 0.239
        val k1 = 0.522
        val hz = DoubleArray(DLEN)
        for (y in 0 until DG) for (x in 0 until DG) {
            hz[y * DG + x] = k0 * at(out, y, x - 1) + k1 * at(out, y, x) + k0 * at(out, y, x + 1)
        }
        val bl = DoubleArray(DLEN)
        for (y in 0 until DG) for (x in 0 until DG) {
            bl[y * DG + x] = k0 * at(hz, y - 1, x) + k1 * at(hz, y, x) + k0 * at(hz, y + 1, x)
        }
        val sb = StringBuilder(DLEN)
        for (v in bl) sb.append('0' + floor(v * 9 + 0.5).toInt().coerceIn(0, 9))
        return sb.toString()
    }

    /** Eski yöntem (256 bit + en/boy cezası). */
    private fun oldDist(a: String, b: String): Int {
        if (!isVisual(a) || !isVisual(b)) return BIG
        var d = 0
        for (i in 0 until BITS) if (a[i] != b[i]) d++
        val aa = aspectOf(a) ?: return BIG
        val bb = aspectOf(b) ?: return BIG
        return d + abs(aa - bb) / 5
    }

    /** Yeni yöntem: 20x20 haritalar, ±SHIFT hücre kaydırma payı, içeriğe göre normalleştirilmiş fark (0..1). */
    private fun descDist(a: IntArray, b: IntArray): Double {
        var best = Double.MAX_VALUE
        for (dy in -SHIFT..SHIFT) for (dx in -SHIFT..SHIFT) {
            var sa = 0
            var sm = 0
            val ys = maxOf(0, dy); val ye = DG + minOf(0, dy)
            val xs = maxOf(0, dx); val xe = DG + minOf(0, dx)
            for (y in ys until ye) {
                val ra = y * DG
                val rb = (y - dy) * DG
                for (x in xs until xe) {
                    val p = a[ra + x]
                    val q = b[rb + x - dx]
                    sa += abs(p - q)
                    sm += maxOf(p, q)
                }
            }
            val v = if (sm == 0) 1.0 else sa.toDouble() / sm
            if (v < best) best = v
        }
        return best
    }

    /** Kayıtların çözülmüş yeni parmak izleri (yoksa boş dizi). Sadece kayıt anahtarları için önbelleğe alınır. */
    private val recCache = HashMap<String, IntArray>()
    private fun recDecoded(k: String): IntArray =
        recCache.getOrPut(k) { descOf(k)?.let { decode(it) } ?: IntArray(0) }

    /**
     * Eşleşme ORANI: 1.0 = tam sınırda, küçük = daha benzer. İki tarafta da yeni parmak izi varsa o,
     * yoksa eski yöntem kullanılır (her biri kendi sınırına bölünür).
     */
    private fun score(qKey: String, qd: IntArray?, k: String, short: Boolean): Double {
        val rd = recDecoded(k)
        if (qd != null && rd.isNotEmpty()) {
            var s = descDist(qd, rd) / (if (short) DESC_LIMIT_SHORT else DESC_LIMIT)
            val aa = aspectOf(qKey)
            val bb = aspectOf(k)
            if (aa != null && bb != null) {
                val mx = maxOf(aa, bb)
                if (mx > 0) s += abs(aa - bb).toDouble() / mx
            }
            val od = oldDist(qKey, k)
            if (od < BIG && od > 32) {
                s += (od - 32).toDouble() / 25.0
            }
            return s
        }
        val d = oldDist(qKey, k)
        if (d >= BIG) return BIGD
        return d.toDouble() / (if (short) MAX_DIST_SHORT else MAX_DIST)
    }

    /** Anahtara en yakın kayıt (kelime uzunluğuna BAKMADAN); oran maxRatio'dan büyükse null. */
    private fun nearestKey(key: String, maxRatio: Double): String? {
        if (isText(key)) {
            if (key in map) return key
            val folded = foldText(key)
            if (folded.length >= 6) {
                val hit = foldedTextIndex[folded].orEmpty()
                if (hit.size == 1) return hit.first()
            }
            return null
        }
        if (key in map) return key
        val qd = descOf(key)?.let { decode(it) }
        val aa = aspectOf(key)
        var best: String? = null
        var bs = BIGD
        for (k in map.keys) {
            if (isText(k)) continue
            if (qd != null && aa != null) {
                val bb = aspectOf(k)
                if (bb != null) {
                    val mx = maxOf(aa, bb)
                    if (mx > 0 && abs(aa - bb).toDouble() / mx > maxRatio) continue
                }
            }
            val s = score(key, qd, k, false)
            if (s < bs) { bs = s; best = k }
        }
        return if (best != null && bs <= maxRatio) best else null
    }

    /**
     * Eski biçimli (yeni parmak izi olmayan) kaydı, aynı ipucunun yeni parmak iziyle yükseltir.
     * Yeni anahtarı döner (yükseltme yoksa aynı anahtar).
     */
    private fun upgrade(target: String, incoming: String): String {
        if (isText(target) || isText(incoming)) return target
        if (target == incoming || descOf(incoming) == null || descOf(target) != null) return target
        if (map.containsKey(incoming)) return target
        val set = map.remove(target) ?: return target
        recCache.remove(target)
        map[incoming] = set
        return incoming
    }

    /**
     * Bu ipucuna ait kayıtlı cevaplar (verilen uzunlukta).
     * Önce TÜM kayıtlar arasında en yakın ipucu bulunur; o ipucunda bu uzunlukta cevap yoksa boş döner
     * (başka bir ipucunun cevabına kaymaz). İki farklı ipucu eşit derecede yakınsa belirsiz sayılır.
     */
    @Synchronized
    fun get(key: String, length: Int, maxVisualRatio: Double = 1.0): List<String> {
        ensureLoaded()
        if (!isValid(key)) {
            GameLog.d(TAG, "get: anahtar geçersiz/BLANK (uzunluk=$length) → boş")
            return emptyList()
        }
        if (isText(key)) {
            val exact = map[key]?.filter { it.length == length }.orEmpty()
            if (exact.isNotEmpty()) {
                GameLog.d(TAG, "get ${shortId(key)} uzunluk=$length: BULUNDU (metin) → ${exact.joinToString(",")}")
                return exact
            }
            // ML Kit Latin OCR sıkça Türkçe nokta/çengel (ı/ö/ü/ş/ç/ğ) veya boşluk hatası yapar.
            val folded = foldText(key)
            val matches = foldedTextIndex[folded].orEmpty()
                .mapNotNull { mk ->
                    val w = map[mk]?.filter { it.length == length }.orEmpty()
                    if (w.isNotEmpty()) mk to w else null
                }
            if (matches.size == 1) {
                val (mk, words) = matches[0]
                GameLog.d(TAG, "get ${shortId(key)} uzunluk=$length: BULUNDU (metin yedek=${shortId(mk)}) → ${words.joinToString(",")}")
                return words
            }
            if (matches.size > 1) {
                val merged = matches.flatMap { it.second }.distinct()
                if (merged.size == 1) {
                    GameLog.d(TAG, "get ${shortId(key)} uzunluk=$length: BULUNDU (metin yedek x${matches.size}) → ${merged[0]}")
                    return merged
                }
            }
            GameLog.d(TAG, "get ${shortId(key)} uzunluk=$length: bulunamadı")
            return emptyList()
        }
        val short = length <= 2
        val qd = descOf(key)?.let { decode(it) }
        if (maxVisualRatio < 1.0 && qd == null) return emptyList()
        var best: String? = null; var bs = BIGD
        var second: String? = null; var ss = BIGD
        for (k in map.keys) {
            if (isText(k)) continue
            val sc = score(key, qd, k, short)
            if (sc < bs) { second = best; ss = bs; best = k; bs = sc }
            else if (sc < ss) { second = k; ss = sc }
        }
        val id = shortId(key)
        val how = if (qd != null) "yeni" else "eski"
        val b = best
        if (b == null) {
            GameLog.d(TAG, "get $id uzunluk=$length: veritabanı boş → boş")
            return emptyList()
        }
        if (bs > maxVisualRatio) {
            if (maxVisualRatio >= 1.0) {
                GameLog.d(TAG, "get $id uzunluk=$length: en yakın kayıt ${shortId(b)} oran=${GameLog.f(bs)} > 1 (sınır) [$how] → bulunamadı")
            }
            return emptyList()
        }
        val bucket = map[b] ?: return emptyList()
        val words = bucket.filter { it.length == length }
        if (words.isEmpty()) {
            if (maxVisualRatio >= 1.0) {
                GameLog.d(TAG, "get $id uzunluk=$length: en yakın ${shortId(b)} oran=${GameLog.f(bs)} ama bu uzunlukta cevabı yok (kayıtlı: ${bucket.joinToString(",")}) → boş")
            }
            return emptyList()
        }
        val s = second
        if (s != null && ss <= 1.0 && ss - bs < AMBIGUOUS_RATIO) {
            val other = map[s]?.filter { it.length == length }.orEmpty()
            if (other.isNotEmpty() && other.toSet() != words.toSet()) {
                if (maxVisualRatio >= 1.0) {
                    GameLog.w(TAG, "get $id uzunluk=$length: BELİRSİZ en yakın ${shortId(b)}=${GameLog.f(bs)} (${words.joinToString(",")}) ikinci ${shortId(s)}=${GameLog.f(ss)} (${other.joinToString(",")}) → boş")
                }
                return emptyList()
            }
        }
        GameLog.d(TAG, "get $id uzunluk=$length: BULUNDU ${shortId(b)} oran=${GameLog.f(bs)} [$how] ikinci=${if (s == null) "yok" else GameLog.f(ss)} → ${words.joinToString(",")}")
        return words
    }

    @Synchronized
    fun put(key: String, word: String) {
        ensureLoaded()
        val dirty = HashSet<String>()
        val removed = HashSet<String>()
        if (putInternal(key, word, dirty, removed)) saveDirty(dirty, removed)
    }

    /** Birden fazla (ipucuAnahtarı, kelime) çiftini tek SQLite işlemiyle kaydeder. */
    @Synchronized
    fun putAll(entries: Iterable<Pair<String, String>>): Int {
        ensureLoaded()
        var changed = 0
        val dirty = HashSet<String>()
        val removed = HashSet<String>()
        for ((key, word) in entries) {
            if (putInternal(key, word, dirty, removed)) changed++
        }
        if (changed > 0 || dirty.isNotEmpty() || removed.isNotEmpty()) saveDirty(dirty, removed)
        return changed
    }

    private fun putInternal(
        key: String,
        word: String,
        dirtyKeys: MutableSet<String>? = null,
        removedKeys: MutableSet<String>? = null
    ): Boolean {
        if (!isValid(key) || word.isEmpty()) return false
        val near = nearestKey(key, MERGE_RATIO)
        var k = near ?: key
        var upgraded = false
        if (near != null) {
            val up = upgrade(near, key)
            if (up != near) {
                removedKeys?.add(near)
                k = up
                upgraded = true
            }
        }
        val added = map.getOrPut(k) { HashSet() }.add(word)
        if (added) cachedWordCount++
        indexTextKey(k)
        if (added || upgraded) {
            dirtyKeys?.add(k)
            val mergeDesc = if (near == null) {
                "YENİ ipucu kaydı"
            } else {
                val upTxt = if (upgraded) " (yeni parmak iziyle yükseltildi)" else ""
                "mevcut kayıt ${shortId(near)} ile birleşti$upTxt"
            }
            val addTxt = if (added) "kelime EKLENDİ" else "kelime zaten vardı"
            GameLog.d(TAG, "put ${shortId(key)} → \"$word\": $mergeDesc, $addTxt (toplam kelime=$cachedWordCount)")
            return true
        }
        return false
    }

    /** Kilitsiz önbellek kelime sayısı (UI bloklamaz). */
    fun peekSize(): Int = cachedWordCount

    /** Toplam kayıtlı kelime sayısı. */
    @Synchronized
    fun size(): Int {
        ensureLoaded()
        return cachedWordCount
    }

    /** Kayıtlı tüm (ipucu, kelime) çiftlerini kelimeye göre sıralı döner. */
    @Synchronized
    fun listRecords(): List<ClueRecord> {
        ensureLoaded()
        val out = ArrayList<ClueRecord>(cachedWordCount)
        for ((k, words) in map) {
            val text = isText(k)
            val label = displayClue(k)
            for (w in words) out.add(ClueRecord(k, w, text, label))
        }
        out.sortWith(compareBy<ClueRecord> { it.word }.thenBy { it.displayClue })
        return out
    }

    /** Tek bir (ipucu, kelime) kaydını siler. */
    @Synchronized
    fun deleteWord(clueKey: String, word: String): Boolean {
        ensureLoaded()
        val set = map[clueKey] ?: return false
        if (!set.remove(word)) return false
        cachedWordCount = (cachedWordCount - 1).coerceAtLeast(0)
        if (set.isEmpty()) {
            map.remove(clueKey)
            unindexTextKey(clueKey)
        }
        runCatching {
            dao.deleteEntry(clueKey, word)
            metaDao.bumpRevision("clues")
        }.onFailure { GameLog.e(TAG, "Room tekil silme hatası", it) }
        GameLog.i(TAG, "kelime silindi: \"$word\" (${shortId(clueKey)})")
        return true
    }

    /** Kayıtlı bir kelimenin yazımını günceller (yalnızca geçerli Türkçe harfler). */
    @Synchronized
    fun updateWord(clueKey: String, oldWord: String, newWord: String): Boolean {
        ensureLoaded()
        val clean = newWord.trim().uppercase(TR)
        if (clean.isEmpty() || clean.any { it !in TR_ALPHABET }) return false
        val set = map[clueKey] ?: return false
        if (oldWord !in set) return false
        if (clean == oldWord) return true
        set.remove(oldWord)
        set.add(clean)
        val now = System.currentTimeMillis()
        runCatching {
            dao.deleteEntry(clueKey, oldWord)
            dao.insertAll(listOf(ClueEntity(clueKey, clean, now)))
            metaDao.bumpRevision("clues", now)
        }.onFailure { GameLog.e(TAG, "Room kelime güncelleme hatası", it) }
        GameLog.i(TAG, "kelime güncellendi: \"$oldWord\" → \"$clean\" (${shortId(clueKey)})")
        return true
    }

    /** Yerel değişiklik sürüm sayacını döner (artımlı senkronizasyon için). */
    @Synchronized
    fun localRevision(): Long {
        ensureLoaded()
        return runCatching { metaDao.get("clues")?.revision ?: 0L }.getOrDefault(0L)
    }

    /** Verilen zaman damgasından sonra eklenen/güncellenen kayıtları JSON olarak döner. */
    @Synchronized
    fun deltaSnapshotSince(sinceMs: Long): JSONObject {
        ensureLoaded()
        val o = JSONObject()
        val rows = runCatching { dao.getUpdatedSince(sinceMs) }.getOrDefault(emptyList())
        val grouped = HashMap<String, MutableList<String>>()
        for (r in rows) grouped.getOrPut(r.clueKey) { ArrayList() }.add(r.word)
        for ((k, v) in grouped) o.put(k, JSONArray(v))
        return o
    }

    /** Kayıtlı tüm ipucu ve kelimeleri hem bellekten hem diskten siler. */
    @Synchronized
    fun clear() {
        ensureLoaded()
        map.clear()
        foldedTextIndex.clear()
        recCache.clear()
        cachedWordCount = 0
        lastSkipped = 0
        runCatching {
            dao.deleteAll()
            metaDao.bumpRevision("clues")
        }.onFailure { GameLog.e(TAG, "Room sıfırlama hatası", it) }
        storage.deleteAll()
        GameLog.i(TAG, "veritabanı sıfırlandı")
    }

    /** Bulut eşitleme için tüm veriyi JSON olarak verir. */
    @Synchronized
    fun snapshot(): JSONObject {
        ensureLoaded()
        return JSONObject(toJson())
    }

    /** JSON'daki kelimeleri birleştirerek ekler (var olanı silmez). Eski biçimli (v2) kayıtlar atlanır. */
    @Synchronized
    fun mergeJson(o: JSONObject): Int {
        ensureLoaded()
        val imported = parseObj(o)
        val wasEmpty = map.isEmpty()
        var added = 0
        var changed = false
        val dirty = HashSet<String>()
        val removed = HashSet<String>()
        for ((k, words) in imported) {
            val near = if (wasEmpty || k in map) {
                if (k in map) k else null
            } else {
                nearestKey(k, MERGE_RATIO)
            }
            var target = near ?: k
            if (near != null) {
                val up = upgrade(near, k)
                if (up != near) {
                    removed.add(near)
                    target = up
                    changed = true
                }
            }
            val set = map.getOrPut(target) { HashSet() }
            indexTextKey(target)
            var keyChanged = false
            for (w in words) if (set.add(w)) { added++; keyChanged = true }
            if (keyChanged || (near != null && target != near)) dirty.add(target)
        }
        recountWords()
        if (added > 0 || changed) saveDirty(dirty, removed)
        GameLog.i(TAG, "buluttan birleştirme: +$added kelime (toplam $cachedWordCount, atlanan eski kayıt=$lastSkipped)")
        return added
    }

    /** Yedek almak için tüm veriyi yazar. */
    @Synchronized
    fun exportTo(out: OutputStream) {
        ensureLoaded()
        out.write(toJson().toByteArray(Charsets.UTF_8))
        out.flush()
    }

    /** Yedekten birleştirerek yükler (var olanı silmez). Yeni eklenen kelime sayısını döner. */
    @Synchronized
    fun importFrom(inp: InputStream): Int {
        ensureLoaded()
        return mergeJson(JSONObject(inp.readBytes().toString(Charsets.UTF_8)))
    }

    private fun toJson(): String {
        val o = JSONObject()
        for ((k, v) in map) o.put(k, JSONArray(v.toList()))
        return o.toString()
    }

    private fun saveDirty(dirtyKeys: Set<String>, removedKeys: Set<String>) {
        runCatching {
            val now = System.currentTimeMillis()
            for (oldKey in removedKeys) {
                if (oldKey !in dirtyKeys) dao.deleteByKey(oldKey)
            }
            val batch = ArrayList<ClueEntity>()
            for (k in dirtyKeys) {
                val words = map[k] ?: continue
                for (w in words) batch.add(ClueEntity(k, w, now))
            }
            if (batch.isNotEmpty()) dao.insertAll(batch)
            metaDao.bumpRevision("clues", now)
        }.onFailure { GameLog.e(TAG, "Room kaydetme hatası", it) }
    }

    private fun persistAllToRoom(now: Long) {
        runCatching {
            val batch = ArrayList<ClueEntity>()
            for ((k, words) in map) {
                for (w in words) batch.add(ClueEntity(k, w, now))
            }
            dao.replaceAll(batch)
            metaDao.bumpRevision("clues", now)
        }.onFailure { GameLog.e(TAG, "Room toplu yazma hatası", it) }
    }
}
