package com.example.crossup.ai

import android.content.Context
import android.util.Log
import com.example.crossup.GameLog
import com.example.crossup.game.TR
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.math.ln

/** Bir sözlük kelimesi, tanımına göre aldığı puan ve eşleşen sorgu kökü sayısı. */
class TdkHit(val word: String, val score: Double, val matched: Int = 1)

/**
 * TDK sözlüğü. Önce telefondaki yüklenmiş kopyaya (filesDir/tdk.txt), yoksa assets/tdk.txt'ye bakar.
 * Açılışta bir kez belleğe yüklenir.
 * Dosya biçimi: her satır "KELİME<TAB>kök1 kök2 kök3 ..." (kökler aksansız, ilk 5 harf).
 * Kelimeler harf sayısına göre gruplanır; arama sadece ilgili uzunluktaki gruba bakar.
 */
class TdkDb private constructor(private val ctx: Context) {

    private class Bucket {
        val words = ArrayList<String>()
        val stems = ArrayList<IntArray>()
    }

    private var buckets: Array<Bucket> = emptyArray()
    private var stemId: HashMap<String, Int> = HashMap()
    private var idf: DoubleArray = DoubleArray(0)
    /** Başlık kelimelerin aksansız küçük harfli hali (satır sonunda bölünmüş kelimeleri birleştirmek için). */
    private var wordSet: HashSet<String> = HashSet()

    @Volatile var isLoaded = false; private set
    @Volatile var wordCount = 0; private set
    @Volatile var lastError = ""; private set

    companion object {
        private const val TAG = "TdkDb"
        const val ASSET = "tdk.txt"
        const val MAX_LEN = 12
        const val STEM_LEN = 5

        @Volatile private var inst: TdkDb? = null
        fun get(ctx: Context): TdkDb =
            inst ?: synchronized(this) {
                inst ?: TdkDb(ctx.applicationContext).also { inst = it }
            }

        // Python betiğindeki (tdk_hazirla.py) liste ile birebir aynı olmalı.
        private val STOP = hashSetOf(
            "bir", "ve", "ile", "olan", "olarak", "icin", "gibi", "cok", "daha", "her",
            "bu", "su", "ise", "ama", "veya", "ya", "ki", "mi", "kadar", "gore", "ait",
            "olma", "etme", "yapma", "yapan", "edilen", "olup", "oldugu", "icinde",
            "uzerinde", "sonra", "once", "bkz", "bak", "ilgili", "bazi", "pek", "hem",
            "tum", "butun", "ayni", "diger", "bunun", "sunun", "onun"
        )

        /** Türkçe çekim/yapım ekleri (aksansız). Sadece "bu parça bir kelimeye benziyor mu" kontrolünde kullanılır. */
        private val SUFFIXES = arrayOf(
            "lerin", "larin", "leri", "lari", "lerde", "larda", "lerden", "lardan",
            "ler", "lar", "nin", "nun", "ini", "unu", "ine", "una", "inde", "unda",
            "den", "dan", "ten", "tan", "de", "da", "te", "ta", "ye", "ya", "ne", "na",
            "yi", "yu", "ni", "nu", "in", "un", "si", "su", "li", "lu", "lik", "luk",
            "siz", "suz", "sel", "sal", "ci", "cu", "ce", "ca", "la", "le", "yla", "yle",
            "mak", "mek", "ma", "me", "mis", "mus", "dir", "dur", "tir", "tur",
            "i", "u", "e", "a"
        )

        /** Fiil gövdesi + mastar eki kontrolü için ortaç/eylemsel ekler (ör. yapil-an -> yapilmak). */
        private val VERB_SUFFIXES = arrayOf(
            "acak", "ecek", "iyor", "uyor", "arak", "erek",
            "dik", "duk", "tik", "tuk", "mis", "mus", "an", "en", "ip", "up"
        )

        /** Küçük harfe çevirir (Türkçe kurallarıyla) ve aksanları siler: ş->s, ı->i, ğ->g ... */
        fun fold(s: String): String {
            val low = s.lowercase(TR)
            val sb = StringBuilder(low.length)
            for (ch in low) {
                sb.append(
                    when (ch) {
                        'ç' -> 'c'
                        'ğ' -> 'g'
                        'ı' -> 'i'
                        'ö' -> 'o'
                        'ş' -> 's'
                        'ü' -> 'u'
                        'â' -> 'a'
                        'î' -> 'i'
                        'û' -> 'u'
                        else -> ch
                    }
                )
            }
            return sb.toString()
        }

        /** Bir metinden anahtar kökleri çıkarır; parantez içi ipuçları ("TABAKLI (TERAZİ)" gibi) da korunur. */
        fun stems(text: String): Set<String> {
            val folded = fold(text)
            val out = LinkedHashSet<String>()
            val cur = StringBuilder()
            fun flush() {
                if (cur.isNotEmpty()) {
                    val t = cur.toString()
                    if (t.length >= 3 && t !in STOP) out.add(t.take(STEM_LEN))
                    cur.setLength(0)
                }
            }
            for (ch in folded) {
                if (ch in 'a'..'z') cur.append(ch) else flush()
            }
            flush()
            return out
        }
    }

