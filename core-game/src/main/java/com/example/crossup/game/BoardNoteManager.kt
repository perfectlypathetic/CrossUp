package com.example.crossup.game

import com.example.crossup.logging.CoreLog
import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.ParsedBoard
import java.util.concurrent.ConcurrentHashMap

/**
 * Tahtadaki kullanıcı notlarını, analiz tahmin notlarını, kullanıcının reddettiği harfleri
 * ve önceki hamlede yanlış çıkmış yerleşimleri yönetir (saf Kotlin).
 */
class BoardNoteManager {
    /** Kullanıcının kalem notları (tahmin harfleri). */
    val notes = NoteBook()
    /** Analizin kendi çözdüğü/tahmin ettiği harfler (ekranda yeşil görünür, kullanıcı silebilir). */
    val solvedNotes = NoteBook()
    /** false ise notlar ekranda kalır ama analizde KULLANILMAZ. */
    @Volatile var useNotes = true

    /** Kullanıcının yanlış diye sildiği otomatik çözümler; aynı harf bir sonraki analizde geri gelmez. */
    private val dismissedSolved = ConcurrentHashMap<CellPos, Char>()
    /** Kullanıcının tek tek sildiği yanlış tahmin harfleri; DB dışı TDK adaylarını elemek için de kullanılır. */
    private val rejectedSolved = ConcurrentHashMap<CellPos, MutableSet<Char>>()
    /** Oyuna konulup yanlış çıktığı için geri dönen harfler; o hücreye bir daha önerilmez (DB dahil). */
    private val wrongPlacements = ConcurrentHashMap<CellPos, MutableSet<Char>>()

    fun putUserNote(p: CellPos, ch: Char) {
        notes.put(p, ch)
        solvedNotes.remove(p)
        dismissedSolved.remove(p)
        rejectedSolved.remove(p)
        val u = ch.toString().uppercase(TR)[0]
        wrongPlacements[p]?.let { set ->
            set.remove(u)
            if (set.isEmpty()) wrongPlacements.remove(p)
        }
        CoreLog.d("Notes", "not yazıldı: $ch→(${p.r + 1},${p.c + 1}) toplamNot=${notes.size}")
    }

    fun removeNoteOrSolved(p: CellPos) {
        val oldNote = notes.get(p)
        notes.remove(p)
        val ch = solvedNotes.get(p)
        if (ch != null) {
            dismissedSolved[p] = ch
            rejectedSolved.computeIfAbsent(p) { ConcurrentHashMap.newKeySet() }.add(ch)
            solvedNotes.remove(p)
        }
        CoreLog.d("Notes", "not/çözüm silindi @(${p.r + 1},${p.c + 1}): not=${oldNote ?: "-"} çözüm=${ch ?: "-"} (reddedilen=${dismissedSolved.size})")
    }

    fun clearAll() {
        val n = notes.size
        val s = solvedNotes.size
        notes.clear()
        for ((p, ch) in solvedNotes.snapshot()) dismissedSolved[p] = ch
        rejectedSolved.clear()
        solvedNotes.clear()
        CoreLog.i("Notes", "tüm notlar temizlendi: silinenNot=$n reddedilenÇözüm=$s")
    }

    fun reset() {
        notes.clear()
        solvedNotes.clear()
        dismissedSolved.clear()
        rejectedSolved.clear()
        wrongPlacements.clear()
    }

    fun prune(board: ParsedBoard): Int {
        val removed = notes.prune(board)
        solvedNotes.prune(board)
        pruneEmptyMap(board, dismissedSolved)
        pruneEmptyMap(board, rejectedSolved)
        pruneEmptyMap(board, wrongPlacements)
        return removed
    }

    fun isRejected(p: CellPos, ch: Char): Boolean =
        rejectedSolved[p]?.contains(ch) == true

