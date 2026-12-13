package com.example.crossup.ai

import android.content.Context
import android.graphics.Bitmap
import com.example.crossup.game.TR
import com.example.crossup.GameLog
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.Rect
import com.example.crossup.parser.crop
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

class Reading(val rack: List<Char>, val letters: Map<CellPos, Char>)

/** Bilinmeyen harf için kullanıcıya sorar. (kırpılmış görüntü, tahmin, kalan bilinmeyen sayısı) -> harf veya null (atla). */
typealias AskLetter = suspend (Bitmap, Char?, Int) -> Char?

const val TR_ALPHABET = "ABCÇDEFGĞHIİJKLMNOÖPRSŞTUÜVYZ"

/**
 * Yerel harf okuyucu.
 * Sıra: 1) şablon eşleştirme  2) ML Kit tahmini (sadece öneri; tüm harfler kayıtlıysa yapılmaz)  3) kullanıcıya sor.
 * Sadece kullanıcının onayladığı harfler şablon olarak kaydedilir.
 */
class LetterReader(ctx: Context) {
    private companion object { const val T = "LetterReader" }

    private val db = LetterDb.get(ctx)
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    /** Son read() çağrısında harfi bulunamayan karo sayısı (raf + tahta). */
    @Volatile var lastUnresolved: Int = 0
        private set

    /**
     * Son read() çağrısında harfi bulunamayan RAF karosu sayısı (bunlar önemli).
     * Raf hiç bulunamadıysa veya bir karodan harf çıkarılamadıysa da sayılır;
     * böylece "Raf tamam" yanlışlıkla görünmez.
     */
    @Volatile var lastUnresolvedRack: Int = 0
        private set

    /** Son read() çağrısında harfi bulunamayan TAHTA hücresi sayısı (analizi engellemez). */
    @Volatile var lastUnresolvedBoard: Int = 0
        private set

    /** Son read() çağrısında GEVŞEK eşleşmeyle (daha az emin) okunan tahta hücreleri. Bunlardan veritabanına kelime öğrenilmez. */
    @Volatile var lastRelaxed: Set<CellPos> = emptySet()
        private set

    /** Son raf aramasının teşhis metni (panelde gösterilir). */
    @Volatile var lastRackInfo: String = ""
        private set

    /** Son `read` çağrısında rafta 0 harf ama tahtada turuncu taslak karolar tespit edildi mi. */
    @Volatile var lastRackAllDraftsOnBoard: Boolean = false
        private set

    /** Son `read` çağrısında parmak izi boş çıkan (hayalet dolu) tahta hücreleri. */
    @Volatile var lastBlankCells: Set<CellPos> = emptySet()
        private set

    private class Item(val rackIdx: Int, val cell: CellPos?, val crop: Bitmap, val fp: Fp, val wide: Bitmap) {
        var ch: Char? = null
        var skipped = false
    }

    /** Log için karo adı. */
    private fun lab(item: Item): String {
        val c = item.cell
        return if (c == null) "raf#${item.rackIdx + 1}" else "hücre(${c.r + 1},${c.c + 1})"
    }

