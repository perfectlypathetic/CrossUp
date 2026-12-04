package com.example.crossup.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.util.Log
import com.example.crossup.GameLog
import com.example.crossup.game.Candidate
import com.example.crossup.game.TR
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.Rect
import com.example.crossup.parser.crop
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * TDK ile çevrimdışı ipucu çözücü.
 *  0) "... SİMGESİ" ipuçları: element tablosundan (OKSİJEN -> O, AZOT -> N ...).
 *  1) readClue: ipucu görüntüsünü ML Kit ile okur (yazı yoksa boş döner).
 *  2) candidates: yazıdan kök çıkarır, uzunluğa ve desene uyan kelimeleri tanım örtüşmesine göre sıralar.
 * Güven düşükse candidates null döner.
 */
class TdkMatcher(ctx: Context) {
    private val db = TdkDb.get(ctx)
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    /** Son candidates() çağrısının sonucu (teşhis için): neden çözüldü / neden elendi. */
    @Volatile var lastReason: String = ""
        private set

    /** Son readClue() çağrısında birleştirilen parçalar (teşhis için), ör. "KUYRUKL+U". */
    @Volatile var lastJoins: String = ""
        private set

    companion object {
        private const val TAG = "TdkMatcher"

        /** En iyi adayın puanı bundan düşükse güvenme (null dön). */
        const val MIN_TOP = 3.0
        /** 1-2 harflik cevaplarda tanım eşleşmesi daha gürültülü: daha yüksek puan ve dar eşitlik sınırı şart. */
        const val MIN_TOP_SHORT = 5.0
        /** En iyi puanın bu oranından düşük adaylar listeye girmez. */
        const val KEEP_RATIO = 0.35
        /** En fazla kaç aday döner. */
        const val MAX_CANDS = 10
        /** En iyi puana yakın (>= %90) bu kadardan çok aday varsa belirsizdir (null dön). */
        const val MAX_TIED = 30
        /** 1-2 harflik cevaplarda eşit aday sınırı. */
        const val MAX_TIED_SHORT = 10

        /** Çevrimdışı zıt anlamlı bulmaca tablosu ("X DEĞİL" kalıpları için). */
        internal val ANTONYMS: Map<String, List<String>> = hashMapOf(
            "oksuz" to listOf("YETİM"), "yetim" to listOf("ÖKSÜZ"),
            "vegan" to listOf("ETÇİL", "OBUR"),
            "aci" to listOf("TATLI"), "tatli" to listOf("ACI", "TUZLU", "EKŞİ"),
            "ak" to listOf("KARA"), "kara" to listOf("AK", "BEYAZ"),
            "beyaz" to listOf("SİYAH", "KARA"), "siyah" to listOf("BEYAZ", "AK"),
            "acik" to listOf("KAPALI", "KOYU"), "kapali" to listOf("AÇIK"),
            "agir" to listOf("HAFİF"), "hafif" to listOf("AĞIR"),
            "alcak" to listOf("YÜKSEK"), "yuksek" to listOf("ALÇAK"),
            "alt" to listOf("ÜST"), "ust" to listOf("ALT"),
            "arti" to listOf("EKSİ"), "eksi" to listOf("ARTI"),
            "asagi" to listOf("YUKARI"), "yukari" to listOf("AŞAĞI"),
            "az" to listOf("ÇOK"), "cok" to listOf("AZ"),
            "baris" to listOf("SAVAŞ", "HARP"), "savas" to listOf("BARIŞ", "SULH"),
            "bati" to listOf("DOĞU", "ŞARK"), "dogu" to listOf("BATI", "GARP"),
            "kuzey" to listOf("GÜNEY"), "guney" to listOf("KUZEY"),
            "bayat" to listOf("TAZE"), "taze" to listOf("BAYAT"),
            "bekar" to listOf("EVLİ"), "evli" to listOf("BEKAR"),
            "bos" to listOf("DOLU"), "dolu" to listOf("BOŞ"),
            "buyuk" to listOf("KÜÇÜK", "UFAK"), "kucuk" to listOf("BÜYÜK", "İRİ"),
            "canli" to listOf("ÖLÜ", "CANSIZ"), "olu" to listOf("CANLI", "DİRİ", "SAĞ"),
            "diri" to listOf("ÖLÜ"), "sag" to listOf("SOL", "ÖLÜ"), "sol" to listOf("SAĞ"),
            "cesur" to listOf("KORKAK"), "korkak" to listOf("CESUR", "YİĞİT"),
            "cimri" to listOf("CÖMERT"), "comert" to listOf("CİMRİ"),
            "cirkin" to listOf("GÜZEL"), "guzel" to listOf("ÇİRKİN"),
            "dar" to listOf("GENİŞ", "BOL"), "genis" to listOf("DAR"),
            "derin" to listOf("SIĞ"), "sig" to listOf("DERİN"),
            "dik" to listOf("EĞİK", "YATAY"), "yatay" to listOf("DİKEY", "DİK"), "dikey" to listOf("YATAY"),
            "dogal" to listOf("YAPAY", "SUNİ"), "yapay" to listOf("DOĞAL", "TABİİ"),
            "dogru" to listOf("YANLIŞ", "EĞRİ"), "yanlis" to listOf("DOĞRU"),
            "dost" to listOf("DÜŞMAN"), "dusman" to listOf("DOST"),
            "duz" to listOf("EĞRİ", "TERS", "KIVIRCIK"), "ters" to listOf("DÜZ"),
            "erkek" to listOf("KADIN", "DİŞİ"), "kadin" to listOf("ERKEK"), "disi" to listOf("ERKEK"),
            "erken" to listOf("GEÇ"), "gec" to listOf("ERKEN"),
            "eski" to listOf("YENİ"), "yeni" to listOf("ESKİ"),
            "fakir" to listOf("ZENGİN", "VARLIKLI"), "zengin" to listOf("FAKİR", "YOKSUL"),
            "gece" to listOf("GÜNDÜZ"), "gunduz" to listOf("GECE"),
            "genc" to listOf("YAŞLI", "İHTİYAR"), "yasli" to listOf("GENÇ"),
            "gercek" to listOf("SAHTE", "HAYAL", "YAPAY"), "sahte" to listOf("GERÇEK", "ASLI"),
            "geri" to listOf("İLERİ"), "ileri" to listOf("GERİ"),
            "giris" to listOf("ÇIKIŞ"), "cikis" to listOf("GİRİŞ", "İNİŞ"),
            "gizli" to listOf("AÇIK", "ALENİ"),
            "hizli" to listOf("YAVAŞ"), "yavas" to listOf("HIZLI", "ÇABUK"),
            "ic" to listOf("DIŞ"), "dis" to listOf("İÇ"),
            "ilk" to listOf("SON"), "son" to listOf("İLK"),
            "ilkel" to listOf("MODERN", "ÇAĞDAŞ"), "modern" to listOf("İLKEL", "ESKİ"),
            "ince" to listOf("KALIN"), "kalin" to listOf("İNCE"),
            "iyi" to listOf("KÖTÜ", "FENA"), "kotu" to listOf("İYİ"),
            "kaba" to listOf("NAZİK", "KİBAR"), "nazik" to listOf("KABA"),
            "karanlik" to listOf("AYDINLIK"), "aydinlik" to listOf("KARANLIK"),
            "kati" to listOf("SIVI", "YUMUŞAK"), "sivi" to listOf("KATI"),
            "kisa" to listOf("UZUN"), "uzun" to listOf("KISA"),
            "kis" to listOf("YAZ"), "yaz" to listOf("KIŞ"),
            "kuru" to listOf("YAŞ", "ISLAK", "NEMLİ"), "yas" to listOf("KURU"), "islak" to listOf("KURU"),
            "mat" to listOf("PARLAK"), "parlak" to listOf("MAT"),
            "mutlu" to listOf("ÜZGÜN", "MUTSUZ"), "uzgun" to listOf("MUTLU", "NEŞELİ"),
            "negatif" to listOf("POZİTİF"), "pozitif" to listOf("NEGATİF"),
            "olgun" to listOf("HAM", "TOY"), "ham" to listOf("OLGUN"),
            "on" to listOf("ARKA"), "arka" to listOf("ÖN"),
            "ozgur" to listOf("TUTSAK", "ESİR"), "esir" to listOf("ÖZGÜR", "HÜR"),
            "pahali" to listOf("UCUZ"), "ucuz" to listOf("PAHALI"),
            "pasif" to listOf("AKTİF", "ETKİN"), "aktif" to listOf("PASİF"),
            "saglam" to listOf("ÇÜRÜK", "BOZUK"), "curuk" to listOf("SAĞLAM"),
            "sert" to listOf("YUMUŞAK"), "yumusak" to listOf("SERT"),
            "sessiz" to listOf("SESLİ", "GÜRÜLTÜLÜ"),
            "sicak" to listOf("SOĞUK"), "soguk" to listOf("SICAK"),
            "somut" to listOf("SOYUT"), "soyut" to listOf("SOMUT"),
            "tek" to listOf("ÇİFT"), "cift" to listOf("TEK"),
            "tembel" to listOf("ÇALIŞKAN"), "caliskan" to listOf("TEMBEL"),
            "temiz" to listOf("KİRLİ", "PİS"), "kirli" to listOf("TEMİZ"), "pis" to listOf("TEMİZ"),
            "tok" to listOf("AÇ"), "ac" to listOf("TOK"),
            "uzak" to listOf("YAKIN"), "yakin" to listOf("UZAK", "IRAK"),
            "var" to listOf("YOK"), "yok" to listOf("VAR"),
            "yerli" to listOf("YABANCI"), "yabanci" to listOf("YERLİ"),
            "zayif" to listOf("ŞİŞMAN", "GÜÇLÜ", "KUVVETLİ"), "sisman" to listOf("ZAYIF", "SISKA", "İNCE"),
            "dev" to listOf("CÜCE"), "cuce" to listOf("DEV"),
            "zor" to listOf("KOLAY"), "kolay" to listOf("ZOR", "GÜÇ"),
            "koy" to listOf("KENT", "ŞEHİR"), "kent" to listOf("KÖY"), "sehir" to listOf("KÖY")
        )
        /** OCR'dan en az bu kadar harf okunmalı, yoksa resimli ipucu sayılır. */
        const val MIN_LETTERS = 3
        /** OCR öncesi görüntü bu yüksekliğe (piksel) büyütülür (en çok 4 kat). */
        private const val TARGET_H = 360f
        /** enlarge() ile eklenen kenar boşluğu (piksel). */
        private const val PAD = 24
        /** Bir satırın genişliği kutunun bu oranından büyükse "kutuyu dolduruyor" sayılır. */
        private const val FULL_LINE = 0.80f
        /** Tek başına gerçek kelime olan kısa parçalar: bunlar bölünmüş ek sayılmaz. */
        private val SHORT_WORDS = hashSetOf("ve", "mi", "mu", "de", "da", "ki", "bu", "su", "ya", "ne", "na", "ise", "ile", "is")
        /** Sözlükte nota/element/harf olarak geçen ama satır sonunda ek parçası olabilen 2 harfliler (ör. "YÖNETİCİ" + "Sİ", "BAHARAT" + "LI"). */
        private val NOTE_SUFFIX_WORDS = hashSetOf(
            "si", "la", "fa", "re", "do",
            "li", "lu", "ci", "cu", "ce", "ca", "le", "ti", "tu", "di", "du", "ni", "nu", "sa", "se", "ma", "me"
        )

        /** Element adı (aksansız, küçük harf) -> sembol. Semboller bilerek büyük harfle yazıldı. */
        private val ELEMENTS: List<Pair<String, String>> = listOf(
            "hidrojen" to "H", "helyum" to "HE", "lityum" to "LI", "berilyum" to "BE", "bor" to "B",
            "karbon" to "C", "azot" to "N", "oksijen" to "O", "flor" to "F", "neon" to "NE",
            "sodyum" to "NA", "magnezyum" to "MG", "aluminyum" to "AL", "silisyum" to "SI",
            "fosfor" to "P", "kukurt" to "S", "klor" to "CL", "argon" to "AR", "potasyum" to "K",
            "kalsiyum" to "CA", "skandiyum" to "SC", "titanyum" to "TI", "vanadyum" to "V", "krom" to "CR",
            "mangan" to "MN", "demir" to "FE", "kobalt" to "CO", "nikel" to "NI", "bakir" to "CU",
            "cinko" to "ZN", "galyum" to "GA", "germanyum" to "GE", "arsenik" to "AS", "selenyum" to "SE",
            "brom" to "BR", "kripton" to "KR", "rubidyum" to "RB", "stronsiyum" to "SR", "itriyum" to "Y",
            "zirkonyum" to "ZR", "niobyum" to "NB", "molibden" to "MO", "teknesyum" to "TC", "rutenyum" to "RU",
            "rodyum" to "RH", "paladyum" to "PD", "gumus" to "AG", "kadmiyum" to "CD", "indiyum" to "IN",
            "kalay" to "SN", "antimon" to "SB", "tellur" to "TE", "iyot" to "I", "ksenon" to "XE",
            "sezyum" to "CS", "baryum" to "BA", "lantan" to "LA", "seriyum" to "CE", "praseodim" to "PR",
            "neodim" to "ND", "prometyum" to "PM", "samaryum" to "SM", "evropiyum" to "EU", "gadolinyum" to "GD",
            "terbiyum" to "TB", "disprozyum" to "DY", "holmiyum" to "HO", "erbiyum" to "ER", "tulyum" to "TM",
            "iterbiyum" to "YB", "lutesyum" to "LU", "hafniyum" to "HF", "tantal" to "TA", "volfram" to "W",
            "tungsten" to "W", "renyum" to "RE", "osmiyum" to "OS", "iridyum" to "IR", "platin" to "PT",
            "altin" to "AU", "civa" to "HG", "talyum" to "TL", "kursun" to "PB", "bizmut" to "BI",
            "polonyum" to "PO", "astat" to "AT", "radon" to "RN", "fransiyum" to "FR", "radyum" to "RA",
            "aktinyum" to "AC", "toryum" to "TH", "protaktinyum" to "PA", "uranyum" to "U", "neptunyum" to "NP",
            "plutonyum" to "PU", "amerikyum" to "AM", "kuryum" to "CM", "berkelyum" to "BK", "kaliforniyum" to "CF",
            "aynstaynyum" to "ES", "fermiyum" to "FM", "mendelevyum" to "MD", "nobelyum" to "NO", "lavrensiyum" to "LR",
            "rutherfordyum" to "RF", "dubniyum" to "DB", "seaborgiyum" to "SG", "bohriyum" to "BH", "hassiyum" to "HS",
            "meitneryum" to "MT", "kurcatovyum" to "KU"
        ).sortedByDescending { it.first.length }
    }

