package com.example.crossup.game

import com.example.crossup.logging.CoreLog
import com.example.crossup.parser.*

/**
 * Aday kelimeler + bilinen/varsayılan harflerden hücre başına harf olasılığı çıkarır.
 * Kesişen yuvalar birbirini budar (arc-consistency, 3 geçiş).
 *
 * ÖNEMLİ: İki yuvanın adayları bir hücrede HİÇ uyuşmuyorsa (biri yanlış: hatalı sözlük adayı,
 * yanlış okunmuş yuva uzunluğu vb.) bu hücrede budama YAPILMAZ. Eskiden kesişim boş kalınca
 * iki yuva da tamamen siliniyordu; bu da zincirleme olarak doğru bilinen kelimeleri
 * (ör. kullanıcının yazdığı OTOMAT, sözlükteki YOSUN) yok edip "BİLGİ YOK" dedirtiyordu.
 * Böyle çelişkili hücrelerde [cellDist] daha emin olan yuvaya güvenir.
 */
class Inference(private val st: GameState) {

    companion object {
        private const val UNTRUSTED_Z_FULL = 0.20
        /** Çapraz doğrulaması olmayan tek yuva TDK tanım araması için tavan güven (%72). */
        private const val UNTRUSTED_SINGLE_CAP = 0.72

        /** 1 veya 2+ çapraz/tahta dayanağıyla tek adaya inmiş güvenilmez TDK yuvası tavanları. */
        private const val ANCHORED_SINGLE_CAP_LOW = 0.88
        private const val ANCHORED_SINGLE_CAP_MED = 0.92
        private const val ANCHORED_SINGLE_CAP_HIGH = 0.95
        private const val CROSS_ANCHOR_MIN_PROB = 0.90
        private const val CROSS_ANCHOR_MIN_SLOT_CONF = 0.90
        private const val MIN_RAW_WEIGHT_FULL_ANCHOR = 0.35
        private const val MIN_RAW_WEIGHT_MULTI_ANCHOR = 0.55
        private const val MIN_RAW_WEIGHT_SINGLE_ANCHOR = 0.85

        /** Başka bir hücrede veya bu hücrede çapraz çelişkisi olan güvenilmez TDK yuvası tavanı (%58). */
        private const val UNTRUSTED_CONFLICT_CAP = 0.58

        /** Çapraz DB yuvalarıyla en az 2 kez doğrulanan güvenilmez yuva için yükseltilmiş tavan (%72). */
        private const val CORROBORATED_CONFLICT_CAP = 0.72

        /** Kesişen güvenilmez yuvaların ikisi de düşük güvenilirlikteyse tavan eşiği. */
        private const val LOW_SLOT_CONF_THRESHOLD = 0.35
        private const val LOW_RIVAL_INTERSECT_CAP = 0.72
        private const val UNTRUSTED_NOISY_OR_PRIOR = 0.88
        private const val BP_MIN_RIVAL_CONF = 0.15

        /** Yumuşak inanç yayılımı (soft BP) için güvenilmez/güvenilir rakip gürültü tabanı. */
        private const val BP_EPS_UNTRUSTED = 0.25
        private const val BP_EPS_TRUSTED = 0.05
        private const val BP_PASSES = 2
    }

    private fun isSlotTrusted(list: List<Candidate>): Boolean =
        list.any { it.fromDb || it.fromNote }

    private data class SlotConflict(val rival: WordSlot, val rivalPeak: Double, val rivalTrusted: Boolean)
    private data class BpRival(val trusted: Boolean, val conf: Double, val dist: Map<Char, Double>)

    private var cachedConfRefined: Map<WordSlot, List<Candidate>>? = null
    private var cachedSlotConf: Map<WordSlot, Double> = emptyMap()
    private var cachedTrustedSupport: Map<WordSlot, Int> = emptyMap()
    private var cachedSoftSupport: Map<WordSlot, Int> = emptyMap()
    private var cachedTopRawWeight: Map<WordSlot, Double> = emptyMap()

