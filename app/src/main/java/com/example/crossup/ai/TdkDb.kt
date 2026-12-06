package com.example.crossup.ai

import android.content.Context
import android.util.Log
import com.example.crossup.GameLog
import com.example.crossup.game.TR
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.ln

/** Bir sözlük kelimesi, tanımına göre aldığı puan ve eşleşen sorgu kökü sayısı. */
class TdkHit(val word: String, val score: Double, val matched: Int = 1)

/**
 * TDK sözlüğü. Önce telefondaki yüklenmiş kopyaya (filesDir/tdk.txt), yoksa assets/tdk.txt'ye bakar.
 * Açılışta bir kez belleğe yüklenir.
 * Dosya biçimi: her satır "KELİME<TAB>kök1 kök2 kök3 ..." (kökler aksansız, ilk 5 harf).
 * Kelimeler harf sayısına göre gruplanır; arama sadece ilgili uzunluktaki gruba bakar.
 */
class TdkDb private constructor(private val ctx: Context?) {

    private class Bucket {
        val words = ArrayList<String>()
        val stems = ArrayList<IntArray>()
        /** Ters indeks: stemId -> bu kökü içeren kelime indeksleri (O(posting) hızlı arama). */
        val postings = HashMap<Int, IntArray>()
        var avgDocLen: Double = 1.0
    }

    private var buckets: Array<Bucket> = emptyArray()
    private var stemId: HashMap<String, Int> = HashMap()
    private var idf: DoubleArray = DoubleArray(0)
    /** Başlık kelimelerin aksansız küçük harfli hali -> TDK kanonik büyük harfli yazımı (O(1) arama). */
    private var canonicalMap: HashMap<String, String> = HashMap()

    @Volatile var isLoaded = false; private set
    @Volatile var wordCount = 0; private set
    @Volatile var lastError = ""; private set