    suspend fun read(
        bmp: Bitmap, board: ParsedBoard, need: List<CellPos>,
        ask: AskLetter?, includeRack: Boolean,
        relaxBoard: Boolean = false
    ): Reading {
        // 29 harfin hepsi kayıtlıysa kullanıcıya ASLA harf sorulmaz.
        lastRelaxed = emptySet()
        lastRackAllDraftsOnBoard = false
        lastBlankCells = emptySet()
        val blankNow = HashSet<CellPos>()
        val relaxedNow = HashSet<CellPos>()
        val complete = db.isComplete()
        val askFn: AskLetter? = if (complete) null else ask
        val items = ArrayList<Item>()
        var rackMissing = 0   // rafta olup okunamayan / hiç bulunamayan karolar
        GameLog.i(T, "okuma başladı: tahtadan okunacak hücre=${need.size} rafOku=$includeRack gevşekTahta=$relaxBoard kullanıcıyaSorabilir=${askFn != null} 29harfTamam=$complete şablon=${db.size()} (${db.counts()})")

        if (includeRack) {
            val tiles = locateRack(bmp, board)
            if (tiles.isEmpty()) rackMissing = 1
            GameLog.i(T, "raf karoları: ${tiles.size} adet " + tiles.joinToString(" ") { "[${it.x0},${it.y0}-${it.x1},${it.y1}]" } + " | $lastRackInfo")
            var noFp = 0
            val rackItems = ArrayList<Item>(tiles.size)
            val failedTiles = ArrayList<Pair<Int, Rect>>()
            tiles.forEachIndexed { i, r ->
                val crop = inner(bmp, r, 0.075)
                val wide = inner(bmp, r, 0.03)
                val fp = LetterFp.of(crop)
                if (fp != null) {
                    rackItems.add(Item(i, null, crop, fp, wide))
                } else {
                    val fpWide = LetterFp.of(wide)
                    if (fpWide != null) {
                        GameLog.d(T, "raf#${i + 1} dar kırpmada boş çıktı, geniş kırpma ile kurtarıldı")
                        rackItems.add(Item(i, null, wide, fpWide, wide))
                    } else {
                        rackMissing++; noFp++
                        failedTiles.add(i to r)
                    }
                }
            }
            if (tiles.isNotEmpty() && noFp == tiles.size && board.orangeSkipped > 0) {
                lastRackAllDraftsOnBoard = true
                GameLog.i(T, "raftaki ${tiles.size} yuva boş (tahtada ${board.orangeSkipped} turuncu taslak karo var)")
            } else if (failedTiles.isNotEmpty()) {
                for ((i, r) in failedTiles) {
                    GameLog.w(T, "raf#${i + 1} karosundan harf çıkarılamadı (kontrast/leke yok) kutu=[${r.x0},${r.y0}-${r.x1},${r.y1}]")
                }
            }
            items.addAll(rackItems)
            lastRackInfo += "; harfi çıkarılamayan karo=$noFp"
            GameLog.i(T, "raf arama özeti: $lastRackInfo")
        } else {
            lastRackInfo = ""
        }
        for (p in need) {
            val crop = inner(bmp, board.cellRects[p.r][p.c], 0.125)
            val wide = inner(bmp, board.cellRects[p.r][p.c], 0.04)
            val fp = LetterFp.of(crop)
            if (fp != null) {
                items.add(Item(-1, p, crop, fp, wide))
            } else {
                // Çengelli/uzun harfler (ör. Ş, Ç) dar kırpmada alt kenara değip silinebiliyor → geniş kırpmayı dene
                val fpWide = LetterFp.of(wide)
                if (fpWide != null) {
                    GameLog.d(T, "hücre(${p.r + 1},${p.c + 1}) dar kırpmada boş çıktı, geniş kırpma ile kurtarıldı")
                    items.add(Item(-1, p, wide, fpWide, wide))
                } else {
                    blankNow.add(p)
                    GameLog.d(T, "hücre(${p.r + 1},${p.c + 1}) için parmak izi çıkarılamadı (harf yok / rozet örtmesi) → hayalet boş adayı")
                }
            }
        }

        // 1) şablon eşleştirme
        for (item in items) {
            item.ch = db.match(item.fp)
            GameLog.d(T, "şablon eşleştirme ${lab(item)}: ${item.ch ?: "EŞLEŞMEDİ"} | en yakın: ${db.explain(item.fp)} | en/boy=${GameLog.f(item.fp.aspect.toDouble())}")
        }

        // 2-3) eşleşmeyenler için tahmin + soru
        val skippedFps = ArrayList<Fp>()
        while (true) {
            val next = items.firstOrNull { it.ch == null && !it.skipped } ?: break

            val again = db.match(next.fp)          // önceki cevaplar yüzünden artık eşleşebilir
            if (again != null) {
                GameLog.d(T, "${lab(next)}: önceki cevaplar sayesinde artık eşleşti → $again")
                next.ch = again; continue
            }

            if (skippedFps.any { LetterDb.dist(it, next.fp) <= 20 } || askFn == null || db.isComplete()) {
                GameLog.d(T, "${lab(next)}: sorulmadı (${if (askFn == null || db.isComplete()) "soru kapalı/29 harf tamam" else "benzeri daha önce atlandı"})")
                next.skipped = true
                continue
            }

            val remaining = items.count { it.ch == null && !it.skipped }
            val guess = guess(next.crop)
            val answer = askFn(next.crop, guess, remaining)
            GameLog.i(T, "kullanıcıya soruldu ${lab(next)}: ML Kit tahmini=${guess ?: "yok"} kalan=$remaining → cevap=${answer ?: "ATLA"} | parmak izi=${next.fp.bits}")
            if (answer == null) {
                skippedFps.add(next.fp)
                next.skipped = true
            } else {
                db.learn(next.fp, answer)
                next.ch = answer
            }
        }

        // 4) Yedek: eşleşmeyen karolar için en yakın şablon.
        //    Raf karoları her zaman harftir; tahtada ise sadece "relaxBoard" açıksa gevşek eşleşme denenir.
        //    Bu tahminler veritabanına KAYDEDİLMEZ.
        val completeNow = db.isComplete()
        for (item in items) {
            if (item.ch != null) continue
            if (item.rackIdx >= 0) {
                item.ch = db.nearest(item.fp, if (completeNow) 80 else 45)
                GameLog.d(T, "yedek (en yakın şablon, sınır=${if (completeNow) 80 else 45}) ${lab(item)}: ${item.ch ?: "BULUNAMADI"} | en yakın: ${db.explain(item.fp)}")
            } else if (relaxBoard) {
                item.ch = db.matchRelaxed(item.fp)
                if (item.ch == null) {
                    val badgeOcc = LetterFp.badgeOcclusionMask(item.crop)
                    if (badgeOcc != null) {
                        item.ch = db.matchMasked(item.fp, badgeOcc)
                        if (item.ch != null) {
                            GameLog.i(T, "rozet maskeli eşleşme ${lab(item)}: ${item.ch} (kapanan bit=${badgeOcc.count { it }}/256)")
                        }
                    }
                    if (item.ch == null) {
                        val balloonOcc = LetterFp.balloonOcclusionMask(item.crop)
                        if (balloonOcc != null) {
                            item.ch = db.matchMasked(item.fp, balloonOcc)
                            if (item.ch != null) {
                                GameLog.i(T, "balon maskeli eşleşme ${lab(item)}: ${item.ch} (kapanan bit=${balloonOcc.count { it }}/256)")
                            }
                        }
                    }
                }
                if (item.ch != null) item.cell?.let { relaxedNow.add(it) }
                GameLog.d(T, "gevşek eşleşme ${lab(item)}: ${item.ch ?: "BULUNAMADI"} | en yakın: ${db.explain(item.fp)}")
            }
        }
        lastRelaxed = relaxedNow

        // 5) Nokta / çengel kontrolü: parmak izi dar kırpıldığı için Ö'nün, İ'nin noktaları kesilebiliyor
        //    (Ö → O, İ → I okunuyordu). Geniş kırpmada harfin üstünde/altında ayrı işaret var mı bakılır.
        for (item in items) {
            val ch = item.ch ?: continue
            if (ch !in "OUIGCSÖÜİĞ") continue
            val m = runCatching { LetterFp.marks(item.wide) }.getOrNull() ?: continue
            val fixed = runCatching { LetterFp.fixDiacritic(ch, m) }.getOrDefault(ch)
            if (fixed != ch) {
                GameLog.i(T, "nokta/çengel düzeltmesi ${lab(item)}: $ch → $fixed (üst=${m.above},alt=${m.below},boşlukÜst=${m.roomAbove})")
                item.ch = fixed
            } else if (m.above > 0 || m.below > 0) {
                GameLog.d(T, "nokta/çengel kontrolü ${lab(item)}: $ch korundu (üst=${m.above},alt=${m.below},boşlukÜst=${m.roomAbove})")
            }
        }
        for (item in items) if (item.ch == null) {
            GameLog.w(T, "ÇÖZÜLEMEDİ ${lab(item)} | en yakın: ${db.explain(item.fp)} | en/boy=${GameLog.f(item.fp.aspect.toDouble())} | parmak izi=${item.fp.bits}")
        }

        lastUnresolved = items.count { it.ch == null } + rackMissing
        lastUnresolvedRack = items.count { it.rackIdx >= 0 && it.ch == null } + rackMissing
        lastUnresolvedBoard = items.count { it.rackIdx < 0 && it.ch == null }
        val rackDetail = items.filter { it.rackIdx >= 0 }.sortedBy { it.rackIdx }
            .joinToString(" ") { "#${it.rackIdx + 1}:${it.ch ?: '?'}(${db.explain(it.fp).substringBefore(' ')})" }
        GameLog.i(T, "okuma özeti: raf=${items.filter { it.rackIdx >= 0 && it.ch != null }.sortedBy { it.rackIdx }.joinToString("") { it.ch.toString() }} [$rackDetail] rafOkunamayan=$lastUnresolvedRack tahtaOkunamayan=$lastUnresolvedBoard gevşekOkunan=${relaxedNow.size} toplamÇözülemeyen=$lastUnresolved şablonSayısı=${db.size()}")

        val rack = items.filter { it.rackIdx >= 0 }
            .sortedBy { it.rackIdx }.mapNotNull { it.ch }
        val letters = HashMap<CellPos, Char>()
        for (item in items) {
            val c = item.cell; val ch = item.ch
            if (c != null && ch != null) letters[c] = ch
        }
        lastBlankCells = blankNow
        return Reading(rack, letters)
    }