    /**
     * Kesişen yuvalarla çelişen güvenilmez (DB/not dışı) yuvaların genel güvenilirliğini hesaplar.
     * Bir yuva (ör. TDK'nin hatalı tek adayı) bir veya daha fazla hücrede dik yuvalarla
     * sıfır kesişim veriyorsa, o yuvanın diğer hücrelerde %100 kesinlik üretmesini engeller.
     */
    private fun slotConfidences(refined: Map<WordSlot, List<Candidate>>): Map<WordSlot, Double> {
        if (cachedConfRefined === refined) return cachedSlotConf

        val trusted = HashMap<WordSlot, Boolean>()
        val topRawWeight = HashMap<WordSlot, Double>()
        val slotCellDist = HashMap<WordSlot, Array<Map<Char, Double>>>()
        for ((s, list) in refined) {
            if (list.isEmpty()) continue
            val total = list.sumOf { it.weight }
            if (total <= 0) continue
            trusted[s] = isSlotTrusted(list)
            topRawWeight[s] = list.maxOf { it.weight }.coerceIn(0.35, 1.0)
            slotCellDist[s] = Array(s.length) { i ->
                val m = HashMap<Char, Double>()
                for (c in list) m.merge(c.word.uppercase(TR)[i], c.weight / total, Double::plus)
                m
            }
        }

        val trustedSupport = computeTrustedSupport(slotCellDist, trusted)

        val conflicts = HashMap<WordSlot, MutableList<SlotConflict>>()
        for (p in st.emptyCells()) {
            val active = st.slotsAt(p).filter { it in slotCellDist }
            if (active.size < 2) continue
            for (a in active.indices) {
                val sa = active[a]
                val da = slotCellDist[sa]?.getOrNull(sa.cells.indexOf(p)) ?: continue
                val peakA = da.values.maxOrNull() ?: 0.0
                for (b in a + 1 until active.size) {
                    val sb = active[b]
                    val db = slotCellDist[sb]?.getOrNull(sb.cells.indexOf(p)) ?: continue
                    val hasOverlap = da.keys.any { it in db }
                    if (!hasOverlap) {
                        val peakB = db.values.maxOrNull() ?: 0.0
                        conflicts.getOrPut(sa) { ArrayList() }.add(SlotConflict(sb, peakB, trusted[sb] == true))
                        conflicts.getOrPut(sb) { ArrayList() }.add(SlotConflict(sa, peakA, trusted[sa] == true))
                    }
                }
            }
        }

        if (conflicts.isEmpty()) {
            cachedConfRefined = refined
            cachedSlotConf = emptyMap()
            cachedTrustedSupport = trustedSupport
            cachedSoftSupport = emptyMap()
            cachedTopRawWeight = topRawWeight
            return cachedSlotConf
        }

        val softSupport = computeSoftSupport(slotCellDist, trusted, conflicts)

        val rawConf = HashMap<WordSlot, Double>()
        for (s in slotCellDist.keys) {
            if (trusted[s] == true) {
                rawConf[s] = 1.0
                continue
            }
            var c = 1.0
            for (cf in conflicts[s].orEmpty()) {
                val rivalCred = if (cf.rivalTrusted) 1.0 else (topRawWeight[cf.rival] ?: 1.0).coerceIn(0.45, 1.0)
                val k = if (cf.rivalTrusted) 0.8 else 0.5 * rivalCred
                c *= (1.0 - k * cf.rivalPeak)
            }
            rawConf[s] = c
        }

        val finalConf = HashMap<WordSlot, Double>()
        for (s in slotCellDist.keys) {
            if (trusted[s] == true) {
                finalConf[s] = 1.0
                continue
            }
            val mySup = trustedSupport[s] ?: 0
            val myRaw = rawConf[s] ?: 1.0
            val myScore = myRaw * (1.0 + 0.45 * mySup)
            var c = 1.0
            for (cf in conflicts[s].orEmpty()) {
                val rRaw = rawConf[cf.rival] ?: 1.0
                val rSup = trustedSupport[cf.rival] ?: 0
                val rScore = rRaw * (1.0 + 0.45 * rSup)
                val rivalCred = if (cf.rivalTrusted) 1.0 else (topRawWeight[cf.rival] ?: 1.0).coerceIn(0.45, 1.0)
                val k = if (cf.rivalTrusted) 0.8 else 0.5 * rivalCred
                val isClearLoser = cf.rivalTrusted || rScore > myScore + 0.15
                val eff = if (!cf.rivalTrusted && myScore > rScore) {
                    val supGap = (mySup - rSup).coerceAtLeast(0)
                    (cf.rivalPeak * rRaw) / (1.0 + 0.45 * supGap)
                } else cf.rivalPeak
                c *= (1.0 - k * eff)
                if (isClearLoser) {
                    c *= if (cf.rivalTrusted) 0.55 else 0.70
                }
            }
            if (c < 0.999) finalConf[s] = c
        }

        cachedConfRefined = refined
        cachedSlotConf = finalConf
        cachedTrustedSupport = trustedSupport
        cachedSoftSupport = softSupport
        cachedTopRawWeight = topRawWeight
        return finalConf
    }

