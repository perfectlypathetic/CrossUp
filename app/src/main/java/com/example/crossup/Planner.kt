package com.example.crossup.game

import com.example.crossup.parser.*
import com.example.crossup.GameLog

/** Boş hücre sayısı bunun altına inince "son 4 tur" başlar. */
const val ENDGAME_EMPTY_LIMIT = 12

/**
 * PUANLAMA:
 *  - Koyduğun her harf +1 puan.
 *  - Bir kelimeyi BİTİREN hamlede, o kelimede bu tur koyduğun harflerin her biri FINISH_LETTER_POINTS (=2) puan
 *    (birden fazla kelimeyi aynı anda bitiren harf her kelime için ayrı puan alır).
 *  - Tek turda 6 harfin tamamını koyana +6 bonus (BONUS_6_LETTERS = 6).
 */
const val FINISH_LETTER_POINTS = 2
const val BONUS_5_LETTERS = 0
const val BONUS_6_LETTERS = 6

data class Placement(val letter: Char, val cell: CellPos, val p: Double)

/** Rafta olup bu tur oynanmayan bir harf ve NEDEN oynanmadığı. */
data class HeldLetter(val letter: Char, val reason: String)

/**
 * @param swap          doluysa bu tur oynamak yerine bu harfler değiştirilmeli
 * @param held          oynanmayan harflerin nedenleri (bilgi eksikliği mi, strateji mi?)
 * @param unknownCells  hiçbir yuvadan bilgi gelmeyen (kelimesi bilinmeyen) boş hücreler
 * @param lines         ekranda gösterilecek açıklama satırları
 */
data class Plan(
    val placements: List<Placement>,
    val expectedValue: Double,
    val pass: Boolean,
    val swap: List<Char> = emptyList(),
    val held: List<HeldLetter> = emptyList(),
    val unknownCells: List<CellPos> = emptyList(),
    val lines: List<String> = emptyList(),
    val guesses: Map<CellPos, Char> = emptyMap()
) {
    override fun toString(): String =
        if (swap.isNotEmpty()) "DEĞİŞTİR " + swap.joinToString("")
        else if (pass) "PAS (EV=%.2f)".format(expectedValue)
        else placements.joinToString { "${it.letter}→(${it.cell.r + 1},${it.cell.c + 1}) %${(it.p * 100).toInt()}" } +
            "  EV=%.2f".format(expectedValue)
}

/**
 * @param endgame            "Son4" butonlarıyla son 4 tur başlatıldı mı
 * @param opponentMovesAfterMe bu hamleden sonra rakibin oynayacağı hamle sayısı (0 ise son hamle)
 * @param myScore / oppScore  izlenen puanlar
 * @param poolSize           çekilebilecek (torbada kalan) harf sayısı tahmini; 0 ise harf değiştirilemez
 * @param oppRackSize        rakibin rafındaki harf sayısı tahmini
 * @param seq                son 4 turda BENİM bir sonraki hamlemden itibaren sıra (true = ben)
 * @param oppHeld            rakibin elinde şu an TUTTUĞU harf sayısı (kimliği bilinmez).
 *                           OYUN KURALI: oynayan kişiye harfler hemen tamamlanmaz; sırası tekrar
 *                           gelince eksik harfler torbadan RASTGELE verilir. Yani rakibin eli şu an
 *                           (6 - son turda oynadığı/değiştirdiği) kadardır; sırası gelince
 *                           min(6 - oppHeld, torba) yeni rastgele harf çeker. 0 = bilinmiyor.
 */
class TurnContext(
    val endgame: Boolean,
    val myMovesLeft: Int,
    val opponentMovesAfterMe: Int,
    val myScore: Int = 0,
    val oppScore: Int = 0,
    val poolSize: Int = 0,
    val oppRackSize: Int = 6,
    val seq: List<Boolean> = emptyList(),
    val oppHeld: Int = 0
)

class PlannerConfig(
    val oppKnows: Double = 0.85,        // rakibin kelimeyi bildiği varsayımı
    val unknownHold: Double = 0.25,     // kelimesi bilinmeyen hücre için rakibin harfe sahip olma çarpanı
    val bonus5: Int = BONUS_5_LETTERS,
    val bonus6: Int = BONUS_6_LETTERS,
    val maxUnknownForSwap: Int = 2,     // bundan fazla bilinmeyen hücre varsa harf değiştirme önerilmez
    val minUsefulP: Double = 0.55,      // bu ihtimalin altı "düşük ihtimal" sayılır
    val leadEntryBonus: Double = 1.0,   // son 4 ele önde girmenin değeri
    val heldMatch: Double = 0.35        // rakibin ELDE TUTTUĞU harflerin aradığımız harf olma payı (tutulan harfler çoğunlukla "işe yaramaz" harflerdir)
)

/**
 * Son 4 tur için TAM BİLGİLİ minimax çözücü.
 * Sonda toplam harf sayısı = boş hücre sayısı olduğundan, rakibin harfleri
 * (boş hücrelerin harfleri - benim rafım) olarak kesin bilinir.
 * Hamle: o turda elindeki harflerden istediğin alt kümeyi doğru yerlere koymak (ya da pas).
 * Puan: harf başına +1; kelimeyi bitiren hamlede o kelimedeki harfler +2'şer (kelimenin tamamı için ayrı puan yok).
 * Değer = (benim puanım - rakibin puanı) farkı; ben maksimize, rakip minimize eder.
 */
