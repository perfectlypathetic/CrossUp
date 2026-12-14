package com.example.crossup.game

import com.example.crossup.parser.*
import com.example.crossup.logging.CoreLog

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
            CoreLog.i("Planner", sb.toString())
        } catch (ex: Throwable) {
            CoreLog.e("Planner", "çıkarım logu hatası", ex)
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
    private fun fitsDict(
        cell: CellPos,
        letter: Char,
        board: Map<CellPos, Char>,
        ignoreUntrustedCands: Boolean = false
    ): Boolean {
        lastDictReject = ""
        if (st.isForbidden(cell, letter)) {
            lastDictReject = "${cellLabel(cell)}='$letter' (daha önce yanlış çıktı)"
            return false
        }
        for (slot in st.board.slots) {
            if (cell !in slot.cells) continue
            if (!validateSlotInDict(slot, cell, letter, board, ignoreUntrustedCands)) return false
        }
        return true
    }

    private fun validateSlotInDict(
        slot: WordSlot,
        cell: CellPos,
        letter: Char,
        board: Map<CellPos, Char>,
        ignoreUntrustedCands: Boolean
    ): Boolean {
        var complete = true
        val sb = StringBuilder(slot.length)
        for (c in slot.cells) {
            val bCh = board[c]
            val ch = when {
                c == cell -> letter
                bCh != null -> bCh
                else -> { complete = false; '?' }
            }
            sb.append(ch)
        }
        val pat = sb.toString()
        val rawCands = st.cands[slot].orEmpty()
        val cands = if (ignoreUntrustedCands) rawCands.filter { it.fromDb || it.fromNote } else rawCands
        val matchesCands = cands.any { cand ->
            val u = cand.word.uppercase(TR)
            u.length == pat.length && pat.indices.all { i -> pat[i] == '?' || boardLetterFits(pat[i], u[i]) }
        }
        return validatePatternAgainstDict(slot, pat, complete, cands.isNotEmpty(), matchesCands)
    }

    private fun validatePatternAgainstDict(
        slot: WordSlot,
        pat: String,
        complete: Boolean,
        hasCands: Boolean,
        matchesCands: Boolean
    ): Boolean {
        val checkWord = isDictWord
        val checkPat = hasDictMatch
        if (complete) {
            if (slot.length < 3) {
                if (hasCands && !matchesCands && checkWord?.invoke(pat) != true) {
                    lastDictReject = "${slotLabel(slot)} tam=\"$pat\" (aday/sözlük dışı)"
                    return false
                }
            } else if (checkWord != null) {
                if (!checkWord(pat) && !matchesCands) {
                    lastDictReject = "${slotLabel(slot)} tam=\"$pat\" (sözlükte yok)"
                    return false
                }
            } else if (hasCands && !matchesCands) {
                lastDictReject = "${slotLabel(slot)} tam=\"$pat\" (aday dışı)"
                return false
            }
        } else if (slot.length >= 3 && checkPat != null) {
            val ok = dictMatchCache.getOrPut(pat) { checkPat(pat) } || matchesCands
            if (!ok) {
                lastDictReject = "${slotLabel(slot)} kısmi=\"$pat\" (eşleşen kelime yok)"
                return false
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
        var remPop = pop
        var remDraws = draws
        // Bir harf grubu çekildikten sonra kalan çekiliş hakkı ve havuz azalır (koşullu hipergeometrik yaklaşım).
        val ordered = need.entries.sortedBy { unseen[it.key] ?: 0 }
        for ((l, n) in ordered) {
            if (remDraws < n || remPop < n) return 0.0
            val avail = minOf(unseen[l] ?: 0, remPop)
            p *= atLeast(remPop, avail, remDraws, n)
            remDraws -= n
            remPop -= n
        }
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
        lastRiskInfo = "u=$u elde=$held torba=$pool yeniÇekilecek=$fresh toplamEl=$total torbaTamamenRakipte=$absorbed w=${CoreLog.f(w)} görülmeyen=$unseen"
        var risk = 0.0
        val slotRisks = if (collectSlots) ArrayList<Pair<String, Double>>() else null
        val placedOrDraft = placed + occupiedDraftCells
        for (slot in st.board.slots) {
            val rem = ArrayList<CellPos>()
            for (c in slot.cells) if (!st.isFilled(c) && c !in placedOrDraft) rem.add(c)
            if (rem.isEmpty() || rem.size > total) continue
            val pRand = oppCompleteProb(rem, unseen, u, total)
            val pFresh = if (rem.size <= fresh && pool > 0) oppCompleteProb(rem, unseen, pool, fresh) else 0.0
            val pMix = w * pRand + (1.0 - w) * pFresh
            // Rakip kelimeyi bitirirse koyduğu her harf +1 yerine +2 alır; 1 boşluk bırakan (özellikle
            // dik kesişen başka bir açık kelimeyle çakışan) ve 2 boşluk yüksek olasılıklı fırsatlar daha tehlikelidir.
            val threatMul = PlannerLocalSearch.slotThreatMultiplier(st, slot, rem, placedOrDraft, pMix)
            val sr = rem.size * (FINISH_LETTER_POINTS - 1) * pMix * threatMul
            risk += sr
            if (slotRisks != null && sr >= 0.01) {
                slotRisks.add("${slotLabel(slot)}(kalan=${rem.size},pRand=${(pRand * 100).toInt()}%,pYeni=${(pFresh * 100).toInt()}%)=${CoreLog.f(sr)}" to sr)
            }
        }
        if (slotRisks != null) {
            lastRiskSlots = slotRisks.sortedByDescending { it.second }.take(6).joinToString(" ") { it.first }
        }
        // Rakip sonraki turda >=6 boş hücre görüyorsa 6'lı bonus (+6) vurma riskini ekle.
        // Kalan boş hücreyi 6'nın altına indirmek bu bonusu rakibe tamamen kapatır.
        val remAfterMove = empties.size - placedOrDraft.size
        if (remAfterMove >= 6 && total >= 6) {
            val bonusWeight = 0.80
            risk += cfg.bonus6 * bonusWeight * cfg.oppKnows
        }
        return risk
    }

    /** Öndeysen savunmacı, gerideysen cesur ol (geç oyunda gerideyken rakibe açık verme). */
    private fun riskMul(ctx: TurnContext): Double {
        val lead = ctx.myScore - ctx.oppScore
        val lateAdj = if (empties.size <= 14) {
            when {
                lead >= 4 -> 0.15
                lead <= -4 -> -0.12
                else -> 0.0
            }
        } else 0.0
        val minMul = if (empties.size <= 16) 0.95 else 0.72
        val maxMul = if (empties.size <= 16) 1.35 else 1.45
        return (1.0 + lead / 40.0 + lateAdj).coerceIn(minMul, maxMul)
    }

    private fun jointProbOf(items: List<Placement>): Double =
        PlannerLocalSearch.jointProbOf(st, baseRefined, items)

    private fun evalFull(pl: List<Placement>, rack: List<Char>, ctx: TurnContext, collectRiskSlots: Boolean = false): Ev {
        var letterPts = 0.0
        for (i in pl.indices) {
            val x = pl[i]
            val marg = baseDist[x.cell]?.get(x.letter) ?: 0.0
            val prefixJoint = if (i == 0) 1.0 else jointProbOf(pl.subList(0, i))
            val effP = minOf(x.p, maxOf(marg, prefixJoint * x.p))
            letterPts += 2 * effP - 1
        }
        var finishBonus = 0.0
        val finishedSlots = ArrayList<String>()
        val cells = HashMap<CellPos, Placement>()
        for (x in pl) cells[x.cell] = x
        // Bir kelimeyi bitiren hamlede o kelimedeki harflerin her biri +1 yerine +2 (fazladan +1).
        // Birden fazla kelimeyi bitiren harf her kelime için ayrı sayılır; kelimedeki TÜM harfler doğru olmalı.
        for (slot in st.board.slots) {
            val before = st.emptyIn(slot)
            if (before == 0) continue
            val slotPlacements = ArrayList<Placement>(before)
            var coveredByDraft = 0
            for (c in slot.cells) {
                val x = cells[c]
                if (x != null) slotPlacements.add(x) else if (c in occupiedDraftCells) coveredByDraft++
            }
            val mineCount = slotPlacements.size
            if (mineCount + coveredByDraft == before) {
                val domWord = PlannerLocalSearch.dominantCandidateWord(baseRefined[slot] ?: st.cands[slot])
                val prod = if (mineCount == 0) 1.0
                else if (domWord != null) slotPlacements.minOf { it.p }
                else jointProbOf(slotPlacements)
                val bonusLetters = mineCount + coveredByDraft
                finishBonus += (FINISH_LETTER_POINTS - 1) * bonusLetters * prod
                finishedSlots.add("${slotLabel(slot)}(+${bonusLetters}h,%${(prod * 100).toInt()})")
            }
        }
        var rackBonus = 0.0
        val turnTileCount = pl.size + currentDrafts
        if (pl.isNotEmpty() && turnTileCount >= 5) {
            val all = jointProbOf(pl)
            rackBonus = (if (turnTileCount >= 6) cfg.bonus6 else cfg.bonus5) * all
        }
        var ev = letterPts + finishBonus + rackBonus
        val placed: Set<CellPos> = cells.keys
        val rackAfter = removeLetters(rack, pl.map { it.letter })
        val riskAfter = totalRisk(placed, rackAfter, ctx, collectSlots = collectRiskSlots)
        val riskBefore = totalRisk(emptySet<CellPos>(), rack, ctx)
        val risk = riskMul(ctx) * (riskAfter - riskBefore)
        ev -= risk
        // Son 4 ele önde girmek önemli (13..15 boş ise PreEndgameSolver zaten kesin hesaplar).
        if (!ctx.endgame && pl.isNotEmpty()) {
            val e0 = empties.size
            if (e0 >= ENDGAME_EMPTY_LIMIT && e0 - pl.size < ENDGAME_EMPTY_LIMIT) {
                val leadAfter = ctx.myScore - ctx.oppScore + ev
                if (leadAfter > 0) ev += cfg.leadEntryBonus else if (leadAfter < 0) ev -= cfg.leadEntryBonus
            }
            ev -= PlannerLocalSearch.endgameParityPenalty(e0, pl.size, occupiedDraftCells.size, rack.size, ctx.oppRackSize)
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
                    val avail = remRack[best.key] ?: 0
                    if (best.value >= 0.99 && avail > 0) {
                        locked.add(c)
                        if (avail <= 1) remRack.remove(best.key) else remRack[best.key] = avail - 1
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
                                val avail = remRack[l] ?: 0
                                if (avail <= 1) remRack.remove(l) else remRack[l] = avail - 1
                                CoreLog.i("Planner", "raf elemesi (son el): ${cellLabel(c)} → $l (torba=0, rakipEli=0)")
                                progress = true
                                break
                            }
                        } else if (filtered.isNotEmpty() && filtered.size < d.size) {
                            val sum = filtered.values.sum()
                            if (sum > 0.0) {
                                val normalized = filtered.mapValues { it.value / sum }
                                baseDist[c] = normalized
                                val best = normalized.maxByOrNull { it.value }
                                if (best != null && best.value >= 0.6) { guess[c] = best.key; guessP[c] = best.value }
                            }
                        }
                    }
                }
                if (progress) continue
                if (unlocked.size == 1 && remRack.size == 1) {
                    val uCell = unlocked[0]
                    val l = remRack.keys.first()
                    val simBoard = HashMap(st.known)
                    for (lc in locked) guess[lc]?.let { simBoard[lc] = it }
                    val fits = fitsDict(uCell, l, simBoard, ignoreUntrustedCands = false) ||
                        fitsDict(uCell, l, simBoard, ignoreUntrustedCands = true)
                    if (fits && (guess[uCell] != l || (guessP[uCell] ?: 0.0) < 1.0)) {
                        rackInferred[uCell] = l
                        baseDist[uCell] = mapOf(l to 1.0)
                        guess[uCell] = l
                        guessP[uCell] = 1.0
                        locked.add(uCell)
                        CoreLog.i("Planner", "raf elemesi (son hücre): ${cellLabel(uCell)} → $l (torba=0, rakipEli=0)")
                    }
                    break
                }
                // Kalan 2..4 boş hücrede not/çözüm eksik veya rafta olmayan harf gösteriyorsa,
                // kalan raf harflerinin sözlükle uyumlu permütasyonlarını dene (ör. ETER/NE/UÇAR).
                if (unlocked.size in 2..4 && remRack.values.sum() == unlocked.size) {
                    val simBoard = HashMap(st.known)
                    for (lc in locked) guess[lc]?.let { simBoard[lc] = it }
                    val strictValid = findValidRackPermutations(
                        unlocked, HashMap(remRack), HashMap(simBoard), ignoreUntrustedCands = false
                    )
                    val valid = if (strictValid.isNotEmpty()) {
                        strictValid
                    } else {
                        findValidRackPermutations(
                            unlocked, HashMap(remRack), HashMap(simBoard), ignoreUntrustedCands = true
                        )
                    }
                    if (valid.isNotEmpty()) {
                        applyPermutationDistributions(unlocked, valid, locked, "raf permütasyonu (son el)")
                    }
                    break
                }
            }
            if (locked.size == empties.size) return
        } else {
            solveRackBagConservation(rack)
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
            CoreLog.i("Planner", "raf elemesi (güvercin yuvası): tek bilgisiz hücre ${cellLabel(uCell)} → $l (rafta ${rackCounts[l]} adet, diğer hücrelerde en fazla $possibleElsewhere)")
        }
    }

    private fun isTrustedLockedCell(c: CellPos): Boolean {
        val d = baseDist[c] ?: return false
        val best = d.maxByOrNull { it.value } ?: return false
        if (best.value < 0.99) return false
        if (c in rackInferred || c in st.cellNotes) return true
        if (st.slotsAt(c).any { s -> st.cands[s].orEmpty().any { it.fromDb || it.fromNote } }) return true
        if (st.slotsAt(c).count { s -> !st.cands[s].isNullOrEmpty() } >= 2) return true
        return empties.size <= 10 && st.slotsAt(c).any { s ->
            val list = st.cands[s]
            list != null && list.size == 1 && s.length <= 2
        }
    }

    /**
     * Torbada/rakipte az sayıda harf kaldığında (outside = boş - raf ∈ 1..3), güvenilir kilitli
     * hücreler tüm dış harfleri tüketiyorsa kalan belirsiz hücreler raf harflerinin sözlükle
     * uyumlu permütasyonlarıyla kesinleştirilir (hatalı TDK tahminlerini de düzeltir).
     */
    private fun solveRackBagConservation(rack: List<Char>) {
        val outside = empties.size - rack.size
        if (empties.size !in 2..12 || rack.isEmpty() || outside !in 1..3) return
        val remRack = HashMap<Char, Int>()
        for (l in rack) remRack[l] = (remRack[l] ?: 0) + 1
        val locked = HashSet<CellPos>()
        val simBoard = HashMap(st.known)
        var usedOutside = 0
        for (c in empties) {
            if (!isTrustedLockedCell(c)) continue
            val ch = baseDist[c]?.maxByOrNull { it.value }?.key ?: continue
            locked.add(c)
            simBoard[c] = ch
            val avail = remRack[ch] ?: 0
            if (avail > 0) {
                if (avail <= 1) remRack.remove(ch) else remRack[ch] = avail - 1
            } else {
                usedOutside++
            }
        }
        val unlocked = empties.filter { it !in locked }
        if (usedOutside == outside && unlocked.size in 1..5 && remRack.values.sum() == unlocked.size &&
            needsRackConservation(unlocked, remRack, simBoard)
        ) {
            val strictValid = findValidRackPermutations(
                unlocked, HashMap(remRack), HashMap(simBoard), ignoreUntrustedCands = false
            )
            val valid = if (strictValid.isNotEmpty()) {
                strictValid
            } else {
                findValidRackPermutations(
                    unlocked, HashMap(remRack), HashMap(simBoard), ignoreUntrustedCands = true
                )
            }
            if (valid.isNotEmpty()) {
                applyPermutationDistributions(unlocked, valid, locked, "raf-torba korunumu (dış=$outside)")
            }
        }
        if (usedOutside <= outside && empties.size <= 10) {
            deduceUniqueRackCells(remRack, simBoard, locked)
        }
    }

    private fun deduceUniqueRackCells(
        remRack: MutableMap<Char, Int>,
        simBoard: MutableMap<CellPos, Char>,
        locked: MutableSet<CellPos>
    ) {
        while (remRack.isNotEmpty()) {
            val unlocked = empties.filter { it !in locked }
            if (unlocked.isEmpty()) break
            val lockedLetter = remRack.keys.toList().firstOrNull { ch ->
                tryLockUniqueLetter(ch, remRack[ch] ?: 0, unlocked, simBoard, locked)
            } ?: break
            remRack.remove(lockedLetter)
        }
    }

    private fun tryLockUniqueLetter(
        ch: Char,
        cnt: Int,
        unlocked: List<CellPos>,
        simBoard: MutableMap<CellPos, Char>,
        locked: MutableSet<CellPos>
    ): Boolean {
        if (cnt <= 0) return false
        val matches = unlocked.filter { uCell ->
            (baseDist[uCell]?.get(ch) ?: 0.0) >= 0.40 && fitsDict(uCell, ch, simBoard, ignoreUntrustedCands = false)
        }
        if (matches.size != cnt || matches.none { (guessP[it] ?: 0.0) < ENDGAME_MIN_GUESS_P }) return false
        var changed = false
        for (uCell in matches) {
            if ((guessP[uCell] ?: 0.0) >= 0.99 && guess[uCell] == ch) continue
            rackInferred[uCell] = ch
            guess[uCell] = ch
            guessP[uCell] = 1.0
            baseDist[uCell] = mapOf(ch to 1.0)
            locked.add(uCell)
            simBoard[uCell] = ch
            CoreLog.i("Planner", "raf güvercin-deliği çıkarımı: ${cellLabel(uCell)} → $ch")
            changed = true
        }
        return changed
    }

    private fun needsRackConservation(
        unlocked: List<CellPos>,
        remRack: Map<Char, Int>,
        simBoard: Map<CellPos, Char>
    ): Boolean {
        val fullGuess = HashMap(simBoard)
        val guessCounts = HashMap<Char, Int>()
        for (c in unlocked) {
            val g = guess[c] ?: return true
            if ((guessP[c] ?: 0.0) < ENDGAME_MIN_GUESS_P) return true
            fullGuess[c] = g
            guessCounts[g] = (guessCounts[g] ?: 0) + 1
        }
        if (guessCounts != remRack) return true
        return unlocked.any { c ->
            val g = fullGuess[c] ?: return@any true
            !fitsDict(c, g, fullGuess, ignoreUntrustedCands = true)
        }
    }

    private fun findValidRackPermutations(
        unlocked: List<CellPos>,
        remRack: MutableMap<Char, Int>,
        simBoard: MutableMap<CellPos, Char>,
        ignoreUntrustedCands: Boolean
    ): List<CharArray> {
        val valid = ArrayList<CharArray>()
        val curAssign = CharArray(unlocked.size)
        fun search(idx: Int) {
            if (idx == unlocked.size) {
                valid.add(curAssign.copyOf())
                return
            }
            val uCell = unlocked[idx]
            for (ch in remRack.keys.toList()) {
                val cnt = remRack[ch] ?: 0
                if (cnt <= 0) continue
                if (!fitsDict(uCell, ch, simBoard, ignoreUntrustedCands)) continue
                if (cnt == 1) remRack.remove(ch) else remRack[ch] = cnt - 1
                simBoard[uCell] = ch
                curAssign[idx] = ch
                search(idx + 1)
                simBoard.remove(uCell)
                remRack[ch] = cnt
            }
        }
        search(0)
        return valid
    }

    private fun applyPermutationDistributions(
        unlocked: List<CellPos>,
        valid: List<CharArray>,
        locked: MutableSet<CellPos>,
        logLabel: String
    ) {
        val total = valid.size.toDouble()
        for (i in unlocked.indices) {
            val uCell = unlocked[i]
            val counts = HashMap<Char, Int>()
            for (a in valid) counts[a[i]] = (counts[a[i]] ?: 0) + 1
            val dist = counts.mapValues { it.value / total }
            baseDist[uCell] = dist
            if (counts.size == 1) {
                val l = counts.keys.first()
                rackInferred[uCell] = l
                guess[uCell] = l
                guessP[uCell] = 1.0
                locked.add(uCell)
                CoreLog.i("Planner", "$logLabel: ${cellLabel(uCell)} → $l (geçerli=${valid.size})")
            } else {
                val best = dist.maxByOrNull { it.value }
                if (best != null && best.value >= 0.6) {
                    guess[uCell] = best.key; guessP[uCell] = best.value
                } else {
                    guess.remove(uCell); guessP.remove(uCell)
                }
            }
        }
    }

    private var currentDrafts = 0
    private var draftKnownCells: Map<CellPos, Char> = emptyMap()
    private var occupiedDraftCells: Set<CellPos> = emptySet()
    private val playableEmpties: List<CellPos>
        get() = if (occupiedDraftCells.isEmpty()) empties else empties.filter { it !in occupiedDraftCells }

    fun plan(
        rack: List<Char>,
        ctx: TurnContext,
        alreadyPlacedDrafts: Int = 0,
        draftCells: Map<CellPos, Char> = emptyMap(),
        occupiedDrafts: Set<CellPos> = draftCells.keys
    ): Plan {
        currentDrafts = alreadyPlacedDrafts.coerceAtLeast(0)
        draftKnownCells = draftCells
        occupiedDraftCells = occupiedDrafts
        val r = rack.map { it.uppercaseChar() }
        inferSingleUnknownFromRack(r, ctx)
        val draftSuffix = if (occupiedDraftCells.isNotEmpty()) " taslak=${occupiedDraftCells.size}" else ""
        CoreLog.i(
            "Planner",
            "plan() raf=${r.joinToString("")} endgame=${ctx.endgame} sıraUzunluğu=${ctx.seq.size} " +
                "boşHücre=${empties.size} skor=${ctx.myScore}-${ctx.oppScore} torba=${ctx.poolSize} " +
                "rakipElinde=${ctx.oppHeld}$draftSuffix"
        )
        if (ctx.endgame && ctx.seq.isNotEmpty()) {
            val ep = planEndgame(r, ctx)
            if (ep != null) return ep
            CoreLog.i("Planner", "Son4 kesin hesap sonuç vermedi → sezgisel plana geçiliyor")
        }
        if (occupiedDraftCells.isEmpty() && empties.size in (ENDGAME_EMPTY_LIMIT + 1)..15) {
            val bagAfterOpp = empties.size - r.size - ctx.oppRackSize
            if (bagAfterOpp in 1..3) {
                val pre = planPreEndgame(r, ctx, bagAfterOpp)
                if (pre != null) return pre
            }
        }
        return planHeuristic(r, ctx)
    }

    // ------------------------------------------------------------------ SON 4 & ÖN-SON4: kesin hesap

    private class ExactBoardData(
        val letterOf: CharArray,
        val slotMasks: IntArray,
        val slotLens: IntArray,
        val have: Map<Char, Int>
    )

    private fun buildExactBoardData(rack: List<Char>, logLabel: String, isEndgame: Boolean): ExactBoardData? {
        val e = empties.size
        val letterOf = CharArray(e)
        for (i in 0 until e) {
            val c = empties[i]
            val g = guess[c]
            if (g == null) {
                endNull("$logLabel: hücre ${cellLabel(c)} harfi belirsiz (tahmin yok)", isEndgame)
                return null
            }
            val gp = guessP[c] ?: 0.0
            if (gp < ENDGAME_MIN_GUESS_P) {
                endNull("$logLabel: hücre ${cellLabel(c)} tahmini %${(gp * 100).toInt()} < %${(ENDGAME_MIN_GUESS_P * 100).toInt()}", isEndgame)
                return null
            }
            letterOf[i] = g
        }
        return buildExactBoardDataFromLetters(letterOf, rack, logLabel, isEndgame, skipDictIdx = -1)
    }

    private fun buildExactBoardDataFromLetters(
        letterOf: CharArray,
        rack: List<Char>,
        logLabel: String,
        isEndgame: Boolean,
        skipDictIdx: Int
    ): ExactBoardData? {
        val e = empties.size
        val fullGuess = HashMap<CellPos, Char>(st.known)
        for (i in 0 until e) if (i != skipDictIdx) fullGuess[empties[i]] = letterOf[i]
        for (i in 0 until e) {
            if (i == skipDictIdx) continue
            if (!fitsDict(empties[i], letterOf[i], fullGuess)) {
                endNull("$logLabel: hücre ${cellLabel(empties[i])} tahmini (${letterOf[i]}) sözlükle uyumsuz", isEndgame)
                return null
            }
        }
        val need = HashMap<Char, Int>()
        for (ch in letterOf) need[ch] = (need[ch] ?: 0) + 1
        val have = HashMap<Char, Int>()
        for (ch in rack) have[ch] = (have[ch] ?: 0) + 1
        for ((ch, n) in have) if (n > (need[ch] ?: 0)) {
            endNull("$logLabel: rafımdaki '$ch' harfi ($n adet) boş hücrelerin harf tahminleriyle tutarsız (beklenen: ${need[ch] ?: 0})", isEndgame)
            return null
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
        return ExactBoardData(letterOf, sm.toIntArray(), sl.toIntArray(), have)
    }

    /** Torba, rakibin bir sonraki çekilişinde boşalmıyorsa kesin (tam bilgili) hesap geçerli değildir. */
    private fun poolBlocksExact(ctx: TurnContext): Boolean =
        ctx.poolSize > maxOf(0, ctx.oppRackSize - ctx.oppHeld)

    private fun endNull(msg: String, isEndgame: Boolean = true): Plan? {
        if (isEndgame) CoreLog.i("Planner", "SON4 kesin hesap YAPILAMADI: $msg")
        else CoreLog.d("Planner", "SON4 kesin hesap YAPILAMADI: $msg")
        return null
    }

    private fun planPreEndgame(rack: List<Char>, ctx: TurnContext, bagAfterOpp: Int): Plan? {
        val e = empties.size
        val data = buildExactBoardData(rack, "Ön-Son4", isEndgame = false) ?: return null
        val diffNow = ctx.myScore - ctx.oppScore
        val postSeq = if (ctx.wentFirst == true) {
            booleanArrayOf(false, true, false, true, false)
        } else {
            booleanArrayOf(false, true, false, true)
        }
        val res = PreEndgameSolver(
            data.letterOf, data.slotMasks, data.slotLens,
            rack, bagAfterOpp, diffNow, cfg.bonus5, cfg.bonus6,
            postSeq = postSeq
        ).solve() ?: return null

        val best = res.best
        val bestFinal = diffNow + best.expectedValue
        val fullFinal = res.bestFullRack?.let { diffNow + it.expectedValue }
        val swing = if (fullFinal != null) bestFinal - fullFinal else 0.0
        val winPct = (best.winRate * 100.0).toInt()
        val topSummary = res.topMoves.take(4).joinToString(" | ") { m ->
            "${m.n}h(anlık=${m.gain},ort=${CoreLog.f(diffNow + m.expectedValue)},min=${diffNow + m.worstValue},kaz=%${(m.winRate * 100).toInt()})"
        }
        val timeoutSuffix = if (res.timedOut) ", ZAMAN_AŞIMI" else ""
        CoreLog.i(
            "Planner",
            "ÖN-SON4 Expectimax (boş=$e, torba=$bagAfterOpp, dal=${res.evaluatedMoves}/${res.totalMoves}, " +
                "torbaOlasılığı=${res.bagOutcomeCount}, süre=${res.elapsedMs}ms$timeoutSuffix): " +
                "enİyi=${best.n}h anlık=${best.gain} beklenenFark=${CoreLog.f(bestFinal)} " +
                "enKötü=${diffNow + best.worstValue} kazanma=%$winPct " +
                (if (fullFinal != null) "vs 6h=${CoreLog.f(fullFinal)} (fark=+${CoreLog.f(swing)})" else "") +
                "\n  adaylar: $topSummary"
        )
        CoreLog.event(
            "pre_endgame_decision",
            mapOf(
                "empty" to e,
                "bag" to bagAfterOpp,
                "chosenN" to best.n,
                "chosenGain" to best.gain,
                "chosenFinal" to CoreLog.f(bestFinal),
                "fullRackFinal" to (fullFinal?.let { CoreLog.f(it) } ?: ""),
                "swing" to CoreLog.f(swing),
                "winPct" to winPct,
                "evaluatedMoves" to res.evaluatedMoves,
                "totalMoves" to res.totalMoves,
                "bagOutcomes" to res.bagOutcomeCount,
                "timedOut" to res.timedOut,
                "elapsedMs" to res.elapsedMs
            )
        )

        val placements = ArrayList<Placement>()
        for (i in 0 until e) {
            if (((best.taken shr i) and 1) == 1) placements.add(Placement(data.letterOf[i], empties[i], 1.0))
        }
        val usedBy = HashMap<Char, Int>()
        for (pl in placements) usedBy[pl.letter] = (usedBy[pl.letter] ?: 0) + 1
        val held = ArrayList<HeldLetter>()
        for ((ch, n) in data.have) {
            val left = n - (usedBy[ch] ?: 0)
            repeat(left.coerceAtLeast(0)) {
                held.add(HeldLetter(ch, "STRATEJİK SAKLA: son turda 6'lı bonus (+6) ve kelime bitirme dalgası için saklanıyor"))
            }
        }
        val sign = if (bestFinal > 0) "+" else ""
        val verdict = if (bestFinal > 0) "KAZANIRSIN" else if (bestFinal < 0) "GERİDE" else "BERABERE"
        val cmpNote = formatPreEndgameCompareNote(best.winRate, res.bestFullRack?.winRate, fullFinal, swing)
        val lines = ArrayList<String>()
        lines.add(
            "ÖN-SON4 KESİN HESAP (torbada $bagAfterOpp harf): ${best.n} harf koy → ort. fark " +
                "$sign${CoreLog.f(bestFinal)} (%$winPct kazanma → $verdict)$cmpNote"
        )
        for (h in held) lines.add("  ${h.letter}: ${h.reason}")
        return Plan(placements, best.expectedValue, placements.isEmpty(), emptyList(), held, emptyList(), lines, HashMap(guess))
    }

    private fun formatPreEndgameCompareNote(
        bestWinRate: Double,
        fullWinRate: Double?,
        fullFinal: Double?,
        swing: Double
    ): String {
        if (fullFinal == null) return ""
        val fullWinPct = ((fullWinRate ?: 1.0) * 100.0).toInt()
        return when {
            bestWinRate >= 0.999 && (fullWinRate ?: 1.0) < 0.5 ->
                " (⚠️ 6h oynarsan %$fullWinPct kazanma, +${CoreLog.f(swing)}p avantaj)"
            swing >= 1.0 -> " (6h oynamak=${CoreLog.f(fullFinal)}, +${CoreLog.f(swing)}p avantaj)"
            else -> ""
        }
    }

    private fun planEndgame(rack: List<Char>, ctx: TurnContext): Plan? {
        val e = empties.size
        CoreLog.d("Planner", "SON4 kesin hesap kontrolü: boş=$e torba=${ctx.poolSize} rakipEl=${ctx.oppHeld}")
        if (e == 0 || e > 14 || rack.isEmpty() || !ctx.seq[0])
            return endNull("boş hücre=$e (1..14 olmalı), raf boş mu=${rack.isEmpty()}, sıra bende mi=${ctx.seq[0]}", ctx.endgame)
        // Kesin hesap için torba rakibin sıradaki çekilişinde tamamen boşalmalı (rakip kalan her harfi görür).
        if (poolBlocksExact(ctx))
            return endNull("torba boşalmıyor: torba=${ctx.poolSize} > rakibin çekeceği=${maxOf(0, ctx.oppRackSize - ctx.oppHeld)}")

        val data = buildExactBoardData(rack, "Son4", ctx.endgame)
            ?: return solveEndgameWithSingleUncertainCell(rack, ctx)
        val letterOf = data.letterOf
        val have = data.have

        val solver = EndgameSolver(
            letterOf, data.slotMasks, data.slotLens, ctx.seq.toBooleanArray(),
            rack, cfg.bonus5, cfg.bonus6, allowPass = true
        )
        solver.solveRoot((1 shl e) - 1)
        val best = solver.bestRoot() ?: return endNull("kök hamle bulunamadı")
        val diffNow = ctx.myScore - ctx.oppScore
        val finalDiff = diffNow + best.value
        CoreLog.i("Planner", "SON4 kesin hesap: boş=$e raf=${rack.joinToString("")} rakipEl=${solver.oppSummary().ifEmpty { "-" }} sıra=${ctx.seq.joinToString("") { if (it) "B" else "R" }} aktifYuva=${data.slotMasks.size} kökHamle=${solver.rootMoves.size} beklenenSonFark=$finalDiff\n            hücre harfleri: ${(0 until e).joinToString(" ") { "${cellLabel(empties[it])}=${letterOf[it]}" }}\n" +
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

        val hasEstimated = (0 until e).any { (guessP[empties[it]] ?: 1.0) < 0.99 }
        val lines = ArrayList<String>()
        lines.add(
            if (hasEstimated) "SON4 KESİN HESAP (${ctx.seq.size} tur, TDK tahmini hücrelerle):"
            else "SON4 KESİN HESAP (${ctx.seq.size} tur, rakip her şeyi bilse bile):"
        )
        val sign = if (finalDiff > 0) "+" else ""
        val verdict = if (finalDiff > 0) "KAZANIRSIN" else if (finalDiff < 0) "GERİDE KALIRSIN" else "BERABERE"
        lines.add("  Beklenen son fark: $sign$finalDiff → $verdict")
        if (placements.isEmpty()) lines.add("  Bu tur PAS en iyisi (rakibi harf oynamaya zorla).")
        for (h in held) lines.add("  ${h.letter}: ${h.reason}")

        val endPlan = Plan(placements, best.value.toDouble(), placements.isEmpty(), emptyList(), held, emptyList(), lines, HashMap(guess))
        CoreLog.i("Planner", "SON4 planı: $endPlan\n" + lines.joinToString("\n"))
        return endPlan
    }

    private fun solveEndgameWithSingleUncertainCell(rack: List<Char>, ctx: TurnContext): Plan? {
        val e = empties.size
        val uncertainIndices = (0 until e).filter { i ->
            val c = empties[i]
            guess[c] == null || (guessP[c] ?: 0.0) < ENDGAME_MIN_GUESS_P
        }
        if (uncertainIndices.size != 1) return null
        val uIdx = uncertainIndices[0]
        val uCell = empties[uIdx]
        val baseLetters = CharArray(e) { i ->
            if (i == uIdx) '*' else (guess[empties[i]] ?: return null)
        }

        // Durum A: Bilinen e-1 hücre rafımdaki tüm harfleri karşılıyor ve uCell adayları rafta yoksa
        // (veya hiç aday yoksa), uCell rakibe ait bir wildcard ('*') olarak kesin çözülebilir.
        val distU = baseDist[uCell].orEmpty()
        val rackSet = rack.toSet()
        val rackTouchesU = distU.any { (ch, p) -> p >= 0.10 && ch in rackSet }
        if (!rackTouchesU) {
            val wildData = buildExactBoardDataFromLetters(baseLetters, rack, "Son4-wildcard", ctx.endgame, skipDictIdx = uIdx)
            if (wildData != null) {
                val solver = EndgameSolver(
                    wildData.letterOf, wildData.slotMasks, wildData.slotLens,
                    ctx.seq.toBooleanArray(), rack, cfg.bonus5, cfg.bonus6, allowPass = true
                )
                solver.solveRoot((1 shl e) - 1)
                val best = solver.bestRoot()
                if (best != null) {
                    val diffNow = ctx.myScore - ctx.oppScore
                    val finalDiff = diffNow + best.value
                    val placements = (0 until e).filter { ((best.taken shr it) and 1) == 1 }
                        .map { Placement(wildData.letterOf[it], empties[it], 1.0) }
                    val held = buildEndgameHeld(wildData.have, placements) { altCell ->
                        val v = solver.valueOf(best.taken or (1 shl altCell))
                        v?.let { best.value - it }
                    }
                    val sign = if (finalDiff > 0) "+" else ""
                    val verdict = if (finalDiff > 0) "KAZANIRSIN" else if (finalDiff < 0) "GERİDE KALIRSIN" else "BERABERE"
                    val lines = ArrayList<String>().apply {
                        add("SON4 KESİN HESAP (${ctx.seq.size} tur, ${cellLabel(uCell)} rakip joker):")
                        add("  Beklenen son fark: $sign$finalDiff → $verdict")
                        if (placements.isEmpty()) add("  Bu tur PAS en iyisi (rakibi harf oynamaya zorla).")
                        for (h in held) add("  ${h.letter}: ${h.reason}")
                    }
                    val plan = Plan(placements, best.value.toDouble(), placements.isEmpty(), emptyList(), held, emptyList(), lines, HashMap(guess))
                    CoreLog.i("Planner", "SON4 wildcard kesin hesap (${cellLabel(uCell)}=*): $plan")
                    return plan
                }
            }
        }

        // Durum B: Tek belirsiz hücrede ilk 2 aday toplam >= %80 olasılık taşıyorsa 2-dal Expectimax.
        val top2 = distU.entries.sortedByDescending { it.value }.take(2)
        if (top2.isEmpty() || top2.sumOf { it.value } < 0.80) return null
        val branchSolvers = ArrayList<Triple<Char, Double, EndgameSolver>>(2)
        val branchLetters = ArrayList<CharArray>(2)
        for ((ch, prob) in top2) {
            if (prob < 0.15) continue
            val arr = baseLetters.copyOf().apply { this[uIdx] = ch }
            val bd = buildExactBoardDataFromLetters(arr, rack, "Son4-dal($ch)", false, skipDictIdx = uIdx) ?: continue
            val solver = EndgameSolver(
                bd.letterOf, bd.slotMasks, bd.slotLens,
                ctx.seq.toBooleanArray(), rack, cfg.bonus5, cfg.bonus6, allowPass = true
            )
            solver.solveRoot((1 shl e) - 1)
            if (solver.bestRoot() != null) {
                branchSolvers.add(Triple(ch, prob, solver))
                branchLetters.add(arr)
            }
        }
        if (branchSolvers.isEmpty()) return null
        if (branchSolvers.size == 1) {
            val (ch, _, solver) = branchSolvers[0]
            val arr = branchLetters[0]
            val best = solver.bestRoot() ?: return null
            val bd = buildExactBoardDataFromLetters(arr, rack, "Son4-tekDal($ch)", ctx.endgame, skipDictIdx = uIdx) ?: return null
            val placements = (0 until e).filter { ((best.taken shr it) and 1) == 1 }
                .map { Placement(arr[it], empties[it], 1.0) }
            val held = buildEndgameHeld(bd.have, placements) { altCell ->
                solver.valueOf(best.taken or (1 shl altCell))?.let { best.value - it }
            }
            val finalDiff = (ctx.myScore - ctx.oppScore) + best.value
            val sign = if (finalDiff > 0) "+" else ""
            val verdict = if (finalDiff > 0) "KAZANIRSIN" else if (finalDiff < 0) "GERİDE KALIRSIN" else "BERABERE"
            val lines = ArrayList<String>().apply {
                add("SON4 KESİN HESAP (${ctx.seq.size} tur, ${cellLabel(uCell)}=$ch kesinleşti):")
                add("  Beklenen son fark: $sign$finalDiff → $verdict")
                if (placements.isEmpty()) add("  Bu tur PAS en iyisi (rakibi harf oynamaya zorla).")
                for (h in held) add("  ${h.letter}: ${h.reason}")
            }
            val plan = Plan(placements, best.value.toDouble(), placements.isEmpty(), emptyList(), held, emptyList(), lines, HashMap(guess).apply { put(uCell, ch) })
            CoreLog.i("Planner", "SON4 tek-dal kesin hesap (${cellLabel(uCell)}=$ch): $plan")
            return plan
        }

        val (_, w1, s1) = branchSolvers[0]
        val (_, w2, s2) = branchSolvers[1]
        val wSum = w1 + w2
        val diffNow = ctx.myScore - ctx.oppScore
        var bestTaken = -1
        var bestEv = Double.NEGATIVE_INFINITY
        var bestGain = -1
        var bestN = -1
        for (m1 in s1.rootMoves) {
            if (((m1.taken shr uIdx) and 1) == 1) continue // Belirsiz hücreye oynamak dal uyumsuzluğu yaratır
            val v2 = s2.valueOf(m1.taken) ?: continue
            val ev = (w1 * m1.value + w2 * v2) / wSum
            if (ev > bestEv + 1e-9 || (kotlin.math.abs(ev - bestEv) <= 1e-9 && (m1.gain > bestGain || (m1.gain == bestGain && m1.n > bestN)))) {
                bestEv = ev
                bestTaken = m1.taken
                bestGain = m1.gain
                bestN = m1.n
            }
        }
        if (bestTaken < 0) return null
        val placements = (0 until e).filter { ((bestTaken shr it) and 1) == 1 }
            .map { Placement(baseLetters[it], empties[it], 1.0) }
        val have = HashMap<Char, Int>()
        for (ch in rack) have[ch] = (have[ch] ?: 0) + 1
        val held = buildEndgameHeld(have, placements) { null }
        val expectedFinal = diffNow + bestEv
        val sign = if (expectedFinal > 0) "+" else ""
        val verdict = if (expectedFinal > 0) "KAZANIRSIN" else if (expectedFinal < 0) "GERİDE KALIRSIN" else "BERABERE"
        val bDesc = "${branchSolvers[0].first}:%${(w1 * 100).toInt()}/${branchSolvers[1].first}:%${(w2 * 100).toInt()}"
        val lines = ArrayList<String>().apply {
            add("SON4 KESİN HESAP (${ctx.seq.size} tur, ${cellLabel(uCell)} 2-dal $bDesc):")
            add("  Beklenen son fark: $sign${CoreLog.f(expectedFinal)} → $verdict")
            if (placements.isEmpty()) add("  Bu tur PAS en iyisi (rakibi harf oynamaya zorla).")
            for (h in held) add("  ${h.letter}: ${h.reason}")
        }
        val plan = Plan(placements, bestEv, placements.isEmpty(), emptyList(), held, emptyList(), lines, HashMap(guess))
        CoreLog.i("Planner", "SON4 2-dal Expectimax (${cellLabel(uCell)} $bDesc): $plan")
        return plan
    }

    private fun buildEndgameHeld(
        have: Map<Char, Int>,
        placements: List<Placement>,
        deltaLookup: (Int) -> Int?
    ): List<HeldLetter> {
        val usedBy = HashMap<Char, Int>()
        for (pl in placements) usedBy[pl.letter] = (usedBy[pl.letter] ?: 0) + 1
        val held = ArrayList<HeldLetter>()
        for ((ch, n) in have) {
            val left = n - (usedBy[ch] ?: 0)
            if (left <= 0) continue
            var alt = Int.MAX_VALUE
            var altCell = -1
            for (i in empties.indices) {
                if ((guess[empties[i]] ?: '*') != ch) continue
                if (placements.any { it.cell == empties[i] }) continue
                val d = deltaLookup(i) ?: continue
                if (d < alt) { alt = d; altCell = i }
            }
            val reason = if (altCell < 0) {
                "STRATEJİK SAKLA: bir sonraki tur / güvenlik için tutuluyor"
            } else {
                val rc = cellLabel(empties[altCell])
                if (alt > 0) "STRATEJİK SAKLA: ${rc} hücresine koyarsan son fark $alt puan düşer"
                else "SAKLA: ${rc} hücresine koysan da fark değişmez, saklamak daha güvenli"
            }
            repeat(left) { held.add(HeldLetter(ch, reason)) }
        }
        return held
    }

    // ------------------------------------------------------------------ NORMAL FAZ (ve belirsiz son4)

    private class Beam(
        val chosen: List<Placement>,
        val assumed: Map<CellPos, Char>,
        val left: List<Char>,
        val ev: Double,
        val stepLogs: List<String>
    )

    private fun buildWordCompletionSeeds(
        rack: List<Char>,
        ctx: TurnContext,
        base: Map<CellPos, Char>
    ): List<Beam> {
        val maxSeedLen = minOf(6, rack.size)
        if (maxSeedLen < 2) return emptyList()
        val seeds = ArrayList<Beam>()
        for (slot in st.board.slots) {
            if (slot.cells.any { it in occupiedDraftCells && it !in base }) continue
            val rem = slot.cells.filter { it !in base }
            if (rem.size !in 2..maxSeedLen) continue
            val avail = rack.toMutableList()
            val tempBoard = HashMap(base)
            val bundle = ArrayList<Placement>(rem.size)
            var ok = true
            for (c in rem) {
                val d = rackInferred[c]?.let { mapOf(it to 1.0) } ?: baseDist[c].orEmpty()
                val pick = avail.distinct()
                    .map { it to (d[it] ?: 0.0) }
                    .filter { it.second >= 0.70 }
                    .maxByOrNull { it.second }
                if (pick == null || !fitsDict(c, pick.first, tempBoard)) {
                    ok = false
                    break
                }
                bundle.add(Placement(pick.first, c, pick.second))
                tempBoard[c] = pick.first
                avail.remove(pick.first)
            }
            if (!ok || bundle.size != rem.size) continue
            val evObj = evalFull(bundle, rack, ctx)
            val assumed = bundle.associate { it.cell to it.letter }
            val minP = bundle.minOf { it.p }
            val tag = "[tohum:${bundle.joinToString("+") { "${it.letter}→${cellLabel(it.cell)}" }}]"
            val logEntry = "#${bundle.size}:$tag(%${(minP * 100).toInt()},EV=${CoreLog.f(evObj.total)})"
            seeds.add(Beam(bundle, assumed, avail, evObj.total, listOf(logEntry)))
        }
        return seeds.sortedByDescending { it.ev }.take(4)
    }

    private fun planHeuristic(rack: List<Char>, ctx: TurnContext): Plan {
        // 1) Beam Search (genişlik=6): tek yollu açgözlü zincir yerine en iyi kısmi hamleleri paralel
        //    izler; 6 harf bonusu (+6) ve çapraz kelime tamamlama sinerjilerini yakalar.
        val beamWidth = 8
        val branchPerBeam = 6
        val base = HashMap<CellPos, Char>(st.known.size + draftKnownCells.size).apply {
            putAll(st.known)
            putAll(draftKnownCells)
        }
        val activeEmpties = playableEmpties
        val maxAdditional = (6 - currentDrafts).coerceAtLeast(1)
        val dictRejects = LinkedHashMap<String, String>()
        var stopReason = "raf bitti"
        var anyAboveMinPGlobal = false

        class CandExp(
            val bundle: List<Placement>,
            val evObj: Ev,
            val rate: Double,
            val minP: Double,
            val finishes: Boolean
        )

        fun beamSig(pl: List<Placement>): String =
            pl.sortedWith(compareBy<Placement> { it.cell.r }.thenBy { it.cell.c }.thenBy { it.letter })
                .joinToString(";") { "${it.cell.r},${it.cell.c}:${it.letter}" }

        val rootBeam = Beam(emptyList(), emptyMap(), rack.toList(), 0.0, emptyList())
        val seedBeams = buildWordCompletionSeeds(rack, ctx, base)
        var beams = (listOf(rootBeam) + seedBeams).distinctBy { beamSig(it.chosen) }
        var bestBeam = beams.maxByOrNull { it.ev } ?: rootBeam
        var deepestBest: Beam? = null

        for (round in 0 until 6) {
            val nextBySig = LinkedHashMap<String, Beam>()
            var expandedAny = false
            for (beam in beams) {
                if (beam.left.isEmpty() || beam.chosen.size >= maxAdditional) continue
                val boardNow = HashMap<CellPos, Char>(base.size + beam.assumed.size)
                boardNow.putAll(base)
                boardNow.putAll(beam.assumed)
                val refined = inf.refine(boardNow)
                val curEv = beam.ev
                val exps = ArrayList<CandExp>()

                fun addExp(bundle: List<Placement>, finishes: Boolean) {
                    val evObj = evalFull(beam.chosen + bundle, rack, ctx)
                    val rate = (evObj.total - curEv) / bundle.size
                    val minP = bundle.minOf { it.p }
                    exps.add(CandExp(bundle, evObj, rate, minP, finishes))
                }

                // Tek harfli adaylar
                for (cell in activeEmpties) {
                    if (cell in beam.assumed) continue
                    val d = rackInferred[cell]?.let { mapOf(it to 1.0) } ?: inf.cellDist(cell, refined)
                    val finishes = st.board.slots.any { slot ->
                        cell in slot.cells && slot.cells.count { it !in base && it !in beam.assumed && it != cell } == 0
                    }
                    for (l in beam.left.distinct()) {
                        val p = d[l] ?: 0.0
                        if (p <= 0.05) continue
                        anyAboveMinPGlobal = true
                        if (!fitsDict(cell, l, boardNow)) {
                            if (p >= 0.15) {
                                val rk = "${l}→${cellLabel(cell)}"
                                if (rk !in dictRejects && dictRejects.size < 12) {
                                    dictRejects[rk] = "%${(p * 100).toInt()} [$lastDictReject]"
                                }
                            }
                            continue
                        }
                        addExp(listOf(Placement(l, cell, p)), finishes)
                    }
                }

                // Çok harfli kelime tamamlama paketleri (2..min(5, kalan): tek tek bakıldığında ara risk
                // yüzünden elenen ama birlikte kelime bitiren çiftler/çoklular, örn. ABİYE için İ+Y veya MİNÖR)
                val maxBundle = minOf(5, 6 - beam.chosen.size, beam.left.size)
                if (maxBundle >= 2) {
                    for (slot in st.board.slots) {
                        if (slot.cells.any { it in occupiedDraftCells && it !in base }) continue
                        val rem = slot.cells.filter { it !in base && it !in beam.assumed }
                        if (rem.size !in 2..maxBundle) continue
                        val avail = beam.left.toMutableList()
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
                            anyAboveMinPGlobal = true
                            addExp(bundle, finishes = true)
                        }
                    }
                }

                if (exps.isEmpty()) continue
                expandedAny = true
                exps.sortWith(
                    compareByDescending<CandExp> { it.rate }
                        .thenByDescending { it.evObj.total }
                        .thenByDescending { it.minP }
                        .thenByDescending { it.finishes }
                )
                for (exp in exps.take(branchPerBeam)) {
                    val nextChosen = beam.chosen + exp.bundle
                    val nextAssumed = HashMap(beam.assumed)
                    val nextLeft = beam.left.toMutableList()
                    for (b in exp.bundle) {
                        nextAssumed[b.cell] = b.letter
                        nextLeft.remove(b.letter)
                    }
                    val tag = if (exp.bundle.size > 1) "[paket:${exp.bundle.joinToString("+") { "${it.letter}→${cellLabel(it.cell)}" }}]"
                    else "${exp.bundle[0].letter}→${cellLabel(exp.bundle[0].cell)}"
                    val logEntry = "#${nextChosen.size}:$tag(%${(exp.minP * 100).toInt()},EV=${CoreLog.f(exp.evObj.total)},harf=${CoreLog.f(exp.evObj.letterPts)},bitir=${CoreLog.f(exp.evObj.finishBonus)},risk=${CoreLog.f(exp.evObj.risk)})"
                    val candBeam = Beam(nextChosen, nextAssumed, nextLeft, exp.evObj.total, beam.stepLogs + logEntry)
                    val sig = beamSig(nextChosen)
                    val prev = nextBySig[sig]
                    if (prev == null || candBeam.ev > prev.ev + 1e-6) {
                        nextBySig[sig] = candBeam
                    }
                }
            }
            if (!expandedAny || nextBySig.isEmpty()) {
                if (bestBeam.chosen.isEmpty()) {
                    stopReason = if (!anyAboveMinPGlobal) "p>0.05 aday kalmadı" else "uygun adayların tümü sözlükle elendi"
                }
                break
            }
            val ranked = nextBySig.values.sortedWith(
                compareByDescending<Beam> { it.ev }.thenByDescending { it.chosen.size }
            )
            beams = ranked.take(beamWidth)
            val top = beams[0]
            deepestBest = top
            if (top.ev > bestBeam.ev + 1e-6 || (kotlin.math.abs(top.ev - bestBeam.ev) <= 1e-6 && top.chosen.size > bestBeam.chosen.size)) {
                bestBeam = top
            }
        }

        // En iyi tam zinciri seç: derinlik sonundaki en iyi beam ile ara turlardaki en yüksek EV'yi kıyasla;
        // eşit veya çok yakınsa daha uzun zinciri al (adım 2'deki alt küme değerlendirmesi fazlalıkları budar).
        val db = deepestBest
        val selectedBeam = if (db != null && db.ev >= bestBeam.ev - 1e-6) db else bestBeam
        val chosen = selectedBeam.chosen.toMutableList()
        val stepLogs = selectedBeam.stepLogs.toMutableList()
        if (selectedBeam.left.isEmpty()) stopReason = "raftaki tüm harfler yerleştirildi"
        else if (chosen.size >= 6) stopReason = "6 harf sınırına ulaşıldı"
        else if (chosen.isNotEmpty()) stopReason = "beam arama tamamlandı (genişlik=$beamWidth)"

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
                    for (altCell in activeEmpties) {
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
                        CoreLog.i("Planner", "yerel iyileştirme: ${old.letter} ${cellLabel(old.cell)} → ${cellLabel(bestNewChain[i].cell)} (EV ${CoreLog.f(curEv)} → ${CoreLog.f(bestNewEv)})")
                        chosen.clear()
                        chosen.addAll(bestNewChain)
                        curEv = bestNewEv
                        improved = true
                    }
                }
                if (!improved) break
            }
            // 1c) 2-opt yerel iyileştirme: iki yerleştirilmiş harfi aynı anda alternatif hücrelere taşıyarak
            //     1-opt ile yakalanamayan ortak risk düşüşü / eş zamanlı kelime bitirme sinerjilerini bul.
            if (chosen.size >= 2) {
                PlannerLocalSearch.runTwoOptRefinement(
                    chosen, base, activeEmpties, rackInferred, baseDist,
                    { c, l, b -> fitsDict(c, l, b) },
                    ::recomputeChainProbs,
                    { trial -> evalFull(trial, rack, ctx).total }
                )
            }
        }

        CoreLog.i("Planner", "açgözlü zincir: " +
            (if (chosen.isEmpty()) "BOŞ ($stopReason)" else chosen.joinToString("  ") { "${it.letter}→${cellLabel(it.cell)} %${(it.p * 100).toInt()}" } + " | bitiş=$stopReason") +
            (if (stepLogs.isNotEmpty()) "\n  adımlar: " + stepLogs.joinToString(" ; ") else "") +
            (if (dictRejects.isNotEmpty()) "\n  sözlükle elenen adaylar (p>=%15): " + dictRejects.entries.joinToString(" | ") { "${it.key} ${it.value}" } else ""))
        val riskNow = totalRisk(emptySet<CellPos>(), rack, ctx, collectSlots = true)
        CoreLog.i("Planner", "rakip tamamlama riski şu an=${CoreLog.f(riskNow)} riskÇarpanı=${CoreLog.f(riskMul(ctx))} | $lastRiskInfo" +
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
        if (empties.size <= PRE_ENDGAME_EMPTY_LIMIT) {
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

        if (!ctx.endgame && bestSub.size >= 2) {
            bestSub = trimLowConfidenceMarginalTiles(bestSub, rack, ctx) { recomputeChainProbs(it) }
            bestEv = if (bestSub.isEmpty()) 0.0 else evalFull(bestSub, rack, ctx).total
        }

        if (!ctx.endgame && empties.size >= 15 && ctx.opponentMovesAfterMe > 0 && bestSub.size >= 2) {
            val rolloutInput = RolloutInput(
                st = st,
                empties = empties,
                activeEmpties = activeEmpties,
                guess = guess,
                rackInferred = rackInferred,
                baseDist = baseDist,
                occupiedDraftCells = occupiedDraftCells,
                rack = rack,
                ctx = ctx,
                cfg = cfg,
                riskMul = riskMul(ctx)
            )
            val rolloutRes = OpeningRolloutEvaluator.refineTopK(
                input = rolloutInput,
                baseChoice = bestSub,
                fitsDict = { c, l, b -> fitsDict(c, l, b) },
                recomputeChainProbs = ::recomputeChainProbs,
                evalCandidate = { seq ->
                    val ev = evalFull(seq, rack, ctx)
                    RolloutEval(ev.letterPts + ev.finishBonus + ev.rackBonus, ev.risk, ev.total)
                }
            )
            if (rolloutRes != null) {
                val action = if (rolloutRes.switched) " → HAMLE GÜNCELLENDİ" else " (mevcut korundu)"
                CoreLog.i(
                    "Planner",
                    "top-k mini-rollout (boş=${empties.size}, aday=${rolloutRes.candidateCount}, " +
                        "örnek=${rolloutRes.samples}, oppKnows=${CoreLog.f(cfg.oppKnows)}, " +
                        "süre=${rolloutRes.elapsedMs}ms): rakipOrt ${CoreLog.f(rolloutRes.baseOppAvg)} → " +
                        "${CoreLog.f(rolloutRes.chosenOppAvg)}$action"
                )
                if (rolloutRes.switched) {
                    bestSub = rolloutRes.bestPlacements
                    bestEv = evalFull(bestSub, rack, ctx).total
                    CoreLog.event(
                        "opening_rollout_switch",
                        mapOf(
                            "empty" to empties.size,
                            "candidates" to rolloutRes.candidateCount,
                            "oppBefore" to CoreLog.f(rolloutRes.baseOppAvg),
                            "oppAfter" to CoreLog.f(rolloutRes.chosenOppAvg),
                            "oppKnows" to CoreLog.f(cfg.oppKnows),
                            "elapsedMs" to rolloutRes.elapsedMs
                        )
                    )
                }
            }
        }

        val chosenRiskAfter = if (bestSub.isNotEmpty()) {
            evalFull(bestSub, rack, ctx, collectRiskSlots = true)
            lastRiskSlots
        } else ""
        CoreLog.i("Planner", "alt küme değerlendirmesi (${evals.size} alt küme; EV = harf + bitir + bonus - netRisk; hiç oynamamak EV=0):\n" +
            evals.sortedByDescending { it.second.total }.take(8).joinToString("\n") { (lbl, ev) ->
                "  [$lbl] EV=${CoreLog.f(ev.total)} (harf=${CoreLog.f(ev.letterPts)} bitir=${CoreLog.f(ev.finishBonus)}" +
                    (if (ev.rackBonus > 0) " 6h=${CoreLog.f(ev.rackBonus)}" else "") +
                    " netRisk=${CoreLog.f(ev.risk)} [${CoreLog.f(ev.riskBefore)}→${CoreLog.f(ev.riskAfter)}]" +
                    (if (ev.finishedSlots.isNotEmpty()) " biten=${ev.finishedSlots.joinToString(",")}" else "") + ")"
            } +
            "\n  SEÇİLEN: EV=${CoreLog.f(bestEv)} " + (if (bestSub.isEmpty()) "HİÇBİRİ (pas/değiştir)" else bestSub.joinToString(" ") { "${it.letter}→${cellLabel(it.cell)}" }) +
            (if (chosenRiskAfter.isNotEmpty()) "\n  riskli yuvalar(sonra): $chosenRiskAfter" else ""))
        // 3) Bilgi durumu
        val unknownCells = empties.filter { baseDist[it].isNullOrEmpty() }
        val unknownSlots = st.board.slots.filter { st.emptyIn(it) > 0 && st.cands[it].isNullOrEmpty() }
        val conflictSlots = st.board.slots.filter {
            st.emptyIn(it) > 0 && !st.cands[it].isNullOrEmpty() && baseRefined[it].isNullOrEmpty()
        }

        CoreLog.i("Planner", "bilgi durumu: bilgisiz hücre=${unknownCells.size} [${unknownCells.joinToString(" ") { cellLabel(it) }}] kelimesiz yuva=${unknownSlots.size} [${unknownSlots.joinToString(" ") { slotLabel(it) }}] çelişen yuva=${conflictSlots.size} [${conflictSlots.joinToString(" ") { slotLabel(it) }}]")
        // 4) Her rafta harf için en iyi hücre ihtimali
        val bestP = HashMap<Char, Double>()
        val bestCell = HashMap<Char, CellPos>()
        for (l in rack.distinct()) {
            for (c in empties) {
                val p = baseDist[c]?.get(l) ?: 0.0
                if (p > (bestP[l] ?: 0.0)) { bestP[l] = p; bestCell[l] = c }
            }
        }

        CoreLog.i("Planner", "rafta harf başına en iyi hücre: " + rack.distinct().joinToString("  ") { l -> "$l→${bestCell[l]?.let { c -> cellLabel(c) } ?: "-"} %${((bestP[l] ?: 0.0) * 100).toInt()}" })
        // 5) Harf değiştirme: ölü harfler çoksa ve oyun bu turdan az değer veriyorsa.
        val usedForSwap = bestSub.map { it.letter }.toMutableList()
        val dead = ArrayList<Char>()
        for (l in rack) {
            if (usedForSwap.remove(l)) continue
            if ((bestP[l] ?: 0.0) < 0.2) dead.add(l)
        }
        CoreLog.d("Planner", "harf değiştirme kontrolü: endgame=${ctx.endgame} torba=${ctx.poolSize}(>=2) bilgisizHücre=${unknownCells.size}(<=${cfg.maxUnknownForSwap}) ölüHarfler(${dead.size})=${dead.joinToString("")}")
        var swap: List<Char> = emptyList()
        if (!ctx.endgame && ctx.poolSize >= 2 && unknownCells.size <= cfg.maxUnknownForSwap && dead.size >= 2) {
            val fv = freshValue(rack)
            val gain = dead.size * fv * 0.7
            CoreLog.i("Planner", "ölü harfler (en iyi ihtimal <%20): ${dead.joinToString("")} | tazeHarfDeğeri=${CoreLog.f(fv)} değiştirme kazancı=${CoreLog.f(gain)} vs en iyi EV+0.3=${CoreLog.f(bestEv + 0.3)} → ${if (gain > bestEv + 0.3) "DEĞİŞTİR" else "değiştirme"}")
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
        CoreLog.i("Planner", "SEZGİSEL plan: $hp\n" + lines.joinToString("\n"))
        return hp
    }

    private fun trimLowConfidenceMarginalTiles(
        initial: List<Placement>,
        rack: List<Char>,
        ctx: TurnContext,
        recomputeProbs: (List<Placement>) -> List<Placement>
    ): List<Placement> {
        val cur = initial.toMutableList()
        while (cur.size >= 2) {
            val curTotal = evalFull(cur, rack, ctx).total
            val curTurnTiles = cur.size + currentDrafts
            var dropIdx = -1
            var bestAfterEv = curTotal
            for (i in cur.indices) {
                val pl = cur[i]
                if (pl.p >= 0.65) continue
                val without = cur.filterIndexed { idx, _ -> idx != i }
                val remTurnTiles = without.size + currentDrafts
                if (curTurnTiles >= 6 && remTurnTiles < 6) continue
                val withoutEv = evalFull(recomputeProbs(without), rack, ctx).total
                val marginal = curTotal - withoutEv
                if (marginal < 0.40 && withoutEv >= bestAfterEv - 0.40) {
                    dropIdx = i
                    bestAfterEv = withoutEv
                }
            }
            if (dropIdx < 0) break
            val dropped = cur.removeAt(dropIdx)
            val recomputed = recomputeProbs(cur)
            cur.clear()
            cur.addAll(recomputed)
            CoreLog.i(
                "Planner",
                "düşük güvenli marjinal taş elendi: ${dropped.letter}→${cellLabel(dropped.cell)} (%${(dropped.p * 100).toInt()}, +${CoreLog.f(curTotal - bestAfterEv)} EV)"
            )
        }
        return cur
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