    private fun computeSoftSupport(
        slotCellDist: Map<WordSlot, Array<Map<Char, Double>>>,
        trusted: Map<WordSlot, Boolean>,
        conflicts: Map<WordSlot, MutableList<SlotConflict>>
    ): Map<WordSlot, Int> {
        val out = HashMap<WordSlot, Int>()
        for ((s, distsArr) in slotCellDist) {
            if (trusted[s] == true) continue
            var sup = 0
            for (i in s.cells.indices) {
                val cell = s.cells[i]
                val topCh = distsArr[i].maxByOrNull { it.value }?.key ?: continue
                val knownCh = st.known[cell]
                if (knownCh != null) {
                    if (boardLetterFits(knownCh, topCh)) sup++
                    continue
                }
                val supported = st.slotsAt(cell).any { r ->
                    if (r == s || !conflicts[r].isNullOrEmpty()) return@any false
                    val rd = slotCellDist[r]?.getOrNull(r.cells.indexOf(cell)) ?: return@any false
                    val peak = rd.values.maxOrNull() ?: 0.0
                    peak >= 0.80 && (rd[topCh] ?: 0.0) >= 0.80
                }
                if (supported) sup++
            }
            out[s] = sup
        }
        return out
    }

    private fun computeTrustedSupport(
        slotCellDist: Map<WordSlot, Array<Map<Char, Double>>>,
        trusted: Map<WordSlot, Boolean>
    ): Map<WordSlot, Int> {
        val out = HashMap<WordSlot, Int>()
        for ((s, distsArr) in slotCellDist) {
            if (trusted[s] == true) continue
            var sup = 0
            for (i in s.cells.indices) {
                val cell = s.cells[i]
                val topCh = distsArr[i].maxByOrNull { it.value }?.key ?: continue
                val knownCh = st.known[cell]
                if (knownCh != null) {
                    if (boardLetterFits(knownCh, topCh)) sup++
                    continue
                }
                for (r in st.slotsAt(cell)) {
                    if (r == s || trusted[r] != true) continue
                    val rd = slotCellDist[r]?.getOrNull(r.cells.indexOf(cell)) ?: continue
                    if ((rd[topCh] ?: 0.0) >= 0.5) sup++
                }
            }
            out[s] = sup
        }
        return out
    }

    private fun isCrossAnchoredCell(
        c: CellPos,
        expectedCh: Char,
        ownerSlot: WordSlot,
        refined: Map<WordSlot, List<Candidate>>,
        slotConf: Map<WordSlot, Double>
    ): Boolean {
        for (other in st.slotsAt(c)) {
            if (other == ownerSlot || (slotConf[other] ?: 1.0) < CROSS_ANCHOR_MIN_SLOT_CONF) continue
            val list = refined[other].orEmpty()
            if (list.isEmpty()) continue
            val total = list.sumOf { it.weight }
            if (total <= 0.0) continue
            val idx = other.cells.indexOf(c)
            var matchW = 0.0
            for (cand in list) {
                if (boardLetterFits(cand.word.uppercase(TR)[idx], expectedCh)) matchW += cand.weight
            }
            if (matchW / total >= CROSS_ANCHOR_MIN_PROB) return true
        }
        return false
    }

    private fun corroboratedSingleCap(
        s: WordSlot,
        p: CellPos,
        refined: Map<WordSlot, List<Candidate>>,
        slotConf: Map<WordSlot, Double>
    ): Double {
        if ((slotConf[s] ?: 1.0) < 0.999) return UNTRUSTED_CONFLICT_CAP
        val list = refined[s] ?: return UNTRUSTED_SINGLE_CAP
        if (list.size != 1) return UNTRUSTED_SINGLE_CAP
        val rawW = cachedTopRawWeight[s] ?: 0.0
        val word = list[0].word.uppercase(TR)
        var filledAnchors = 0
        var crossAnchors = 0
        for (i in s.cells.indices) {
            val c = s.cells[i]
            if (c == p) continue
            if (st.isFilled(c)) {
                filledAnchors++
            } else if (isCrossAnchoredCell(c, word[i], s, refined, slotConf)) {
                crossAnchors++
            }
        }
        val totalAnchors = filledAnchors + crossAnchors
        val allOthersAnchored = totalAnchors >= 2 && totalAnchors >= s.cells.size - 1
        return when {
            (filledAnchors >= 2 || allOthersAnchored) && rawW >= MIN_RAW_WEIGHT_FULL_ANCHOR -> ANCHORED_SINGLE_CAP_HIGH
            totalAnchors >= 2 && rawW >= MIN_RAW_WEIGHT_MULTI_ANCHOR -> ANCHORED_SINGLE_CAP_MED
            totalAnchors == 1 && rawW >= MIN_RAW_WEIGHT_SINGLE_ANCHOR -> ANCHORED_SINGLE_CAP_LOW
            else -> UNTRUSTED_SINGLE_CAP
        }
    }