    companion object {
        private const val TAG = "TdkDb"
        const val ASSET = "tdk.txt"
        const val BINARY_ASSET = "tdk.bin"
        const val MAX_LEN = 12
        const val STEM_LEN = 5
        /** BM25 tanım uzunluğu normalizasyon katsayısı (0 = kapalı, 1 = tam uzunluk cezası). */
        private const val BM25_B = 0.50
        /** Kısa/doğrudan eş anlamlı tanımların alabileceği en yüksek uzunluk çarpanı (1 / 0.70 ≈ 1.43x). */
        private const val MIN_LEN_NORM = 0.70
        /** Çoklu sorgu kökü eşleşmesinde kapsama bonusu. */
        private const val COVERAGE_BOOST = 0.18
        /** Tanımda ardışık (yan yana) geçen sorgu kök çiftleri için bigram yakınlık bonusu. */
        private const val BIGRAM_BOOST = 0.12
        private const val MAX_BIGRAM_BOOST = 0.24

        /** Türkçe ünlü düşmesi (çekimli kök <-> yalın kök, 5 harfe kırpılmış aksansız biçimler). */
        private val VOWEL_DROP_VARIANTS = hashMapOf(
            "burnu" to "burun", "burna" to "burun", "burni" to "burun",
            "agzi" to "agiz", "agza" to "agiz", "agzin" to "agiz",
            "sehri" to "sehir", "sehre" to "sehir", "sehrin" to "sehir",
            "beyni" to "beyin", "beyne" to "beyin",
            "gogsu" to "gogus", "gogse" to "gogus",
            "omzu" to "omuz", "omza" to "omuz", "omzun" to "omuz",
            "karni" to "karin", "karna" to "karin",
            "boynu" to "boyun", "boyna" to "boyun",
            "alni" to "alin", "alna" to "alin", "alnin" to "alin",
            "akli" to "akil", "akla" to "akil", "aklin" to "akil",
            "fikri" to "fikir", "fikre" to "fikir",
            "resmi" to "resim", "resme" to "resim",
            "ismi" to "isim", "isme" to "isim", "ismin" to "isim",
            "cismi" to "cisim", "cisme" to "cisim",
            "kismi" to "kisim", "kisma" to "kisim",
            "hukmu" to "hukum", "hukme" to "hukum",
            "omru" to "omur", "omre" to "omur", "omrun" to "omur",
            "emri" to "emir", "emre" to "emir", "emrin" to "emir",
            "sabri" to "sabir", "sabra" to "sabir",
            "sukru" to "sukur", "sukre" to "sukur",
            "asli" to "asil", "asla" to "asil", "aslin" to "asil",
            "nesli" to "nesil", "nesle" to "nesil",
            "zihni" to "zihin", "zihne" to "zihin",
            "kesfi" to "kesif", "kesfe" to "kesif",
            "vakti" to "vakit", "vakte" to "vakit",
            "nakti" to "nakit", "nakdi" to "nakit",
            "oglu" to "ogul", "ogla" to "ogul", "oglun" to "ogul",
            "gonlu" to "gonul", "gonle" to "gonul",
            "bagri" to "bagir", "bagra" to "bagir",
            "devri" to "devir", "devre" to "devir",
            "nehri" to "nehir", "nehre" to "nehir",
            "zehri" to "zehir", "zehre" to "zehir",
            "kabri" to "kabir", "kabre" to "kabir",
            "satri" to "satir", "satra" to "satir",
            "kahri" to "kahir", "kahra" to "kahir",
            "kaybi" to "kayip", "kayba" to "kayip",
            "kutbu" to "kutup", "kutba" to "kutup",
            "metni" to "metin", "metne" to "metin",
            "ufku" to "ufuk", "ufka" to "ufuk", "ufkun" to "ufuk",
            "zulmu" to "zulum", "zulme" to "zulum",
            "nutku" to "nutuk", "nutka" to "nutuk",
            "keyfi" to "keyif", "keyfe" to "keyif",
            "lutfu" to "lutuf", "lutfa" to "lutuf",
            "hakki" to "hak", "haddi" to "had", "sirri" to "sir"
        )

        @Volatile private var inst: TdkDb? = null
        fun get(ctx: Context): TdkDb =
            inst ?: synchronized(this) {
                inst ?: TdkDb(ctx.applicationContext).also { inst = it }
            }

        /** Birim testleri için bellek-içi satırlardan TdkDb oluşturur (Android Context gerekmez). */
        internal fun fromLinesForTest(lines: List<String>): TdkDb =
            TdkDb(null).apply { loadLines(lines.asSequence()) }

        /** Birim testleri için TDK1 ikili indeks baytlarından TdkDb yükler (Android Context gerekmez). */
        internal fun fromBinaryForTest(bytes: ByteArray): TdkDb =
            TdkDb(null).apply { loadBinaryIndex(ByteArrayInputStream(bytes)) }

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

    private fun requireCtx(): Context = checkNotNull(ctx) { "TdkDb Context olmadan dosya işlemi yapamaz" }

    private fun localFile() = File(requireCtx().filesDir, "tdk.txt")

    /**
     * Sözlük dosyasını açar: 1) telefona yüklenmiş kopya  2) assets/tdk.txt  3) assets'te adı "tdk" ile başlayan dosya.
     * Hiçbiri yoksa assets içinde ne olduğunu hata mesajına yazar.
     */
    private fun openAsset(): InputStream {
        val local = localFile()
        if (local.exists() && local.length() > 0) return local.inputStream()
        val assets = requireCtx().assets
        try {
            return assets.open(ASSET)
        } catch (e: IOException) {
            val names = try { assets.list("")?.toList() ?: emptyList() } catch (x: Exception) { emptyList() }
            val alt = names.firstOrNull { it.startsWith("tdk", ignoreCase = true) }
            if (alt != null) return assets.open(alt)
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
            val t = File(requireCtx().filesDir, "tdk.txt.tmp")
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

    /** Sözlüğü yükler (ilk çağrıda). Önce kullanıcı kopyası, yoksa ön-derlenmiş ikili indeks, yoksa ham metin okunur. */
    @Synchronized
    fun ensureLoaded(): Boolean {
        if (isLoaded) return true
        val t0 = System.currentTimeMillis()
        GameLog.i(TAG, "sözlük yükleniyor…")
        try {
            val local = localFile()
            val hasLocal = local.exists() && local.length() > 0
            if (!hasLocal) {
                val binLoaded = runCatching {
                    requireCtx().assets.open(BINARY_ASSET).use { inp ->
                        loadBinaryIndex(BufferedInputStream(inp, 64 * 1024))
                    }
                }
                val stemCount = binLoaded.getOrNull()
                if (stemCount != null) {
                    Log.i(TAG, "TDK ikili indeksten yüklendi: $wordCount kelime, $stemCount kök")
                    GameLog.i(TAG, "TDK yüklendi: $wordCount kelime, $stemCount kök, ${System.currentTimeMillis() - t0} ms, kaynak=assets(ikili indeks)")
                    return true
                }
                binLoaded.exceptionOrNull()?.let { ex ->
                    GameLog.d(TAG, "ikili indeks atlandı (${ex.message}), metin sözlüğe düşülüyor")
                }
            }
            val stemCount = openAsset().bufferedReader(Charsets.UTF_8).useLines { lines ->
                loadLines(lines)
            }
            Log.i(TAG, "TDK yüklendi: $wordCount kelime, $stemCount kök")
            GameLog.i(TAG, "TDK yüklendi: $wordCount kelime, $stemCount kök, ${System.currentTimeMillis() - t0} ms, kaynak=${if (hasLocal) "telefona yüklenmiş kopya" else "assets"}")
            return true
        } catch (e: Throwable) {   // OutOfMemoryError dahil
            lastError = (e.message ?: e.javaClass.simpleName).take(120)
            Log.w(TAG, "TDK yüklenemedi: $lastError")
            GameLog.e(TAG, "TDK YÜKLENEMEDİ: $lastError", e)
            return false
        }
    }

    /** Yüklü sözlüğü TDK1 ikili indeks biçiminde yazar (testler ve doğrulama için). */
    internal fun writeBinaryIndex(out: OutputStream) {
        check(isLoaded) { "TDK yüklü değil" }
        val d = DataOutputStream(BufferedOutputStream(out, 64 * 1024))
        d.writeByte('T'.code)
        d.writeByte('D'.code)
        d.writeByte('K'.code)
        d.writeByte('1'.code)
        d.writeInt(wordCount)
        d.writeInt(idf.size)
        val orderedStems = Array(idf.size) { "" }
        for ((s, id) in stemId) orderedStems[id] = s
        for (id in orderedStems.indices) {
            d.writeUTF(orderedStems[id])
            d.writeDouble(idf[id])
        }
        d.writeInt(canonicalMap.size)
        for ((folded, canonical) in canonicalMap) {
            d.writeUTF(folded)
            d.writeUTF(canonical)
        }
        for (len in 1..MAX_LEN) {
            val b = buckets[len]
            d.writeInt(b.words.size)
            if (b.words.isEmpty()) continue
            d.writeDouble(b.avgDocLen)
            for (i in b.words.indices) {
                d.writeUTF(b.words[i])
                val st = b.stems[i]
                d.writeInt(st.size)
                for (id in st) d.writeInt(id)
            }
            d.writeInt(b.postings.size)
            for ((id, arr) in b.postings) {
                d.writeInt(id)
                d.writeInt(arr.size)
                for (idx in arr) d.writeInt(idx)
            }
        }
        d.flush()
    }

    private fun loadBinaryIndex(inp: InputStream): Int {
        val d = DataInputStream(inp)
        if (d.readByte().toInt() != 'T'.code ||
            d.readByte().toInt() != 'D'.code ||
            d.readByte().toInt() != 'K'.code ||
            d.readByte().toInt() != '1'.code
        ) {
            throw IOException("Geçersiz TDK ikili indeks başlığı")
        }
        val n = d.readInt()
        val sc = d.readInt()
        val ids = HashMap<String, Int>(sc * 2)
        val idfArr = DoubleArray(sc)
        for (id in 0 until sc) {
            ids[d.readUTF()] = id
            idfArr[id] = d.readDouble()
        }
        val cmSize = d.readInt()
        val cm = HashMap<String, String>(cmSize * 2)
        for (i in 0 until cmSize) {
            val f = d.readUTF()
            cm[f] = d.readUTF()
        }
        val bk = Array(MAX_LEN + 1) { Bucket() }
        for (len in 1..MAX_LEN) {
            val wc = d.readInt()
            if (wc == 0) continue
            val b = bk[len]
            b.words.ensureCapacity(wc)
            b.stems.ensureCapacity(wc)
            b.avgDocLen = d.readDouble()
            for (i in 0 until wc) {
                b.words.add(d.readUTF())
                val sl = d.readInt()
                val st = IntArray(sl)
                for (j in 0 until sl) st[j] = d.readInt()
                b.stems.add(st)
            }
            val pc = d.readInt()
            for (i in 0 until pc) {
                val id = d.readInt()
                val al = d.readInt()
                val arr = IntArray(al)
                for (j in 0 until al) arr[j] = d.readInt()
                b.postings[id] = arr
            }
        }
        canonicalMap = cm
        idf = idfArr
        buckets = bk
        stemId = ids
        wordCount = n
        isLoaded = true
        lastError = ""
        return sc
    }

    /** Satır dizisinden sözlüğü, BM25 uzunluk istatistiklerini ve ters indeksi oluşturur. */
    private fun loadLines(lines: Sequence<String>): Int {
        val bk = Array(MAX_LEN + 1) { Bucket() }
        val ids = HashMap<String, Int>()
        val dfList = ArrayList<Int>()
        val cm = HashMap<String, String>()
        var n = 0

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
            val folded = fold(word)
            if (folded !in cm) cm[folded] = word
            val b = bk[word.length]
            b.words.add(word)
            b.stems.add(tmp.copyOf(k))
            n++
        }

        if (n == 0) throw IOException("tdk.txt okundu ama içinde kelime yok")

        // Her uzunluk kovası için ortalama tanım uzunluğu (BM25) ve kompakt ters indeks (posting list) oluştur.
        for (len in 1..MAX_LEN) {
            val b = bk[len]
            if (b.words.isEmpty()) continue
            var totalStems = 0L
            val counts = HashMap<Int, Int>()
            for (i in b.stems.indices) {
                val st = b.stems[i]
                totalStems += maxOf(1, st.size)
                for (id in st) counts[id] = (counts[id] ?: 0) + 1
            }
            b.avgDocLen = maxOf(1.0, totalStems.toDouble() / b.words.size)
            val cursors = HashMap<Int, Int>(counts.size * 2)
            for ((id, cnt) in counts) {
                b.postings[id] = IntArray(cnt)
                cursors[id] = 0
            }
            for (i in b.stems.indices) {
                for (id in b.stems[i]) {
                    val arr = b.postings[id] ?: continue
                    val pos = cursors[id] ?: 0
                    if (pos == 0 || arr[pos - 1] != i) {
                        arr[pos] = i
                        cursors[id] = pos + 1
                    }
                }
            }
            // Aynı tanımda tekrar eden kökler varsa diziyi gerçek uzunluğuna kırp.
            for ((id, pos) in cursors) {
                val arr = b.postings[id] ?: continue
                if (pos < arr.size) b.postings[id] = arr.copyOf(pos)
            }
        }

        canonicalMap = cm
        val total = n.toDouble()
        idf = DoubleArray(dfList.size) { ln(1.0 + total / dfList[it]) }
        buckets = bk
        stemId = ids
        wordCount = n
        isLoaded = true
        lastError = ""
        return dfList.size
    }

    /** Aksansız küçük harfli metin, sözlükte başlık kelime olarak var mı? */
    fun isWord(folded: String): Boolean = folded in canonicalMap

    /** Aksansız küçük harfli kelimenin TDK'daki Türkçe büyük harfli yazımını döner (ör. "gumus" -> "GÜMÜŞ"). */
    fun canonicalWord(folded: String): String? {
        if (!isLoaded || folded.length !in 1..MAX_LEN) return null
        return canonicalMap[folded]
    }

    /** Verilen uzunluk ve desene (ör. "?TR", büyük harf) uyan en az bir kelime sözlükte var mı? */
    fun hasMatch(pattern: String): Boolean {
        if (!isLoaded || pattern.length !in 1..MAX_LEN) return true
        val b = buckets[pattern.length]
        for (w in b.words) if (fits(w, pattern)) return true
        return false
    }

    /**
     * Verilen desene (`?` veya `_` joker) uyan sözlük kelimelerini döner.
     * Onay ekranındaki çözülmemiş yuvalar için hızlı aday önerisi üretir.
     */
    fun matchPattern(pattern: String, limit: Int = 12): List<String> {
        if (!isLoaded || pattern.length !in 1..MAX_LEN || limit <= 0) return emptyList()
        val norm = pattern.replace('_', '?').uppercase(TR)
        val b = buckets[norm.length]
        val seen = LinkedHashSet<String>(minOf(limit, 16))
        for (w in b.words) {
            if (fits(w, norm)) {
                seen.add(w)
                if (seen.size >= limit) break
            }
        }
        return seen.toList()
    }

    /**
     * Metin bir Türkçe kelimeye benziyor mu? Başlık kelime olarak var olması ya da
     * (ekleri atılınca, en az 3 harf kalacak şekilde) bir başlık kelimeye dönüşmesi yeterli.
     * Girdi aksansız, küçük harfli, sadece a-z olmalı (bkz. fold).
     */
    fun looksLikeWord(folded: String): Boolean {
        if (!isLoaded || folded.isEmpty()) return false
        if (folded in canonicalMap) return true
        for (suf in SUFFIXES) {
            if (folded.length - suf.length >= 3 && folded.endsWith(suf)) {
                val root = folded.substring(0, folded.length - suf.length)
                if (root in canonicalMap) return true
                // ikinci kat ek (ör. kitap-lar-in)
                for (suf2 in SUFFIXES) {
                    if (root.length - suf2.length >= 3 && root.endsWith(suf2) &&
                        root.substring(0, root.length - suf2.length) in canonicalMap) return true
                }
            }
        }
        for (vs in VERB_SUFFIXES) {
            if (folded.length - vs.length >= 2 && folded.endsWith(vs)) {
                val stem = folded.substring(0, folded.length - vs.length)
                if ((stem + "mak") in canonicalMap || (stem + "mek") in canonicalMap) return true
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

    /** Türkçe kök varyantları: ünlü düşmesi (burnu->burun), ünsüz yumuşaması (kitab<->kitap, ayagi->ayak, kalb<->kalp). */
    private fun stemVariants(q: String): List<String> {
        val out = ArrayList<String>(3)
        VOWEL_DROP_VARIANTS[q]?.let { out.add(it) }
        if (q.length in 4..STEM_LEN) {
            val alt = when (q.last()) {
                'd' -> 't'
                't' -> 'd'
                'b' -> 'p'
                'p' -> 'b'
                'g' -> 'k'
                'k' -> 'g'
                else -> null
            }
            if (alt != null) out.add(q.dropLast(1) + alt)
        }
        // 5 harfli çekimli köklerde sonda ünlü + yumuşamış ünsüz (ör. ayagi -> ayak, etegi -> etek, ocagi -> ocak)
        if (q.length == STEM_LEN && q[4] in "aeiou") {
            val soft = when (q[3]) {
                'g' -> 'k'
                'b' -> 'p'
                'd' -> 't'
                else -> null
            }
            if (soft != null) out.add(q.substring(0, 3) + soft)
        }
        return out
    }

    /**
     * Verilen uzunluk ve desene (ör. "A??E?") uyan kelimeleri, tanımlarının
     * sorgu köklerini ne kadar içerdiğine göre puanlar. En yüksek puan başta.
     */
    fun search(length: Int, pattern: String, query: Set<String>, exactAt: BooleanArray? = null): List<TdkHit> {
        if (!isLoaded || length !in 1..MAX_LEN || query.isEmpty()) return emptyList()
        // Her sorgu kökü kendi grubuna atanır; ünlü düşmesi/ünsüz yumuşaması varyantları aynı grupta yer alır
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
            for (alt in stemVariants(q)) {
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
        // Ters indeks: tüm kovayı taramak yerine yalnızca sorgu köklerinden en az birini içeren adayları topla.
        val candIndices = LinkedHashSet<Int>()
        for (id in idToGroup.keys) {
            val posting = b.postings[id] ?: continue
            for (idx in posting) candIndices.add(idx)
        }
        if (candIndices.isEmpty()) return emptyList()

        val out = ArrayList<TdkHit>(candIndices.size)
        val bestPerGroup = DoubleArray(groups)
        val avgdl = b.avgDocLen
        for (i in candIndices) {
            val w = b.words[i]
            if (!fits(w, pattern, exactAt)) continue
            bestPerGroup.fill(0.0)
            val docStems = b.stems[i]
            var prevGroup = -1
            var bigramMask = 0L
            for (id in docStems) {
                val g = idToGroup[id]
                if (g == null) {
                    prevGroup = -1
                    continue
                }
                val x = idToWeight[id] ?: 0.0
                if (x > bestPerGroup[g]) bestPerGroup[g] = x
                if (prevGroup >= 0 && kotlin.math.abs(g - prevGroup) == 1) {
                    val pairIdx = minOf(g, prevGroup)
                    if (pairIdx < 63) bigramMask = bigramMask or (1L shl pairIdx)
                }
                prevGroup = g
            }
            var raw = 0.0
            var m = 0
            for (g in 0 until groups) {
                if (bestPerGroup[g] > 0.0) { raw += bestPerGroup[g]; m++ }
            }
            if (raw <= 0.0) continue
            // BM25 tanım uzunluğu normalizasyonu: kısa doğrudan eş anlamlıları öne çıkarır, uzun ansiklopedik tanımları dengeler.
            val dl = maxOf(1, docStems.size)
            val lenNorm = (1.0 - BM25_B + BM25_B * (dl.toDouble() / avgdl)).coerceAtLeast(MIN_LEN_NORM)
            var s = raw / lenNorm
            // Çoklu sorgu kökü kapsama bonusu + ardışık (bigram) ifade yakınlık bonusu.
            if (groups >= 2 && m >= 2) {
                val cov = (m - 1).toDouble() / (groups - 1).toDouble()
                s *= (1.0 + COVERAGE_BOOST * cov)
                val bigrams = bigramMask.countOneBits()
                if (bigrams > 0) {
                    s *= (1.0 + minOf(MAX_BIGRAM_BOOST, bigrams * BIGRAM_BOOST))
                }
            }
            out.add(TdkHit(w, s, m))
        }
        out.sortWith(compareByDescending<TdkHit> { it.score }.thenByDescending { it.matched })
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
        val exact = ArrayList<String>()
        val fuzzy = ArrayList<String>()
        for (w in b.words) {
            val fw = fold(w)
            if (fw.length != w.length) continue
            if (prefix.isNotEmpty() && !fw.startsWith(prefix)) continue
            if (suffix.isNotEmpty() && !fw.endsWith(suffix)) continue
            val mid = w.substring(prefix.length, prefix.length + length)
            if (!fits(mid, pattern, exactAt)) continue
            val isExact = mid.indices.all { pattern[it] == '?' || mid[it] == pattern[it] }
            if (isExact) exact.add(mid) else fuzzy.add(mid)
        }
        return (exact + fuzzy).distinct()
    }
}
