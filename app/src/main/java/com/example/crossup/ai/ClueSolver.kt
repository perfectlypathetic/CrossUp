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
        /** En iyi puana yakın (>= %90) bu kadardan çok aday varsa belirsizdir (null dön). */
        const val MAX_TIED = 30
        /** 1-2 harflik cevaplarda eşit aday sınırı. */
        const val MAX_TIED_SHORT = 10
        /** OCR'dan en az bu kadar harf okunmalı, yoksa resimli ipucu sayılır. */
        const val MIN_LETTERS = 3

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

        elementSymbol(clueText, length, pattern)?.let { sym ->
            return MatchResult(listOf(Candidate(sym, 1.0, fromDb = true)), "ÇÖZÜLDÜ (element): $sym")
        }

        letterName(clueText, length, pattern)?.let { name ->
            return MatchResult(listOf(Candidate(name, 1.0, fromDb = true)), "ÇÖZÜLDÜ (harf adı): $name")
        }

        romanNumeral(clueText, length, pattern)?.let { rom ->
            return MatchResult(listOf(Candidate(rom, 1.0, fromDb = true)), "ÇÖZÜLDÜ (romen): $rom")
        }

        ordinalNote(clueText, length, pattern)?.let { note ->
            return MatchResult(listOf(Candidate(note, 1.0, fromDb = true)), "ÇÖZÜLDÜ (nota): $note")
        }

        ordinalLetter(clueText, length, pattern)?.let { ltr ->
            return MatchResult(listOf(Candidate(ltr, 1.0, fromDb = true)), "ÇÖZÜLDÜ (sıralı harf): $ltr")
        }

        monthSequence(clueText, length, pattern)?.let { mon ->
            return MatchResult(listOf(Candidate(mon, 1.0, fromDb = true)), "ÇÖZÜLDÜ (ay sırası): $mon")
        }

        specialCrossUpClue(clueText, length, pattern)?.let { sp ->
            return MatchResult(listOf(Candidate(sp, 1.0, fromDb = true)), "ÇÖZÜLDÜ (özel kural): $sp")
        }

        val foldedTokens = TdkDb.fold(clueText).split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        if (foldedTokens.size in 2..3 && foldedTokens.last() == "degil") {
            negatedAntonym(foldedTokens.dropLast(1), length, pattern, exactAt)?.let { ants ->
                return MatchResult(ants, "ÇÖZÜLDÜ (zıt anlam): " + ants.take(3).joinToString(",") { it.word })
            }
            return MatchResult(null, "olumsuz ipucu (DEĞİL)")
        }

        val q = TdkDb.stems(clueText)
        if (q.isEmpty()) return MatchResult(null, "anahtar kelime yok")

        val hits = db.search(length, pattern, q, exactAt)
        if (hits.isEmpty()) {
            abbrevSingleLetter(clueText, length, pattern)?.let { ch ->
                return MatchResult(listOf(Candidate(ch, 1.0, fromDb = true)), "ÇÖZÜLDÜ (kısaltma): $ch")
            }
            implicitBlankFill(clueText, length, pattern, exactAt)?.let { bf ->
                return bf
            }
            return MatchResult(null, "sözlükte eşleşme yok")
        }

        val top = hits[0].score
        if (length <= 2 && q.size >= 2 && hits[0].matched < 2) {
            return MatchResult(null, "kısa kelime: tek kök eşleşmesi (${hits[0].word}=${String.format(Locale.US, "%.1f", top)})")
        }
        val minTop = when {
            length == 2 && q.size == 1 && (hits.size == 1 || top >= hits[1].score * 1.45) -> 4.2
            length <= 2 -> MIN_TOP_SHORT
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
        if (hits.size > MAX_TIED_SHORT) return MatchResult(null, "resimli ek: belirsiz (${hits.size} aday)")
        val keep = hits.take(MAX_CANDS)
        return MatchResult(
            keep.map { Candidate(it, 0.80, fromDb = false) },
            "ÇÖZÜLDÜ (resimli ek): " + keep.take(3).joinToString(",")
        )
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

    /** "100'Ü 1 LİRA" → "KR", "KURUŞ (KIS.)" → "KR" gibi kalıplaşmış CrossUp birim/para ipuçlarını çözer. */
    private fun specialCrossUpClue(clueText: String, length: Int, pattern: String): String? {
        if (length != 2) return null
        val folded = TdkDb.fold(clueText)
        val compact = folded.filter { it in 'a'..'z' || it in '0'..'9' }
        val candidate = when {
            compact.contains("100u1lira") || compact.contains("yuzde1lira") || compact.contains("yuzdebirilira") -> "KR"
            folded.contains("(kis") || folded.contains("kis.") || folded.contains("kisalt") -> {
                val abbrs = listOf(
                    "kurus" to "KR", "turk lirasi" to "TL", "lira" to "TL",
                    "kilometre" to "KM", "santimetre" to "CM", "milimetre" to "MM",
                    "kilogram" to "KG", "miligram" to "MG",
                    "dakika" to "DK", "saniye" to "SN", "saat" to "SA",
                    "mililitre" to "ML", "litre" to "LT", "hektar" to "HA"
                )
                abbrs.firstOrNull { (k, _) -> folded.contains(k) }?.second
            }
            else -> null
        } ?: return null
        for (i in candidate.indices) if (pattern[i] != '?' && pattern[i] != candidate[i]) return null
        return candidate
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
        val keep = hits.take(MAX_CANDS)
        return MatchResult(
            keep.map { Candidate(it, 1.0, fromDb = true) },
            "ÇÖZÜLDÜ (boşluk): " + keep.take(3).joinToString(",")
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
                else boardLetterFits(p, w[i])
                if (!ok) return@filter false
            }
            true
        }
        if (matched.isEmpty()) return null
        return matched.take(MAX_CANDS).map { Candidate(it, 1.0, fromDb = true) }
    }
}