    private fun fits(slot: WordSlot, w: String, fixed: Map<CellPos, Char>): Boolean {
        if (w.length != slot.length) return false
        for (i in slot.cells.indices) {
            val cell = slot.cells[i]
            val f = fixed[cell]
            if (f != null && !boardLetterFits(f, w[i])) return false
            if (f == null && st.isForbidden(cell, w[i])) return false
        }
        return true
    }

    private fun slotLab(s: WordSlot) = "${if (s.dir == Dir.ACROSS) "→" else "↓"}(${s.clueCell.r + 1},${s.clueCell.c + 1})×${s.length}"

    /** fixed: known + (planlayıcının "doğru" varsaydığı harfler). */
    fun refine(fixed: Map<CellPos, Char>, logDetails: Boolean = false): Map<WordSlot, List<Candidate>> {
        val rawMap = st.board.slots.associateWith { s -> st.cands[s] ?: emptyList() }
        var cur: Map<WordSlot, List<Candidate>> = st.board.slots.associateWith { s ->
            val orig = rawMap[s].orEmpty()
            val kept = orig.filter { fits(s, it.word.uppercase(TR), fixed) }
            if (logDetails && orig.isNotEmpty() && kept.size < orig.size) {
                val pat = s.cells.map { fixed[it] ?: '?' }.joinToString("")
                val dropped = orig.filter { it !in kept }.take(4).joinToString(",") { it.word }
                if (kept.isEmpty()) CoreLog.w("Inference", "tahta filtresi ${slotLab(s)} desen=$pat tüm ${orig.size} adayı eledi [$dropped]")
                else CoreLog.d("Inference", "tahta filtresi ${slotLab(s)} desen=$pat: ${orig.size}→${kept.size} (elenen: $dropped)")
            }
            kept
        }
        repeat(3) { pass ->
            // Hücre başına: her (adayı olan) yuvanın o hücreye izin verdiği harf kümeleri.
            val sets = HashMap<CellPos, MutableList<Pair<WordSlot, Set<Char>>>>()
            for ((s, list) in cur) {
                if (list.isEmpty()) continue
                // Yalnızca güvenilir kaynaklar (veritabanı veya kullanıcı notu) kesişen yuvaları
                // kesin olarak budar; TDK'nin gürültülü ilk-10 tahminleri birbirini yok etmez.
                if (!list.any { it.fromDb || it.weight > 1.0 }) continue
                val ups = list.map { it.word.uppercase(TR) }
                for (i in s.cells.indices) {
                    val cell = s.cells[i]
                    if (cell in fixed) continue          // harfi zaten belli: budamaya gerek yok
                    sets.getOrPut(cell) { ArrayList() }.add(s to ups.map { it[i] }.toSet())
                }
            }
            val allowed = HashMap<CellPos, Set<Char>>()
            for ((cell, l) in sets) {
                if (l.isEmpty()) continue
                val inter = l.map { it.second }.reduce { a, b -> a intersect b }
                if (inter.isNotEmpty()) {
                    allowed[cell] = inter
                } else if (logDetails && pass == 0) {
                    val desc = l.joinToString(" vs ") { "${slotLab(it.first)}=${it.second.sorted().joinToString("")}" }
                    CoreLog.w("Inference", "arc çelişkisi @(${cell.r + 1},${cell.c + 1}): $desc → kesişim boş, budama yapılmadı")
                }
            }
            cur = cur.mapValues { (s, list) ->
                val filtered = list.filter { c ->
                    val w = c.word.uppercase(TR)
                    s.cells.indices.all { i -> allowed[s.cells[i]]?.contains(w[i]) ?: true }
                }
                if (logDetails && filtered.size < list.size) {
                    val dropped = list.filter { it !in filtered }.take(4).joinToString(",") { it.word }
                    CoreLog.d("Inference", "arc budama (geçiş ${pass + 1}) ${slotLab(s)}: ${list.size}→${filtered.size} (elenen: $dropped | kalan: ${filtered.take(4).joinToString(",") { it.word }})")
                }
                filtered
            }
        }
        cur = softBeliefPropagate(cur, fixed)
        return cur
    }

