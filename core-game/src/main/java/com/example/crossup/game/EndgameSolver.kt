package com.example.crossup.game

/**
 * Son 4 tur için TAM BİLGİLİ minimax çözücü.
 * Sonda toplam harf sayısı = boş hücre sayısı olduğundan, rakibin harfleri
 * (boş hücrelerin harfleri - benim rafım) olarak kesin bilinir.
 * Hamle: o turda elindeki harflerden istediğin alt kümeyi doğru yerlere koymak (ya da pas).
 * Puan: harf başına +1; kelimeyi bitiren hamlede o kelimedeki harfler +2'şer (kelimenin tamamı için ayrı puan yok).
 * Değer = (benim puanım - rakibin puanı) farkı; ben maksimize, rakip minimize eder.
 */
@Suppress("LongParameterList")
class EndgameSolver(
    private val letterOf: CharArray,
    private val slotMasks: IntArray,
    @Suppress("UNUSED_PARAMETER") slotLens: IntArray,
    private val seq: BooleanArray,
    myTiles: List<Char>,
    private val bonus5: Int,
    private val bonus6: Int,
    private val allowPass: Boolean = false,
    initialMask: Int = (1 shl letterOf.size) - 1,
    ttBits: Int = DEFAULT_TT_BITS
) {
    class RootMove(val taken: Int, val value: Int, val gain: Int, val n: Int)

    companion object {
        private const val NEG_INF = -1_000_000
        private const val POS_INF = 1_000_000
        private const val FLAG_EXACT = 0L
        private const val FLAG_LOWER = 1L
        private const val FLAG_UPPER = 2L
        private const val MAX_TILES_PER_TURN = 6
        private const val DEFAULT_TT_BITS = 14
        private const val MIN_TT_BITS = 10
        private const val MAX_TT_BITS = 16
        private const val TT_MAX_PROBE = 8
        private const val EMPTY_KEY = -1L
        private const val TT_MISSING = Long.MIN_VALUE
    }

    private val nc = letterOf.size
    private val letters: List<Char> = letterOf.toList().distinct()
    private val nl = letters.size
    private val lidx = IntArray(nc) { letters.indexOf(letterOf[it]) }
    private val myCnt = IntArray(nl)
    private val oppCnt = IntArray(nl)
    private val cellTotals = IntArray(nl)
    private val lastNeed = IntArray(nl)
    private val availBuf = Array(seq.size + 1) { IntArray(nc) }
    private val moveBuf = Array(seq.size + 1) { LongArray(256) }
    private val activeNeedBuf = IntArray(slotMasks.size)
    private val activeBonusBuf = IntArray(slotMasks.size)
    private var myTotal = 0
    private var oppTotal = 0

    private val ttCap = 1 shl ttBits.coerceIn(MIN_TT_BITS, MAX_TT_BITS)
    private val ttMask = ttCap - 1

    /** Açık adreslemeli ilkel transposition table: key -> (value << 2) | boundFlag. */
    private val ttKeys = LongArray(ttCap).apply { fill(EMPTY_KEY) }
    private val ttVals = LongArray(ttCap)
    private var collectRootMoves = false
    private var lastRootMask = 0
    val rootMoves = ArrayList<RootMove>()

    init {
        require(nc <= 14) { "EndgameSolver supports at most 14 empty cells, got $nc" }
        for (i in 0 until nc) {
            if (((initialMask shr i) and 1) == 1) cellTotals[lidx[i]]++
        }
        applyHand(myTiles)
    }

    private fun applyHand(myTiles: List<Char>) {
        myCnt.fill(0)
        var mt = 0
        for (t in myTiles) {
            val k = letters.indexOf(t)
            if (k >= 0) {
                myCnt[k]++
                mt++
            }
        }
        var ot = 0
        for (k in 0 until nl) {
            val oc = maxOf(0, cellTotals[k] - myCnt[k])
            oppCnt[k] = oc
            ot += oc
        }
        myTotal = mt
        oppTotal = ot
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

    private fun ttHash(k: Long): Int {
        var h = k xor (k ushr 33)
        h *= 0x62a9d9ed799705f5L
        return ((h xor (h ushr 28)).toInt()) and ttMask
    }

    private fun ttGet(k: Long): Long {
        val start = ttHash(k)
        for (i in 0 until TT_MAX_PROBE) {
            val slot = (start + i) and ttMask
            val tk = ttKeys[slot]
            if (tk == k) return ttVals[slot]
            if (tk == EMPTY_KEY) return TT_MISSING
        }
        return TT_MISSING
    }

    private fun ttPut(k: Long, packed: Long) {
        val start = ttHash(k)
        for (i in 0 until TT_MAX_PROBE) {
            val slot = (start + i) and ttMask
            val tk = ttKeys[slot]
            if (tk == k || tk == EMPTY_KEY) {
                ttKeys[slot] = k
                ttVals[slot] = packed
                return
            }
        }
        val vic = (start + (k.toInt() and (TT_MAX_PROBE - 1))) and ttMask
        ttKeys[vic] = k
        ttVals[vic] = packed
    }

    private fun tryLastTurnFast(mask: Int, isMe: Boolean): Int? {
        val cnt = if (isMe) myCnt else oppCnt
        lastNeed.fill(0)
        var availMask = 0
        var availCount = 0
        for (pos in 0 until nc) {
            if (((mask shr pos) and 1) == 1) {
                val li = lidx[pos]
                if (cnt[li] > 0) {
                    availMask = availMask or (1 shl pos)
                    availCount++
                    lastNeed[li]++
                }
            }
        }
        if (availCount == 0) return 0
        if (availCount > MAX_TILES_PER_TURN) return null
        for (li in 0 until nl) {
            if (lastNeed[li] > cnt[li]) return null
        }
        val g = points(availMask, availCount, mask)
        return if (isMe) g else -g
    }

    private fun isTtCut(flag: Long, ttVal: Int, alpha: Int, beta: Int): Boolean =
        flag == FLAG_EXACT ||
            (flag == FLAG_LOWER && ttVal >= beta) ||
            (flag == FLAG_UPPER && ttVal <= alpha)

    private fun tryImmediateFinish(mask: Int, remCount: Int, isMe: Boolean): Int? {
        val curTotal = if (isMe) myTotal else oppTotal
        val otherTotal = if (isMe) oppTotal else myTotal
        if (otherTotal != 0 || curTotal != remCount || curTotal !in 1..MAX_TILES_PER_TURN) return null
        val g = points(mask, curTotal, mask)
        return if (isMe) g else -g
    }

    private fun solve(mask: Int, idx: Int, alpha0: Int, beta0: Int): Int {
        if (idx >= seq.size || mask == 0) return 0
        val isMe = seq[idx]
        val remCount = mask.countOneBits()
        tryImmediateFinish(mask, remCount, isMe)?.let { return it }
        if (idx == seq.size - 1 && !(idx == 0 && collectRootMoves)) {
            tryLastTurnFast(mask, isMe)?.let { return it }
        }
        val k = key(mask, idx)
        var alpha = alpha0
        var beta = beta0
        val hit = ttGet(k)
        if (hit != TT_MISSING) {
            val vHit = (hit shr 2).toInt()
            val flag = hit and 3L
            if (isTtCut(flag, vHit, alpha0, beta0)) return vHit
            if (flag == FLAG_LOWER && vHit > alpha) alpha = vHit
            else if (flag == FLAG_UPPER && vHit < beta) beta = vHit
        }
        val start = if (isMe) NEG_INF else POS_INF
        val v = if (remCount >= 5) {
            searchOrdered(mask, idx, isMe, alpha, beta)
        } else {
            search(0, mask, idx, 0, 0, isMe, start, alpha, beta)
        }
        val flag = when {
            v <= alpha0 -> FLAG_UPPER
            v >= beta0 -> FLAG_LOWER
            else -> FLAG_EXACT
        }
        ttPut(k, (v.toLong() shl 2) or flag)
        return v
    }

    private fun hasPlayableMove(mask: Int, isMe: Boolean): Boolean {
        val cnt = if (isMe) myCnt else oppCnt
        for (pos in 0 until nc) {
            if (((mask shr pos) and 1) == 1 && cnt[lidx[pos]] > 0) return true
        }
        return false
    }

    private fun search(
        pos: Int,
        mask: Int,
        idx: Int,
        taken: Int,
        n: Int,
        isMe: Boolean,
        best0: Int,
        alpha0: Int,
        beta0: Int
    ): Int {
        if (pos == nc) {
            if (n == 0 && !allowPass && hasPlayableMove(mask, isMe)) return best0
            val gain = points(taken, n, mask)
            val nextMask = mask and taken.inv()
            val child = if (idx == 0 && collectRootMoves) {
                // Kök hamlelerin her biri için tam minimax değeri gerekir (valueOf / stratejik sakla açıklaması).
                solve(nextMask, idx + 1, NEG_INF, POS_INF)
            } else {
                val cAlpha = if (isMe) alpha0 - gain else alpha0 + gain
                val cBeta = if (isMe) beta0 - gain else beta0 + gain
                solve(nextMask, idx + 1, cAlpha, cBeta)
            }
            val v = (if (isMe) gain else -gain) + child
            if (idx == 0 && collectRootMoves) rootMoves.add(RootMove(taken, v, gain, n))
            return if (isMe) maxOf(best0, v) else minOf(best0, v)
        }

        var best = best0
        var alpha = alpha0
        var beta = beta0

        // Hamle sıralaması: önce harf koymayı dene (kelime bitirme / 6 harf bonusu erken bulunur -> daha fazla alpha-beta budaması).
        if (n < MAX_TILES_PER_TURN && ((mask shr pos) and 1) == 1) {
            val li = lidx[pos]
            val cnt = if (isMe) myCnt else oppCnt
            if (cnt[li] > 0) {
                addTotal(isMe, -1)
                cnt[li]--
                best = search(pos + 1, mask, idx, taken or (1 shl pos), n + 1, isMe, best, alpha, beta)
                cnt[li]++
                addTotal(isMe, 1)
                if (idx > 0 || !collectRootMoves) {
                    if (isMe) {
                        if (best > alpha) alpha = best
                        if (alpha >= beta) return best
                    } else {
                        if (best < beta) beta = best
                        if (alpha >= beta) return best
                    }
                }
            }
        }
        best = search(pos + 1, mask, idx, taken, n, isMe, best, alpha, beta)
        return best
    }

    private fun collectActiveSlots(mask: Int): Int {
        var count = 0
        for (s in slotMasks.indices) {
            val need = slotMasks[s] and mask
            if (need != 0) {
                val cntNeed = need.countOneBits()
                if (cntNeed <= MAX_TILES_PER_TURN) {
                    activeNeedBuf[count] = need
                    activeBonusBuf[count] = cntNeed * (FINISH_LETTER_POINTS - 1)
                    count++
                }
            }
        }
        return count
    }

    private fun pointsFast(taken: Int, n: Int, activeCount: Int): Int {
        if (n == 0) return 0
        var pts = n
        for (si in 0 until activeCount) {
            if ((taken and activeNeedBuf[si]) == activeNeedBuf[si]) {
                pts += activeBonusBuf[si]
            }
        }
        if (n >= 6) pts += bonus6 else if (n == 5) pts += bonus5
        return pts
    }

    private fun searchOrdered(mask: Int, idx: Int, isMe: Boolean, alpha0: Int, beta0: Int): Int {
        val cnt = if (isMe) myCnt else oppCnt
        val avail = availBuf[idx]
        var availCount = 0
        for (pos in 0 until nc) {
            if (((mask shr pos) and 1) == 1 && cnt[lidx[pos]] > 0) avail[availCount++] = pos
        }
        if (availCount == 0) return solve(mask, idx + 1, alpha0, beta0)

        val activeSlotCount = collectActiveSlots(mask)
        var moves = moveBuf[idx]
        var moveCount = 0
        fun collectMoves(ai: Int, taken: Int, n: Int) {
            if (ai == availCount || n == MAX_TILES_PER_TURN) {
                if (n > 0 || allowPass) {
                    val g = pointsFast(taken, n, activeSlotCount)
                    val scoreKey = (g.toLong() shl 20) or (n.toLong() shl 16) or taken.toLong()
                    if (moveCount == moves.size) {
                        moves = moves.copyOf(moves.size * 2)
                        moveBuf[idx] = moves
                    }
                    moves[moveCount++] = scoreKey
                }
                return
            }
            val pos = avail[ai]
            val li = lidx[pos]
            if (cnt[li] > 0) {
                cnt[li]--
                collectMoves(ai + 1, taken or (1 shl pos), n + 1)
                cnt[li]++
            }
            collectMoves(ai + 1, taken, n)
        }
        collectMoves(0, 0, 0)
        if (moveCount == 0) return solve(mask, idx + 1, alpha0, beta0)
        sortMovesAsc(moves, moveCount)

        var best = if (isMe) NEG_INF else POS_INF
        var alpha = alpha0
        var beta = beta0
        for (mi in (moveCount - 1) downTo 0) {
            val packed = moves[mi]
            val taken = (packed and 0xFFFFL).toInt()
            val gain = (packed shr 20).toInt()
            adjustCounts(taken, -1, cnt, isMe)
            val nextMask = mask and taken.inv()
            val v = if (isMe) gain + solve(nextMask, idx + 1, alpha - gain, beta - gain)
            else -gain + solve(nextMask, idx + 1, alpha + gain, beta + gain)
            adjustCounts(taken, 1, cnt, isMe)
            if (isMe) {
                if (v > best) best = v
                if (best > alpha) alpha = best
            } else {
                if (v < best) best = v
                if (best < beta) beta = best
            }
            if (alpha >= beta) break
        }
        return best
    }

    private fun sortMovesAsc(arr: LongArray, size: Int) {
        if (size <= 32) {
            for (i in 1 until size) {
                val key = arr[i]
                var j = i - 1
                while (j >= 0 && arr[j] > key) {
                    arr[j + 1] = arr[j]
                    j--
                }
                arr[j + 1] = key
            }
        } else {
            java.util.Arrays.sort(arr, 0, size)
        }
    }

    private fun addTotal(isMe: Boolean, delta: Int) {
        if (isMe) myTotal += delta else oppTotal += delta
    }

    private fun adjustCounts(taken: Int, delta: Int, cnt: IntArray, isMe: Boolean) {
        var t = taken
        var changed = 0
        while (t != 0) {
            val lsb = t and -t
            val pos = lsb.countTrailingZeroBits()
            cnt[lidx[pos]] += delta
            changed += delta
            t = t xor lsb
        }
        if (isMe) myTotal += changed else oppTotal += changed
    }

    /** Sıra bende (seq[0] = true) iken tüm hamleleri dener; rootMoves dolar. */
    fun solveRoot(mask: Int): Int {
        lastRootMask = mask
        rootMoves.clear()
        collectRootMoves = true
        return try {
            search(0, mask, 0, 0, 0, true, NEG_INF, NEG_INF, POS_INF)
        } finally {
            collectRootMoves = false
        }
    }

    /** seq[0] oyuncusundan (true=ben, false=rakip) itibaren tam alpha-beta minimax değerini döner. */
    fun solveAt(mask: Int): Int {
        collectRootMoves = false
        return solve(mask, 0, NEG_INF, POS_INF)
    }

    /** Aynı alt tahtada farklı el dağılımlarıyla transposition table'ı koruyarak çözer. */
    fun solveAtWithHand(mask: Int, myTiles: List<Char>): Int {
        applyHand(myTiles)
        return solveAt(mask)
    }

    /** En iyi hamle: önce değer, eşitlikte hamle yapmayı koruyarak açgözlü rakip sömürüsü, ardından anlık puan ve çok harf. */
    fun bestRoot(preferGreedyExploit: Boolean = true): RootMove? {
        if (rootMoves.isEmpty()) return null
        val maxVal = rootMoves.maxOf { it.value }
        val tiedAll = rootMoves.filter { it.value == maxVal }
        val tied = tiedAll.filter { it.n > 0 }.ifEmpty { tiedAll }
        if (tied.size == 1 || !preferGreedyExploit || seq.size < 2 || seq[1]) {
            return tied.maxWithOrNull(compareBy<RootMove> { it.gain }.thenBy { it.n })
        }
        var best: RootMove? = null
        var bestExploit = Int.MIN_VALUE
        for (m in tied) {
            val exploit = greedyExploitScore(m)
            if (isBetterRoot(m, exploit, best, bestExploit)) {
                best = m
                bestExploit = exploit
            }
        }
        return best
    }

    private fun isBetterRoot(m: RootMove, exploit: Int, best: RootMove?, bestExploit: Int): Boolean {
        if (best == null || exploit != bestExploit) return best == null || exploit > bestExploit
        if (m.gain != best.gain) return m.gain > best.gain
        return m.n > best.n
    }

    private fun greedyExploitScore(m: RootMove): Int {
        val nextMask = lastRootMask and m.taken.inv()
        if (nextMask == 0 || oppTotal == 0) return m.value
        adjustCounts(m.taken, -1, myCnt, true)
        return try {
            val (maxOppGain, greedyTakens) = collectGreedyOppTakens(nextMask)
            if (greedyTakens.isEmpty()) {
                m.gain + solve(nextMask, 2, NEG_INF, POS_INF)
            } else {
                var worstAfter = Int.MAX_VALUE
                for (oppTaken in greedyTakens) {
                    adjustCounts(oppTaken, -1, oppCnt, false)
                    val sub = solve(nextMask and oppTaken.inv(), 2, NEG_INF, POS_INF)
                    adjustCounts(oppTaken, 1, oppCnt, false)
                    val tot = m.gain - maxOppGain + sub
                    if (tot < worstAfter) worstAfter = tot
                }
                worstAfter
            }
        } finally {
            adjustCounts(m.taken, 1, myCnt, true)
        }
    }

    private fun collectGreedyOppTakens(nextMask: Int): Pair<Int, List<Int>> {
        val avail = availBuf[1]
        var availCount = 0
        for (pos in 0 until nc) {
            if (((nextMask shr pos) and 1) == 1 && oppCnt[lidx[pos]] > 0) avail[availCount++] = pos
        }
        if (availCount == 0) return 0 to emptyList()
        val activeSlots = collectActiveSlots(nextMask)
        var maxOppGain = -1
        val greedyTakens = ArrayList<Int>(4)
        fun collectOpp(ai: Int, taken: Int, n: Int) {
            if (ai == availCount || n == MAX_TILES_PER_TURN) {
                if (n == 0) return
                val g = pointsFast(taken, n, activeSlots)
                if (g > maxOppGain) {
                    maxOppGain = g
                    greedyTakens.clear()
                    greedyTakens.add(taken)
                } else if (g == maxOppGain && greedyTakens.size < 16) {
                    greedyTakens.add(taken)
                }
                return
            }
            val pos = avail[ai]
            val li = lidx[pos]
            if (oppCnt[li] > 0) {
                oppCnt[li]--
                collectOpp(ai + 1, taken or (1 shl pos), n + 1)
                oppCnt[li]++
            }
            collectOpp(ai + 1, taken, n)
        }
        collectOpp(0, 0, 0)
        return maxOppGain to greedyTakens
    }

    fun valueOf(taken: Int): Int? {
        for (m in rootMoves) if (m.taken == taken) return m.value
        return null
    }
}