    /**
     * Önceki planda önerilen harflerden tahtaya yerleşmeyip hâlâ boş kalanları yanlış çıkmış olarak kaydeder;
     * aynı harflerin aynı hücrelere bir daha önerilmesini engellemek için [GameState.forbidden]'i doldurur.
     */
    fun recordWrongPlacementsFromPlan(
        board: ParsedBoard,
        filledSet: Set<CellPos>,
        rack: List<Char>,
        prevPlan: Plan?,
        scoreTracker: ScoreTracker,
        turns: TurnTracker,
        st: GameState
    ): List<Pair<CellPos, Char>> {
        val newlyWrong = ArrayList<Pair<CellPos, Char>>()
        val emptyCellsNow = board.cellsOf(CellKind.EMPTY)
        val soleRemainingCell =
            if (emptyCellsNow.size == 1 && rack.size == 1 && board.orangeSkipped == 0) emptyCellsNow[0] else null
        if (scoreTracker.turnChanged && scoreTracker.lastIPlayed && !scoreTracker.lastWasMidTurnDraft &&
            prevPlan != null && prevPlan.placements.isNotEmpty()
        ) {
            val oldPlanCells = prevPlan.placements.map { it.cell }.toSet()
            val ignoredPlan = scoreTracker.lastMineCells.isNotEmpty() && scoreTracker.lastMineCells.none { it in oldPlanCells }
            val waitForOppInEndgame = turns.endgame && !turns.nextIsMine && scoreTracker.lastMineCells.isEmpty()
            if (!ignoredPlan && !waitForOppInEndgame) {
                for (pl in prevPlan.placements) {
                    // %100 kesin (pl.p >= 0.99) bir hamle tahtaya konmadıysa kullanıcı o harfi
                    // bilerek bırakmış/süre yetmemiş olabilir; kesin harfleri yanlış diye yasaklama.
                    if (pl.p >= 0.99) continue
                    if (pl.cell !in filledSet && pl.cell !in board.orangeCells) {
                        val ch = pl.letter.toString().uppercase(TR)[0]
                        if (soleRemainingCell != null && pl.cell == soleRemainingCell && ch == rack[0]) continue
                        val added = wrongPlacements.computeIfAbsent(pl.cell) { ConcurrentHashMap.newKeySet() }.add(ch)
                        if (added) newlyWrong.add(pl.cell to ch)
                        if (notes.get(pl.cell)?.toString()?.uppercase(TR)?.get(0) == ch) notes.remove(pl.cell)
                        if (solvedNotes.get(pl.cell)?.toString()?.uppercase(TR)?.get(0) == ch) solvedNotes.remove(pl.cell)
                    }
                }
            }
        }
        if (soleRemainingCell != null) {
            wrongPlacements.remove(soleRemainingCell)
        }
        prune(board)
        st.forbidden.clear()
        for ((p, set) in wrongPlacements) {
            if (set.isNotEmpty() && !st.isFilled(p)) st.forbidden[p] = set.toSet()
        }
        if (newlyWrong.isNotEmpty()) {
            CoreLog.i("Game", "önceki hamlede yanlış çıkan harfler kaydedildi: ${newlyWrong.joinToString(" ") { "${it.second}@(${it.first.r + 1},${it.first.c + 1})" }}")
        }
        if (st.forbidden.isNotEmpty()) {
            val forbTxt = st.forbidden.entries.sortedWith(compareBy({ it.key.r }, { it.key.c }))
                .joinToString(" ") { "(${it.key.r + 1},${it.key.c + 1})!=${it.value.sorted().joinToString("")}" }
            CoreLog.i("Game", "yasaklı (yanlış çıkmış) hücre-harf çiftleri: $forbTxt")
        }
        return newlyWrong
    }

    fun filterCandidatesByForbiddenAndRejected(
        st: GameState,
        board: ParsedBoard,
        candsFormatter: (List<Candidate>?) -> String
    ) {
        if (st.forbidden.isNotEmpty()) {
            for (s in board.slots) {
                if (st.emptyIn(s) == 0) continue
                val cur = st.cands[s].orEmpty()
                if (cur.isEmpty()) continue
                val filtered = cur.filter { cand ->
                    val u = cand.word.uppercase(TR)
                    s.cells.indices.none { i ->
                        val p = s.cells[i]
                        !st.isFilled(p) && i < u.length && st.isForbidden(p, u[i])
                    }
                }
                if (filtered.size != cur.size) {
                    st.cands[s] = filtered
                    CoreLog.i("Notes", "${slotName(s)} yanlış çıkan harflerle çelişen ${cur.size - filtered.size}/${cur.size} aday elendi → ${candsFormatter(filtered)}")
                }
            }
        }
        if (rejectedSolved.isNotEmpty()) {
            for (s in board.slots) {
                if (st.emptyIn(s) == 0) continue
                val cur = st.cands[s].orEmpty()
                if (cur.isEmpty()) continue
                val filtered = cur.filter { cand ->
                    if (cand.fromDb) return@filter true
                    val u = cand.word.uppercase(TR)
                    s.cells.indices.none { i ->
                        val p = s.cells[i]
                        !st.isFilled(p) && i < u.length && isRejected(p, u[i])
                    }
                }
                if (filtered.size != cur.size) {
                    st.cands[s] = filtered
                    CoreLog.i("Notes", "${slotName(s)} reddedilen harflerle çelişen ${cur.size - filtered.size}/${cur.size} aday elendi → ${candsFormatter(filtered)}")
                }
            }
        }
    }

    fun applyPlanGuesses(board: ParsedBoard, guesses: Map<CellPos, Char>) {
        prune(board)
        solvedNotes.clear()
        for ((p, ch) in guesses) {
            if (notes.get(p) != null) continue
            if (dismissedSolved[p] == ch) continue
            solvedNotes.put(p, ch)
        }
        if (solvedNotes.size > 0 || dismissedSolved.isNotEmpty()) {
            val snTxt = solvedNotes.snapshot().entries.sortedWith(compareBy({ it.key.r }, { it.key.c }))
                .joinToString(" ") { "${it.value}→(${it.key.r + 1},${it.key.c + 1})" }
            val disTxt = dismissedSolved.entries.sortedWith(compareBy({ it.key.r }, { it.key.c }))
                .joinToString(" ") { "${it.value}@(${it.key.r + 1},${it.key.c + 1})" }
            CoreLog.i("Game", "tahmin notları: yeşil=[${snTxt.ifEmpty { "yok" }}] reddedilen=[${disTxt.ifEmpty { "yok" }}]")
        }
    }

    private fun <V> pruneEmptyMap(board: ParsedBoard, map: ConcurrentHashMap<CellPos, V>) {
        for (p in map.keys.toList()) {
            val ok = p.r in 0 until board.rows && p.c in 0 until board.cols &&
                board.kinds[p.r][p.c] == CellKind.EMPTY
            if (!ok) map.remove(p)
        }
    }
}