    /**
     * Yumuşak olasılıksal inanç yayılımı (damped loopy belief propagation).
     * Kesişen TDK yuvaları birbirini kesin olarak silmeden (gürültü tabanı eps > 0),
     * uyuşan kelimelerin ağırlığını güçlendirip uyuşmayanları bastırır; böylece
     * tahta genelinde zincirleme çapraz doğrulama sağlanır.
     */
    private fun softBeliefPropagate(
        initial: Map<WordSlot, List<Candidate>>,
        fixed: Map<CellPos, Char>
    ): Map<WordSlot, List<Candidate>> {
        var cur = initial
        repeat(BP_PASSES) {
            val bpConf = slotConfidences(cur)
            val trusted = HashMap<WordSlot, Boolean>(cur.size * 2)
            val slotDists = HashMap<WordSlot, Array<Map<Char, Double>>>(cur.size * 2)
            for ((s, list) in cur) {
                if (list.isEmpty()) continue
                val total = list.sumOf { it.weight }
                if (total <= 0.0) continue
                trusted[s] = isSlotTrusted(list)
                slotDists[s] = Array(s.length) { i ->
                    val m = HashMap<Char, Double>()
                    for (c in list) m.merge(c.word.uppercase(TR)[i], c.weight / total, Double::plus)
                    m
                }
            }
            if (slotDists.size < 2) return cur

            val next = HashMap<WordSlot, List<Candidate>>(cur.size * 2)
            for ((s, list) in cur) {
                if (list.size < 2) {
                    next[s] = list
                    continue
                }
                val origSum = list.sumOf { it.weight }
                if (origSum <= 0.0) {
                    next[s] = list
                    continue
                }
                // Kesişen rakipleri hücre bazında önceden topla.
                val crossRivals = arrayOfNulls<List<BpRival>>(s.length)
                var hasAnyRival = false
                for (i in s.cells.indices) {
                    val cell = s.cells[i]
                    if (cell in fixed) continue
                    val rivals = ArrayList<BpRival>(2)
                    for (r in st.slotsAt(cell)) {
                        if (r == s) continue
                        val rd = slotDists[r] ?: continue
                        val ri = r.cells.indexOf(cell)
                        if (ri in rd.indices) {
                            rivals.add(BpRival(trusted[r] == true, bpConf[r] ?: 1.0, rd[ri]))
                        }
                    }
                    if (rivals.isNotEmpty()) {
                        crossRivals[i] = rivals
                        hasAnyRival = true
                    }
                }
                if (!hasAnyRival) {
                    next[s] = list
                    continue
                }
                val newWeights = DoubleArray(list.size)
                var newSum = 0.0
                for (ci in list.indices) {
                    val c = list[ci]
                    val w = c.word.uppercase(TR)
                    var factor = 1.0
                    for (i in s.cells.indices) {
                        val rivals = crossRivals[i] ?: continue
                        val ch = w[i]
                        for (rival in rivals) {
                            val eps = if (rival.trusted) {
                                BP_EPS_TRUSTED
                            } else {
                                1.0 - (1.0 - BP_EPS_UNTRUSTED) * rival.conf.coerceIn(BP_MIN_RIVAL_CONF, 1.0)
                            }
                            val pCross = rival.dist[ch] ?: 0.0
                            factor *= (eps + (1.0 - eps) * pCross)
                        }
                    }
                    val nw = c.weight * factor
                    newWeights[ci] = nw
                    newSum += nw
                }
                if (newSum > 0.0) {
                    val scale = origSum / newSum
                    next[s] = List(list.size) { ci ->
                        val c = list[ci]
                        c.copy(weight = newWeights[ci] * scale)
                    }
                } else {
                    next[s] = list
                }
            }
            cur = next
        }
        return cur
    }