    private fun localFile() = File(ctx.filesDir, "tdk.txt")

    /**
     * Sözlük dosyasını açar: 1) telefona yüklenmiş kopya  2) assets/tdk.txt  3) assets'te adı "tdk" ile başlayan dosya.
     * Hiçbiri yoksa assets içinde ne olduğunu hata mesajına yazar.
     */
    private fun openAsset(): InputStream {
        val local = localFile()
        if (local.exists() && local.length() > 0) return local.inputStream()
        try {
            return ctx.assets.open(ASSET)
        } catch (e: IOException) {
            val names = try { ctx.assets.list("")?.toList() ?: emptyList() } catch (x: Exception) { emptyList() }
            val alt = names.firstOrNull { it.startsWith("tdk", ignoreCase = true) }
            if (alt != null) return ctx.assets.open(alt)
            val found = if (names.isEmpty()) "assets klasörü boş/yok" else names.take(8).joinToString(",")
            throw IOException("assets'te tdk.txt yok. Bulunanlar: $found")
        }
    }

    /**
     * Kullanıcının seçtiği tdk.txt dosyasını telefona kopyalar ve yükler.
     * Arka plan iş parçacığında çağır. Başarılıysa true.
     */
    @Synchronized
    fun installFrom(inp: InputStream): Boolean {
        return try {
            val f = localFile()
            val t = File(ctx.filesDir, "tdk.txt.tmp")
            t.outputStream().use { out -> inp.copyTo(out) }
            if (t.length() == 0L) throw IOException("seçilen dosya boş")
            f.delete()
            if (!t.renameTo(f)) {
                t.copyTo(f, overwrite = true)
                t.delete()
            }
            isLoaded = false
            ensureLoaded()
        } catch (e: Throwable) {
            lastError = (e.message ?: e.javaClass.simpleName).take(120)
            GameLog.e(TAG, "TDK dosyası kurulamadı: $lastError", e)
            false
        }
    }

    /** Sözlüğü yükler (ilk çağrıda). Dosya okuduğu için arka plan iş parçacığında çağır. */
    @Synchronized
    fun ensureLoaded(): Boolean {
        if (isLoaded) return true
        val t0 = System.currentTimeMillis()
        GameLog.i(TAG, "sözlük yükleniyor…")
        try {
            val bk = Array(MAX_LEN + 1) { Bucket() }
            val ids = HashMap<String, Int>()
            val dfList = ArrayList<Int>()
            val ws = HashSet<String>()
            var n = 0

            openAsset().bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (line.isEmpty() || line[0] == '#') continue
                    val tab = line.indexOf('\t')
                    if (tab <= 0) continue
                    val word = line.substring(0, tab)
                    if (word.length !in 1..MAX_LEN) continue
                    val parts = line.substring(tab + 1).trim().split(' ')
                    val tmp = IntArray(parts.size)
                    var k = 0
                    for (p in parts) {
                        if (p.isEmpty()) continue
                        var id = ids[p]
                        if (id == null) {
                            id = dfList.size
                            ids[p] = id
                            dfList.add(0)
                        }
                        dfList[id] = dfList[id] + 1
                        tmp[k++] = id
                    }
                    ws.add(fold(word))
                    bk[word.length].words.add(word)
                    bk[word.length].stems.add(tmp.copyOf(k))
                    n++
                }
            }

