package com.example.crossup.game

import com.example.crossup.GameLog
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
    }

    private fun fits(slot: WordSlot, w: String, fixed: Map<CellPos, Char>): Boolean {
        if (w.length != slot.length) return false
        for (i in slot.cells.indices) {
            val f = fixed[slot.cells[i]]
            if (f != null && !boardLetterFits(f, w[i])) return false
        }
        return true
    }

    private fun slotLab(s: WordSlot) = "${if (s.dir == Dir.ACROSS) "→" else "↓"}(${s.clueCell.r + 1},${s.clueCell.c + 1})×${s.length}"

    /** fixed: known + (planlayıcının "doğru" varsaydığı harfler). */
    fun refine(fixed: Map<CellPos, Char>, logDetails: Boolean = false): Map<WordSlot, List<Candidate>> {
        val rawMap = st.board.slots.associateWith { s -> st.cands[s] ?: emptyList() }
        var cur: Map<WordSlot, List<Candidate>> = st.board.slots.associateWith { s ->
            val orig = rawMap[s]!!
            val kept = orig.filter { fits(s, it.word.uppercase(TR), fixed) }
            if (logDetails && orig.isNotEmpty() && kept.size < orig.size) {
                val pat = s.cells.map { fixed[it] ?: '?' }.joinToString("")
                val dropped = orig.filter { it !in kept }.take(4).joinToString(",") { it.word }
                if (kept.isEmpty()) GameLog.w("Inference", "tahta filtresi ${slotLab(s)} desen=$pat tüm ${orig.size} adayı eledi [$dropped]")
                else GameLog.d("Inference", "tahta filtresi ${slotLab(s)} desen=$pat: ${orig.size}→${kept.size} (elenen: $dropped)")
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
                    GameLog.w("Inference", "arc çelişkisi @(${cell.r + 1},${cell.c + 1}): $desc → kesişim boş, budama yapılmadı")
                }
            }
            cur = cur.mapValues { (s, list) ->
                val filtered = list.filter { c ->
                    val w = c.word.uppercase(TR)
                    s.cells.indices.all { i -> allowed[s.cells[i]]?.contains(w[i]) ?: true }
                }
                if (logDetails && filtered.size < list.size) {
                    val dropped = list.filter { it !in filtered }.take(4).joinToString(",") { it.word }
                    GameLog.d("Inference", "arc budama (geçiş ${pass + 1}) ${slotLab(s)}: ${list.size}→${filtered.size} (elenen: $dropped | kalan: ${filtered.take(4).joinToString(",") { it.word }})")
                }
                filtered
            }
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
            dists.add(Triple(s, list.any { it.fromDb || it.weight > 1.0 }, m))
        }
        if (dists.isEmpty()) {
            val note = st.cellNotes[p]
            return if (note != null) mapOf(note to 1.0) else emptyMap()
        }
        if (dists.size == 1) return dists[0].third

        var prod: Map<Char, Double> = dists[0].third
        for (k in 1 until dists.size) {
            val m = dists[k].third
            prod = prod.keys.intersect(m.keys).associateWith { prod[it]!! * m[it]!! }
        }
        val z = prod.values.sum()
        if (z > 0) {
            // Güvenilir kaynak (DB veya kullanıcı notu) yoksa çok küçük kesişim (z < 0.20),
            // gürültülü TDK tahminlerinin tesadüfi çakışmasını %80-%100 kesinlik gibi şişirmemeli.
            val anyTrusted = dists.any { it.second }
            val conf = if (!anyTrusted && z < UNTRUSTED_Z_FULL) z / UNTRUSTED_Z_FULL else 1.0
            val norm = prod.mapValues { (it.value / z) * conf }
            if (logConflict && (z < 0.25 || conf < 1.0)) {
                val perSlot = dists.joinToString(" & ") { (s, _, m) ->
                    "${slotLab(s)}:[${m.entries.sortedByDescending { it.value }.take(2).joinToString(",") { "${it.key}:${(it.value * 100).toInt()}%" }}]"
                }
                val resTxt = norm.entries.sortedByDescending { it.value }.take(3).joinToString(" ") { "${it.key}:${(it.value * 100).toInt()}%" }
                val confTxt = if (conf < 1.0) " güven=${GameLog.f(conf)}" else ""
                GameLog.d("Inference", "kesişim @(${p.r + 1},${p.c + 1}) z=${GameLog.f(z)}$confTxt: $perSlot → $resTxt")
            }
            return norm
        }

        // Çelişki: yuvalar bu hücrede uyuşmuyor. Veritabanından gelen yuvaya öncelik ver,
        // eşitlikte en emin yuvaya (tepe olasılığı en yüksek) güven; rakip yuva kadar indirim yap.
        val sorted = dists.sortedWith(
            compareByDescending<Triple<WordSlot, Boolean, Map<Char, Double>>> { it.second }
                .thenByDescending { it.third.values.maxOrNull() ?: 0.0 }
        )
        val rivalMax = sorted[1].third.values.maxOrNull() ?: 0.0
        val f = 1.0 - 0.5 * rivalMax
        if (logConflict) {
            val desc = sorted.joinToString(" vs ") { (s, db, m) ->
                val top = m.entries.sortedByDescending { it.value }.take(2).joinToString(",") { "${it.key}:${(it.value * 100).toInt()}%" }
                "${slotLab(s)}(db=$db)=$top"
            }
            GameLog.w("Inference", "hücre çelişkisi @(${p.r + 1},${p.c + 1}): $desc → kazanan=${slotLab(sorted[0].first)} indirim=${GameLog.f(f)} (rakipTepe=${GameLog.f(rivalMax)})")
        }
        return sorted[0].third.mapValues { it.value * f }
    }
}