    /** Hücre için harf olasılık dağılımı; hiçbir yuvadan bilgi yoksa boş map. */
    fun cellDist(p: CellPos, refined: Map<WordSlot, List<Candidate>>, logConflict: Boolean = false): Map<Char, Double> {
        val dists = ArrayList<Triple<WordSlot, Boolean, Map<Char, Double>>>()
        for (s in st.slotsAt(p)) {
            val list = refined[s] ?: continue
            if (list.isEmpty()) continue
            val i = s.cells.indexOf(p)
            val total = list.sumOf { it.weight }
            if (total <= 0) continue
            val m = HashMap<Char, Double>()
            for (c in list) m.merge(c.word.uppercase(TR)[i], c.weight / total, Double::plus)
            dists.add(Triple(s, isSlotTrusted(list), m))
        }
        if (dists.isEmpty()) {
            val note = st.cellNotes[p]
            return if (note != null && !st.isForbidden(p, note)) mapOf(note to 1.0) else emptyMap()
        }
        val slotConf = slotConfidences(refined)
        if (dists.size == 1) {
            val (s, isTrusted, m) = dists[0]
            var sc = slotConf[s] ?: 1.0
            if (!isTrusted) {
                sc = minOf(sc, corroboratedSingleCap(s, p, refined, slotConf))
            }
            return if (sc < 0.999) m.mapValues { it.value * sc } else m
        }

        var prod: Map<Char, Double> = dists[0].third
        for (k in 1 until dists.size) {
            val m = dists[k].third
            prod = prod.keys.intersect(m.keys).associateWith { (prod[it] ?: 0.0) * (m[it] ?: 0.0) }
        }
        val z = prod.values.sum()
        if (z > 0) {
            // Güvenilir kaynak (DB veya kullanıcı notu) yoksa:
            // 1) Çok küçük kesişim (z < 0.20) tesadüfi çakışmayı %80-%100 şişirmemeli.
            // 2) Başka hücrelerde çeliştiği için güvenilirliği düşmüş (slotConf) yuvaların
            //    tesadüfen tek harfte kesişmesi de %100 kesinlik üretmemeli.
            val anyTrusted = dists.any { it.second }
            val conf = if (anyTrusted) {
                1.0
            } else {
                val zConf = if (z < UNTRUSTED_Z_FULL) z / UNTRUSTED_Z_FULL else 1.0
                val slotConfs = dists.map { (s, _, _) -> slotConf[s] ?: 1.0 }
                var slotCap = if (slotConfs.all { it < LOW_SLOT_CONF_THRESHOLD }) {
                    slotConfs.maxOrNull() ?: 0.0
                } else {
                    1.0 - slotConfs.fold(1.0) { acc, c -> acc * (1.0 - c * UNTRUSTED_NOISY_OR_PRIOR) }
                }
                if (slotConfs.any { it < 0.50 }) {
                    slotCap = minOf(slotCap, LOW_RIVAL_INTERSECT_CAP)
                }
                minOf(zConf, slotCap)
            }
            val norm = prod.mapValues { (it.value / z) * conf }
            if (logConflict && (z < 0.25 || conf < 1.0)) {
                val perSlot = dists.joinToString(" & ") { (s, _, m) ->
                    val sc = slotConf[s]
                    val scTxt = if (sc != null && sc < 0.999) "(g=${CoreLog.f(sc)})" else ""
                    "${slotLab(s)}$scTxt:[${m.entries.sortedByDescending { it.value }.take(2).joinToString(",") { "${it.key}:${(it.value * 100).toInt()}%" }}]"
                }
                val resTxt = norm.entries.sortedByDescending { it.value }.take(3).joinToString(" ") { "${it.key}:${(it.value * 100).toInt()}%" }
                val confTxt = if (conf < 1.0) " güven=${CoreLog.f(conf)}" else ""
                CoreLog.d("Inference", "kesişim @(${p.r + 1},${p.c + 1}) z=${CoreLog.f(z)}$confTxt: $perSlot → $resTxt")
            }
            return norm
        }

        // Çelişki: yuvalar bu hücrede uyuşmuyor. Veritabanından gelen yuvaya, ardından başka
        // hücrelerde daha az çelişen (güvenilirliği yüksek) yuvaya, eşitlikte tepe olasılığı
        // yüksek yuvaya güven; rakip yuva kadar indirim yap.
        val sorted = dists.sortedWith(
            compareByDescending<Triple<WordSlot, Boolean, Map<Char, Double>>> { it.second }
                .thenByDescending { slotConf[it.first] ?: 1.0 }
                .thenByDescending { cachedTrustedSupport[it.first] ?: 0 }
                .thenByDescending { it.third.values.maxOrNull() ?: 0.0 }
        )
        val winnerTrusted = sorted[0].second
        val winConf = slotConf[sorted[0].first] ?: 1.0
        val winSupport = cachedTrustedSupport[sorted[0].first] ?: 0
        val rivalSupport = cachedTrustedSupport[sorted[1].first] ?: 0
        val winSoftSupport = cachedSoftSupport[sorted[0].first] ?: 0
        val rivalSoftSupport = cachedSoftSupport[sorted[1].first] ?: 0
        val rivalConf = slotConf[sorted[1].first] ?: 1.0
        val rivalMax = (sorted[1].third.values.maxOrNull() ?: 0.0) * rivalConf
        var f = minOf(winConf, 1.0 - 0.5 * rivalMax)
        if (!winnerTrusted) {
            val hasTrustedCorrob = winSupport >= 2 && rivalSupport == 0
            val hasSoftCorrob = winSoftSupport >= 3 && rivalSoftSupport == 0 && winConf >= 0.75 && rivalConf <= 0.60
            val cap = if (hasTrustedCorrob || hasSoftCorrob) CORROBORATED_CONFLICT_CAP else UNTRUSTED_CONFLICT_CAP
            f = minOf(f, cap)
        }
        if (logConflict) {
            val desc = sorted.joinToString(" vs ") { (s, db, m) ->
                val top = m.entries.sortedByDescending { it.value }.take(2).joinToString(",") { "${it.key}:${(it.value * 100).toInt()}%" }
                val sc = slotConf[s] ?: 1.0
                "${slotLab(s)}(db=$db,g=${CoreLog.f(sc)})=$top"
            }
            CoreLog.w("Inference", "hücre çelişkisi @(${p.r + 1},${p.c + 1}): $desc → kazanan=${slotLab(sorted[0].first)} indirim=${CoreLog.f(f)} (rakipTepe=${CoreLog.f(rivalMax)})")
        }
        return sorted[0].third.mapValues { it.value * f }
    }