class EndgameSolver(
    private val letterOf: CharArray,
    private val slotMasks: IntArray,
    private val slotLens: IntArray,
    private val seq: BooleanArray,
    myTiles: List<Char>,
    private val bonus5: Int,
    private val bonus6: Int
) {
    class RootMove(val taken: Int, val value: Int, val gain: Int, val n: Int)

    private val nc = letterOf.size
    private val letters: List<Char> = letterOf.toList().distinct()
    private val nl = letters.size
    private val lidx = IntArray(nc) { letters.indexOf(letterOf[it]) }
    private val myCnt = IntArray(nl)
    private val oppCnt = IntArray(nl)
    private val memo = HashMap<Long, Int>()
    val rootMoves = ArrayList<RootMove>()

    init {
        val total = IntArray(nl)
        for (i in 0 until nc) total[lidx[i]]++
        for (t in myTiles) {
            val k = letters.indexOf(t)
            if (k >= 0) myCnt[k]++
        }
        for (k in 0 until nl) oppCnt[k] = total[k] - myCnt[k]
    }

    fun oppSummary(): String =
        (0 until nl).filter { oppCnt[it] > 0 }.joinToString("") { "${letters[it]}".repeat(oppCnt[it]) }

    private fun key(mask: Int, idx: Int): Long {
        var k = mask.toLong()
        k = (k shl 4) or idx.toLong()
        for (i in 0 until nl) k = (k shl 3) or (myCnt[i].toLong() and 7L)
        return k
    }

    private fun points(taken: Int, n: Int, mask: Int): Int {
        if (n == 0) return 0
        var pts = n                       // koyduğum her harf +1
        val after = mask and taken.inv()
        var finCount = 0                  // bu hamlede biten kelimelere koyulan harf sayısı (her kelime ayrı sayılır)
        for (s in slotMasks.indices) {
            val sm = slotMasks[s]
            if ((sm and taken) != 0 && (sm and after) == 0) finCount += (sm and taken).countOneBits()
        }
        // Kelimeyi bitiren hamledeki harfler 1 yerine FINISH_LETTER_POINTS puan (fazladan +1).
        pts += finCount * (FINISH_LETTER_POINTS - 1)
        if (n >= 6) pts += bonus6 else if (n == 5) pts += bonus5
        return pts
    }

    private fun solve(mask: Int, idx: Int): Int {
        if (idx >= seq.size || mask == 0) return 0
        val k = key(mask, idx)
        val hit = memo[k]
        if (hit != null) return hit
        val isMe = seq[idx]
        val start = if (isMe) Int.MIN_VALUE else Int.MAX_VALUE
        val v = search(0, mask, idx, 0, 0, isMe, start)
        memo[k] = v
        return v
    }

    private fun search(pos: Int, mask: Int, idx: Int, taken: Int, n: Int, isMe: Boolean, best0: Int): Int {
        if (pos == nc) {
            val gain = points(taken, n, mask)
            val child = solve(mask and taken.inv(), idx + 1)
            val v = (if (isMe) gain else -gain) + child
            if (idx == 0) rootMoves.add(RootMove(taken, v, gain, n))
            return if (isMe) maxOf(best0, v) else minOf(best0, v)
        }
        var best = search(pos + 1, mask, idx, taken, n, isMe, best0)
        if (((mask shr pos) and 1) == 1) {
            val li = lidx[pos]
            val cnt = if (isMe) myCnt else oppCnt
            if (cnt[li] > 0) {
                cnt[li]--
                best = search(pos + 1, mask, idx, taken or (1 shl pos), n + 1, isMe, best)
                cnt[li]++
            }
        }
        return best
    }

    /** Sıra bende (seq[0] = true) iken tüm hamleleri dener; rootMoves dolar. */
    fun solveRoot(mask: Int): Int {
        rootMoves.clear()
        return search(0, mask, 0, 0, 0, true, Int.MIN_VALUE)
    }

    /** En iyi hamle: önce değer, eşitse anlık puan, eşitse çok harf. */
    fun bestRoot(): RootMove? {
        var best: RootMove? = null
        for (m in rootMoves) {
            val b = best
            if (b == null || m.value > b.value ||
                (m.value == b.value && (m.gain > b.gain || (m.gain == b.gain && m.n > b.n)))
            ) best = m
        }
        return best
    }

    fun valueOf(taken: Int): Int? {
        for (m in rootMoves) if (m.taken == taken) return m.value
        return null
    }
}

private class Ev(
    val total: Double,
    val risk: Double,
    val letterPts: Double = 0.0,
    val finishBonus: Double = 0.0,
    val rackBonus: Double = 0.0,
    val riskBefore: Double = 0.0,
    val riskAfter: Double = 0.0,
    val finishedSlots: List<String> = emptyList()
)

/**
 * Strateji:
 *  - SON 4 TUR: tüm hücrelerin harfi güvenle biliniyorsa kesin (minimax) hesap.
 *  - NORMAL FAZ: beklenen puan + rakibin kelime tamamlama riski (torbadaki harflerden
 *    hipergeometrik tahminle) + skora göre risk ayarı + harf değiştirme / pas kararı.
 *  - Oynanmayan her harf için NEDEN açıklanır (bilgi eksik mi, stratejik mi).
 */
