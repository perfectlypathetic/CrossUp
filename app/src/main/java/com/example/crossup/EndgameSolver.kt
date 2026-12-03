package com.example.crossup.game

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