    /**
     * İki güvenilir (DB/not) yuvanın boş bir hücrede sıfır harf kesişimi verdiği çelişkili yuvaları döner.
     * Birden fazla yuvayla çelişen hatalı kaydı izole eder; 1'e 1 çelişkide her iki yuvayı da döner.
     */
    fun findDbConflictSlots(refined: Map<WordSlot, List<Candidate>>): Set<WordSlot> {
        val dbSlots = refined.filterValues { it.isNotEmpty() && isSlotTrusted(it) }
        if (dbSlots.isEmpty()) return emptySet()
        val cellLetters = HashMap<WordSlot, Array<Set<Char>>>(dbSlots.size * 2)
        for ((s, list) in dbSlots) {
            cellLetters[s] = Array(s.length) { i ->
                list.mapTo(HashSet()) { it.word.uppercase(TR)[i] }
            }
        }
        val conflictCounts = HashMap<WordSlot, Int>()
        val pairs = if (dbSlots.size >= 2) collectDbConflictPairs(cellLetters, conflictCounts) else emptyList()
        val out = HashSet<WordSlot>()
        for ((sa, sb) in pairs) {
            resolveDbConflictPair(sa, sb, conflictCounts, cellLetters, refined, out)
        }
        detectUnsupportedShortDbVsCorroboratedLong(dbSlots, cellLetters, refined, out)
        return out
    }

    private fun collectDbConflictPairs(
        cellLetters: Map<WordSlot, Array<Set<Char>>>,
        conflictCounts: MutableMap<WordSlot, Int>
    ): List<Pair<WordSlot, WordSlot>> {
        val pairs = ArrayList<Pair<WordSlot, WordSlot>>()
        for (p in st.emptyCells()) {
            val active = st.slotsAt(p).filter { it in cellLetters }
            if (active.size < 2) continue
            for (a in active.indices) {
                val sa = active[a]
                val la = cellLetters[sa]?.getOrNull(sa.cells.indexOf(p)) ?: continue
                for (b in a + 1 until active.size) {
                    val sb = active[b]
                    val lb = cellLetters[sb]?.getOrNull(sb.cells.indexOf(p)) ?: continue
                    if (la.none { it in lb }) {
                        pairs.add(sa to sb)
                        conflictCounts[sa] = (conflictCounts[sa] ?: 0) + 1
                        conflictCounts[sb] = (conflictCounts[sb] ?: 0) + 1
                    }
                }
            }
        }
        return pairs
    }

    /**
     * 1-2 harflik görsel/metin DB kaydı (destek=0), kesiştiği 4+ harflik tek-adaylı ve en az 3
     * bağımsız destekli (tahta harfi / kullanıcı notu / kesişen yuva) kelimeyle çelişiyorsa,
     * kısa DB kaydı hatalı eşleşme veya alternatif cevap sayılır (ör. M#4 A#17 AV vs KÖŞEBAŞI).
     */
    private fun detectUnsupportedShortDbVsCorroboratedLong(
        dbSlots: Map<WordSlot, List<Candidate>>,
        dbCellLetters: Map<WordSlot, Array<Set<Char>>>,
        refined: Map<WordSlot, List<Candidate>>,
        out: MutableSet<WordSlot>
    ) {
        for ((shortSlot, shortList) in dbSlots) {
            if (shortSlot.length > 2 || shortSlot in out || shortList.any { it.fromNote }) continue
            val shortLetters = dbCellLetters[shortSlot] ?: continue
            val contradicted = isContradictedByStrongLongWord(shortSlot, shortLetters, dbSlots, refined)
            if (contradicted && slotDbSupport(shortSlot, dbCellLetters, refined) == 0) {
                out.add(shortSlot)
            }
        }
    }

