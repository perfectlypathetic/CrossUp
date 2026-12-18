package com.example.crossup.ai

import com.example.crossup.game.Candidate
import com.example.crossup.game.TR
import com.example.crossup.game.boardLetterFits
import java.util.Locale

/** [ClueSolver.solve] dönüşü: adaylar (güven düşükse null) ve teşhis nedeni (durumsuz, iş parçacığı güvenli). */
data class MatchResult(val candidates: List<Candidate>?, val reason: String)

/**
 * Çevrimdışı ipucu çözücü (saf Kotlin, Android bağımsız).
 * Kural tabanlı çözücüler (element simgesi, harf adı, Romen rakamı, nota/harf sırası, kısaltma,
 * zıt anlamlı, boşluk doldurma) + TDK BM25 tanım eşleştirme boru hattını durumsuz biçimde yürütür.
 */
class ClueSolver(private val db: TdkDb) {

    companion object {
        /** En iyi adayın puanı bundan düşükse güvenme (null dön). */
        const val MIN_TOP = 3.0
        /** 1-2 harflik cevaplarda tanım eşleşmesi daha gürültülü: daha yüksek puan ve dar eşitlik sınırı şart. */
        const val MIN_TOP_SHORT = 5.0
        /** En iyi puanın bu oranından düşük adaylar listeye girmez. */
        const val KEEP_RATIO = 0.35
        /** En fazla kaç aday döner. */
        const val MAX_CANDS = 10

        /** Resimli ek aramasında biraz daha geniş aday sınırı (YUNUS -> YU gibi örnekler için). */
        const val MAX_CANDS_AFFIX = 12
        /** En iyi puana yakın (>= %90) bu kadardan çok aday varsa belirsizdir (null dön). */
        const val MAX_TIED = 30
        /** 1-2 harflik cevaplarda eşit aday sınırı. */
        const val MAX_TIED_SHORT = 10
        /** OCR'dan en az bu kadar harf okunmalı, yoksa resimli ipucu sayılır. */
        const val MIN_LETTERS = 3

        /** İpucu metninde sık geçen ama sözlük tanımlarında gürültü üreten kalıp meta-sözcükler (tdk.bin'i bozmaz). */
        private val QUERY_META_STOP = setOf("denen", "denil", "sozu", "turu", "cinsi")
        private val ANTONYM_SUFFIXES = setOf("degil", "karsiti", "ziddi", "tersi")

        /** Çevrimdışı zıt anlamlı bulmaca tablosu ("X DEĞİL" kalıpları için). */
        val ANTONYMS: Map<String, List<String>> = hashMapOf(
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
            "gercek" to listOf("SAHTE", "HAYAL", "YAPAY"), "sahte" to listOf("GERÇEK", "ASLI", "HAS", "SAHİCİ"),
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
            "koy" to listOf("KENT", "ŞEHİR"), "kent" to listOf("KÖY"), "sehir" to listOf("KÖY"),
            "ora" to listOf("BURA", "ŞURA"), "bura" to listOf("ORA"),
            "takma" to listOf("SÖKME", "GERÇEK", "DOĞAL"), "sokme" to listOf("TAKMA"),
            "flu" to listOf("NET"), "net" to listOf("FLU", "BULANIK"),
            "sivri" to listOf("KÜT"),
            "pratik" to listOf("TEORİ", "KURAM"), "teori" to listOf("PRATİK", "UYGULAMA"),
            "satim" to listOf("ALIM"), "alim" to listOf("SATIM"),
            "gider" to listOf("GELİR"), "gelir" to listOf("GİDER"),
            "ithal" to listOf("İHRAÇ"), "ihrac" to listOf("İTHAL"),
            "toptan" to listOf("PERAKENDE"), "zarar" to listOf("KÂR", "KAR", "YARAR")
        )

        /** Durak/bağlaç/edat gibi TDK kök aramasından düşen kısa ipuçları için doğrudan eşleşmeler. */
        private val SHORT_STOP_CLUES: Map<String, List<String>> = hashMapOf(
            "ya da" to listOf("VEYA", "YAHUT"),
            "degin" to listOf("KADAR", "DEK"),
            "dair" to listOf("AİT", "İLGİLİ", "HAKKINDA")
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

    /** İpucu metninden adayları ve teşhis nedenini durumsuz biçimde üretir. */
    fun solve(clueText: String, length: Int, pattern: String, exactAt: BooleanArray? = null): MatchResult {
        if (!db.isLoaded) return MatchResult(null, "sözlük yüklü değil")

        if (clueText.contains('_')) {
            return blankFill(clueText, length, pattern, exactAt)
        }
        val trimmedClue = clueText.trim()
        if (!trimmedClue.contains(' ') && (trimmedClue.startsWith('-') || trimmedClue.endsWith('-'))) {
            val bf = blankFill(trimmedClue.replace('-', '_'), length, pattern, exactAt)
            if (bf.candidates != null) return bf
        }

        if (clueText.count { it.isLetter() } < MIN_LETTERS) {
            return MatchResult(null, "yazı okunamadı (resimli?)")
        }

        solveByRules(clueText, length, pattern)?.let { return it }

        val foldedTokens = TdkDb.fold(clueText).split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        val lastTok = foldedTokens.lastOrNull()
        if (foldedTokens.size in 2..3 && lastTok in ANTONYM_SUFFIXES) {
            negatedAntonym(foldedTokens.dropLast(1), length, pattern, exactAt)?.let { ants ->
                return MatchResult(ants, "ÇÖZÜLDÜ (zıt anlam): " + ants.take(3).joinToString(",") { it.word })
            }
            if (lastTok == "degil") return MatchResult(null, "olumsuz ipucu (DEĞİL)")
        }

        val rawQ = TdkDb.stems(clueText)
        val q = rawQ.filterNot { it in QUERY_META_STOP }.toSet().ifEmpty { rawQ }
        if (q.isEmpty()) {
            shortStopClue(foldedTokens, length, pattern, exactAt)?.let { return it }
            return MatchResult(null, "anahtar kelime yok")
        }

        var hits = db.search(length, pattern, q, exactAt)
        if (hits.isEmpty() && foldedTokens.size == 1 && clueText.trim().length in 4..12) {
            hits = ocrConfusedHits(clueText.trim(), length, pattern, exactAt)
        }
        if (hits.isEmpty() && foldedTokens.isNotEmpty()) {
            hits = ocrDedupHits(foldedTokens, length, pattern, exactAt)
        }
        if (hits.isEmpty()) {
            shortStopClue(foldedTokens, length, pattern, exactAt)?.let { return it }
            abbrevSingleLetter(clueText, length, pattern)?.let { ch ->
                return MatchResult(listOf(Candidate(ch, 1.0, fromDb = true)), "ÇÖZÜLDÜ (kısaltma): $ch")
            }
            implicitBlankFill(clueText, length, pattern, exactAt)?.let { bf ->
                return bf
            }
            return MatchResult(null, "sözlükte eşleşme yok")
        }

        val top = hits[0].score
        val clearSingleStemForTwo = length == 2 && q.size >= 2 && top >= 4.5 &&
            (hits.size == 1 || top >= hits[1].score * 1.6)
        if (length <= 2 && q.size >= 2 && hits[0].matched < 2 && !clearSingleStemForTwo) {
            return MatchResult(null, "kısa kelime: tek kök eşleşmesi (${hits[0].word}=${String.format(Locale.US, "%.1f", top)})")
        }
        if (length >= 3 && q.size == 1 && top < 4.5 && hits.count { it.score >= top * 0.78 } >= 6) {
            return MatchResult(null, "tek kök belirsiz (${hits[0].word}=${String.format(Locale.US, "%.1f", top)})")
        }
        val knownCount = pattern.count { it != '?' }
        val blanks = length - knownCount
        val constrainedPattern = length >= 4 && blanks in 1..2 && knownCount * 2 >= length
        val minTop = when {
            length == 2 && q.size == 1 && (hits.size == 1 || top >= hits[1].score * 1.45) -> 4.2
            clearSingleStemForTwo -> 4.5
            length <= 2 -> MIN_TOP_SHORT
            constrainedPattern && (hits.size == 1 || top >= hits[1].score * 1.4) -> 2.0
            else -> MIN_TOP
        }
        if (top < minTop) {
            implicitBlankFill(clueText, length, pattern, exactAt)?.let { bf ->
                return bf
            }
            return MatchResult(null, "düşük güven (" + String.format(Locale.US, "%.1f", top) + ") en iyi: " + hits.first().word)
        }
        val tied = hits.count { it.score >= top * 0.9 }
        val maxTied = if (length <= 2) MAX_TIED_SHORT else MAX_TIED
        if (tied > maxTied) {
            return MatchResult(null, "belirsiz ($tied eşit aday)")
        }

        val keep = hits.filter { it.score >= top * KEEP_RATIO }.take(MAX_CANDS)
        val cands = keep.map {
            val r = it.score / top
            Candidate(it.word, (r * r).coerceAtLeast(0.05))
        }
        return MatchResult(cands, "ÇÖZÜLDÜ: " + keep.take(3).joinToString(",") { it.word })
    }

    private fun solveByRules(clueText: String, length: Int, pattern: String): MatchResult? {
        val rules = listOf<Pair<String, (String, Int, String) -> String?>>(
            "element" to ::elementSymbol,
            "harf adı" to ::letterName,
            "alfabe komşu" to ::alphabetNeighbor,
            "romen" to ::romanNumeral,
            "nota" to ::ordinalNote,
            "sıralı harf" to ::ordinalLetter,
            "sıralı ünlü" to ::ordinalVowel,
            "ay sırası" to ::monthSequence,
            "özel kural" to ::specialCrossUpClue
        )
        for ((label, fn) in rules) {
            val ans = fn(clueText, length, pattern)
            if (ans != null) {
                return MatchResult(listOf(Candidate(ans, 1.0, fromDb = true)), "ÇÖZÜLDÜ ($label): $ans")
            }
        }
        return null
    }

    /** Tek sözcüklü ipuçlarında sık OCR karakter karışmalarını (C↔G, S↔Ş, I↔İ, O↔Ö, U↔Ü) dener. */
    private fun ocrConfusedHits(word: String, length: Int, pattern: String, exactAt: BooleanArray?): List<TdkHit> {
        val swaps = mapOf(
            'C' to 'G', 'G' to 'C', 'S' to 'Ş', 'Ş' to 'S',
            'I' to 'İ', 'İ' to 'I', 'O' to 'Ö', 'Ö' to 'O', 'U' to 'Ü', 'Ü' to 'U'
        )
        val upper = word.uppercase(TR)
        val tried = HashSet<String>()
        for (i in upper.indices) {
            val rep = swaps[upper[i]] ?: continue
            val alt = upper.substring(0, i) + rep + upper.substring(i + 1)
            if (tried.add(alt) && db.isWord(TdkDb.fold(alt))) {
                val hits = db.search(length, pattern, TdkDb.stems(alt), exactAt)
                if (hits.isNotEmpty()) return hits
            }
        }
        return emptyList()
    }

    /** OCR'da çiftlenen harfleri (ör. "MEYVESSİ" → "MEYVESİ") tekleyerek yedek TDK araması yapar. */
    private fun ocrDedupHits(
        foldedTokens: List<String>,
        length: Int,
        pattern: String,
        exactAt: BooleanArray?
    ): List<TdkHit> {
        val deduped = foldedTokens.map { tok ->
            if (tok.length < 5) tok
            else tok.replace(Regex("(.)\\1+"), "$1")
        }
        if (deduped == foldedTokens) return emptyList()
        val dq = TdkDb.stems(deduped.joinToString(" ")).filterNot { it in QUERY_META_STOP }.toSet()
        return if (dq.isNotEmpty()) db.search(length, pattern, dq, exactAt) else emptyList()
    }

    /** "YA DA" → VEYA/YAHUT, "DEĞİN" → KADAR gibi kök süzgecine takılan kalıp ipuçlarını çözer. */
    private fun shortStopClue(
        foldedTokens: List<String>,
        length: Int,
        pattern: String,
        exactAt: BooleanArray?
    ): MatchResult? {
        val key = foldedTokens.joinToString(" ")
        val raw = SHORT_STOP_CLUES[key] ?: return null
        val matched = raw.filter { w ->
            w.length == length && w.indices.all { i ->
                val p = pattern[i]
                p == '?' || if (exactAt != null && i < exactAt.size && exactAt[i]) w[i] == p else boardLetterFits(p, w[i])
            }
        }
        if (matched.isEmpty()) return null
        return MatchResult(
            matched.map { Candidate(it, 1.0, fromDb = false) },
            "ÇÖZÜLDÜ (kalıp): " + matched.joinToString(",")
        )
    }

    /** Resimli harf çıkarma ipuçlarından üretilen ek desenini (`"MA_Tİ"`, `"_RAL"`) TDK ile çözer. */
    fun solvePicAffix(affixPattern: String, length: Int, pattern: String, exactAt: BooleanArray? = null): MatchResult {
        val norm = TdkDb.fold(affixPattern).filter { it in 'a'..'z' || it == '_' }.replace(Regex("_+"), "_")
        val u = norm.indexOf('_')
        if (u < 0 || norm.indexOf('_', u + 1) >= 0) return MatchResult(null, "resimli ek: geçersiz biçim")
        val prefix = norm.substring(0, u)
        val suffix = norm.substring(u + 1)
        if (prefix.length + suffix.length < 2) return MatchResult(null, "resimli ek: çok kısa")
        val hits = db.searchBlank(prefix, suffix, length, pattern, exactAt)
        if (hits.isEmpty()) return MatchResult(null, "resimli ek: eşleşme yok ($prefix _ $suffix)")
        val exactHits = hits.filter { w ->
            w.indices.all { idx -> pattern[idx] == '?' || w[idx] == pattern[idx] }
        }
        val chosen = exactHits.ifEmpty { hits }
        if (chosen.size > MAX_CANDS_AFFIX) return MatchResult(null, "resimli ek: belirsiz (${chosen.size} aday)")
        val keep = chosen.take(MAX_CANDS_AFFIX)
        return MatchResult(
            keep.map { Candidate(it, 0.80, fromDb = false) },
            "ÇÖZÜLDÜ (resimli ek): " + keep.take(3).joinToString(",")
        )
    }

    /** Yüksek doluluklu (en az %50 harfi bilinen, 1-2 veya 7+ harfte 3 boşluklu) yuvalarda yazısız/resimli ipucu için desen yedeği. */
    fun solveByPatternOnly(length: Int, pattern: String, exactAt: BooleanArray? = null): MatchResult {
        if (!db.isLoaded) return MatchResult(null, "sözlük yüklü değil")
        if (length < 4 || pattern.length != length) return MatchResult(null, "desen yedeği: kısa")
        val knownCount = pattern.count { it != '?' }
        val blanks = length - knownCount
        val maxBlanks = if (length >= 7) 3 else 2
        if (blanks !in 1..maxBlanks || knownCount < (length + 1) / 2) {
            return MatchResult(null, "desen yedeği: yetersiz harf")
        }
        val matches = db.findByPattern(pattern, exactAt, limit = 2)
        return when {
            matches.size == 1 -> MatchResult(
                listOf(Candidate(matches[0], 0.90, fromDb = false)),
                "ÇÖZÜLDÜ (tek desen): ${matches[0]}"
            )
            matches.size == 2 && length >= 5 && blanks == 1 -> MatchResult(
                matches.map { Candidate(it, 0.50, fromDb = false) },
                "ÇÖZÜLDÜ (2 desen): ${matches.joinToString(",")}"
            )
            else -> MatchResult(null, "desen yedeği: belirsiz")
        }
    }

    /** OCR `_` alt çizgisini düşürdüyse (`_AYGI` → `"AYGI"`, `_AYI` → `"AYI"`) 1-2 harflik boşluk araması dener. */
    private fun implicitBlankFill(clueText: String, length: Int, pattern: String, exactAt: BooleanArray?): MatchResult? {
        if (length !in 1..2) return null
        val trimmed = clueText.trim()
        if (trimmed.contains(' ')) return null
        val folded = TdkDb.fold(trimmed)
        if (folded.length !in 3..10 || folded.any { it !in 'a'..'z' }) return null
        val merged = (db.searchBlank("", folded, length, pattern, exactAt) +
            db.searchBlank(folded, "", length, pattern, exactAt)).distinct()
        if (merged.isEmpty() || merged.size > MAX_TIED_SHORT) return null
        val keep = merged.take(MAX_CANDS)
        return MatchResult(
            keep.map { Candidate(it, 0.75, fromDb = false) },
            "ÇÖZÜLDÜ (örtük boşluk): " + keep.take(3).joinToString(",")
        )
    }

    /** "MARTTAN SONRAKİ" → "NİSAN", "OCAKTAN ÖNCEKİ" → "ARALIK", "3. AY" → "MART" gibi ay sırası ipuçlarını çözer. */
    private fun monthSequence(clueText: String, length: Int, pattern: String): String? {
        val months = arrayOf(
            "OCAK", "ŞUBAT", "MART", "NİSAN", "MAYIS", "HAZİRAN",
            "TEMMUZ", "AĞUSTOS", "EYLÜL", "EKİM", "KASIM", "ARALIK"
        )
        val foldedMonths = months.map { TdkDb.fold(it) }
        val folded = TdkDb.fold(clueText)
        var targetIdx: Int? = null

        val seqMatch = Regex("\\b([a-z]+)(?:dan|den|tan|ten)\\s+(sonraki|onceki)\\b").find(folded)
        if (seqMatch != null) {
            val baseIdx = foldedMonths.indexOf(seqMatch.groupValues[1])
            if (baseIdx >= 0) {
                targetIdx = if (seqMatch.groupValues[2] == "sonraki") (baseIdx + 1) % 12 else (baseIdx + 11) % 12
            }
        }
        if (targetIdx == null) {
            val numMatch = Regex("\\b([1-9]|1[0-2])\\s*\\.?\\s*ay(?:i|imiz)?\\b").find(folded)
            if (numMatch != null) {
                targetIdx = numMatch.groupValues[1].toInt() - 1
            } else if (Regex("\\bilk\\s+ay(?:i|imiz)?\\b").containsMatchIn(folded)) {
                targetIdx = 0
            } else if (Regex("\\bson\\s+ay(?:i|imiz)?\\b").containsMatchIn(folded)) {
                targetIdx = 11
            }
        }

        val idx = targetIdx ?: return null
        val ans = months[idx]
        if (ans.length != length) return null
        for (i in ans.indices) if (pattern[i] != '?' && pattern[i] != ans[i]) return null
        return ans
    }

    /** "100'Ü 1 LİRA" → "KR", "VİRAJ BİÇİMİ" → "S", "TUZA KATILAN" → "I" gibi kalıplaşmış CrossUp ipuçlarını çözer. */
    private fun specialCrossUpClue(clueText: String, length: Int, pattern: String): String? {
        val folded = TdkDb.fold(clueText)
        val compact = folded.filter { it in 'a'..'z' || it in '0'..'9' }
        val candidate = when (length) {
            1 -> specialSingleLetterClue(compact, pattern) ?: consonantPairClue(compact, 1)
            2 -> specialTwoLetterClue(folded, compact) ?: consonantPairClue(compact, 2)
            else -> null
        } ?: return null
        val ok = candidate.length == length &&
            candidate.indices.all { pattern[it] == '?' || pattern[it] == candidate[it] }
        return if (ok) candidate else null
    }

    private fun specialSingleLetterClue(compact: String, pattern: String): String? = when {
        compact.contains("virajbicimi") || compact.contains("virajsekli") -> "S"
        compact.contains("tuzakatilan") || compact.contains("tuzakonan") -> "I"
        compact.contains("aitlikeki") || compact.contains("ilgieki") -> "K"
        compact.contains("kuvvetbirimi") -> "N"
        compact.contains("basinc") && (compact.contains("harf") || compact.contains("simge") || compact.contains("sembol")) -> "P"
        compact.contains("ucuncueksen") -> "Z"
        compact.contains("ragbikalesi") || compact.contains("rugbykalesi") -> "H"
        compact.contains("ciltvitamini") -> "E"
        compact.contains("barisisareti") || compact.contains("barissembol") -> "V"
        compact.contains("uykuharfi") -> "Z"
        compact.contains("belirtmeeki") -> listOf("İ", "I", "U", "Ü").singleOrNull { ch ->
            pattern.isEmpty() || pattern[0] == '?' || pattern[0] == ch[0]
        }
        else -> null
    }

    /** "DE'NİN SERTİ" → T/TE, "KE'NİN YUMUŞAĞI" → G/GE gibi ünsüz sertleşmesi/yumuşaması ipuçlarını çözer. */
    private fun consonantPairClue(compact: String, length: Int): String? {
        val isHard = compact.contains("serti") || compact.contains("sertles")
        val isSoft = compact.contains("yumusagi") || compact.contains("yumusa")
        if (!isHard && !isSoft) return null
        val pairs = if (isHard) {
            listOf("be" to 'P', "ce" to 'Ç', "de" to 'T', "ge" to 'K')
        } else {
            listOf("pe" to 'B', "ce" to 'C', "te" to 'D', "ke" to 'G')
        }
        for ((src, dst) in pairs) {
            if (compact.startsWith("${src}nin") || compact.startsWith("${src[0]}nin")) {
                return if (length == 1) dst.toString() else "${dst}E"
            }
        }
        return null
    }

    private fun specialTwoLetterClue(folded: String, compact: String): String? {
        if (compact.contains("100u1lira") || compact.contains("yuzde1lira") || compact.contains("yuzdebirilira")) {
            return "KR"
        }
        if (compact.contains("aitlikeki") || compact.contains("ilgieki")) return "Kİ"
        if (compact == "100gram" || compact == "yuzgram") return "HG"
        if (compact == "lansmanisi") return "PR"
        val siUnits = mapOf(
            "milyonvolt" to "MV", "megavolt" to "MV", "binvolt" to "KV", "kilovolt" to "KV",
            "milyonvat" to "MW", "milyonwatt" to "MW", "megavat" to "MW", "megawatt" to "MW",
            "binvat" to "KW", "binwatt" to "KW", "kilovat" to "KW", "kilowatt" to "KW",
            "binbayt" to "KB", "kilobayt" to "KB", "milyonbayt" to "MB", "megabayt" to "MB",
            "milyarbayt" to "GB", "gigabayt" to "GB",
            "miliamper" to "MA", "kilojul" to "KJ",
            "santilitre" to "CL", "desilitre" to "DL", "desimetre" to "DM"
        )
        siUnits[compact]?.let { return it }
        if (!folded.contains("(kis") && !folded.contains("kis.") && !folded.contains("kisalt")) return null
        val abbrs = listOf(
            "kurus" to "KR", "turk lirasi" to "TL", "lira" to "TL",
            "kilometre" to "KM", "santimetre" to "CM", "milimetre" to "MM",
            "kilogram" to "KG", "miligram" to "MG",
            "dakika" to "DK", "saniye" to "SN", "saat" to "SA",
            "mililitre" to "ML", "litre" to "LT", "hektar" to "HA"
        )
        return abbrs.firstOrNull { (k, _) -> folded.contains(k) }?.second
    }

    private fun blankFill(clueText: String, length: Int, pattern: String, exactAt: BooleanArray?): MatchResult {
        if (!clueText.contains('_')) return MatchResult(null, "alt çizgi yok")
        val norm = TdkDb.fold(clueText).filter { it in 'a'..'z' || it == '_' }.replace(Regex("_+"), "_")
        val u = norm.indexOf('_')
        if (u < 0 || norm.indexOf('_', u + 1) >= 0) return MatchResult(null, "boşluk doldurma: geçersiz biçim")
        if (norm.none { it in 'a'..'z' }) return MatchResult(null, "boşluk doldurma: harf yok")
        val prefix = norm.substring(0, u)
        val suffix = norm.substring(u + 1)
        val hits = db.searchBlank(prefix, suffix, length, pattern, exactAt)
        if (hits.isEmpty()) {
            return MatchResult(null, "boşluk doldurma: eşleşme yok ($prefix _ $suffix)")
        }
        if (hits.size > MAX_TIED) {
            return MatchResult(null, "boşluk doldurma: belirsiz (${hits.size} aday)")
        }
        val trusted = hits.size == 1
        return MatchResult(
            hits.map { Candidate(it, 1.0, fromDb = trusted) },
            "ÇÖZÜLDÜ (boşluk): " + hits.take(3).joinToString(",")
        )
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
        val tokens = folded.split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        val symTok = tokens.firstOrNull { !it.startsWith("simge") && !it.startsWith("sembol") && it.length in 1..2 }
            ?.uppercase(Locale.US) ?: return null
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

    /**
     * "F'DEN SONRA" → GE, "N'DEN ÖNCE" → M, "ME'DEN ÖNCE" → LE, "J İLE L ARASI" → K
     * gibi Türk alfabesi (29 harf) komşuluk ipuçlarını deterministik olarak çözer.
     */
    private fun alphabetNeighbor(clueText: String, length: Int, pattern: String): String? {
        if (length !in 1..2) return null
        val alpha = "ABCÇDEFGĞHIİJKLMNOÖPRSŞTUÜVYZ"
        val vowels = "AEIİOÖUÜ"
        val norm = clueText.uppercase(TR).trim().replace('’', '\'').replace(Regex("\\s+"), " ")
        val betweenRx = Regex("^([A-ZÇĞİÖŞÜ])E?(?:\\s*İLE|\\s+VE)\\s*([A-ZÇĞİÖŞÜ])E?\\s+ARASI(?:NDA)?$")
        val neighborRx = Regex("^([A-ZÇĞİÖŞÜ])E?(?:\\s*'?\\s*(?:DEN|DAN|TEN|TAN))?\\s+(SONRA|ÖNCE)(?:Kİ)?$")
        val targetChar = betweenRx.matchEntire(norm)?.let { m ->
            val i1 = alpha.indexOf(m.groupValues[1][0])
            val i2 = alpha.indexOf(m.groupValues[2][0])
            if (i1 >= 0 && i2 >= 0 && kotlin.math.abs(i2 - i1) == 2) alpha[(i1 + i2) / 2] else null
        } ?: neighborRx.matchEntire(norm)?.let { m ->
            val idx = alpha.indexOf(m.groupValues[1][0])
            val delta = if (m.groupValues[2] == "SONRA") 1 else -1
            val tIdx = idx + delta
            if (idx >= 0 && tIdx in alpha.indices) alpha[tIdx] else null
        } ?: return null

        val ans = when (length) {
            1 -> targetChar.toString()
            2 -> if (targetChar !in vowels) "${targetChar}E" else return null
            else -> return null
        }
        for (i in ans.indices) {
            if (pattern[i] != '?' && pattern[i] != ans[i]) return null
        }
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

    /** "İKİNCİ ÜNLÜ", "İLK ÜNLÜ", "3. ÜNLÜ" gibi Türkçe ünlü sırası ipuçlarını çözer (1=A..8=Ü). */
    private fun ordinalVowel(clueText: String, length: Int, pattern: String): String? {
        if (length != 1) return null
        val folded = TdkDb.fold(clueText)
        if (!Regex("\\bunlu(?:su|muz)?\\b").containsMatchIn(folded)) return null
        val vowels = "AEIİOÖUÜ"
        val ordMap = mapOf(
            "birinci" to 1, "ilk" to 1, "ikinci" to 2, "ucuncu" to 3, "dorduncu" to 4,
            "besinci" to 5, "altinci" to 6, "yedinci" to 7, "sekizinci" to 8, "son" to 8
        )
        val idx = Regex("\\b([1-8])\\s*\\.?\\s*unlu").find(folded)?.groupValues?.get(1)?.toIntOrNull()
            ?: folded.split(Regex("[^a-z]+")).firstNotNullOfOrNull { ordMap[it] }
            ?: return null
        if (idx !in 1..vowels.length) return null
        val ch = vowels[idx - 1]
        if (pattern.isNotEmpty() && pattern[0] != '?' && pattern[0] != ch) return null
        return ch.toString()
    }

    /** "YEDİNCİ HARF", "7. HARF", "21. HARF" (RE), "İLK HARF", "SON HARF" gibi alfabe sırası ipuçlarını çözer (1=A..29=Z). */
    private fun ordinalLetter(clueText: String, length: Int, pattern: String): String? {
        if (length !in 1..2) return null
        val folded = TdkDb.fold(clueText)
        if (!Regex("\\bharf(?:i|imiz)?\\b").containsMatchIn(folded)) return null
        val alpha = "ABCÇDEFGĞHIİJKLMNOÖPRSŞTUÜVYZ"
        val vowels = "AEIİOÖUÜ"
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
        val ans = when {
            length == 1 -> ch.toString()
            ch !in vowels -> "${ch}E"
            else -> return null
        }
        for (i in ans.indices) if (pattern[i] != '?' && pattern[i] != ans[i]) return null
        return ans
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
                else boardLetterFits(p, w[i])
                if (!ok) return@filter false
            }
            true
        }
        if (matched.isEmpty()) return null
        return matched.take(MAX_CANDS).map { Candidate(it, 1.0, fromDb = true) }
    }
}