    /** Sözlüğü yükler (ilk seferde ~0,5 sn). Başarılıysa true. */
    suspend fun prepare(): Boolean = withContext(Dispatchers.IO) { db.ensureLoaded() }

    val ready: Boolean get() = db.isLoaded

    /** Kelime TDK sözlüğünde başlık kelime olarak var mı? */
    fun isWord(word: String): Boolean = db.isLoaded && db.isWord(TdkDb.fold(word))

    /** Desene (ör. "?TR", büyük harf) uyan en az bir TDK kelimesi var mı? */
    fun hasMatch(pattern: String): Boolean = db.isLoaded && db.hasMatch(pattern)

    /** Sözlük yüklenemediyse sebebi (teşhis için). */
    val loadError: String get() = db.lastError

    /** OCR'ın okuduğu tek satır: metin, üst/alt/sol/sağ konum ve genişliğin görüntü genişliğine oranı (bilinmiyorsa null). */
    private class ClueLine(val text: String, val top: Int, val bottom: Int, val left: Int, val fill: Float?, val right: Int = 0)

    /** Aynı metin bölgesini iki kez okuyan örtüşen ML Kit satırlarını eler (ör. "K_LMAK" + üstüne binen "K"). */
    private fun dedupOverlappingLines(lines: List<ClueLine>): List<ClueLine> {
        if (lines.size < 2) return lines
        val ordered = lines.sortedWith(
            compareByDescending<ClueLine> { it.text.trim().length }
                .thenByDescending { it.right - it.left }
        )
        val kept = ArrayList<ClueLine>(lines.size)
        for (cand in ordered) {
            val cw = cand.right - cand.left
            val ch = cand.bottom - cand.top
            val dup = cw > 0 && ch > 0 && kept.any { k ->
                val kw = k.right - k.left
                val kh = k.bottom - k.top
                if (kw <= 0 || kh <= 0) return@any false
                val ovX = minOf(cand.right, k.right) - maxOf(cand.left, k.left)
                val ovY = minOf(cand.bottom, k.bottom) - maxOf(cand.top, k.top)
                ovX * 2 >= minOf(cw, kw) && ovY * 2 >= minOf(ch, kh)
            }
            if (!dup) kept.add(cand)
        }
        return kept
    }

    private suspend fun ocrLines(bmp: Bitmap): List<ClueLine> {
        val big = enlarge(bmp)
        val contentW = (big.width - 2 * PAD).toFloat().coerceAtLeast(1f)
        return suspendCancellableCoroutine { cont ->
            recognizer.process(InputImage.fromBitmap(big, 0))
                .addOnSuccessListener { t ->
                    val out = ArrayList<ClueLine>()
                    for (b in t.textBlocks) for (l in b.lines) {
                        val bb = l.boundingBox
                        out.add(ClueLine(l.text, bb?.top ?: 0, bb?.bottom ?: 0, bb?.left ?: 0, bb?.let { it.width() / contentW }, bb?.right ?: 0))
                    }
                    if (cont.isActive) cont.resume(dedupOverlappingLines(out))
                }
                .addOnFailureListener {
                    GameLog.w(TAG, "OCR (ML Kit) hata verdi: ${it.message}")
                    if (cont.isActive) cont.resume(emptyList())
                }
        }
    }

    /** İpucu kırpması yeşil arka planlı yazılı ipucu mu (resimli değil)? */
    private fun isGreenClueBg(crop: Bitmap): Boolean {
        val w = crop.width; val h = crop.height
        if (w < 16 || h < 16) return false
        var bgGreen = 0; var nonGreenColor = 0; var tot = 0
        var y = 2
        while (y < h - 2) {
            var x = 2
            while (x < w - 2) {
                val p = crop.getPixel(x, y)
                val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                tot++
                val isNewClueGreen = kotlin.math.abs(r - 0xDB) + kotlin.math.abs(g - 0xED) + kotlin.math.abs(b - 0xDE) < 40
                val isOldClueGreen = kotlin.math.abs(r - 0xD7) + kotlin.math.abs(g - 0xF1) + kotlin.math.abs(b - 0xCA) < 45
                if (isNewClueGreen || isOldClueGreen) bgGreen++
                else if (maxOf(r, g, b) > 125 && maxOf(r, g, b) - minOf(r, g, b) > 25) nonGreenColor++
                x += 2
            }
            y += 2
        }
        return tot > 0 && bgGreen * 2 >= tot && nonGreenColor * 10 <= tot
    }