    private fun isContradictedByStrongLongWord(
        shortSlot: WordSlot,
        shortLetters: Array<Set<Char>>,
        dbSlots: Map<WordSlot, List<Candidate>>,
        refined: Map<WordSlot, List<Candidate>>
    ): Boolean {
        for (i in shortSlot.cells.indices) {
            val cell = shortSlot.cells[i]
            if (st.isFilled(cell)) continue
            val sChars = shortLetters[i]
            val strongConflict = st.slotsAt(cell).any { other ->
                other != shortSlot &&
                    other.length >= 4 &&
                    other !in dbSlots &&
                    isStrongSingleWordConflict(other, cell, sChars, refined, shortSlot)
            }
            if (strongConflict) return true
        }
        return false
    }

    private fun isStrongSingleWordConflict(
        other: WordSlot,
        cell: CellPos,
        shortChars: Set<Char>,
        refined: Map<WordSlot, List<Candidate>>,
        excludeSlot: WordSlot
    ): Boolean {
        val oList = refined[other].orEmpty()
        if (oList.size != 1) return false
        val oWord = oList[0].word.uppercase(TR)
        val oi = other.cells.indexOf(cell)
        if (oi !in oWord.indices) return false
        if (shortChars.any { boardLetterFits(it, oWord[oi]) }) return false
        return wordCorroborationSupport(other, oWord, refined, excludeSlot) >= 3
    }

    private fun wordCorroborationSupport(
        slot: WordSlot,
        word: String,
        allCands: Map<WordSlot, List<Candidate>>,
        excludeSlot: WordSlot
    ): Int {
        var sup = 0
        for (i in slot.cells.indices) {
            val cell = slot.cells[i]
            val ch = word[i]
            val knownCh = st.known[cell]
            if (knownCh != null) {
                if (boardLetterFits(knownCh, ch)) sup++
                continue
            }
            val noteCh = st.cellNotes[cell]
            if (noteCh != null && boardLetterFits(noteCh, ch)) {
                sup++
                continue
            }
            for (other in st.slotsAt(cell)) {
                if (other == slot || other == excludeSlot) continue
                val oList = allCands[other].orEmpty()
                if (oList.isEmpty()) continue
                val total = oList.sumOf { it.weight }
                if (total <= 0.0) continue
                val oi = other.cells.indexOf(cell)
                val matchW = oList.sumOf { c ->
                    if (boardLetterFits(ch, c.word.uppercase(TR)[oi])) c.weight else 0.0
                }
                if (matchW / total >= 0.50) {
                    sup++
                    break
                }
            }
        }
        return sup
    }

    private fun resolveDbConflictPair(
        sa: WordSlot,
        sb: WordSlot,
        conflictCounts: Map<WordSlot, Int>,
        cellLetters: Map<WordSlot, Array<Set<Char>>>,
        refined: Map<WordSlot, List<Candidate>>,
        out: MutableSet<WordSlot>
    ) {
        val ca = conflictCounts[sa] ?: 0
        val cb = conflictCounts[sb] ?: 0
        when {
            ca > cb -> out.add(sa)
            cb > ca -> out.add(sb)
            else -> {
                val supA = slotDbSupport(sa, cellLetters, refined)
                val supB = slotDbSupport(sb, cellLetters, refined)
                when {
                    supA >= supB + 2 -> out.add(sb)
                    supB >= supA + 2 -> out.add(sa)
                    else -> { out.add(sa); out.add(sb) }
                }
            }
        }
    }

    private fun slotDbSupport(
        s: WordSlot,
        dbCellLetters: Map<WordSlot, Array<Set<Char>>>,
        allCands: Map<WordSlot, List<Candidate>>
    ): Int {
        val letters = dbCellLetters[s] ?: return 0
        var sup = 0
        for (i in s.cells.indices) {
            val cell = s.cells[i]
            val chs = letters[i]
            val knownCh = st.known[cell]
            if (knownCh != null) {
                if (chs.any { boardLetterFits(knownCh, it) }) sup++
                continue
            }
            for (other in st.slotsAt(cell)) {
                if (other == s) continue
                val oList = allCands[other].orEmpty()
                if (oList.isEmpty()) continue
                val total = oList.sumOf { it.weight }
                if (total <= 0.0) continue
                val oi = other.cells.indexOf(cell)
                val matchW = oList.sumOf { c ->
                    val och = c.word.uppercase(TR)[oi]
                    if (chs.any { boardLetterFits(it, och) }) c.weight else 0.0
                }
                if (matchW / total >= 0.50) sup++
            }
        }
        return sup
    }
}