class Planner(
    private val st: GameState,
    private val cfg: PlannerConfig = PlannerConfig(),
    private val isDictWord: ((String) -> Boolean)? = null,
    private val hasDictMatch: ((String) -> Boolean)? = null
) {
    private val inf = Inference(st)
    private val empties: List<CellPos> = st.emptyCells()
    private val baseRefined: Map<WordSlot, List<Candidate>> = inf.refine(st.known, logDetails = true)
    private val baseDist: MutableMap<CellPos, Map<Char, Double>> = HashMap(empties.associateWith { inf.cellDist(it, baseRefined, logConflict = true) })
    private val rackInferred = HashMap<CellPos, Char>()
    private val guess = HashMap<CellPos, Char>()
    private val guessP = HashMap<CellPos, Double>()
    private val dictMatchCache = HashMap<String, Boolean>()

    init {
        for (c in empties) {
            val d = baseDist[c]
            if (d == null || d.isEmpty()) continue
            var bl = ' '
            var bp = 0.0
            for ((l, p) in d) {
                if (p > bp) { bp = p; bl = l }
            }
            if (bp >= 0.6) { guess[c] = bl; guessP[c] = bp }
        }
        logInference()
    }

    private var lastRiskInfo = ""
    private var lastRiskSlots = ""
    private var lastDictReject = ""

    private fun logInference() {
        try {
            val sb = StringBuilder()
            sb.append("PLANNER çıkarım: boş hücre=${empties.size}, bilinen harf=${st.known.size}, kesin tahmin (>=%60)=${guess.size}\n")
            for (c in empties) {
                val d = baseDist[c]
                val txt = if (d == null || d.isEmpty()) "BİLGİ YOK"
                else d.entries.sortedByDescending { it.value }.take(4).joinToString(" ") { "${it.key}:${(it.value * 100).toInt()}%" }
                sb.append("  hücre ${cellLabel(c)} → $txt").append(if (guess.containsKey(c)) "  [tahmin ${guess[c]}]" else "").append("\n")
            }
            sb.append("yuva budama (aday sayısı: çözücüden → tahtayla budanmış):\n")
            for (s in st.board.slots) {
                if (st.emptyIn(s) == 0) continue
                val raw = st.cands[s]?.size ?: 0
                val ref = baseRefined[s]?.size ?: 0
                sb.append("  ${slotLabel(s)} boş=${st.emptyIn(s)} aday=$raw → $ref")
                if (raw > 0 && ref == 0) {
                    val pat = s.cells.map { st.known[it] ?: '?' }.joinToString("")
                    val orig = st.cands[s].orEmpty().take(4).joinToString(",") { it.word }
                    sb.append("  !!! TAHTAYLA ÇELİŞİYOR (desen=$pat adaylar=$orig)")
                }
                sb.append("\n")
            }
            GameLog.i("Planner", sb.toString())
        } catch (ex: Throwable) {
            GameLog.e("Planner", "çıkarım logu hatası", ex)
        }
    }

    // ------------------------------------------------------------------ yardımcılar

    private fun slotLabel(s: WordSlot): String {
        val arrow = if (s.dir == Dir.ACROSS) "→" else "↓"
        return "(${s.clueCell.r + 1},${s.clueCell.c + 1})$arrow${s.length}"
    }

    private fun cellLabel(c: CellPos): String = "(${c.r + 1},${c.c + 1})"

    /**
     * [board] üzerine [cell]→[letter] koyulduğunda etkilenen tüm yuvaların sözlükle uyumlu
     * kaldığını doğrular:
     *  - yuva tamamlanıyorsa: 3+ harflilerde sözlükte olmalı; 1-2 harflilerde sözlükte veya adaylarda olmalı,
     *  - yuva 3+ harfli ve kısmi kalıyorsa: sözlükte bu desene uyan en az bir kelime bulunmalı.
     */
    private fun fitsDict(cell: CellPos, letter: Char, board: Map<CellPos, Char>): Boolean {
        lastDictReject = ""
        val checkWord = isDictWord
        val checkPat = hasDictMatch
        for (slot in st.board.slots) {
            if (cell !in slot.cells) continue
            var complete = true
            val sb = StringBuilder(slot.length)
            for (c in slot.cells) {
                val ch = when {
                    c == cell -> letter
                    c in board -> board[c]!!
                    else -> { complete = false; '?' }
                }
                sb.append(ch)
            }
            val pat = sb.toString()
            val cands = st.cands[slot].orEmpty()
            fun matchesCands(): Boolean = cands.any { cand ->
                val u = cand.word.uppercase(TR)
                u.length == pat.length && pat.indices.all { i ->
                    pat[i] == '?' || boardLetterFits(pat[i], u[i])
                }
            }
            if (complete) {
                if (slot.length < 3) {
                    // 1-2 harfli yuvalarda kısaltma/tek harf/ekler sözlükte olmayabilir:
                    // adayı varsa adayla/sözlükle doğrula, adayı yoksa engelleme.
                    if (cands.isNotEmpty() && !matchesCands() && checkWord?.invoke(pat) != true) {
                        lastDictReject = "${slotLabel(slot)} tam=\"$pat\" (aday/sözlük dışı)"
                        return false
                    }
                } else if (checkWord != null) {
                    if (!checkWord(pat) && !matchesCands()) {
                        lastDictReject = "${slotLabel(slot)} tam=\"$pat\" (sözlükte yok)"
                        return false
                    }
                } else if (cands.isNotEmpty() && !matchesCands()) {
                    lastDictReject = "${slotLabel(slot)} tam=\"$pat\" (aday dışı)"
                    return false
                }
            } else if (slot.length >= 3 && checkPat != null) {
                val ok = dictMatchCache.getOrPut(pat) { checkPat(pat) } || matchesCands()
                if (!ok) {
                    lastDictReject = "${slotLabel(slot)} kısmi=\"$pat\" (eşleşen kelime yok)"
                    return false
                }
            }
        }
        return true
    }

    private fun choose(n: Int, k: Int): Double {
        if (k < 0 || k > n) return 0.0
        val kk = minOf(k, n - k)
        var r = 1.0
        for (i in 1..kk) r = r * (n - kk + i) / i
        return r
    }

    /** Toplam u harften c tanesi "istenen" ise, d çekilişte en az need tanesinin gelme olasılığı. */
    private fun atLeast(u: Int, c: Int, draws: Int, need: Int): Double {
        if (need <= 0) return 1.0
        val d = minOf(draws, u)
        if (c < need || d < need) return 0.0
        val total = choose(u, d)
        if (total <= 0.0) return 0.0
        var s = 0.0
        for (k in need..minOf(c, d)) s += choose(c, k) * choose(u - c, d - k) / total
        return s.coerceIn(0.0, 1.0)
    }

    private fun removeLetters(rack: List<Char>, used: List<Char>): List<Char> {
        val m = rack.toMutableList()
        for (u in used) m.remove(u)
        return m
    }

    /** Görülmemiş (rakipte veya torbada olabilecek) harflerin sayımı. */
    private fun unseenCounts(placed: Set<CellPos>, rackAfter: List<Char>): Map<Char, Int> {
        val m = HashMap<Char, Int>()
        for (c in empties) {
            if (c in placed) continue
            val g = guess[c] ?: continue
            m[g] = (m[g] ?: 0) + 1
        }
        for (l in rackAfter) {
            val v = (m[l] ?: 0) - 1
            if (v > 0) m[l] = v else m.remove(l)
        }
        return m
    }

    /**
     * pop: harflerin çekileceği havuzun büyüklüğü, draws: o havuzdan çekilen harf sayısı.
     * Rakibin her gerekli harfe sahip olma ihtimali hipergeometrik olarak hesaplanır.
     */
    private fun oppCompleteProb(rem: List<CellPos>, unseen: Map<Char, Int>, pop: Int, draws: Int): Double {
        var unknown = 0
        val need = HashMap<Char, Int>()
        for (c in rem) {
            val g = guess[c]
            if (g == null) unknown++ else need[g] = (need[g] ?: 0) + 1
        }
        var p = 1.0
        for ((l, n) in need) p *= atLeast(pop, minOf(unseen[l] ?: 0, pop), draws, n)
        if (unknown > 0) p *= Math.pow(cfg.unknownHold, unknown.toDouble())
        return p * cfg.oppKnows
    }

    /**
     * Hamleden sonra rakibin tamamlayabileceği kelimelerin beklenen puanı.
     *
     * KURAL: rakibe harfler hemen tamamlanmaz, sırası gelince torbadan rastgele verilir.
     * Rakibin sıradaki eli = ELDE TUTTUKLARI (held) + YENİ ÇEKTİKLERİ (fresh).
     *  - Yeni çekilenler gerçekten rastgeledir (torbadan, hipergeometrik).
     *  - Elde tutulanlar rakibin geçen tur OYNAMADIĞI harflerdir; zaten oynanabilecek bir hücreye
     *    ait olsalardı oynardı. Bu yüzden çoğunlukla bizim aradığımız harf değildirler (heldMatch).
     *  - Torba tamamen rakibe geçecekse (fresh >= pool) rakip kalan her harfi görür: kesin bilgi.
     */
    private fun totalRisk(placed: Set<CellPos>, rackAfter: List<Char>, ctx: TurnContext, collectSlots: Boolean = false): Double {
        if (ctx.opponentMovesAfterMe <= 0) {
            lastRiskInfo = "rakibin sonraki hamlesi yok → risk 0"
            if (collectSlots) lastRiskSlots = ""
            return 0.0
        }
        val uRaw = empties.size - placed.size - rackAfter.size
        if (uRaw <= 0) {
            lastRiskInfo = "kalan görülmemiş harf yok → risk 0"
            if (collectSlots) lastRiskSlots = ""
            return 0.0
        }
        val unseen = unseenCounts(placed, rackAfter)
        val u = uRaw
        val cap = maxOf(1, ctx.oppRackSize)
        val held = minOf(ctx.oppHeld.coerceIn(0, cap), u)
        val pool = u - held
        val fresh = minOf(cap - held, pool)
        val total = held + fresh
        val absorbed = fresh >= pool
        val w = if (absorbed) 1.0 else maxOf(cfg.heldMatch, held.toDouble() / u)
        lastRiskInfo = "u=$u elde=$held torba=$pool yeniÇekilecek=$fresh toplamEl=$total torbaTamamenRakipte=$absorbed w=${GameLog.f(w)} görülmeyen=$unseen"
        var risk = 0.0
        val slotRisks = if (collectSlots) ArrayList<Pair<String, Double>>() else null
        for (slot in st.board.slots) {
            val rem = ArrayList<CellPos>()
            for (c in slot.cells) if (!st.isFilled(c) && c !in placed) rem.add(c)
            if (rem.isEmpty() || rem.size > total) continue
            val pRand = oppCompleteProb(rem, unseen, u, total)
            val pFresh = if (rem.size <= fresh && pool > 0) oppCompleteProb(rem, unseen, pool, fresh) else 0.0
            // Rakip kelimeyi bitirirse koyduğu her harf +1 yerine +2 alır: fazladan kazancı = kalan hücre sayısı.
            val sr = rem.size * (FINISH_LETTER_POINTS - 1) * (w * pRand + (1.0 - w) * pFresh)
            risk += sr
            if (slotRisks != null && sr >= 0.01) {
                slotRisks.add("${slotLabel(slot)}(kalan=${rem.size},pRand=${(pRand * 100).toInt()}%,pYeni=${(pFresh * 100).toInt()}%)=${GameLog.f(sr)}" to sr)
            }
        }
        if (slotRisks != null) {
            lastRiskSlots = slotRisks.sortedByDescending { it.second }.take(6).joinToString(" ") { it.first }
        }
        return risk
    }

    /** Öndeysen savunmacı, gerideysen cesur ol. */
    private fun riskMul(ctx: TurnContext): Double {
        val lead = ctx.myScore - ctx.oppScore
        return (1.0 + lead / 40.0).coerceIn(0.75, 1.35)
    }

    private fun evalFull(pl: List<Placement>, rack: List<Char>, ctx: TurnContext, collectRiskSlots: Boolean = false): Ev {
        var letterPts = 0.0
        var prefixJoint = 1.0
        for (x in pl) {
            val marg = baseDist[x.cell]?.get(x.letter) ?: 0.0
            val effP = minOf(x.p, maxOf(marg, prefixJoint * x.p))
            letterPts += 2 * effP - 1
            prefixJoint *= x.p
        }
        var finishBonus = 0.0
        val finishedSlots = ArrayList<String>()
        val cells = HashMap<CellPos, Placement>()
        for (x in pl) cells[x.cell] = x
        // Bir kelimeyi bitiren hamlede o kelimedeki harflerin her biri +1 yerine +2 (fazladan +1).
        // Birden fazla kelimeyi bitiren harf her kelime için ayrı sayılır; kelimedeki TÜM harfler doğru olmalı (prod).
        for (slot in st.board.slots) {
            val before = st.emptyIn(slot)
            if (before == 0) continue
            var mineCount = 0
            var prod = 1.0
            for (c in slot.cells) {
                val x = cells[c]
                if (x != null) { mineCount++; prod *= x.p }
            }
            if (mineCount > 0 && mineCount == before) {
                finishBonus += (FINISH_LETTER_POINTS - 1) * mineCount * prod
                finishedSlots.add("${slotLabel(slot)}(+${mineCount}h,%${(prod * 100).toInt()})")
            }
        }
        var rackBonus = 0.0
        if (pl.size >= 5) {
            var all = 1.0
            for (x in pl) all *= x.p
            rackBonus = (if (pl.size >= 6) cfg.bonus6 else cfg.bonus5) * all
        }
        var ev = letterPts + finishBonus + rackBonus
        val placed: Set<CellPos> = cells.keys
        val rackAfter = removeLetters(rack, pl.map { it.letter })
        val riskAfter = totalRisk(placed, rackAfter, ctx, collectSlots = collectRiskSlots)
        val riskBefore = totalRisk(emptySet<CellPos>(), rack, ctx)
        val risk = riskMul(ctx) * (riskAfter - riskBefore)
        ev -= risk
        // Son 4 ele önde girmek önemli.
        if (!ctx.endgame && pl.isNotEmpty()) {
            val e0 = empties.size
            if (e0 >= ENDGAME_EMPTY_LIMIT && e0 - pl.size < ENDGAME_EMPTY_LIMIT) {
                val leadAfter = ctx.myScore - ctx.oppScore + ev
                if (leadAfter > 0) ev += cfg.leadEntryBonus else if (leadAfter < 0) ev -= cfg.leadEntryBonus
            }
        }
        return Ev(ev, risk, letterPts, finishBonus, rackBonus, riskBefore, riskAfter, finishedSlots)
    }

    /** Torbadan gelecek taze bir harfin ortalama faydası (harf değiştirme kararı için). */
    private fun freshValue(rack: List<Char>): Double {
        val unseen = unseenCounts(emptySet<CellPos>(), rack)
        val tot = unseen.values.sum()
        if (tot <= 0) return 0.0
        var v = 0.0
        for ((l, n) in unseen) {
            var mp = 0.0
            for (c in empties) {
                val p = baseDist[c]?.get(l) ?: 0.0
                if (p > mp) mp = p
            }
            v += (n.toDouble() / tot) * maxOf(0.0, 2 * mp - 1)
        }
        return v
    }

    // ------------------------------------------------------------------ ana giriş

    /**
     * Tahtada tek bir bilgisiz hücre varsa ve raftaki bir harf diğer boş hücrelerin hepsinde
     * olabilecek sayıdan daha fazlaysa, o harf kesinlikle bu tek bilgisiz hücreye aittir.
     */
    private fun inferSingleUnknownFromRack(rack: List<Char>, ctx: TurnContext) {
        // Torba ve rakip eli boşsa ve tahtadaki boş hücre sayısı raftaki harf sayısına eşitse,
        // kalan tüm boş hücrelerin harfleri kesinlikle raftaki harflerden oluşur.
        if (ctx.poolSize == 0 && ctx.oppHeld == 0 && empties.isNotEmpty() && empties.size == rack.size) {
            val remRack = HashMap<Char, Int>()
            for (l in rack) remRack[l] = (remRack[l] ?: 0) + 1
            val locked = HashSet<CellPos>()
            var progress = true
            while (progress) {
                progress = false
                for (c in empties) {
                    if (c in locked) continue
                    val d = baseDist[c] ?: continue
                    val best = d.maxByOrNull { it.value } ?: continue
                    if (best.value >= 0.99 && (remRack[best.key] ?: 0) > 0) {
                        locked.add(c)
                        remRack[best.key] = remRack[best.key]!! - 1
                        if (remRack[best.key] == 0) remRack.remove(best.key)
                        progress = true
                    }
                }
                val unlocked = empties.filter { it !in locked }
                if (unlocked.isEmpty() || remRack.isEmpty()) break
                for (c in unlocked) {
                    val d = baseDist[c]
                    if (!d.isNullOrEmpty()) {
                        val filtered = d.filterKeys { it in remRack }
                        if (filtered.size == 1) {
                            val l = filtered.keys.first()
                            if (fitsDict(c, l, st.known)) {
                                rackInferred[c] = l
                                baseDist[c] = mapOf(l to 1.0)
                                guess[c] = l
                                guessP[c] = 1.0
                                locked.add(c)
                                remRack[l] = remRack[l]!! - 1
                                if (remRack[l] == 0) remRack.remove(l)
                                GameLog.i("Planner", "raf elemesi (son el): ${cellLabel(c)} → $l (torba=0, rakipEli=0)")
                                progress = true
                                break
                            }
                        } else if (filtered.isNotEmpty() && filtered.size < d.size) {
                            val sum = filtered.values.sum()
                            if (sum > 0.0) {
                                baseDist[c] = filtered.mapValues { it.value / sum }
                                val best = baseDist[c]!!.maxByOrNull { it.value }!!
                                if (best.value >= 0.6) { guess[c] = best.key; guessP[c] = best.value }
                            }
                        }
                    }
                }
                if (progress) continue
                if (unlocked.size == 1 && remRack.size == 1) {
                    val uCell = unlocked[0]
                    val l = remRack.keys.first()
                    if (fitsDict(uCell, l, st.known) && (guessP[uCell] ?: 0.0) < 1.0) {
                        rackInferred[uCell] = l
                        baseDist[uCell] = mapOf(l to 1.0)
                        guess[uCell] = l
                        guessP[uCell] = 1.0
                        GameLog.i("Planner", "raf elemesi (son hücre): ${cellLabel(uCell)} → $l (torba=0, rakipEli=0)")
                    }
                    break
                }
            }
            if (locked.size == empties.size) return
        }
        val unknown = empties.filter { baseDist[it].isNullOrEmpty() }
        if (unknown.size != 1) return
        val uCell = unknown[0]
        val rackCounts = HashMap<Char, Int>()
        for (l in rack) rackCounts[l] = (rackCounts[l] ?: 0) + 1
        val forced = ArrayList<Pair<Char, Int>>()
        for ((l, cnt) in rackCounts) {
            val possibleElsewhere = empties.count { c -> c != uCell && (baseDist[c]?.get(l) ?: 0.0) > 0.0 }
            if (cnt > possibleElsewhere && fitsDict(uCell, l, st.known)) {
                forced.add(l to possibleElsewhere)
            }
        }
        if (forced.size == 1) {
            val (l, possibleElsewhere) = forced[0]
            rackInferred[uCell] = l
            baseDist[uCell] = mapOf(l to 1.0)
            guess[uCell] = l
            guessP[uCell] = 1.0
            GameLog.i("Planner", "raf elemesi (güvercin yuvası): tek bilgisiz hücre ${cellLabel(uCell)} → $l (rafta ${rackCounts[l]} adet, diğer hücrelerde en fazla $possibleElsewhere)")
        }
    }

    fun plan(rack: List<Char>, ctx: TurnContext): Plan {
        val r = rack.map { it.uppercaseChar() }
        inferSingleUnknownFromRack(r, ctx)
        GameLog.i("Planner", "plan() raf=${r.joinToString("")} endgame=${ctx.endgame} sıraUzunluğu=${ctx.seq.size} boşHücre=${empties.size} skor=${ctx.myScore}-${ctx.oppScore} torba=${ctx.poolSize} rakipElinde=${ctx.oppHeld}")
        if (ctx.endgame && ctx.seq.isNotEmpty()) {
            val ep = planEndgame(r, ctx)
            if (ep != null) return ep
            GameLog.i("Planner", "Son4 kesin hesap sonuç vermedi → sezgisel plana geçiliyor")
        }
        return planHeuristic(r, ctx)
    }

    // ------------------------------------------------------------------ SON 4: kesin hesap

    /** Torba, rakibin bir sonraki çekilişinde boşalmıyorsa kesin (tam bilgili) hesap geçerli değildir. */
    private fun poolBlocksExact(ctx: TurnContext): Boolean =
        ctx.poolSize > maxOf(0, ctx.oppRackSize - ctx.oppHeld)

    private fun endNull(msg: String): Plan? {
        GameLog.i("Planner", "SON4 kesin hesap YAPILAMADI: $msg")
        return null
    }

    private fun planEndgame(rack: List<Char>, ctx: TurnContext): Plan? {
        val e = empties.size
        if (e == 0 || e > 14 || rack.isEmpty() || !ctx.seq[0])
            return endNull("boş hücre=$e (1..14 olmalı), raf boş mu=${rack.isEmpty()}, sıra bende mi=${ctx.seq[0]}")
        // Kesin hesap için torba rakibin sıradaki çekilişinde tamamen boşalmalı (rakip kalan her harfi görür).
        if (poolBlocksExact(ctx))
            return endNull("torba boşalmıyor: torba=${ctx.poolSize} > rakibin çekeceği=${maxOf(0, ctx.oppRackSize - ctx.oppHeld)}")

        val letterOf = CharArray(e)
        for (i in 0 until e) {
            val c = empties[i]
            val g = guess[c] ?: return endNull("hücre ${cellLabel(c)} harfi belirsiz (tahmin yok)")
            if ((guessP[c] ?: 0.0) < 0.75)
                return endNull("hücre ${cellLabel(c)} tahmini %${((guessP[c] ?: 0.0) * 100).toInt()} < %75")
            letterOf[i] = g
        }
        val fullGuess = HashMap<CellPos, Char>(st.known)
        for (i in 0 until e) fullGuess[empties[i]] = letterOf[i]
        for (i in 0 until e) {
            if (!fitsDict(empties[i], letterOf[i], fullGuess))
                return endNull("hücre ${cellLabel(empties[i])} tahmini (${letterOf[i]}) sözlükle uyumsuz")
        }
        // Rafım, boş hücrelerin harfleriyle tutarlı olmalı (rakibin harfleri = kalanlar).
        val need = HashMap<Char, Int>()
        for (ch in letterOf) need[ch] = (need[ch] ?: 0) + 1
        val have = HashMap<Char, Int>()
        for (ch in rack) have[ch] = (have[ch] ?: 0) + 1
        for ((ch, n) in have) if (n > (need[ch] ?: 0)) {
            return endNull("rafımdaki '$ch' harfi ($n adet) boş hücrelerin harf tahminleriyle tutarsız (beklenen: ${need[ch] ?: 0})")
        }

        val cellIdx = HashMap<CellPos, Int>()
        for (i in 0 until e) cellIdx[empties[i]] = i
        val sm = ArrayList<Int>()
        val sl = ArrayList<Int>()
        for (slot in st.board.slots) {
            var m = 0
            for (c in slot.cells) {
                val i = cellIdx[c]
                if (i != null) m = m or (1 shl i)
            }
            if (m != 0) { sm.add(m); sl.add(slot.length) }
        }

        val solver = EndgameSolver(
            letterOf, sm.toIntArray(), sl.toIntArray(), ctx.seq.toBooleanArray(),
            rack, cfg.bonus5, cfg.bonus6
        )
        solver.solveRoot((1 shl e) - 1)
        val best = solver.bestRoot() ?: return endNull("kök hamle bulunamadı")
        val diffNow = ctx.myScore - ctx.oppScore
        val finalDiff = diffNow + best.value
        GameLog.i("Planner", "SON4 kesin hesap: boş=$e raf=${rack.joinToString("")} rakipEl=${solver.oppSummary().ifEmpty { "-" }} sıra=${ctx.seq.joinToString("") { if (it) "B" else "R" }} aktifYuva=${sm.size} kökHamle=${solver.rootMoves.size} beklenenSonFark=$finalDiff\n            hücre harfleri: ${(0 until e).joinToString(" ") { "${cellLabel(empties[it])}=${letterOf[it]}" }}\n" +
            solver.rootMoves.sortedByDescending { it.value }.take(8).joinToString("\n") { m ->
                "  değer=${m.value} anlıkPuan=${m.gain} harf=${m.n} hamle=" +
                    (0 until e).filter { ((m.taken shr it) and 1) == 1 }.joinToString(" ") { i -> "${letterOf[i]}→${cellLabel(empties[i])}" }
            } + "\n  EN İYİ: değer=${best.value} anlıkPuan=${best.gain} harf=${best.n}")

        val placements = ArrayList<Placement>()
        for (i in 0 until e) {
            if (((best.taken shr i) and 1) == 1) placements.add(Placement(letterOf[i], empties[i], 1.0))
        }

        // Oynanmayan harflerin nedeni: koysaydım sonuç ne olurdu?
        val usedBy = HashMap<Char, Int>()
        for (pl in placements) usedBy[pl.letter] = (usedBy[pl.letter] ?: 0) + 1
        val held = ArrayList<HeldLetter>()
        for ((ch, n) in have) {
            val left = n - (usedBy[ch] ?: 0)
            if (left <= 0) continue
            var alt = Int.MIN_VALUE
            var altCell = -1
            for (i in 0 until e) {
                if (letterOf[i] != ch) continue
                if (((best.taken shr i) and 1) == 1) continue
                val v = solver.valueOf(best.taken or (1 shl i)) ?: continue
                if (v > alt) { alt = v; altCell = i }
            }
            val reason: String
            if (altCell < 0) {
                reason = "SAKLA: koyabileceği boş hücre kalmadı"
            } else {
                val d = best.value - alt
                val rc = cellLabel(empties[altCell])
                reason = if (d > 0) "STRATEJİK SAKLA: ${rc} hücresine koyarsan son fark $d puan düşer"
                else "SAKLA: ${rc} hücresine koysan da fark değişmez, saklamak daha güvenli"
            }
            for (k in 0 until left) held.add(HeldLetter(ch, reason))
        }

        val lines = ArrayList<String>()
        lines.add("SON4 KESİN HESAP (${ctx.seq.size} tur, rakip her şeyi bilse bile):")
        val sign = if (finalDiff > 0) "+" else ""
        val verdict = if (finalDiff > 0) "KAZANIRSIN" else if (finalDiff < 0) "GERİDE KALIRSIN" else "BERABERE"
        lines.add("  Beklenen son fark: $sign$finalDiff → $verdict")
        if (placements.isEmpty()) lines.add("  Bu tur PAS en iyisi (rakibi harf oynamaya zorla).")
        for (h in held) lines.add("  ${h.letter}: ${h.reason}")

        val endPlan = Plan(placements, best.value.toDouble(), placements.isEmpty(), emptyList(), held, emptyList(), lines, HashMap(guess))
        GameLog.i("Planner", "SON4 planı: $endPlan\n" + lines.joinToString("\n"))
        return endPlan
    }

    // ------------------------------------------------------------------ NORMAL FAZ (ve belirsiz son4)

    private fun planHeuristic(rack: List<Char>, ctx: TurnContext): Plan {
        // 1) Açgözlü zincir: her adımda beklenen değeri (tamamlama bonusu - rakip riski dahil) en çok
        //    artıran (harf, hücre); sözlükte olmayan kelime oluşturan hamleler elenir.
        val base = HashMap<CellPos, Char>(st.known)
        val assumed = HashMap<CellPos, Char>()
        val left = rack.toMutableList()
        val chosen = ArrayList<Placement>()
        val stepLogs = ArrayList<String>()
        val dictRejects = LinkedHashMap<String, String>()
        var stopReason = "raf bitti"
        while (left.isNotEmpty() && chosen.size < 6) {
            val boardNow = base + assumed
            val refined = inf.refine(boardNow)
            val curEv = if (chosen.isEmpty()) 0.0 else evalFull(chosen, rack, ctx).total
            var bestBundle: List<Placement>? = null
            var bestStepEvObj: Ev? = null
            var bestRate = Double.NEGATIVE_INFINITY
            var bestStepEv = Double.NEGATIVE_INFINITY
            var bestFinishes = false
            var bestMinP = 0.0
            var anyAboveMinP = false

            fun consider(bundle: List<Placement>, finishes: Boolean) {
                val evObj = evalFull(chosen + bundle, rack, ctx)
                val stepEv = evObj.total
                val rate = (stepEv - curEv) / bundle.size
                val minP = bundle.minOf { it.p }
                if (bestBundle == null ||
                    rate > bestRate + 1e-6 ||
                    (kotlin.math.abs(rate - bestRate) <= 1e-6 &&
                        (stepEv > bestStepEv + 1e-6 ||
                            (kotlin.math.abs(stepEv - bestStepEv) <= 1e-6 &&
                                (minP > bestMinP + 1e-6 || (kotlin.math.abs(minP - bestMinP) <= 1e-6 && finishes && !bestFinishes)))))
                ) {
                    bestBundle = bundle
                    bestStepEvObj = evObj
                    bestRate = rate
                    bestStepEv = stepEv
                    bestFinishes = finishes
                    bestMinP = minP
                }
            }

            // Tek harfli adaylar
            for (cell in empties) {
                if (cell in assumed) continue
                val d = rackInferred[cell]?.let { mapOf(it to 1.0) } ?: inf.cellDist(cell, refined)
                val finishes = st.board.slots.any { slot ->
                    cell in slot.cells && slot.cells.count { it !in base && it !in assumed && it != cell } == 0
                }
                for (l in left.distinct()) {
                    val p = d[l] ?: 0.0
                    if (p <= 0.05) continue
                    anyAboveMinP = true
                    if (!fitsDict(cell, l, boardNow)) {
                        if (p >= 0.15) {
                            val rk = "${l}→${cellLabel(cell)}"
                            if (rk !in dictRejects && dictRejects.size < 12) {
                                dictRejects[rk] = "%${(p * 100).toInt()} [$lastDictReject]"
                            }
                        }
                        continue
                    }
                    consider(listOf(Placement(l, cell, p)), finishes)
                }
            }

            // Çok harfli kelime tamamlama paketleri (2..min(3, kalan): tek tek bakıldığında ara risk
            // yüzünden elenen ama birlikte kelime bitiren çiftler/üçlüler, örn. ABİYE için İ+Y)
            val maxBundle = minOf(3, 6 - chosen.size, left.size)
            if (maxBundle >= 2) {
                for (slot in st.board.slots) {
                    val rem = slot.cells.filter { it !in base && it !in assumed }
                    if (rem.size !in 2..maxBundle) continue
                    val avail = left.toMutableList()
                    val tempBoard = HashMap(boardNow)
                    val bundle = ArrayList<Placement>(rem.size)
                    var ok = true
                    for (c in rem) {
                        val d = rackInferred[c]?.let { mapOf(it to 1.0) } ?: inf.cellDist(c, refined)
                        val pick = avail.distinct()
                            .map { it to (d[it] ?: 0.0) }
                            .filter { it.second > 0.05 }
                            .maxByOrNull { it.second }
                        if (pick == null || !fitsDict(c, pick.first, tempBoard)) {
                            ok = false; break
                        }
                        bundle.add(Placement(pick.first, c, pick.second))
                        tempBoard[c] = pick.first
                        avail.remove(pick.first)
                    }
                    if (ok && bundle.size == rem.size) {
                        anyAboveMinP = true
                        consider(bundle, finishes = true)
                    }
                }
            }

            val bList = bestBundle
            if (bList == null) {
                stopReason = if (!anyAboveMinP) "p>0.05 aday kalmadı" else "uygun adayların tümü sözlükle elendi"
                break
            }
            val eo = bestStepEvObj!!
            for (b in bList) {
                chosen.add(b)
                assumed[b.cell] = b.letter
                left.remove(b.letter)
            }
            val tag = if (bList.size > 1) "[paket:${bList.joinToString("+") { "${it.letter}→${cellLabel(it.cell)}" }}]"
            else "${bList[0].letter}→${cellLabel(bList[0].cell)}"
            stepLogs.add("#${chosen.size}:$tag(%${(bList.minOf { it.p } * 100).toInt()},EV=${GameLog.f(eo.total)},harf=${GameLog.f(eo.letterPts)},bitir=${GameLog.f(eo.finishBonus)},risk=${GameLog.f(eo.risk)})")
        }
        if (left.isEmpty()) stopReason = "raftaki tüm harfler yerleştirildi"
        else if (chosen.size >= 6) stopReason = "6 harf sınırına ulaşıldı"

        // Sıralı koşullu olasılıkları baştan (veya startIdx'ten) yeniden hesapla;
        // yerel iyileştirme ve alt küme değerlendirmesinde döngüsel koşullamayı önler.
        fun recomputeChainProbs(seq: List<Placement>, startIdx: Int = 0): List<Placement> {
            val acc = HashMap<CellPos, Char>(base)
            val out = ArrayList<Placement>(seq.size)
            for (kIdx in 0 until startIdx) {
                val pl = seq[kIdx]
                out.add(pl)
                acc[pl.cell] = pl.letter
            }
            for (kIdx in startIdx until seq.size) {
                val pl = seq[kIdx]
                val ref = inf.refine(acc)
                val d = rackInferred[pl.cell]?.let { mapOf(it to 1.0) } ?: inf.cellDist(pl.cell, ref)
                val p = d[pl.letter] ?: 0.0
                out.add(Placement(pl.letter, pl.cell, p))
                acc[pl.cell] = pl.letter
            }
            return out
        }

        // 1b) Yerel iyileştirme (1-opt): yerleştirilmiş bir harfi başka bir geçerli boş hücreye
        //     taşımak toplam EV'yi artırıyorsa (ör. mevcut başka bir harfle kelime tamamlamak), uygula.
        if (chosen.size >= 2) {
            for (iter in 0 until 3) {
                var curEv = evalFull(chosen, rack, ctx).total
                var improved = false
                for (i in chosen.indices) {
                    val old = chosen[i]
                    val others = HashMap<CellPos, Char>(base)
                    for (j in chosen.indices) if (j != i) others[chosen[j].cell] = chosen[j].letter
                    val prefixBoard = HashMap<CellPos, Char>(base)
                    for (j in 0 until i) prefixBoard[chosen[j].cell] = chosen[j].letter
                    val refPrefix = inf.refine(prefixBoard)
                    var bestNewChain: List<Placement>? = null
                    var bestNewEv = curEv
                    for (altCell in empties) {
                        if (altCell == old.cell || altCell in others) continue
                        val d = rackInferred[altCell]?.let { mapOf(it to 1.0) } ?: inf.cellDist(altCell, refPrefix)
                        val p = d[old.letter] ?: 0.0
                        if (p <= 0.05) continue
                        if (!fitsDict(altCell, old.letter, others)) continue
                        val rawTrial = chosen.toMutableList().also { it[i] = Placement(old.letter, altCell, p) }
                        val trial = recomputeChainProbs(rawTrial, i + 1)
                        if (trial.any { it.p <= 0.05 }) continue
                        val ev = evalFull(trial, rack, ctx).total
                        if (ev > bestNewEv + 1e-6) {
                            bestNewEv = ev
                            bestNewChain = trial
                        }
                    }
                    if (bestNewChain != null) {
                        GameLog.i("Planner", "yerel iyileştirme: ${old.letter} ${cellLabel(old.cell)} → ${cellLabel(bestNewChain[i].cell)} (EV ${GameLog.f(curEv)} → ${GameLog.f(bestNewEv)})")
                        chosen.clear()
                        chosen.addAll(bestNewChain)
                        curEv = bestNewEv
                        improved = true
                    }
                }
                if (!improved) break
            }
        }

        GameLog.i("Planner", "açgözlü zincir: " +
            (if (chosen.isEmpty()) "BOŞ ($stopReason)" else chosen.joinToString("  ") { "${it.letter}→${cellLabel(it.cell)} %${(it.p * 100).toInt()}" } + " | bitiş=$stopReason") +
            (if (stepLogs.isNotEmpty()) "\n  adımlar: " + stepLogs.joinToString(" ; ") else "") +
            (if (dictRejects.isNotEmpty()) "\n  sözlükle elenen adaylar (p>=%15): " + dictRejects.entries.joinToString(" | ") { "${it.key} ${it.value}" } else ""))
        val riskNow = totalRisk(emptySet<CellPos>(), rack, ctx, collectSlots = true)
        GameLog.i("Planner", "rakip tamamlama riski şu an=${GameLog.f(riskNow)} riskÇarpanı=${GameLog.f(riskMul(ctx))} | $lastRiskInfo" +
            (if (lastRiskSlots.isNotEmpty()) "\n  riskli yuvalar(önce): $lastRiskSlots" else ""))
        // 2) Tahtada 12 ve daha az boşluk kaldığında zincirin TÜM alt kümelerini değerlendir (harf saklama);
        //    aksi halde tüm zinciri oyna.
        val k = chosen.size
        var bestSub: List<Placement> = emptyList()
        var bestEv = 0.0
        val evals = ArrayList<Pair<String, Ev>>()
        fun evalSubset(mask: Int) {
            val rawSub = ArrayList<Placement>()
            for (i in 0 until k) if (((mask shr i) and 1) == 1) rawSub.add(chosen[i])
            val isPrefix = mask == ((1 shl rawSub.size) - 1)
            val sub = if (isPrefix) rawSub else recomputeChainProbs(rawSub)
            if (!isPrefix && sub.any { it.p <= 0.05 }) return
            val ev = evalFull(sub, rack, ctx)
            evals.add(sub.joinToString(" ") { "${it.letter}→${cellLabel(it.cell)}" } to ev)
            if (ev.total > bestEv) { bestEv = ev.total; bestSub = sub }
        }
        if (empties.size <= ENDGAME_EMPTY_LIMIT) {
            for (m in 1 until (1 shl k)) evalSubset(m)
        } else if (chosen.isNotEmpty()) {
            // Normal fazda kesin/güçlü harfleri (koşulsuz p >= minUsefulP) oyna; düşük ihtimalli eklemeler
            // beklenen değeri düşürüyorsa elenir (ör. %29 tahmin).
            var reqMask = 0
            for (i in 0 until k) {
                val marg = baseDist[chosen[i].cell]?.get(chosen[i].letter) ?: 0.0
                if (marg >= cfg.minUsefulP) reqMask = reqMask or (1 shl i)
            }
            if (reqMask != 0) bestEv = Double.NEGATIVE_INFINITY
            for (m in 1 until (1 shl k)) {
                if ((m and reqMask) != reqMask) continue
                evalSubset(m)
            }
        }

        val chosenRiskAfter = if (bestSub.isNotEmpty()) {
            evalFull(bestSub, rack, ctx, collectRiskSlots = true)
            lastRiskSlots
        } else ""
        GameLog.i("Planner", "alt küme değerlendirmesi (${evals.size} alt küme; EV = harf + bitir + bonus - netRisk; hiç oynamamak EV=0):\n" +
            evals.sortedByDescending { it.second.total }.take(8).joinToString("\n") { (lbl, ev) ->
                "  [$lbl] EV=${GameLog.f(ev.total)} (harf=${GameLog.f(ev.letterPts)} bitir=${GameLog.f(ev.finishBonus)}" +
                    (if (ev.rackBonus > 0) " 6h=${GameLog.f(ev.rackBonus)}" else "") +
                    " netRisk=${GameLog.f(ev.risk)} [${GameLog.f(ev.riskBefore)}→${GameLog.f(ev.riskAfter)}]" +
                    (if (ev.finishedSlots.isNotEmpty()) " biten=${ev.finishedSlots.joinToString(",")}" else "") + ")"
            } +
            "\n  SEÇİLEN: EV=${GameLog.f(bestEv)} " + (if (bestSub.isEmpty()) "HİÇBİRİ (pas/değiştir)" else bestSub.joinToString(" ") { "${it.letter}→${cellLabel(it.cell)}" }) +
            (if (chosenRiskAfter.isNotEmpty()) "\n  riskli yuvalar(sonra): $chosenRiskAfter" else ""))
        // 3) Bilgi durumu
        val unknownCells = empties.filter { baseDist[it].isNullOrEmpty() }
        val unknownSlots = st.board.slots.filter { st.emptyIn(it) > 0 && st.cands[it].isNullOrEmpty() }
        val conflictSlots = st.board.slots.filter {
            st.emptyIn(it) > 0 && !st.cands[it].isNullOrEmpty() && baseRefined[it].isNullOrEmpty()
        }

        GameLog.i("Planner", "bilgi durumu: bilgisiz hücre=${unknownCells.size} [${unknownCells.joinToString(" ") { cellLabel(it) }}] kelimesiz yuva=${unknownSlots.size} [${unknownSlots.joinToString(" ") { slotLabel(it) }}] çelişen yuva=${conflictSlots.size} [${conflictSlots.joinToString(" ") { slotLabel(it) }}]")
        // 4) Her rafta harf için en iyi hücre ihtimali
        val bestP = HashMap<Char, Double>()
        val bestCell = HashMap<Char, CellPos>()
        for (l in rack.distinct()) {
            for (c in empties) {
                val p = baseDist[c]?.get(l) ?: 0.0
                if (p > (bestP[l] ?: 0.0)) { bestP[l] = p; bestCell[l] = c }
            }
        }

        GameLog.i("Planner", "rafta harf başına en iyi hücre: " + rack.distinct().joinToString("  ") { l -> "$l→${bestCell[l]?.let { c -> cellLabel(c) } ?: "-"} %${((bestP[l] ?: 0.0) * 100).toInt()}" })
        // 5) Harf değiştirme: ölü harfler çoksa ve oyun bu turdan az değer veriyorsa.
        val usedForSwap = bestSub.map { it.letter }.toMutableList()
        val dead = ArrayList<Char>()
        for (l in rack) {
            if (usedForSwap.remove(l)) continue
            if ((bestP[l] ?: 0.0) < 0.2) dead.add(l)
        }
        GameLog.d("Planner", "harf değiştirme kontrolü: endgame=${ctx.endgame} torba=${ctx.poolSize}(>=2) bilgisizHücre=${unknownCells.size}(<=${cfg.maxUnknownForSwap}) ölüHarfler(${dead.size})=${dead.joinToString("")}")
        var swap: List<Char> = emptyList()
        if (!ctx.endgame && ctx.poolSize >= 2 && unknownCells.size <= cfg.maxUnknownForSwap && dead.size >= 2) {
            val fv = freshValue(rack)
            val gain = dead.size * fv * 0.7
            GameLog.i("Planner", "ölü harfler (en iyi ihtimal <%20): ${dead.joinToString("")} | tazeHarfDeğeri=${GameLog.f(fv)} değiştirme kazancı=${GameLog.f(gain)} vs en iyi EV+0.3=${GameLog.f(bestEv + 0.3)} → ${if (gain > bestEv + 0.3) "DEĞİŞTİR" else "değiştirme"}")
            if (gain > bestEv + 0.3) swap = dead.take(ctx.poolSize)
        }
        val finalPl: List<Placement> = if (swap.isNotEmpty()) emptyList() else {
            var prefixJoint = 1.0
            bestSub.map { x ->
                val marg = baseDist[x.cell]?.get(x.letter) ?: 0.0
                val effP = minOf(x.p, maxOf(marg, prefixJoint * x.p))
                prefixJoint *= x.p
                if (effP < x.p - 1e-6) Placement(x.letter, x.cell, effP) else x
            }
        }

        // 6) Oynanmayan harflerin nedenleri
        val held = ArrayList<HeldLetter>()
        val usedCells = finalPl.associate { it.cell to it.letter }
        val usedL = finalPl.map { it.letter }.toMutableList()
        val swapLeft = swap.toMutableList()
        for (l in rack) {
            if (usedL.remove(l)) continue
            if (swapLeft.remove(l)) continue
            var hp = 0.0
            var hcell: CellPos? = null
            for (c in empties) {
                if (c in usedCells) continue
                val p = baseDist[c]?.get(l) ?: 0.0
                if (p > hp) { hp = p; hcell = c }
            }
            if (hp <= 0.0) {
                for (c in empties) {
                    val placedLetter = usedCells[c] ?: continue
                    if (placedLetter == l) continue
                    val p = baseDist[c]?.get(l) ?: 0.0
                    if (p > hp) { hp = p; hcell = c }
                }
            }
            val reason = if (swap.isNotEmpty()) "bu tur oynanmıyor (diğer harfler değiştiriliyor)"
            else explainHold(l, finalPl, rack, ctx, hp, hcell, unknownCells.size)
            held.add(HeldLetter(l, reason))
        }

        // 7) Ekran satırları
        val lines = ArrayList<String>()
        if (ctx.endgame) {
            lines.add(
                if (poolBlocksExact(ctx)) "Son4: torbada hâlâ harf var (≈${ctx.poolSize}), kesin hesap yapılamaz; tahminle oynanıyor."
                else "Son4: kesin hesap yapılamadı (bazı hücrelerin harfi belirsiz), tahminle oynanıyor."
            )
        }
        if (swap.isNotEmpty()) {
            lines.add("Torbada ≈${ctx.poolSize} harf var; ${swap.joinToString(" ")} harflerini değiştir.")
            lines.add("  (Harf değiştirmek bu turun hamlesidir: tahtaya harf koymazsın, sıra rakibe geçer.)")
        } else if (finalPl.isEmpty()) {
            lines.add(
                if (unknownSlots.isNotEmpty()) "PAS nedeni: kelimesi bilinmeyen yuvalar var, güvenli hamle bulunamadı."
                else "PAS nedeni: artı beklentili hamle yok."
            )
        }
        for (h in held) lines.add("  ${h.letter}: ${h.reason}")
        if (unknownSlots.isNotEmpty()) {
            lines.add(
                "Kelimesi BULUNAMAYAN yuva (${unknownSlots.size}): " +
                    unknownSlots.take(4).joinToString(" ") { slotLabel(it) } +
                    (if (unknownSlots.size > 4) " …" else "") + "  [sarı noktalı hücreler]"
            )
        }
        if (conflictSlots.isNotEmpty()) {
            lines.add(
                "Adayı tahtayla ÇELİŞEN yuva (${conflictSlots.size}): " +
                    conflictSlots.take(4).joinToString(" ") { slotLabel(it) }
            )
        }

        val hp = Plan(finalPl, if (swap.isNotEmpty()) 0.0 else bestEv, finalPl.isEmpty() && swap.isEmpty(),
            swap, held, unknownCells, lines, HashMap(guess))
        GameLog.i("Planner", "SEZGİSEL plan: $hp\n" + lines.joinToString("\n"))
        return hp
    }

    /** Harf neden oynanmadı? Bilgi eksikliği ile stratejiyi ayırır. */
    private fun explainHold(
        l: Char, plan: List<Placement>, rack: List<Char>, ctx: TurnContext,
        p: Double, cell: CellPos?, unknownCount: Int
    ): String {
        if (p <= 0.0 || cell == null) {
            return if (unknownCount > 0)
                "BİLGİ YOK: kelimesi bulunamayan $unknownCount hücre var, bu harf oraya ait olabilir (strateji değil)"
            else "hiçbir aday kelimede yok (oynanamaz)"
        }
        val rc = cellLabel(cell)
        val pct = (p * 100).toInt()
        if (p < cfg.minUsefulP) return "DÜŞÜK İHTİMAL: $rc için %$pct, riske değmez"
        if (plan.any { it.cell == cell }) return "$rc hücresi başka harfle dolduruluyor, bu harf sonra"
        val boardWithPlan = st.known + plan.associate { it.cell to it.letter }
        if (!fitsDict(cell, l, boardWithPlan)) return "SÖZLÜK DIŞI: $rc %$pct ama oluşan kelime sözlükte yok"
        val baseEv = evalFull(plan, rack, ctx)
        val withIt = ArrayList<Placement>(plan)
        withIt.add(Placement(l, cell, p))
        val ev = evalFull(withIt, rack, ctx)
        val d = ev.total - baseEv.total
        val riskUp = ev.risk - baseEv.risk
        if (riskUp > 0.25) {
            val rs = "%.1f".format(riskUp)
            return "STRATEJİK SAKLA: $rc %$pct ama rakibe kelime tamamlatır (risk +$rs)"
        }
        val ds = "%.1f".format(d)
        return "STRATEJİK SAKLA: $rc %$pct ama koyarsan beklenen puan $ds"
    }
}

/**
 * Tur bağlamı yardımcısı (eski kodla uyum için tutuldu).
 */
object Phase {
    fun context(st: GameState, myMovesLeft: Int, oppMovesAfterMyMove: Int) =
        TurnContext(st.inEndgame(), myMovesLeft, oppMovesAfterMyMove)
}