    /**
     * "KOMP_" veya "İ_İN" gibi tek satırlı boşluklu ipuçlarındaki alt çizgiyi (_) görsel olarak bulur.
     * ML Kit alt çizgiyi ya tamamen atlar ("KOMP") ya da komşu harfle birleştirir ("LİN").
     * Dönüş: (solVar, sağVar, x0, x1, yTop, yBot) veya null.
     */
    private fun findUnderscore(crop: Bitmap): IntArray? {
        val w = crop.width; val h = crop.height
        if (!isGreenClueBg(crop)) return null

        fun isInk(px: Int, py: Int): Boolean {
            val p = crop.getPixel(px, py)
            return maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) < 120
        }

        val xMin = 3; val xMax = w - 3
        val yMin = 3; val yMax = h - 3
        if (xMax <= xMin || yMax <= yMin) return null
        val rowHas = BooleanArray(yMax - yMin) { ry ->
            val py = yMin + ry
            (xMin until xMax).any { px -> isInk(px, py) }
        }
        val gapMax = maxOf(2, h / 32)
        val bands = ArrayList<Pair<Int, Int>>()
        var i = 0
        while (i < rowHas.size) {
            if (!rowHas[i]) { i++; continue }
            val s = i
            while (i < rowHas.size) {
                if (rowHas[i]) { i++; continue }
                var next = -1
                for (d in 1..gapMax) if (i + d < rowHas.size && rowHas[i + d]) { next = i + d; break }
                if (next >= 0) i = next else break
            }
            bands.add((yMin + s) to (yMin + i - 1))
        }
        // Ğ/İ/Ö/Ü üzerindeki nokta/yay veya alt çizginin ince ayrı şeridini ana metin şeridiyle birleştir.
        var merged = true
        while (merged && bands.size > 1) {
            merged = false
            for (bi in 0 until bands.size - 1) {
                val a = bands[bi]; val b = bands[bi + 1]
                val ha = a.second - a.first + 1
                val hb = b.second - b.first + 1
                val gap = b.first - a.second - 1
                val thinLimit = maxOf(5, maxOf(ha, hb) / 3)
                if (gap <= maxOf(6, h / 10) && minOf(ha, hb) <= thinLimit) {
                    bands[bi] = a.first to b.second
                    bands.removeAt(bi + 1)
                    merged = true
                    break
                }
            }
        }
        if (bands.size != 1) return null
        val (yt, yb) = bands[0]
        val lh = yb - yt + 1
        if (lh < 8) return null

        // Ş/Ç çengeli yb'yi alt çizginin altına çekebilir; alt %30 bandı alt çizgiyi güvenle kapsar.
        val botCut = yb - maxOf(2, (lh * 0.30).toInt())
        val topCut = botCut
        val cols = xMax - xMin
        var bestS = -1; var bestE = -1; var curS = -1
        for (ci in 0 until cols) {
            val px = xMin + ci
            val hasUpper = (yt until topCut).any { py -> isInk(px, py) }
            val hasLower = (botCut..yb).any { py -> isInk(px, py) }
            val isBar = hasLower && !hasUpper
            if (isBar) {
                if (curS < 0) curS = ci
            } else if (curS >= 0) {
                if (ci - 1 - curS > bestE - bestS) { bestS = curS; bestE = ci - 1 }
                curS = -1
            }
        }
        if (curS >= 0 && cols - 1 - curS > bestE - bestS) { bestS = curS; bestE = cols - 1 }
        if (bestS < 0) return null

        val bw = bestE - bestS + 1
        val bx0 = xMin + bestS; val bx1 = xMin + bestE
        if (bw < maxOf(4, (lh * 0.35).toInt()) || bw > (w * 0.65).toInt()) return null
        // Alt çizginin gerçek dikey aralığını bul (harf tabanının altında kalabilir;
        // ör. "_AYIK"ta A'nın sol ayağı üst satırda biterken alt çizgi daha aşağıdadır).
        var barY0 = yb; var barY1 = botCut
        for (py in botCut..yb) {
            if ((bx0..bx1).any { px -> isInk(px, py) }) {
                if (py < barY0) barY0 = py
                if (py > barY1) barY1 = py
            }
        }
        // Alt çizgi yatay olarak harften kopuk olmalı (L harfinin alt çizgisi sol dikmeye yapışıktır).
        val leftConn = bx0 > xMin && (barY0..barY1).any { py -> isInk(bx0 - 1, py) }
        val rightConn = bx1 + 1 < xMax && (barY0..barY1).any { py -> isInk(bx1 + 1, py) }
        if (leftConn || rightConn) return null

