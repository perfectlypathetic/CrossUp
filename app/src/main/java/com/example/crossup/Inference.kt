package com.example.crossup.game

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

    private fun fits(slot: WordSlot, w: String, fixed: Map<CellPos, Char>): Boolean {
        if (w.length != slot.length) return false
        for (i in slot.cells.indices) {
            val f = fixed[slot.cells[i]]
            if (f != null && !boardLetterFits(f, w[i])) return false
        }
        return true
    }

    /** fixed: known + (planlayıcının "doğru" varsaydığı harfler). */
    fun refine(fixed: Map<CellPos, Char>): Map<WordSlot, List<Candidate>> {
        var cur: Map<WordSlot, List<Candidate>> = st.board.slots.associateWith { s ->
            (st.cands[s] ?: emptyList()).filter { fits(s, it.word.uppercase(TR), fixed) }
        }
        repeat(3) {
            // Hücre başına: her (adayı olan) yuvanın o hücreye izin verdiği harf kümeleri.
            val sets = HashMap<CellPos, MutableList<Set<Char>>>()
            for ((s, list) in cur) {
                if (list.isEmpty()) continue
                // Yalnızca güvenilir kaynaklar (veritabanı veya kullanıcı notu) kesişen yuvaları
                // kesin olarak budar; TDK/AI'ın gürültülü ilk-10 tahminleri birbirini yok etmez.
                if (!list.any { it.fromDb || it.weight > 1.0 }) continue
                val ups = list.map { it.word.uppercase(TR) }
                for (i in s.cells.indices) {
                    val cell = s.cells[i]
                    if (cell in fixed) continue          // harfi zaten belli: budamaya gerek yok
                    sets.getOrPut(cell) { ArrayList() }.add(ups.map { it[i] }.toSet())
                }
            }
            val allowed = HashMap<CellPos, Set<Char>>()
            for ((cell, l) in sets) {
                if (l.size < 2) continue
                val inter = l.reduce { a, b -> a intersect b }
                if (inter.isNotEmpty()) allowed[cell] = inter   // boşsa: çelişki, budama yok
            }
            cur = cur.mapValues { (s, list) ->
                list.filter { c ->
                    val w = c.word.uppercase(TR)
                    s.cells.indices.all { i -> allowed[s.cells[i]]?.contains(w[i]) ?: true }
                }
            }
        }
        return cur
    }

    /** Hücre için harf olasılık dağılımı; hiçbir yuvadan bilgi yoksa boş map. */
    fun cellDist(p: CellPos, refined: Map<WordSlot, List<Candidate>>): Map<Char, Double> {
        val dists = ArrayList<Pair<Boolean, Map<Char, Double>>>()
        for (s in st.slotsAt(p)) {
            val list = refined[s] ?: continue
            if (list.isEmpty()) continue
            val i = s.cells.indexOf(p)
            val total = list.sumOf { it.weight }
            if (total <= 0) continue
            val m = HashMap<Char, Double>()
            for (c in list) m.merge(c.word.uppercase(TR)[i], c.weight / total, Double::plus)
            dists.add(list.any { it.fromDb } to m)
        }
        if (dists.isEmpty()) return emptyMap()
        if (dists.size == 1) return dists[0].second

        var prod: Map<Char, Double> = dists[0].second
        for (k in 1 until dists.size) {
            val m = dists[k].second
            prod = prod.keys.intersect(m.keys).associateWith { prod[it]!! * m[it]!! }
        }
        val z = prod.values.sum()
        if (z > 0) return prod.mapValues { it.value / z }

        // Çelişki: yuvalar bu hücrede uyuşmuyor. Veritabanından gelen yuvaya öncelik ver,
        // eşitlikte en emin yuvaya (tepe olasılığı en yüksek) güven; rakip yuva kadar indirim yap.
        val sorted = dists.sortedWith(
            compareByDescending<Pair<Boolean, Map<Char, Double>>> { it.first }
                .thenByDescending { it.second.values.maxOrNull() ?: 0.0 }
        )
        val rivalMax = sorted[1].second.values.maxOrNull() ?: 0.0
        val f = 1.0 - 0.5 * rivalMax
        return sorted[0].second.mapValues { it.value * f }
    }
}