            if (n == 0) throw IOException("tdk.txt okundu ama içinde kelime yok")

            wordSet = ws
            val total = n.toDouble()
            idf = DoubleArray(dfList.size) { ln(1.0 + total / dfList[it]) }
            buckets = bk
            stemId = ids
            wordCount = n
            isLoaded = true
            lastError = ""
            Log.i(TAG, "TDK yüklendi: $n kelime, ${dfList.size} kök")
            GameLog.i(TAG, "TDK yüklendi: $n kelime, ${dfList.size} kök, ${System.currentTimeMillis() - t0} ms, kaynak=${if (localFile().exists() && localFile().length() > 0) "telefona yüklenmiş kopya" else "assets"}")
            return true
        } catch (e: Throwable) {   // OutOfMemoryError dahil
            lastError = (e.message ?: e.javaClass.simpleName).take(120)
            Log.w(TAG, "TDK yüklenemedi: $lastError")
            GameLog.e(TAG, "TDK YÜKLENEMEDİ: $lastError", e)
            return false
        }
    }

    /** Aksansız küçük harfli metin, sözlükte başlık kelime olarak var mı? */
    fun isWord(folded: String): Boolean = folded in wordSet

    /** Aksansız küçük harfli kelimenin TDK'daki Türkçe büyük harfli yazımını döner (ör. "gumus" -> "GÜMÜŞ"). */
    fun canonicalWord(folded: String): String? {
        if (!isLoaded || folded.length !in 1..MAX_LEN || folded !in wordSet) return null
        return buckets[folded.length].words.firstOrNull { fold(it) == folded }
    }

    /** Verilen uzunluk ve desene (ör. "?TR", büyük harf) uyan en az bir kelime sözlükte var mı? */
    fun hasMatch(pattern: String): Boolean {
        if (!isLoaded || pattern.length !in 1..MAX_LEN) return true
        val b = buckets[pattern.length]
        for (w in b.words) if (fits(w, pattern)) return true
        return false
    }

    /**
     * Metin bir Türkçe kelimeye benziyor mu? Başlık kelime olarak var olması ya da
     * (ekleri atılınca, en az 3 harf kalacak şekilde) bir başlık kelimeye dönüşmesi yeterli.
     * Girdi aksansız, küçük harfli, sadece a-z olmalı (bkz. fold).
     */
    fun looksLikeWord(folded: String): Boolean {
        if (!isLoaded || folded.isEmpty()) return false
        if (folded in wordSet) return true
        for (suf in SUFFIXES) {
            if (folded.length - suf.length >= 3 && folded.endsWith(suf)) {
                val root = folded.substring(0, folded.length - suf.length)
                if (root in wordSet) return true
                // ikinci kat ek (ör. kitap-lar-in)
                for (suf2 in SUFFIXES) {
                    if (root.length - suf2.length >= 3 && root.endsWith(suf2) &&
                        root.substring(0, root.length - suf2.length) in wordSet) return true
                }
            }
        }
        for (vs in VERB_SUFFIXES) {
            if (folded.length - vs.length >= 2 && folded.endsWith(vs)) {
                val stem = folded.substring(0, folded.length - vs.length)
                if ((stem + "mak") in wordSet || (stem + "mek") in wordSet) return true
            }
        }
        return false
    }

    private fun fits(w: String, pattern: String, exactAt: BooleanArray? = null): Boolean {
        if (w.length != pattern.length) return false
        for (i in w.indices) {
            val p = pattern[i]
            if (p == '?') continue
            val ok = if (exactAt != null && i < exactAt.size && exactAt[i]) w[i] == p
                     else com.example.crossup.game.boardLetterFits(p, w[i])
            if (!ok) return false
        }
        return true
    }

    /** 5 harfli Türkçe köklerde ünsüz yumuşaması/sertleşmesi eşdeğeri (ör. kagid <-> kagit, kitab <-> kitap). */
    private fun consonantVariant(q: String): String? {
        if (q.length != STEM_LEN) return null
        val alt = when (q.last()) {
            'd' -> 't'
            't' -> 'd'
            'b' -> 'p'
            'p' -> 'b'
            'g' -> 'k'
            'k' -> 'g'
            else -> return null
        }
        return q.dropLast(1) + alt
    }

    /**
     * Verilen uzunluk ve desene (ör. "A??E?") uyan kelimeleri, tanımlarının
     * sorgu köklerini ne kadar içerdiğine göre puanlar. En yüksek puan başta.
     */
    fun search(length: Int, pattern: String, query: Set<String>, exactAt: BooleanArray? = null): List<TdkHit> {
        if (!isLoaded || length !in 1..MAX_LEN || query.isEmpty()) return emptyList()
        // Her sorgu kökü kendi grubuna atanır; ünsüz yumuşaması varyantı aynı grupta yer alır
        // ki bir tanımda ikisi birden geçse bile çift puan yazılmasın.
        val idToGroup = HashMap<Int, Int>()
        val idToWeight = HashMap<Int, Double>()
        var groups = 0
        for (q in query) {
            val g = groups
            var any = false
            stemId[q]?.let { id ->
                idToGroup[id] = g
                idToWeight[id] = idf[id]
                any = true
            }
            consonantVariant(q)?.let { alt ->
                stemId[alt]?.let { id ->
                    if (id !in idToGroup) {
                        idToGroup[id] = g
                        idToWeight[id] = idf[id]
                        any = true
                    }
                }
            }
            if (any) groups++
        }
        if (groups == 0) return emptyList()

        val b = buckets[length]
        val out = ArrayList<TdkHit>()
        val bestPerGroup = DoubleArray(groups)
        for (i in b.words.indices) {
            val w = b.words[i]
            if (!fits(w, pattern, exactAt)) continue
            bestPerGroup.fill(0.0)
            var hitAny = false
            for (id in b.stems[i]) {
                val g = idToGroup[id] ?: continue
                val x = idToWeight[id] ?: continue
                if (x > bestPerGroup[g]) bestPerGroup[g] = x
                hitAny = true
            }
            if (!hitAny) continue
            var s = 0.0
            var m = 0
            for (g in 0 until groups) {
                if (bestPerGroup[g] > 0.0) { s += bestPerGroup[g]; m++ }
            }
            if (s > 0.0) out.add(TdkHit(w, s, m))
        }
        out.sortByDescending { it.score }
        return out
    }

    /**
     * "te_o" veya "Karş_" gibi boşluklu ipuçları için: prefix + [length harf] + suffix
     * biçiminde sözlükteki kelimeleri arar, pattern'e uyan orta kısmı döndürür.
     */
    fun searchBlank(prefix: String, suffix: String, length: Int, pattern: String, exactAt: BooleanArray? = null): List<String> {
        val totalLen = prefix.length + length + suffix.length
        if (!isLoaded || length <= 0 || totalLen !in 1..MAX_LEN || pattern.length != length) return emptyList()
        val b = buckets[totalLen]
        val out = ArrayList<String>()
        for (w in b.words) {
            val fw = fold(w)
            if (fw.length != w.length) continue
            if (prefix.isNotEmpty() && !fw.startsWith(prefix)) continue
            if (suffix.isNotEmpty() && !fw.endsWith(suffix)) continue
            val mid = w.substring(prefix.length, prefix.length + length)
            if (fits(mid, pattern, exactAt)) out.add(mid)
        }
        return out.distinct()
    }
}