        val hasLeft = (xMin until (bx0 - 1)).any { px -> (yt..yb).any { py -> isInk(px, py) } }
        val hasRight = ((bx1 + 2) until xMax).any { px -> (yt..yb).any { py -> isInk(px, py) } }
        if (!hasLeft && !hasRight) return null
        return intArrayOf(if (hasLeft) 1 else 0, if (hasRight) 1 else 0, bx0, bx1, yt, yb)
    }

    /**
     * Alt çizgisi temizlenmiş kırpmada ML Kit sembollerini x konumuna göre sol/sağ olarak ayırır.
     * Tek harfli dar kırpmalarda ML Kit'in harfi çiftlemesini ("U" -> "UU") ve üst üste binen blok
     * tekrarlarını ("İZ" -> "İİZZ") önler.
     */
    private suspend fun ocrSplitAtX(cleaned: Bitmap, splitXCrop: Float): Pair<String, String> {
        val scale = (TARGET_H / cleaned.height.toFloat()).coerceIn(1f, 4f)
        val splitBig = PAD + splitXCrop * scale
        val big = enlarge(cleaned)
        return suspendCancellableCoroutine { cont ->
            recognizer.process(InputImage.fromBitmap(big, 0))
                .addOnSuccessListener { t ->
                    val leftSyms = ArrayList<Triple<Int, Int, String>>()
                    val rightSyms = ArrayList<Triple<Int, Int, String>>()
                    for (b in t.textBlocks) for (l in b.lines) for (el in l.elements) {
                        val syms = el.symbols
                        if (syms.isNotEmpty()) {
                            for (s in syms) {
                                val bb = s.boundingBox ?: continue
                                val cx = (bb.left + bb.right) * 0.5f
                                val sym = Triple(bb.left, bb.right, s.text)
                                if (cx < splitBig) leftSyms.add(sym) else rightSyms.add(sym)
                            }
                        } else {
                            val bb = el.boundingBox ?: continue
                            val cx = (bb.left + bb.right) * 0.5f
                            val sym = Triple(bb.left, bb.right, el.text)
                            if (cx < splitBig) leftSyms.add(sym) else rightSyms.add(sym)
                        }
                    }
                    fun mergeDedup(list: List<Triple<Int, Int, String>>): String {
                        val kept = ArrayList<Triple<Int, Int, String>>()
                        for (s in list.sortedWith(compareBy({ it.first }, { it.second }))) {
                            val prev = kept.lastOrNull()
                            if (prev != null) {
                                val ov = minOf(prev.second, s.second) - maxOf(prev.first, s.first)
                                val minW = minOf(prev.second - prev.first, s.second - s.first).coerceAtLeast(1)
                                if (ov * 10 >= minW * 4) continue
                            }
                            kept.add(s)
                        }
                        return kept.joinToString("") { it.third }.replace(Regex("\\s+"), "").uppercase(TR)
                    }
                    val l = mergeDedup(leftSyms)
                    val r = mergeDedup(rightSyms)
                    if (cont.isActive) cont.resume(l to r)
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume("" to "")
                }
        }
    }

    /** Verilen yatay aralıktaki bağımsız mürekkep sütun kümelerinin sayısını döner (harf sayısı tahmini). */
    private fun countInkClusters(crop: Bitmap, yMin: Int, yMax: Int, xStart: Int, xEnd: Int): Int {
        val xs = xStart.coerceIn(0, crop.width)
        val xe = xEnd.coerceIn(xs, crop.width)
        var clusters = 0
        var inInk = false
        for (px in xs until xe) {
            var has = false
            for (py in yMin..yMax) {
                val p = crop.getPixel(px, py)
                if (maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) < 120) {
                    has = true; break
                }
            }
            if (has && !inInk) { clusters++; inInk = true }
            else if (!has) inInk = false
        }
        return clusters
    }

    /** ML Kit her harfi iki kez okuduğunda ("İİZZ" -> "İZ", "UU" -> "U") mürekkep kümesi sayısıyla doğrulanmışsa düzeltir. */
    private fun collapseDoubledOcr(s: String, clusters: Int): String {
        if (s.length < 2 || s.length % 2 != 0 || clusters != s.length / 2) return s
        for (i in 0 until s.length step 2) if (s[i] != s[i + 1]) return s
        val sb = StringBuilder(s.length / 2)
        for (i in 0 until s.length step 2) sb.append(s[i])
        return sb.toString()
    }

    /**
     * ML Kit'in atladığı tek başına ince dikey 'I' veya 'İ' harfini yapısal olarak tanır
     * (ör. "MAKSATL" + alt satırda tek "I").
     */
    private fun detectSingleI(crop: Bitmap, yMin: Int, yMax: Int, xStart: Int = 4, xEnd: Int = crop.width - 6): String? {
        val bh = yMax - yMin + 1
        if (bh < 10) return null
        val xs = xStart.coerceIn(0, crop.width)
        val xe = xEnd.coerceIn(xs, crop.width)
        var xMin = xe; var xMax = -1; var ink = 0
        val rowInk = IntArray(bh)
        for (py in yMin..yMax) {
            var r = 0
            for (px in xs until xe) {
                val p = crop.getPixel(px, py)
                if (maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) < 130) {
                    r++
                    if (px < xMin) xMin = px
                    if (px > xMax) xMax = px
                }
            }
            rowInk[py - yMin] = r
            ink += r
        }
        if (xMax < xMin) return null
        val bw = xMax - xMin + 1
        if (bw < 2 || bw > maxOf(5, (bh * 0.42).toInt())) return null
        // Üst bölgede boş satır aralığı varsa noktalı 'İ', kesintisiz dikey çubuksa 'I'.
        val dotLimit = (bh * 0.42).toInt().coerceAtLeast(2)
        var gapStart = -1; var gapEnd = -1
        for (i in 1 until dotLimit) {
            if (rowInk[i] == 0) {
                if (gapStart < 0) gapStart = i
                gapEnd = i
            } else if (gapStart >= 0) break
        }
        if (gapStart > 0 && gapEnd < bh - 4) {
            val dotRows = (0 until gapStart).count { rowInk[it] > 0 }
            val stemRows = (gapEnd + 1 until bh).count { rowInk[it] > 0 }
            val stemSpan = bh - (gapEnd + 1)
            if (dotRows >= 1 && stemRows * 10 >= stemSpan * 8 && stemSpan * 10 >= bh * 5) return "İ"
        }
        val filledRows = rowInk.count { it > 0 }
        return if (filledRows * 10 >= bh * 8 && ink * 10 >= bw * bh * 5) "I" else null
    }

    /**
     * Harf veya alt çizgiye bitişik '0' rakamlarını 'O' harfine düzeltir ("0_DU" → "O_DU", "0ZANIN" → "OZANIN").
     * Sayısal ipuçlarını ("22. HARF", "10. YIL") bozmaz.
     */
    private fun fixZeroAsO(s: String): String {
        if (!s.contains('0')) return s
        var cur = s
        val rx = Regex("(?<=[\\p{L}_])0|0(?=[\\p{L}_])")
        while (true) {
            val next = rx.replace(cur, "O")
            if (next == cur) return cur
            cur = next
        }
    }

    /** İpucu görüntüsündeki yazıyı okur. Okunamazsa boş metin döner. Ortadan bölünmüş kelimeler birleştirilir. */
    suspend fun readClue(crop: Bitmap): String {
        if (!db.isLoaded) return ""
        return try {
            val under = findUnderscore(crop)
            if (under != null) {
                val hasLeft = under[0] == 1; val hasRight = under[1] == 1
                val bx0 = under[2]; val bx1 = under[3]
                val yt = under[4]; val yb = under[5]
                // Alt çizgiyi arka plan rengiyle boyayıp tam kutuda oku (dar tek-harf kırpma halüsinasyonunu önler).
                val cleaned = crop.copy(Bitmap.Config.ARGB_8888, true)
                val bgPx = (0xFF shl 24) or (crop.getPixel(minOf(1, crop.width - 1), minOf(1, crop.height - 1)) and 0xFFFFFF)
                for (py in yt..yb) for (px in bx0..bx1) cleaned.setPixel(px, py, bgPx)
                val (sLeft, sRight) = ocrSplitAtX(cleaned, (bx0 + bx1) * 0.5f)
                val y0Tight = (yt - 4).coerceAtLeast(0)
                val y1Tight = (yb + 5).coerceAtMost(crop.height)
                val leftRaw = if (!hasLeft) "" else sLeft.ifEmpty {
                    val lc = crop.crop(Rect(0, y0Tight, bx0.coerceAtLeast(2), y1Tight))
                    joinLines(ocrLines(lc)).replace(Regex("\\s+"), "").uppercase(TR)
                        .ifEmpty { detectSingleI(crop, yt, yb, 2, bx0) ?: "" }
                }
                val rightRaw = if (!hasRight) "" else sRight.ifEmpty {
                    val rx = (bx1 + 1).coerceAtMost(crop.width - 2)
                    val rc = crop.crop(Rect(rx, y0Tight, crop.width, y1Tight))
                    joinLines(ocrLines(rc)).replace(Regex("\\s+"), "").uppercase(TR)
                        .ifEmpty { detectSingleI(crop, yt, yb, rx, crop.width - 2) ?: "" }
                }
                val leftTxt = if (leftRaw.isEmpty()) "" else collapseDoubledOcr(leftRaw, countInkClusters(crop, yt, yb, 3, bx0))
                val rightTxt = if (rightRaw.isEmpty()) "" else collapseDoubledOcr(rightRaw, countInkClusters(crop, yt, yb, bx1 + 1, crop.width - 3))
                if (leftTxt.isNotEmpty() || rightTxt.isNotEmpty()) {
                    val res = fixZeroAsO("${leftTxt}_${rightTxt}")
                    lastJoins = ""
                    val fixNote = if (leftTxt != leftRaw || rightTxt != rightRaw) " (çiftleme düzeltildi: ${leftRaw}_${rightRaw})" else ""
                    GameLog.d(TAG, "OCR ${crop.width}x${crop.height} (altçizgi x=$bx0..$bx1): \"$res\"$fixNote")
                    return res
                }
            }
            val lines = ocrLines(crop).toMutableList()
            val greenBg = isGreenClueBg(crop)
            fun isPicSubText(ls: List<ClueLine>, joinedUpper: String): Boolean {
                // Resimli harf çıkarma ipuçları ("-LE", "RAK-", "J-", "kan-" + "J-a") ince/gri çizimlerde yeşil
                // arka plan oranını düşürmeyebilir; tireli önek/sonek her zaman resimlidir.
                if (Regex("(?:^|\\s)-\\p{L}|\\p{L}-(?:\\s|$)").containsMatchIn(joinedUpper)) return true
                // joinLines tireli satırları birleştirmeden önce ham satırlarda küçük harfli tire eki varsa ("kan-", "J-a")
                // kesinlikle resimli harf çıkarma ipucudur (normal ipuçları BÜYÜK harflidir).
                if (ls.any { ln -> Regex("(?:^|\\s)-\\p{Ll}|\\p{Ll}-(?:\\s|$)|-\\p{Ll}+$").containsMatchIn(ln.text.trim()) }) return true
                // ML Kit tireyi düşürse bile CrossUp harf çıkarma ekleri küçük harfle yazılır ("rak", "le", "j").
                // Normal yazılı ipuçları tamamen BÜYÜK harflidir.
                val allShortLower = ls.isNotEmpty() && ls.all { ln ->
                    val t = ln.text.trim()
                    t.isNotEmpty() && t.length <= 4 && t.all { ch -> ch.isLowerCase() || ch == '-' }
                }
                if (!allShortLower) return false
                if (!greenBg) return true
                // Yeşil arka planlı hücrede büyük/küçük biçimi farklı en az bir küçük harf varsa kesinlikle resimli ek çıkarmadır.
                return ls.any { ln -> ln.text.any { ch -> ch.isLowerCase() && ch !in "cosuvwxzçöüş" } }
            }
            val initialJoined = joinLines(lines).uppercase(TR)
            if (isPicSubText(lines, initialJoined)) {
                GameLog.d(TAG, "OCR ${crop.width}x${crop.height}: \"$initialJoined\" → resimli harf çıkarma ipucu, metin yok sayıldı")
                return ""
            }
            if (lines.isNotEmpty() && greenBg) {
                val scale = (TARGET_H / crop.height.toFloat()).coerceIn(1f, 4f)
                val lastBotBig = lines.maxOf { it.bottom }
                val lastBotCrop = ((lastBotBig - PAD) / scale).toInt().coerceIn(0, crop.height)
                if (crop.height - lastBotCrop >= 14) {
                    var yMin = crop.height; var yMax = -1; var inkTot = 0
                    for (py in (lastBotCrop + 3) until (crop.height - 3)) {
                        var rowInk = 0
                        for (px in 4 until (crop.width - 6)) {
                            val p = crop.getPixel(px, py)
                            if (maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) < 130) rowInk++
                        }
                        if (rowInk >= 2) {
                            inkTot += rowInk
                            if (py < yMin) yMin = py
                            yMax = py
                        }
                    }
                    if (inkTot >= 25 && yMax - yMin >= 6) {
                        val sub = crop.crop(Rect(0, (yMin - 4).coerceAtLeast(0), crop.width, (yMax + 5).coerceAtMost(crop.height)))
                        val hc = toBlackOnWhite(sub, 115, 200)
                        val extra = ocrLines(hc).toMutableList()
                        if (extra.isEmpty()) {
                            detectSingleI(crop, yMin, yMax)?.let { ch ->
                                extra.add(ClueLine(ch, 0, 0, 0, 0.1f))
                            }
                        }
                        GameLog.d(TAG, "ek alt satır OCR (y=$yMin..$yMax, mürekkep=$inkTot): ${extra.size} satır [${extra.joinToString(",") { it.text }}]")
                        for ((idx, el) in extra.withIndex()) {
                            lines.add(ClueLine(el.text, lastBotBig + 10 + idx * 40, lastBotBig + 40 + idx * 40, el.left, el.fill))
                        }
                    }
                }
            }
            val joined = fixZeroAsO(joinLines(lines).uppercase(TR))
            if (isPicSubText(lines, joined)) {
                GameLog.d(TAG, "OCR ${crop.width}x${crop.height}: \"$joined\" → resimli harf çıkarma ipucu, metin yok sayıldı")
                return ""
            }
            GameLog.d(TAG, "OCR ${crop.width}x${crop.height}: ${lines.size} satır: " +
                lines.joinToString(" | ") { "\"${it.text}\"@${it.top},${it.left},dolgu=${it.fill?.let { f -> GameLog.f(f.toDouble()) } ?: "?"}" } +
                " → \"$joined\" birleştirmeler=[$lastJoins]")
            joined
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            GameLog.e(TAG, "OCR istisna", e)
            ""
        }
    }

    /**
     * Tahtanın üstündeki "Sen <puan>" ve "<puan> <rakip>" kutularından gerçek oyun skorlarını okur.
     * Okunamayan taraf null döner.
     */
    suspend fun readScreenScores(bmp: Bitmap, board: ParsedBoard): Pair<Int?, Int?> {
        return try {
            val r0 = board.cellRects[0][0]
            val cw = (r0.x1 - r0.x0).toDouble()
            val top = r0.y0
            val left = r0.x0
            val right = board.cellRects[0].last().x1
            val mid = bmp.width / 2
            val y0 = (top - cw * 0.80).toInt().coerceIn(0, bmp.height - 8)
            val y1 = (top - cw * 0.24).toInt().coerceIn(y0 + 8, bmp.height)
            val lx0 = (left + cw * 0.60).toInt().coerceIn(0, mid - 8)
            val lx1 = (mid - cw * 0.68).toInt().coerceIn(lx0 + 8, bmp.width)
            val rx0 = (mid + cw * 0.72).toInt().coerceIn(0, bmp.width - 8)
            val rx1 = (right - cw * 0.60).toInt().coerceIn(rx0 + 8, bmp.width)

            suspend fun ocrScoreBox(rect: Rect, blackAt: Int = 175, whiteAt: Int = 238, scale: Int = 3): Pair<String, List<Triple<String, Double, Double>>> {
                val c = bmp.crop(rect)
                val enh = toBlackOnWhite(c, blackAt, whiteAt)
                val w = enh.width; val h = enh.height
                val sw = w * scale; val sh = h * scale
                val pad = 16
                val out = Bitmap.createBitmap(sw + 2 * pad, sh + 2 * pad, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(out)
                canvas.drawColor(0xFFFFFFFF.toInt())
                canvas.drawBitmap(
                    enh, null,
                    android.graphics.Rect(pad, pad, pad + sw, sh + pad),
                    Paint(Paint.FILTER_BITMAP_FLAG)
                )
                return suspendCancellableCoroutine { cont ->
                    recognizer.process(InputImage.fromBitmap(out, 0))
                        .addOnSuccessListener { t ->
                            val els = ArrayList<Triple<String, Double, Double>>()
                            for (b in t.textBlocks) for (l in b.lines) for (el in l.elements) {
                                val bb = el.boundingBox ?: continue
                                val ox0 = rect.x0 + (bb.left - pad) / scale.toDouble()
                                val ox1 = rect.x0 + (bb.right - pad) / scale.toDouble()
                                els.add(Triple(el.text.trim(), ox0, ox1))
                            }
                            if (cont.isActive) cont.resume(t.text.trim() to els)
                        }
                        .addOnFailureListener { if (cont.isActive) cont.resume("" to emptyList()) }
                }
            }

            val (lTxt, lEls) = ocrScoreBox(Rect(lx0, y0, lx1, y1))
            val (rTxt, rEls) = ocrScoreBox(Rect(rx0, y0, rx1, y1))
            // Yalnızca harflere bitişik olmayan bağımsız sayıları kabul et; aksi halde üstten geçen
            // bildirim şeridi ("Harf havuzunda harf kalmadı..." -> "ller bitince5T", "33n kazattg")
            // bozuk skor olarak okunur.
            val standaloneNum = Regex("(?<![\\p{L}\\d])(\\d+)(?![\\p{L}\\d])")
            val gluedLeft = Regex("[\\p{L}]\\d|\\d[\\p{L}]").containsMatchIn(lTxt)
            val gluedRight = Regex("^[^\\p{L}\\d]*\\d+[\\p{L}]").containsMatchIn(rTxt)
            val bannerBlocked = gluedLeft || gluedRight
            // Skor her zaman ortaya yakın iç bölgededir; kullanıcı adındaki sayıları (ör. rakip="1881") dışla.
            val lxScoreMin = (mid - cw * 1.50).toInt().coerceIn(lx0, lx1 - 8)
            val rxScoreMax = (mid + cw * 1.55).toInt().coerceIn(rx0 + 8, rx1)
            val lScoreTxt = lEls
                .filter { (it.second + it.third) * 0.5 >= lxScoreMin }
                .sortedBy { it.second }
                .joinToString(" ") { it.first }
            val rScoreTxt = rEls
                .filter { (it.second + it.third) * 0.5 <= rxScoreMax }
                .sortedBy { it.second }
                .joinToString(" ") { it.first }
            fun validScore(n: Int?): Int? = if (n != null && n in 0..300) n else null
            var my = if (bannerBlocked) null else
                validScore(standaloneNum.findAll(lScoreTxt).lastOrNull()?.groupValues?.get(1)?.toIntOrNull())
                    ?: if (Regex("(?:^|\\s)[Oo][^\\p{L}\\d]*$").containsMatchIn(lScoreTxt)) 0 else null
            var opp = if (bannerBlocked) null else
                validScore(Regex("^[^\\p{L}\\d]*(\\d+)(?![\\p{L}\\d])").find(rScoreTxt)?.groupValues?.get(1)?.toIntOrNull())
                    ?: if (Regex("^[^\\p{L}\\d]*[Oo](?:\\s|$)").containsMatchIn(rScoreTxt)) 0 else null
            var myFallback = ""
            var oppFallback = ""
            // ML Kit bazen 2 basamaklı soluk gri skoru 3 basamaklı çiftlenmiş okuyor (ör. "34" -> "344").
            // 3+ basamaklı okumayı sayı kutusundaki gerçek mürekkep grubu sayısı ve en/boy oranıyla doğrula.
            suspend fun verifyMultiDigit(v: Int?, numRect: Rect, isLeft: Boolean): Pair<Int?, String> {
                if (v == null || v < 100) return v to ""
                val digits = v.toString().length
                val (groups, ratio) = countScoreInkGroups(bmp.crop(numRect))
                if (groups in 1 until digits && ratio < 1.75) {
                    val t2 = ocrScoreBox(numRect, blackAt = 165, whiteAt = 232, scale = 2).first
                    val norm2 = if (t2.equals("O", ignoreCase = true)) "0" else t2
                    val n2 = if (norm2.any { it.isLetter() }) null else validScore(
                        if (isLeft) standaloneNum.findAll(norm2).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
                        else Regex("^[^\\p{L}\\d]*(\\d+)(?![\\p{L}\\d])").find(norm2)?.groupValues?.get(1)?.toIntOrNull()
                    )
                    val ok2 = n2 != null && n2.toString().length <= groups
                    val chosen = if (ok2) n2 else null
                    return chosen to " [basamakDoğrulama:${v}→${chosen ?: "?"}(grup=$groups,enBoy=${GameLog.f(ratio)},tekrar=\"${t2.replace('\n', ' ')}\")]"
                }
                return v to ""
            }
            if (my == null && !bannerBlocked) {
                val numRect = Rect(lxScoreMin, y0, lx1, y1)
                val t = ocrScoreBox(numRect).first
                val norm = if (t.equals("O", ignoreCase = true)) "0" else t
                val hasLetters = norm.any { it.isLetter() }
                val zeroGlyph = t.isEmpty() && isZeroGlyph(bmp.crop(numRect))
                my = if (hasLetters) null else validScore(standaloneNum.findAll(norm).lastOrNull()?.groupValues?.get(1)?.toIntOrNull())
                    ?: if (zeroGlyph) 0 else null
                myFallback = " [solYedek=\"${t.replace('\n', ' ')}\" sıfırGlif=$zeroGlyph]"
            }
            if (opp == null && !bannerBlocked) {
                val numRect = Rect(rx0, y0, rxScoreMax, y1)
                val t = ocrScoreBox(numRect).first
                val norm = if (t.equals("O", ignoreCase = true)) "0" else t
                val hasLetters = norm.any { it.isLetter() }
                val zeroGlyph = t.isEmpty() && isZeroGlyph(bmp.crop(numRect))
                opp = if (hasLetters) null else validScore(Regex("^[^\\p{L}\\d]*(\\d+)(?![\\p{L}\\d])").find(norm)?.groupValues?.get(1)?.toIntOrNull())
                    ?: if (zeroGlyph) 0 else null
                oppFallback = " [sağYedek=\"${t.replace('\n', ' ')}\" sıfırGlif=$zeroGlyph]"
            }
            if (!bannerBlocked) {
                val (myV, myNote) = verifyMultiDigit(my, Rect(lxScoreMin, y0, lx1, y1), isLeft = true)
                my = myV; myFallback += myNote
                val (oppV, oppNote) = verifyMultiDigit(opp, Rect(rx0, y0, rxScoreMax, y1), isLeft = false)
                opp = oppV; oppFallback += oppNote
            }
            val bannerNote = if (bannerBlocked) " [bildirim/bozuk OCR → yoksayıldı]" else ""
            GameLog.d(TAG, "ekran skoru OCR: sol=\"${lTxt.replace('\n', ' ')}\"→${my ?: "?"}$myFallback sağ=\"${rTxt.replace('\n', ' ')}\"→${opp ?: "?"}$oppFallback$bannerNote")
            my to opp
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            GameLog.w(TAG, "ekran skoru OCR hatası: ${e.message ?: e.javaClass.simpleName}")
            null to null
        }
    }

    /** Aksansız, küçük harfli, sadece a-z harflerinden oluşan hali. */
    private fun letters(s: String): String = TdkDb.fold(s).filter { it in 'a'..'z' }

    /**
     * Satır sonunda kelime ortadan bölünmüş mü? (ör. "KUYRUKL" + "U HİLAL", "HAYIRSEV" + "ER").
     * Ipucu kutusuna sığmayan uzun kelimeler alt satıra bölünür; ama bunu doğrudan anlamanın yolu yok,
     * o yüzden sözlük + satırın genişliği birlikte kullanılır:
     *  - A+B sözlükte bir kelimeye benziyor ve A tek başına benzemiyorsa -> birleştir.
     *  - A satırı kutuyu neredeyse dolduruyorsa (kelime sığmadığı için kesilmiştir) ve B çok kısaysa
     *    (1-3 harf, ek parçası gibi) -> birleştir.
     * Kesme işareti (ROMA'DA), nokta/virgül ile biten satırlar asla birleştirilmez.
     */
    private fun shouldJoin(a: String, b: String, aFill: Float?): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        if (!a.last().isLetter() || !b.first().isLetter()) return false
        if (a.indexOf('\'') >= 0 || a.indexOf('\u2019') >= 0 || b.indexOf('\'') >= 0 || b.indexOf('\u2019') >= 0) return false
        val fa = letters(a)
        val fb = letters(b)
        if (fa.length < 2 || fb.isEmpty()) return false
        val wA = db.looksLikeWord(fa)
        val wJ = db.looksLikeWord(fa + fb)
        val full = aFill != null && aFill >= FULL_LINE
        // Dolu satır sonunda bölünmüş iyelik/hal eki ("YÖNETİCİ" + "Sİ"), sözlükteki nota ("si") ile çakışsa da birleşir.
        if (full && wJ && fb in NOTE_SUFFIX_WORDS) return true
        // İki parça da kendi başına geçerli Türkçe kelimeyse (ör. "YAPILAN" + "İŞ") birleştirme.
        if (wA && fb.length >= 2 && db.isWord(fb)) return false
        val realShort = isRealShortWord(fb) && b.lowercase(TR) != "ış"
        // 1) Birleşince kelime oluyor, ilk parça kelime değil (satır doluysa kısa kelime ayrımı da aşılır: KAPATILM + IŞ).
        if (wJ && !wA && (full || !realShort)) return true
        // 2) Satır dolu + kısa ek parçası + birleşince kelime.
        if (wJ && full && fa.length >= 6 && fb.length <= 3 && !realShort) return true
        // 3) Satır dolu (veya ilk parça kelime değil) + ikinci parça kendi başına kelime değil + birleşince kelime (ör. SONUÇLA + NDIRMA).
        if (wJ && (full || !wA) && !db.looksLikeWord(fb) && !realShort) return true
        // 4) Satır dolu + ilk parça kelime değil + 1-3 harflik geçersiz parça (ör. VAKTİNDE+N, LAVRENSİ+YUM).
        if (full && !wA && fa.length >= 6 && fb.length <= 3 && !db.looksLikeWord(fb) && !realShort) return true
        // 5) Satır dolu + ilk parça eksik kelime + alt satırda tek harf ("KATIŞIKSI" + "Z"):
        //    İlk parça zaten tam kelimeyse (ör. "ÇENGELLİ" + "C") birleştirme.
        if (full && !wA && fb.length == 1 && !realShort) return true
        return false
    }

    /** Alt satıra düşen tek harfin (ör. KATIŞIKSI + N→Z) sık OCR karışmasını sözlükle düzeltir. */
    private fun fixWrappedSingleChar(a: String, b: String, aFill: Float?): String {
        if (b.length != 1 || aFill == null || aFill < FULL_LINE) return b
        val fa = letters(a)
        val fb = letters(b)
        if (fa.length < 4 || fb.length != 1 || db.isWord(fa + fb)) return b
        val alts = when (b.uppercase(TR)[0]) {
            'N' -> "Z"
            'Z' -> "N"
            'I', 'İ' -> "L"
            'L' -> "I"
            'O', 'Ö' -> "D"
            'D' -> "O"
            'B' -> "R"
            'R' -> "B"
            'U', 'Ü' -> "V"
            'V' -> "U"
            else -> ""
        }
        for (ch in alts) {
            val cand = fa + letters(ch.toString())
            if (db.isWord(cand)) return ch.toString()
        }
        return b
    }

    private fun isRealShortWord(f: String) = f in SHORT_WORDS

    /** Alt satıra düşen 1-3 harflik ek sonraki kelimeye yapışmışsa (ör. "RADYOAKTİVİT" + "EÖLÇÜ") ayırıp ilk kelimeye ekler. */
    private fun splitGluedPrefix(a: String, b: String): Pair<String, String>? {
        if (a.length < 2 || b.length < 3) return null
        if (!a.last().isLetter() || !b.first().isLetter()) return null
        if (a.indexOf('\'') >= 0 || a.indexOf('\u2019') >= 0 || b.indexOf('\'') >= 0 || b.indexOf('\u2019') >= 0) return null
        val fa = letters(a)
        val fb = letters(b)
        if (fa.length != a.length || fb.length != b.length) return null
        if (db.looksLikeWord(fa) || db.looksLikeWord(fb)) return null
        for (k in 1..minOf(3, fb.length - 2)) {
            if (db.looksLikeWord(fa + fb.substring(0, k)) && db.looksLikeWord(fb.substring(k))) {
                return (a + b.substring(0, k)) to b.substring(k)
            }
        }
        return null
    }

    /** OCR satırlarını tek metne çevirir; ortadan bölünmüş kelimeleri birleştirir. */
    private fun joinLines(raw: List<ClueLine>): String {
        val lines = if (raw.all { it.top != 0 || it.left != 0 })
            raw.sortedWith(compareBy({ it.top }, { it.left })) else raw
        val words = ArrayList<String>()
        var prev: ClueLine? = null
        val joins = ArrayList<String>()
        for (line in lines) {
            var toks = line.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (toks.isEmpty()) continue
            if (prev != null && words.isNotEmpty()) {
                val a = words.last()
                val b = toks.first()
                if (a.length > 1 && a.endsWith("-") && !b.startsWith("-")) {
                    words[words.size - 1] = a.dropLast(1) + b
                    toks = toks.drop(1)
                } else if (shouldJoin(a, b, prev.fill)) {
                    val fixedB = fixWrappedSingleChar(a, b, prev.fill)
                    words[words.size - 1] = a + fixedB
                    joins.add(if (fixedB != b) "$a+$b→$fixedB" else "$a+$b")
                    toks = toks.drop(1)
                } else {
                    splitGluedPrefix(a, b)?.let { (joinedA, restB) ->
                        words[words.size - 1] = joinedA
                        joins.add("$a+${b.take(b.length - restB.length)}|$restB")
                        toks = listOf(restB) + toks.drop(1)
                    }
                }
            }
            words.addAll(toks)
            prev = line
        }
        lastJoins = joins.joinToString(",")
        return words.joinToString(" ")
    }

    /** "OKSİJENİN SİMGESİ" -> O ve "SİMGESİ CR" -> KROM gibi element ipuçlarını çözer. Uymazsa null. */
    private fun elementSymbol(clueText: String, length: Int, pattern: String): String? {
        val folded = TdkDb.fold(clueText)
        val compact = folded.filter { it in 'a'..'z' }
        if (!compact.contains("simge") && !compact.contains("sembol")) return null
        for ((name, sym) in ELEMENTS) {
            if (compact.startsWith(name)) {
                if (sym.length != length) return null
                for (i in sym.indices) if (pattern[i] != '?' && pattern[i] != sym[i]) return null
                return sym
            }
        }
        // Ters yön: "SİMGESİ CR", "SEMBOLÜ FE" -> element adı.
        val tokens = folded.split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        val symTok = tokens.firstOrNull { !it.startsWith("simge") && !it.startsWith("sembol") && it.length in 1..2 }
            ?.uppercase(java.util.Locale.US) ?: return null
        for ((name, sym) in ELEMENTS) {
            if (sym == symTok && name.length == length) {
                val word = db.canonicalWord(name) ?: name.uppercase(TR)
                if (word.length != length) continue
                if (word.indices.all { pattern[it] == '?' || pattern[it] == word[it] }) return word
            }
        }
        return null
    }

    /** "K'NİN ADI", "M HARFİNİN ADI" gibi ünsüz harf adı ipuçları için 2 harflik okunuşu döner (K -> KE). */
    private fun letterName(clueText: String, length: Int, pattern: String): String? {
        if (length != 2) return null
        val m = Regex("^([BCÇDFGĞHJKLMNPRSŞTVYZ])(?:\\s+HARF[İI]N[İI]N|['’\\s]*N[İI]N)\\s+(?:AD[Iİ]|OKUNUŞU)$")
            .find(clueText.uppercase(TR).trim()) ?: return null
        val ans = "${m.groupValues[1]}E"
        for (i in ans.indices) if (pattern[i] != '?' && pattern[i] != ans[i]) return null
        return ans
    }

    /** "BİN (ROMEN)", "ELLİ (ROMEN)", "50 (ROMEN)" gibi Romen rakamı ipuçlarını çözer. */
    private fun romanNumeral(clueText: String, length: Int, pattern: String): String? {
        val folded = TdkDb.fold(clueText)
        if (!folded.contains("romen") && !folded.contains("roma")) return null
        val tokens = folded.split(Regex("[^a-z0-9]+")).filter {
            it.isNotEmpty() && !it.startsWith("romen") && !it.startsWith("roma") && !it.startsWith("rakam") && !it.startsWith("sayi")
        }
        if (tokens.isEmpty()) return null
        var num = tokens.firstNotNullOfOrNull { it.toIntOrNull() }
        if (num == null) {
            val units = mapOf("bir" to 1, "iki" to 2, "uc" to 3, "dort" to 4, "bes" to 5, "alti" to 6, "yedi" to 7, "sekiz" to 8, "dokuz" to 9)
            val tens = mapOf("on" to 10, "yirmi" to 20, "otuz" to 30, "kirk" to 40, "elli" to 50, "altmis" to 60, "yetmis" to 70, "seksen" to 80, "doksan" to 90)
            var total = 0; var cur = 0; var any = false
            for (t in tokens) {
                val uVal = units[t]
                val tVal = tens[t]
                when {
                    uVal != null -> { cur += uVal; any = true }
                    tVal != null -> { cur += tVal; any = true }
                    t == "yuz" -> { cur = (if (cur == 0) 1 else cur) * 100; any = true }
                    t == "bin" -> { total += (if (cur == 0) 1 else cur) * 1000; cur = 0; any = true }
                    else -> return null
                }
            }
            if (!any) return null
            num = total + cur
        }
        if (num !in 1..3999) return null
        val vals = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
        val syms = arrayOf("M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I")
        var n = num
        val sb = StringBuilder()
        for (i in vals.indices) {
            while (n >= vals[i]) { sb.append(syms[i]); n -= vals[i] }
        }
        val ans = sb.toString()
        if (ans.length != length) return null
        for (i in ans.indices) if (pattern[i] != '?' && pattern[i] != ans[i]) return null
        return ans
    }

    /** "4. NOTA", "DÖRDÜNCÜ NOTA", "İLK NOTA" gibi sıralı nota ipuçlarını çözer (1=DO..7=Sİ). */
    private fun ordinalNote(clueText: String, length: Int, pattern: String): String? {
        val folded = TdkDb.fold(clueText)
        if (!Regex("\\bnota(?:si)?\\b").containsMatchIn(folded)) return null
        val notes = arrayOf("DO", "RE", "Mİ", "FA", "SOL", "LA", "Sİ")
        val idx = Regex("\\b([1-7])\\s*\\.?\\s*nota").find(folded)?.groupValues?.get(1)?.toIntOrNull()
            ?: when {
                Regex("\\b(?:birinci|ilk)\\b").containsMatchIn(folded) -> 1
                Regex("\\bikinci\\b").containsMatchIn(folded) -> 2
                Regex("\\bucuncu\\b").containsMatchIn(folded) -> 3
                Regex("\\bdorduncu\\b").containsMatchIn(folded) -> 4
                Regex("\\bbesinci\\b").containsMatchIn(folded) -> 5
                Regex("\\baltinci\\b").containsMatchIn(folded) -> 6
                Regex("\\b(?:yedinci|son)\\b").containsMatchIn(folded) -> 7
                else -> null
            } ?: return null
        val ans = notes[idx - 1]
        if (ans.length != length) return null
        for (i in ans.indices) if (pattern[i] != '?' && pattern[i] != ans[i]) return null
        return ans
    }

    /** "YEDİNCİ HARF", "7. HARF", "İLK HARF", "SON HARF" gibi Türkçe alfabe sırası ipuçlarını çözer (1=A..29=Z). */
    private fun ordinalLetter(clueText: String, length: Int, pattern: String): String? {
        if (length != 1) return null
        val folded = TdkDb.fold(clueText)
        if (!Regex("\\bharf(?:i|imiz)?\\b").containsMatchIn(folded)) return null
        val alpha = "ABCÇDEFGĞHIİJKLMNOÖPRSŞTUÜVYZ"
        val ordMap = mapOf(
            "birinci" to 1, "ilk" to 1, "ikinci" to 2, "ucuncu" to 3, "dorduncu" to 4, "besinci" to 5,
            "altinci" to 6, "yedinci" to 7, "sekizinci" to 8, "dokuzuncu" to 9, "onuncu" to 10,
            "onbirinci" to 11, "onikinci" to 12, "onucuncu" to 13, "ondorduncu" to 14, "onbesinci" to 15,
            "onaltinci" to 16, "onyedinci" to 17, "onsekizinci" to 18, "ondokuzuncu" to 19, "yirminci" to 20,
            "son" to 29
        )
        val idx = Regex("\\b([1-9]|[12][0-9])\\s*\\.?\\s*harf").find(folded)?.groupValues?.get(1)?.toIntOrNull()
            ?: run {
                val joined = folded.replace(Regex("\\bon\\s+"), "on").replace(Regex("\\byirmi\\s+"), "yirmi")
                val tokens = joined.split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
                val direct = tokens.firstNotNullOfOrNull { ordMap[it] }
                if (direct != null) direct
                else {
                    val y = tokens.firstOrNull { it.startsWith("yirmi") && it.length > 5 }?.removePrefix("yirmi")
                    y?.let { ordMap[it]?.let { u -> 20 + u } }
                }
            } ?: return null
        if (idx !in 1..alpha.length) return null
        val ch = alpha[idx - 1]
        if (pattern.isNotEmpty() && pattern[0] != '?' && pattern[0] != ch) return null
        return ch.toString()
    }

    /** "KUZEY (KIS.)" gibi 1 harflik kısaltma ipuçları için ilk sözcüğün baş harfini döner. */
    private fun abbrevSingleLetter(clueText: String, length: Int, pattern: String): String? {
        if (length != 1) return null
        val folded = TdkDb.fold(clueText)
        if (!folded.contains("(kis") && !folded.contains("kis.") && !folded.contains("kisalt")) return null
        val upper = clueText.uppercase(TR)
        val firstWord = upper.split(Regex("[^A-ZÇĞİÖŞÜÂÎÛ]+")).firstOrNull { it.length >= 2 } ?: return null
        if (TdkDb.fold(firstWord).startsWith("kis")) return null
        val ch = firstWord[0]
        if (pattern.isNotEmpty() && pattern[0] != '?' && pattern[0] != ch) return null
        return ch.toString()
    }

    /** "SOĞUK DEĞİL", "ÖKSÜZ DEĞİL" gibi olumsuz bulmaca ipuçları için çevrimdışı zıt anlam eşleştirici (<1 ms). */
    private fun negatedAntonym(
        tokens: List<String>,
        length: Int,
        pattern: String,
        exactAt: BooleanArray?
    ): List<Candidate>? {
        val key = tokens.joinToString(" ")
        val raw = ANTONYMS[key] ?: (if (tokens.size == 1) ANTONYMS[tokens[0]] else null) ?: return null
        val matched = raw.filter { w ->
            if (w.length != length) return@filter false
            for (i in w.indices) {
                val p = pattern[i]
                if (p == '?') continue
                val ok = if (exactAt != null && i < exactAt.size && exactAt[i]) w[i] == p
                else com.example.crossup.game.boardLetterFits(p, w[i])
                if (!ok) return@filter false
            }
            true
        }
        if (matched.isEmpty()) return null
        return matched.take(MAX_CANDS).map { Candidate(it, 1.0, fromDb = true) }
    }

    /**
     * OCR metninden aday üretir.
     * null  = güven düşük / yazı yok / TDK'da uygun kelime yok.
     * liste = en olası adaylar (weight: en iyiye göre göreli).
     */
    fun candidates(clueText: String, length: Int, pattern: String, exactAt: BooleanArray? = null): List<Candidate>? {
        val r = candidatesCore(clueText, length, pattern, exactAt)
        GameLog.d(TAG, "candidates uzunluk=$length desen=$pattern yazı=\"${clueText.take(80)}\" → " +
            (if (r == null) "ÇÖZÜLEMEDİ" else r.joinToString(",") { it.word + "(" + GameLog.f(it.weight) + ")" }) +
            " | neden: $lastReason")
        return r
    }

    private fun blankFill(clueText: String, length: Int, pattern: String, exactAt: BooleanArray? = null): List<Candidate>? {
        if (!clueText.contains('_')) return null
        val norm = TdkDb.fold(clueText).filter { it in 'a'..'z' || it == '_' }.replace(Regex("_+"), "_")
        val u = norm.indexOf('_')
        if (u < 0 || norm.indexOf('_', u + 1) >= 0) return null
        if (norm.none { it in 'a'..'z' }) return null
        val prefix = norm.substring(0, u)
        val suffix = norm.substring(u + 1)
        val hits = db.searchBlank(prefix, suffix, length, pattern, exactAt)
        if (hits.isEmpty()) {
            lastReason = "boşluk doldurma: eşleşme yok ($prefix _ $suffix)"
            return null
        }
        if (hits.size > MAX_TIED) {
            lastReason = "boşluk doldurma: belirsiz (${hits.size} aday)"
            return null
        }
        val keep = hits.take(MAX_CANDS)
        lastReason = "ÇÖZÜLDÜ (boşluk): " + keep.take(3).joinToString(",")
        return keep.map { Candidate(it, 1.0, fromDb = true) }
    }

    private fun candidatesCore(clueText: String, length: Int, pattern: String, exactAt: BooleanArray? = null): List<Candidate>? {
        lastReason = ""
        if (!db.isLoaded) { lastReason = "sözlük yüklü değil"; return null }

        if (clueText.contains('_')) {
            return blankFill(clueText, length, pattern, exactAt)
        }
        // Alt çizgi ML Kit tarafından başta/sonda '-' olarak okunmuşsa ("-ŞARI" gibi) boşluk doldurmayı dene.
        val trimmedClue = clueText.trim()
        if (!trimmedClue.contains(' ') && (trimmedClue.startsWith('-') || trimmedClue.endsWith('-'))) {
            blankFill(trimmedClue.replace('-', '_'), length, pattern, exactAt)?.let { return it }
        }

        if (clueText.count { it.isLetter() } < MIN_LETTERS) {
            lastReason = "yazı okunamadı (resimli?)"; return null
        }

        elementSymbol(clueText, length, pattern)?.let { sym ->
            lastReason = "ÇÖZÜLDÜ (element): $sym"
            return listOf(Candidate(sym, 1.0, fromDb = true))
        }

        letterName(clueText, length, pattern)?.let { name ->
            lastReason = "ÇÖZÜLDÜ (harf adı): $name"
            return listOf(Candidate(name, 1.0, fromDb = true))
        }

        romanNumeral(clueText, length, pattern)?.let { rom ->
            lastReason = "ÇÖZÜLDÜ (romen): $rom"
            return listOf(Candidate(rom, 1.0, fromDb = true))
        }

        ordinalNote(clueText, length, pattern)?.let { note ->
            lastReason = "ÇÖZÜLDÜ (nota): $note"
            return listOf(Candidate(note, 1.0, fromDb = true))
        }

        ordinalLetter(clueText, length, pattern)?.let { ltr ->
            lastReason = "ÇÖZÜLDÜ (sıralı harf): $ltr"
            return listOf(Candidate(ltr, 1.0, fromDb = true))
        }

        // "ÖKSÜZ DEĞİL", "SOĞUK DEĞİL" gibi olumsuz/zıt anlamlı ipuçlarında önce çevrimdışı
        // zıt anlam tablosunu dene; eşleşme yoksa TDK tanım aramasının ters cevap üretmesini engelle.
        val foldedTokens = TdkDb.fold(clueText).split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        if (foldedTokens.size in 2..3 && foldedTokens.last() == "degil") {
            negatedAntonym(foldedTokens.dropLast(1), length, pattern, exactAt)?.let { ants ->
                lastReason = "ÇÖZÜLDÜ (zıt anlam): " + ants.take(3).joinToString(",") { it.word }
                return ants
            }
            lastReason = "olumsuz ipucu (DEĞİL)"
            return null
        }

        val q = TdkDb.stems(clueText)
        if (q.isEmpty()) { lastReason = "anahtar kelime yok"; return null }

        val hits = db.search(length, pattern, q, exactAt)
        if (hits.isEmpty()) {
            abbrevSingleLetter(clueText, length, pattern)?.let { ch ->
                lastReason = "ÇÖZÜLDÜ (kısaltma): $ch"
                GameLog.d(TAG, "TDK kısaltma: \"$clueText\" -> $ch")
                return listOf(Candidate(ch, 1.0, fromDb = true))
            }
            GameLog.d(TAG, "TDK arama: kökler=$q uzunluk=$length desen=$pattern → 0 sonuç")
            lastReason = "sözlükte eşleşme yok"
            return null
        }
        GameLog.d(TAG, "TDK arama: kökler=$q uzunluk=$length desen=$pattern → ${hits.size} sonuç, ilk 5: " + hits.take(5).joinToString(", ") { "${it.word}=${GameLog.f(it.score)}(${it.matched}/${q.size})" })

        val top = hits[0].score
        if (length <= 2 && q.size >= 2 && hits[0].matched < 2) {
            lastReason = "kısa kelime: tek kök eşleşmesi (${hits[0].word}=${String.format("%.1f", top)})"
            GameLog.d(TAG, "TDK tek kök reddi (kısa): \"$clueText\" → ${hits[0].word} (${GameLog.f(top)}, eşleşen=${hits[0].matched}/${q.size})")
            return null
        }
        val minTop = if (length <= 2) MIN_TOP_SHORT else MIN_TOP
        if (top < minTop) {
            lastReason = "düşük güven (" + String.format("%.1f", top) + ") en iyi: " + hits.first().word
            GameLog.d(TAG, "TDK düşük güven: \"$clueText\" → ${hits.first().word} (${GameLog.f(top)} < $minTop)")
            return null
        }
        val tied = hits.count { it.score >= top * 0.9 }
        val maxTied = if (length <= 2) MAX_TIED_SHORT else MAX_TIED
        if (tied > maxTied) {
            lastReason = "belirsiz ($tied eşit aday)"
            GameLog.d(TAG, "TDK belirsiz ($tied eşit aday): \"$clueText\"")
            return null
        }

        val keep = hits.filter { it.score >= top * KEEP_RATIO }.take(MAX_CANDS)
        lastReason = "ÇÖZÜLDÜ: " + keep.take(3).joinToString(",") { it.word }
        GameLog.d(TAG, "TDK çözüldü: \"$clueText\" -> " + keep.joinToString { it.word + "(" + GameLog.f(it.score) + ")" })
        return keep.map {
            val r = it.score / top
            Candidate(it.word, (r * r).coerceAtLeast(0.05))
        }
    }

    /** Kontrast germe ile beyaz arka plan üzerinde siyah mürekkep görüntüsü üretir. */
    private fun toBlackOnWhite(c: Bitmap, blackAt: Int, whiteAt: Int): Bitmap {
        val w = c.width; val h = c.height
        val px = IntArray(w * h)
        c.getPixels(px, 0, w, 0, 0, w, h)
        val span = (whiteAt - blackAt).coerceAtLeast(1)
        for (i in px.indices) {
            val p = px[i]
            val minC = minOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)
            val g = (((minC - blackAt) * 255) / span).coerceIn(0, 255)
            px[i] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Sayı kutusundaki ayrık yatay mürekkep gruplarını (basamak sayısı tahmini) ve en/boy oranını döndürür. */
    private fun countScoreInkGroups(c: Bitmap): Pair<Int, Double> {
        val w = c.width; val h = c.height
        if (w < 8 || h < 8) return 0 to 0.0
        val y0 = (h * 0.12).toInt().coerceIn(1, h - 2)
        val y1 = (h * 0.88).toInt().coerceIn(y0 + 1, h - 1)
        var bx0 = w; var bx1 = -1; var by0 = h; var by1 = -1
        var groups = 0; var runLen = 0
        for (x in 2 until w - 2) {
            var colInk = false
            for (y in y0..y1) {
                val p = c.getPixel(x, y)
                if (minOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) < 210) {
                    colInk = true
                    if (x < bx0) bx0 = x; if (x > bx1) bx1 = x
                    if (y < by0) by0 = y; if (y > by1) by1 = y
                }
            }
            if (colInk) {
                runLen++
            } else {
                if (runLen >= 2) groups++
                runLen = 0
            }
        }
        if (runLen >= 2) groups++
        val bw = (bx1 - bx0 + 1).coerceAtLeast(0)
        val bh = (by1 - by0 + 1).coerceAtLeast(1)
        return groups to (bw.toDouble() / bh)
    }

    /** ML Kit tek başına duran soluk '0' rakamını atladığında, ortalı boş halkayı yapısal olarak tanır. */
    private fun isZeroGlyph(c: Bitmap): Boolean {
        val w = c.width; val h = c.height
        if (w < 12 || h < 12) return false
        fun isDarkPx(x: Int, y: Int): Boolean {
            val p = c.getPixel(x, y)
            return minOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) < 205
        }
        var bx0 = w; var by0 = h; var bx1 = -1; var by1 = -1
        for (y in 2 until h - 2) for (x in 2 until w - 2) {
            if (isDarkPx(x, y)) {
                if (x < bx0) bx0 = x; if (x > bx1) bx1 = x
                if (y < by0) by0 = y; if (y > by1) by1 = y
            }
        }
        val bw = bx1 - bx0 + 1; val bh = by1 - by0 + 1
        if (bw < 6 || bh < 10 || bw > bh * 1.1) return false
        val cx0 = bx0 + bw / 3; val cx1 = bx1 - bw / 3
        val cy0 = by0 + bh / 3; val cy1 = by1 - bh / 3
        if (cx1 < cx0 || cy1 < cy0) return false
        var cTot = 0; var cBright = 0
        for (y in cy0..cy1) for (x in cx0..cx1) {
            cTot++
            val p = c.getPixel(x, y)
            if (minOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) >= 215) cBright++
        }
        if (cTot == 0 || cBright * 5 < cTot * 4) return false
        val topWall = (bx0..bx1).any { x -> (by0..minOf(by1, by0 + bh / 4)).any { y -> isDarkPx(x, y) } }
        val botWall = (bx0..bx1).any { x -> (maxOf(by0, by1 - bh / 4)..by1).any { y -> isDarkPx(x, y) } }
        val leftWall = (by0..by1).any { y -> (bx0..minOf(bx1, bx0 + bw / 4)).any { x -> isDarkPx(x, y) } }
        val rightWall = (by0..by1).any { y -> (maxOf(bx0, bx1 - bw / 4)..bx1).any { x -> isDarkPx(x, y) } }
        return topWall && botWall && leftWall && rightWall
    }

    /** Küçük yazıyı ML Kit okuyabilsin diye büyütür ve kenarlarına boşluk ekler. */
    private fun enlarge(src: Bitmap): Bitmap {
        val scale = (TARGET_H / src.height.toFloat()).coerceIn(1f, 4f)
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        val pad = PAD
        val out = Bitmap.createBitmap(w + 2 * pad, h + 2 * pad, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val p = src.getPixel(minOf(1, src.width - 1), minOf(1, src.height - 1))
        canvas.drawColor((0xFF shl 24) or (p and 0xFFFFFF))
        canvas.drawBitmap(
            src, null,
            android.graphics.Rect(pad, pad, pad + w, pad + h),
            Paint(Paint.FILTER_BITMAP_FLAG)
        )
        return out
    }
}