    /** Tahtadaki turuncu taslak karoların harflerini en iyi çabayla okur (kullanıcıya sormaz). */
    fun readDraftCells(bmp: Bitmap, board: ParsedBoard): Map<CellPos, Char> {
        if (board.orangeCells.isEmpty()) return emptyMap()
        val out = HashMap<CellPos, Char>(board.orangeCells.size)
        for (p in board.orangeCells) {
            val rc = board.cellRects[p.r][p.c]
            val crop = inner(bmp, rc, 0.125)
            val fp = LetterFp.of(crop) ?: LetterFp.of(inner(bmp, rc, 0.04)) ?: continue
            val ch = db.match(fp) ?: db.matchRelaxed(fp) ?: continue
            out[p] = ch
        }
        return out
    }

    private fun inner(bmp: Bitmap, r: Rect, frac: Double): Bitmap {
        val dx = ((r.x1 - r.x0) * frac).toInt()
        val dy = ((r.y1 - r.y0) * frac).toInt()
        return bmp.crop(Rect(r.x0 + dx, r.y0 + dy, r.x1 - dx, r.y1 - dy))
    }

    /**
     * ML Kit ile tek harf tahmini (sadece öneri).
     * Tüm harflerin şablonu zaten kayıtlıysa tahmin yapılmaz (null döner).
     */
    private suspend fun guess(crop: Bitmap): Char? {
        if (db.hasAll(TR_ALPHABET)) return null
        return try {
            val big = Bitmap.createScaledBitmap(crop, crop.width * 2, crop.height * 2, true)
            val text = suspendCancellableCoroutine<String> { cont ->
                recognizer.process(InputImage.fromBitmap(big, 0))
                    .addOnSuccessListener { t -> if (cont.isActive) cont.resume(t.text) }
                    .addOnFailureListener { if (cont.isActive) cont.resume("") }
            }
            text.trim().uppercase(TR).firstOrNull { it in TR_ALPHABET }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    // ---------- raf konumu ----------

    private fun differs(p: Int, bg: Int): Boolean =
        abs(((p shr 16) and 0xFF) - ((bg shr 16) and 0xFF)) +
        abs(((p shr 8) and 0xFF) - ((bg shr 8) and 0xFF)) +
        abs((p and 0xFF) - (bg and 0xFF)) > 30

    /** Koyu mürekkep (harf/karo çerçevesi). */
    private fun isInk(p: Int): Boolean =
        maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) < 100

    /** Tahtanın altındaki raf karolarını bulur (soldan sağa). Önce arka plan farkıyla, olmazsa koyu mürekkeple. */
    private fun locateRack(bmp: Bitmap, board: ParsedBoard): List<Rect> {
        val first = board.cellRects[0][0]
        val cw = first.x1 - first.x0
        val bottom = board.cellRects.last()[0].y1
        val h = bmp.height
        val info = StringBuilder("ekran ${bmp.width}x$h, tahta alt=$bottom, hücre=$cw")
        val yStart = bottom + maxOf(3, (cw * 0.04).roundToInt())
        val yEnd = minOf(h - 1, bottom + (cw * 1.6).toInt())
        if (yStart >= yEnd) {
            lastRackInfo = info.append("; raf alanı ekranın dışında").toString()
            return emptyList()
        }
        info.append("; renk yöntemi")
        var tiles = locateByTileColor(bmp, cw, yStart, yEnd, info, ::isTile)
        if (tiles.isEmpty()) {
            info.append("; soluk renk yöntemi")
            tiles = locateByTileColor(bmp, cw, yStart, yEnd, info, ::isDimmedTile)
        }
        if (tiles.isEmpty()) {
            info.append("; arka plan yöntemi")
            tiles = locateByBackground(bmp, cw, yStart, yEnd, info)
        }
        if (tiles.isEmpty()) {
            info.append("; yedek yöntem")
            val inkTopEnd = minOf(yEnd, bottom + (cw * 0.7).toInt())
            tiles = locateByInk(bmp, cw, yStart, inkTopEnd, info)
        }
        if (tiles.isEmpty()) {
            info.append("; alt renk yöntemi")
            val colorYFrom = if (board.orangeSkipped > 0) yStart else (h * 0.55).toInt()
            tiles = locateByTileColor(bmp, cw, colorYFrom, h - 1, info, ::isTile)
            if (tiles.isEmpty()) {
                tiles = locateByTileColor(bmp, cw, colorYFrom, h - 1, info, ::isDimmedTile)
            }
        }
        lastRackInfo = info.append("; bulunan karo=${tiles.size}").toString()
        return tiles
    }

    /** Yöntem 1: arka plandan farklı bölgeler. */
    private fun locateByBackground(bmp: Bitmap, cw: Int, yStart: Int, yEnd: Int, info: StringBuilder): List<Rect> {
        val w = bmp.width

        // Karoların dikey aralığı: arka plandan farklı piksel oranı yüksek satırlar.
        val gapBreak = maxOf(6, (cw * 0.08).roundToInt())
        var top = -1; var bot = -1
        for (y in yStart..yEnd) {
            val bg = bmp.getPixel(3, y)
            var n = 0; var d = 0
            var x = 0
            while (x < w) {
                n++
                if (differs(bmp.getPixel(x, y), bg)) d++
                x += 4
            }
            if (d.toDouble() / n > 0.06) {
                if (top < 0) top = y
                bot = y
            } else if (top >= 0 && y - bot > gapBreak) {
                // Tahta altındaki ince gölge bandını (ör. 6..15px) atla, gerçek raf karolarını ara.
                if (bot - top < cw / 2) {
                    top = -1; bot = -1
                } else break
            }
        }
        info.append("; bant=$top..$bot")
        if (top < 0 || bot - top < cw / 2) return emptyList()

        // Karo yüksekliği yaklaşık hücre kadardır; taşmışsa kes.
        if (bot - top > cw * 1.25) bot = top + (cw * 1.1).toInt()

        // Karonun üst yarısındaki iki çizgide arka plandan farklı bölgeler (birleştirilir).
        val lines = listOf(0.18, 0.30).map { top + ((bot - top) * it).toInt() }
        val bgs = lines.map { bmp.getPixel(3, it) }
        fun inkAt(x: Int): Boolean {
            for (i in lines.indices) if (differs(bmp.getPixel(x, lines[i]), bgs[i])) return true
            return false
        }

        val runs = ArrayList<Rect>()
        var start = -1; var lastD = -100
        fun close() {
            if (start >= 0) {
                val len = lastD - start + 1
                if (len >= cw * 0.6 && len <= cw * 1.4) runs.add(Rect(start, top, lastD + 1, bot + 1))
                start = -1
            }
        }
        val runGap = maxOf(2, (cw * 0.027).roundToInt())
        for (x in 0 until w) {
            if (inkAt(x)) {
                if (start < 0) start = x
                lastD = x
            } else if (start >= 0 && x - lastD > runGap) close()
        }
        close()
        return runs
    }

    /** Raf karosunun şeftali rengi (255,216,173). */
    private fun isTile(p: Int): Boolean =
        abs(((p shr 16) and 0xFF) - 255) + abs(((p shr 8) and 0xFF) - 216) + abs((p and 0xFF) - 173) < 50

    /** Rakip sırasındaki soluk raf karosu rengi (≈236,234,211; yeşil/kırmızı arka plandan ayrılır). */
    private fun isDimmedTile(p: Int): Boolean {
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        return abs(r - 236) + abs(g - 234) + abs(b - 211) < 35 && r >= g - 5 && r - b >= 12 && g - b >= 10
    }

    /**
     * Yöntem 2/3: karoların şeftali (veya rakip sırasındaki soluk bej) rengiyle arar.
     * İnce parlaklık şeritlerini (karo alt gölgesi) atlayıp gerçek karo yüksekliğindeki bandı bulur;
     * yatay aramada üst+alt iki çizgi kullanır (İ noktası / Ç çengeli karoyu ikiye bölmesin).
     */
    private fun locateByTileColor(
        bmp: Bitmap, cw: Int, yFrom: Int, yTo: Int, info: StringBuilder, matchTile: (Int) -> Boolean
    ): List<Rect> {
        val w = bmp.width; val h = bmp.height
        fun rowCount(y: Int): Int {
            var n = 0; var x = 0
            while (x < w) { if (matchTile(bmp.getPixel(x, y))) n++; x += 3 }
            return n
        }
        var top = -1; var bot = -1
        var y = minOf(h - 1, yTo)
        while (y >= yFrom) {
            if (rowCount(y) * 3 >= cw * 0.6) {
                val b = y
                var t = y
                while (t - 1 >= yFrom && rowCount(t - 1) * 3 >= cw * 0.5) t--
                if (b - t >= cw / 2) {
                    top = t; bot = b; break
                }
                y = t - 1
            } else {
                y--
            }
        }
        if (top < 0) { info.append("; şeftali bant yok"); return emptyList() }

        val lines = listOf(0.08, 0.92).map { top + ((bot - top) * it).toInt() }
        fun tileAt(x: Int): Boolean {
            for (ly in lines) if (matchTile(bmp.getPixel(x, ly))) return true
            return false
        }
        val runs = ArrayList<Rect>()
        var start = -1; var lastD = -100
        fun close() {
            if (start >= 0) {
                val len = lastD - start + 1
                if (len >= cw * 0.5 && len <= cw * 1.4) runs.add(Rect(start, top, lastD + 1, bot + 1))
                start = -1
            }
        }
        val runGap = maxOf(2, (cw * 0.027).roundToInt())
        for (x in 0 until w) {
            if (tileAt(x)) {
                if (start < 0) start = x
                lastD = x
            } else if (start >= 0 && x - lastD > runGap) close()
        }
        close()
        info.append("; şeftali bant=$top..$bot")
        return runs
    }

    /**
     * Yöntem 3 (yedek): koyu mürekkep (harf + karo çerçevesi) ile rafın yerini bulur,
     * karoları eşit aralıklı ve ekrana ortalı varsayar (karo ≈ hücre boyu, aralık ≈ %17).
     * Yalnızca harf gövdesi yakalandıysa (koyu çerçeve yoksa) kutuyu harflerin dikey ortasına hizalar.
     */
    private fun locateByInk(bmp: Bitmap, cw: Int, yStart: Int, yEnd: Int, info: StringBuilder): List<Rect> {
        val w = bmp.width; val h = bmp.height
        val minInkCols = maxOf(6, (cw * 0.08).roundToInt())
        val gapBreak = maxOf(6, (cw * 0.08).roundToInt())
        val minBandH = maxOf(8, (cw * 0.25).toInt())
        fun inkCount(y: Int): Int {
            var n = 0; var x = 0
            while (x < w) { if (isInk(bmp.getPixel(x, y))) n++; x += 2 }
            return n
        }
        var inkTop = -1; var inkBot = -1
        var y = yStart
        while (y <= yEnd) {
            if (inkCount(y) >= minInkCols) {
                val t = y
                var b = y
                val scanEnd = minOf(h - 1, t + (cw * 1.1).toInt())
                for (yy in t..scanEnd) {
                    if (inkCount(yy) >= minInkCols) {
                        b = yy
                    } else if (yy - b > gapBreak) {
                        break
                    }
                }
                if (b - t + 1 >= minBandH) {
                    inkTop = t; inkBot = b; break
                }
                y = b + 1
            } else {
                y++
            }
        }
        if (inkTop < 0) { info.append("; koyu piksel yok"); return emptyList() }
        val tileW = cw * 0.985
        val tileH = (cw * 0.99).toInt()
        val gap = cw * 0.17
        val top = if (inkBot - inkTop + 1 < (cw * 0.75).toInt()) {
            maxOf(yStart, (inkTop + inkBot) / 2 - tileH / 2)
        } else {
            inkTop
        }
        val bot = minOf(h - 1, top + tileH)

        var xMin = w; var xMax = -1
        for (yy in inkTop..inkBot step 2) {
            var x = 0
            while (x < w) {
                if (isInk(bmp.getPixel(x, yy))) { if (x < xMin) xMin = x; if (x > xMax) xMax = x }
                x += 2
            }
        }
        if (xMax < xMin) { info.append("; koyu piksel yok"); return emptyList() }

        val width = xMax - xMin + 1
        val n = (((width + gap) / (tileW + gap)) + 0.2).roundToInt().coerceIn(1, 8)
        val center = (xMin + xMax) / 2.0
        val total = n * tileW + (n - 1) * gap
        val x0 = center - total / 2
        info.append("; mürekkep y=$inkTop..$inkBot kutuY=$top..$bot x=$xMin..$xMax n=$n")
        return List(n) { i ->
            val a = (x0 + i * (tileW + gap)).roundToInt()
            Rect(a, top, a + tileW.roundToInt(), bot + 1)
        }
    }
}
