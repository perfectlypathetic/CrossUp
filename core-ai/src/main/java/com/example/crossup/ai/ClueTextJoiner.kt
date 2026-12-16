package com.example.crossup.ai

import com.example.crossup.game.TR

/** OCR'ın okuduğu tek satır: metin, üst/alt/sol/sağ konum ve genişliğin görüntü genişliğine oranı (bilinmiyorsa null). */
data class ClueLine(
    val text: String,
    val top: Int,
    val bottom: Int,
    val left: Int,
    val fill: Float?,
    val right: Int = 0
)

/** [ClueTextJoiner.joinLines] sonucu: birleştirilmiş metin ve teşhis için birleştirme özeti. */
data class JoinResult(val text: String, val joins: String)

/**
 * OCR satır temizleme ve Türkçe kelime-bölünme birleştiricisi (saf Kotlin, Android bağımsız).
 * İpucu kutusuna sığmayıp alt satıra taşan veya OCR tarafından çiftlenen/bozulan metinleri düzeltir.
 */
class ClueTextJoiner(private val db: TdkDb) {

    companion object {
        /** Bir satırın genişliği kutunun bu oranından büyükse "kutuyu dolduruyor" sayılır. */
        const val FULL_LINE = 0.80f

        /** Tek başına gerçek kelime olan kısa parçalar: bunlar bölünmüş ek sayılmaz. */
        private val SHORT_WORDS = hashSetOf(
            "ve", "mi", "mu", "de", "da", "ki", "bu", "su", "ya", "ne", "na", "ise", "ile", "is"
        )

        /** Sözlükte nota/element/harf olarak geçen ama satır sonunda ek parçası olabilen 2 harfliler (ör. "YÖNETİCİ" + "Sİ"). */
        private val NOTE_SUFFIX_WORDS = hashSetOf(
            "si", "la", "fa", "re", "do",
            "li", "lu", "ci", "cu", "ce", "ca", "le", "ti", "tu", "di", "du", "ni", "nu", "sa", "se", "ma", "me"
        )

        /** Aynı metin bölgesini iki kez okuyan örtüşen ML Kit satırlarını eler (ör. "K_LMAK" + üstüne binen "K"). */
        fun dedupOverlappingLines(lines: List<ClueLine>): List<ClueLine> {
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

        /** ML Kit her harfi iki kez okuduğunda ("İİZZ" -> "İZ", "UU" -> "U") mürekkep kümesi sayısıyla doğrulanmışsa düzeltir. */
        fun collapseDoubledOcr(s: String, clusters: Int): String {
            if (s.length < 2 || s.length % 2 != 0 || clusters != s.length / 2) return s
            for (i in 0 until s.length step 2) if (s[i] != s[i + 1]) return s
            val sb = StringBuilder(s.length / 2)
            for (i in 0 until s.length step 2) sb.append(s[i])
            return sb.toString()
        }

        /**
         * Harf veya alt çizgiye bitişik '0' rakamlarını 'O' harfine düzeltir ("0_DU" → "O_DU", "0ZANIN" → "OZANIN").
         * Sayısal ipuçlarını ("22. HARF", "10. YIL") bozmaz.
         */
        fun fixZeroAsO(s: String): String {
            if (!s.contains('0')) return s
            var cur = s
            val rx = Regex("(?<=[\\p{L}_])0|0(?=[\\p{L}_])")
            while (true) {
                val next = rx.replace(cur, "O")
                if (next == cur) return cur
                cur = next
            }
        }

        /**
         * Resimli harf çıkarma ipuçlarındaki metin parçalarını ("-LE", "RAK-", "kan-" + "J-a") tespit eder.
         * Normal yazılı ipuçları BÜYÜK harflidir.
         */
        fun isPicSubText(ls: List<ClueLine>, joinedUpper: String, greenBg: Boolean): Boolean {
            if (Regex("(?:^|\\s)-\\p{L}|\\p{L}-(?:\\s|$)").containsMatchIn(joinedUpper)) return true
            if (ls.any { ln -> Regex("(?:^|\\s)-\\p{Ll}|\\p{Ll}-(?:\\s|$)|-\\p{Ll}+$").containsMatchIn(ln.text.trim()) }) return true
            val allShortLower = ls.isNotEmpty() && ls.all { ln ->
                val t = ln.text.trim()
                t.isNotEmpty() && t.length <= 4 && t.all { ch -> ch.isLowerCase() || ch == '-' }
            }
            if (!allShortLower) return false
            if (!greenBg) return true
            return ls.any { ln -> ln.text.any { ch -> ch.isLowerCase() && ch !in "cosuvwxzçöüş" } }
        }

        /**
         * Resimli harf çıkarma ipuçlarından (`"MA- -Tİ"`, `"P PZ -AMA"`, `"-RAL"`, `"DEV-"`) boşluklu
         * arama deseni adayları (`["P_AMA", "_AMA"]` vb.) üretir. Yeterli ek yoksa boş liste döner.
         */
        fun extractPicAffixCandidates(ls: List<ClueLine>, joinedUpper: String): List<String> {
            val ordered = if (ls.all { it.top != 0 || it.left != 0 }) {
                ls.sortedWith(compareBy({ it.top }, { it.left }))
            } else {
                ls
            }
            val tokens = ArrayList<String>()
            for (ln in ordered) {
                for (tok in ln.text.trim().split(Regex("\\s+"))) {
                    val clean = fixZeroAsO(tok.uppercase(TR)).trim(',', '.', ';', ':', '!', '?', '(', ')')
                    if (clean.isNotEmpty()) tokens.add(clean)
                }
            }
            for (tok in joinedUpper.trim().split(Regex("\\s+"))) {
                val clean = fixZeroAsO(tok.uppercase(TR)).trim(',', '.', ';', ':', '!', '?', '(', ')')
                if (clean.isNotEmpty() && clean !in tokens) tokens.add(clean)
            }
            val prefRx = Regex("^(\\p{L}+)-$")
            val noisyPrefRx = Regex("^(\\p{L}{2,})-\\p{L}$")
            val sufRx = Regex("^-(\\p{L}+)$")
            val prefix = tokens.firstNotNullOfOrNull { prefRx.matchEntire(it)?.groupValues?.get(1) }
                ?: tokens.firstNotNullOfOrNull { noisyPrefRx.matchEntire(it)?.groupValues?.get(1) }
                ?: ""
            val suffix = tokens.lastOrNull { sufRx.matches(it) }?.let { sufRx.matchEntire(it)?.groupValues?.get(1) } ?: ""
            if (prefix.isEmpty() && suffix.isEmpty()) return emptyList()
            val out = ArrayList<String>(2)
            if (prefix.isEmpty() && suffix.isNotEmpty()) {
                val bareTok = tokens.firstOrNull { tok ->
                    tok.length in 1..2 && tok.all { it.isLetter() } && tok != suffix
                }
                if (bareTok != null && 1 + suffix.length >= 2) {
                    out.add("${bareTok}_$suffix")
                }
            }
            if (prefix.length + suffix.length >= 2) {
                out.add("${prefix}_$suffix")
            }
            return out.distinct()
        }

        /** Birincil resimli ek desenini döndürür (yoksa null). */
        fun extractPicAffixPattern(ls: List<ClueLine>, joinedUpper: String): String? =
            extractPicAffixCandidates(ls, joinedUpper).firstOrNull()
    }

    private fun letters(s: String): String = TdkDb.fold(s).filter { it in 'a'..'z' }

    private fun isRealShortWord(f: String) = f in SHORT_WORDS

    /**
     * Satır sonunda kelime ortadan bölünmüş mü? (ör. "KUYRUKL" + "U HİLAL", "HAYIRSEV" + "ER").
     * Kesme işareti (ROMA'DA), nokta/virgül ile biten satırlar asla birleştirilmez.
     */
    fun shouldJoin(a: String, b: String, aFill: Float?): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        if (!a.last().isLetter() || !b.first().isLetter()) return false
        if (a.indexOf('\'') >= 0 || a.indexOf('\u2019') >= 0 || b.indexOf('\'') >= 0 || b.indexOf('\u2019') >= 0) return false
        val fa = letters(a)
        val fb = letters(b)
        if (fa.length < 2 || fb.isEmpty()) return false
        val wA = db.looksLikeWord(fa)
        val wJ = db.looksLikeWord(fa + fb)
        val full = aFill != null && aFill >= FULL_LINE
        if (full && wJ && fb in NOTE_SUFFIX_WORDS) return true
        if (wA && fb.length >= 2 && db.isWord(fb)) return false
        val realShort = isRealShortWord(fb) && b.lowercase(TR) != "ış"
        if (wJ && !wA && (full || !realShort)) return true
        if (wJ && full && fa.length >= 6 && fb.length <= 3 && !realShort) return true
        if (wJ && (full || !wA) && !db.looksLikeWord(fb) && !realShort) return true
        if (full && !wA && fa.length >= 6 && fb.length <= 3 && !db.looksLikeWord(fb) && !realShort) return true
        if (full && !wA && fb.length == 1 && !realShort) return true
        return false
    }

    /** Alt satıra düşen tek harfin (ör. KATIŞIKSI + N→Z) sık OCR karışmasını sözlükle düzeltir. */
    fun fixWrappedSingleChar(a: String, b: String, aFill: Float?): String {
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

    /** Alt satıra düşen 1-3 harflik ek sonraki kelimeye yapışmışsa (ör. "RADYOAKTİVİT" + "EÖLÇÜ") ayırıp ilk kelimeye ekler. */
    fun splitGluedPrefix(a: String, b: String): Pair<String, String>? {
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

    /** OCR satırlarını tek metne çevirir; ortadan bölünmüş kelimeleri birleştirir (durumsuz). */
    fun joinLines(raw: List<ClueLine>): JoinResult {
        val lines = if (raw.all { it.top != 0 || it.left != 0 }) {
            raw.sortedWith(compareBy({ it.top }, { it.left }))
        } else raw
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
        return JoinResult(words.joinToString(" "), joins.joinToString(","))
    }
}
