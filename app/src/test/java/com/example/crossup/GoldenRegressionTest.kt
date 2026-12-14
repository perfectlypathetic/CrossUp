package com.example.crossup

import com.example.crossup.ai.ClueLine
import com.example.crossup.ai.ClueSolver
import com.example.crossup.ai.ClueTextJoiner
import com.example.crossup.ai.TdkDb
import com.example.crossup.game.GameState
import com.example.crossup.game.MatchStrategyAuditor
import com.example.crossup.game.Planner
import com.example.crossup.game.TurnContext
import com.example.crossup.game.TurnStrategySnapshot
import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.Dir
import com.example.crossup.parser.FrameStabilizer
import com.example.crossup.parser.GridParser
import com.example.crossup.parser.ParserConfig
import com.example.crossup.parser.PixelSource
import com.example.crossup.parser.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Altın (golden) regresyon test paketi:
 * 1) `test/resources/boards/` altındaki JSON fikstürlerini okuyup `GridParser` çıktısını doğrular.
 * 2) Tam uçtan uca oyun boru hattını (`GridParser` → `ClueTextJoiner` → `ClueSolver` → `Planner`) koşar.
 */
class GoldenRegressionTest {

    private class MemoryPixels(
        override val width: Int,
        override val height: Int,
        bgColor: Int
    ) : PixelSource {
        private val px = IntArray(width * height) { bgColor }

        override fun rgb(x: Int, y: Int): Int =
            if (x !in 0 until width || y !in 0 until height) 0 else px[y * width + x]

        fun set(x: Int, y: Int, color: Int) {
            if (x in 0 until width && y in 0 until height) px[y * width + x] = color
        }

        fun fillRect(x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
            for (y in maxOf(0, y0) until minOf(height, y1)) {
                for (x in maxOf(0, x0) until minOf(width, x1)) {
                    px[y * width + x] = color
                }
            }
        }

        fun drawRightArrow(rc: Rect, color: Int) {
            val midY = (rc.y0 + rc.y1) / 2
            for (dx in 1..6) {
                val half = 7 - dx
                for (dy in -half..half) set(rc.x1 + dx, midY + dy, color)
            }
        }

        fun drawDownArrow(rc: Rect, color: Int) {
            val midX = (rc.x0 + rc.x1) / 2
            for (dy in 1..6) {
                val half = 7 - dy
                for (dx in -half..half) set(midX + dx, rc.y1 + dy, color)
            }
        }
    }

    /** Saf JVM JSON okuyucu (test ortamında android.jar stub'larına bağımlı kalmamak için). */
    private class MiniJson(private val src: String) {
        private var pos = 0

        fun parse(): Any? {
            skipWs()
            if (pos >= src.length) error("Unexpected EOF")
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't', 'f' -> parseBool()
                'n' -> { pos += 4; null }
                else -> parseNumber()
            }
        }

        private fun skipWs() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun parseObject(): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            pos++ // '{'
            skipWs()
            if (src[pos] == '}') { pos++; return map }
            while (true) {
                skipWs()
                val k = parseString()
                skipWs()
                require(src[pos++] == ':')
                val v = parse()
                map[k] = v
                skipWs()
                val ch = src[pos++]
                if (ch == '}') break
                require(ch == ',')
            }
            return map
        }

        private fun parseArray(): List<Any?> {
            val list = ArrayList<Any?>()
            pos++ // '['
            skipWs()
            if (src[pos] == ']') { pos++; return list }
            while (true) {
                list.add(parse())
                skipWs()
                val ch = src[pos++]
                if (ch == ']') break
                require(ch == ',')
            }
            return list
        }

        private fun parseString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    val esc = src[pos++]
                    sb.append(
                        when (esc) {
                            '"', '\\', '/' -> esc
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            else -> esc
                        }
                    )
                } else {
                    sb.append(c)
                }
            }
            error("Unterminated string")
        }

        private fun parseBool(): Boolean =
            if (src.startsWith("true", pos)) { pos += 4; true } else { pos += 5; false }

        private fun parseNumber(): Int {
            val start = pos
            if (src[pos] == '-') pos++
            while (pos < src.length && src[pos].isDigit()) pos++
            return src.substring(start, pos).toInt()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun verifyGoldenBoard(resourcePath: String) {
        val raw = javaClass.classLoader!!.getResourceAsStream(resourcePath)!!.bufferedReader().use { it.readText() }
        val obj = MiniJson(raw).parse() as Map<String, Any?>
        val pal = obj["palette"] as Map<String, Any?>
        fun hex(k: String) = (pal[k] as String).removePrefix("0x").toInt(16)

        val rows = obj["rows"] as Int
        val cols = obj["cols"] as Int
        val srcW = obj["srcWidth"] as Int
        val srcH = obj["srcHeight"] as Int
        val cell = obj["cellSize"] as Int
        val left = obj["left"] as Int
        val top = obj["top"] as Int
        val gridRows = obj["grid"] as List<String>

        val px = MemoryPixels(srcW, srcH, hex("bg"))
        fun cellRect(r: Int, c: Int) = Rect(left + c * cell, top + r * cell, left + (c + 1) * cell, top + (r + 1) * cell)

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val rc = cellRect(r, c)
                val color = when (gridRows[r][c]) {
                    'C' -> hex("clue")
                    'F' -> hex("filled")
                    else -> hex("empty")
                }
                px.fillRect(rc.x0, rc.y0, rc.x1, rc.y1, color)
            }
        }
        val border = hex("border")
        val right = left + cols * cell
        val bottom = top + rows * cell
        for (r in 0..rows) {
            val y = if (r == 0) top - 1 else top + r * cell
            px.fillRect(left - 1, y, right + 1, y + 1, border)
        }
        for (c in 0..cols) {
            val x = if (c == 0) left - 1 else if (c == cols) right else left + c * cell
            px.fillRect(x, top - 1, x + 1, bottom + 1, border)
        }

        val arrowColor = hex("arrow")
        for (a in obj["arrows"] as List<Map<String, Any?>>) {
            val rc = cellRect(a["r"] as Int, a["c"] as Int)
            if (a["dir"] == "ACROSS") px.drawRightArrow(rc, arrowColor) else px.drawDownArrow(rc, arrowColor)
        }

        val balloons = paintGoldenOverlays(px, obj, pal, cell, ::cellRect)

        val board = GridParser(ParserConfig(cols = cols)).parse(px)
        assertNotNull("Golden board $resourcePath failed to parse", board)
        board!!
        assertEquals(rows, board.rows)
        assertEquals(cols, board.cols)
        (obj["expectedOrangeSkipped"] as? Int)?.let { expOrange ->
            assertEquals("Orange draft count mismatch in $resourcePath", expOrange, board.orangeSkipped)
        }
        (obj["expectedMinRight"] as? Int)?.let { minRight ->
            assertTrue("Edge column collapsed in $resourcePath", board.cellRects[0][cols - 1].x1 >= minRight)
        }
        for (bl in balloons) {
            val r = bl["r"] as Int
            val c = bl["c"] as Int
            val occ = FrameStabilizer.detectTransientOcclusion(px, board.cellRects[r][c])
            assertTrue("Opponent balloon should be flagged as transient occlusion at ($r,$c)", occ.occluded)
        }
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val expectedKind = when (gridRows[r][c]) {
                    'C' -> CellKind.CLUE
                    'F' -> CellKind.FILLED
                    else -> CellKind.EMPTY
                }
                assertEquals("Mismatch at ($r,$c) in $resourcePath", expectedKind, board.kinds[r][c])
            }
        }

        val expectedSlots = (obj["expectedSlots"] as List<Map<String, Any?>>).map {
            "${it["dir"]}@${it["r"]},${it["c"]}:${it["len"]}"
        }.toSet()
        val actualSlots = board.slots.map { "${it.dir}@${it.clueCell.r},${it.clueCell.c}:${it.length}" }.toSet()
        assertEquals("Slot mismatch in $resourcePath", expectedSlots, actualSlots)
    }

    @Suppress("UNCHECKED_CAST")
    private fun paintGoldenOverlays(
        px: MemoryPixels,
        obj: Map<String, Any?>,
        pal: Map<String, Any?>,
        cell: Int,
        cellRect: (Int, Int) -> Rect
    ): List<Map<String, Any?>> {
        val drafts = obj["orangeDrafts"] as? List<Map<String, Any?>> ?: emptyList()
        val orangeColor = (pal["orange"] as? String)?.removePrefix("0x")?.toInt(16) ?: 0xE6AD55
        for (d in drafts) {
            val rc = cellRect(d["r"] as Int, d["c"] as Int)
            px.fillRect(rc.x0 - 2, rc.y0 - 2, rc.x1 + 2, rc.y1 + 2, orangeColor)
        }
        for (b in obj["badges"] as? List<Map<String, Any?>> ?: emptyList()) {
            val rc = cellRect(b["r"] as Int, b["c"] as Int)
            val col = (b["color"] as? String)?.removePrefix("0x")?.toInt(16) ?: 0x2EAD5B
            px.fillRect(rc.x1 - cell / 3, rc.y0 + 4, rc.x1 - 4, rc.y0 + cell / 3, col)
        }
        val balloons = obj["opponentBalloons"] as? List<Map<String, Any?>> ?: emptyList()
        for (bl in balloons) {
            val rc = cellRect(bl["r"] as Int, bl["c"] as Int)
            val col = (bl["color"] as? String)?.removePrefix("0x")?.toInt(16) ?: 0x2E86DE
            px.fillRect(rc.x0 + cell / 4, rc.y0 + 6, rc.x1 - 4, rc.y0 + cell / 2, col)
        }
        for (pc in obj["pictureClues"] as? List<Map<String, Any?>> ?: emptyList()) {
            val rc = cellRect(pc["r"] as Int, pc["c"] as Int)
            val colsList = (pc["colors"] as? List<String>).orEmpty()
            val inset = (cell * 0.24).toInt()
            val bw = ((rc.x1 - rc.x0) - 2 * inset).coerceAtLeast(8)
            val bh = ((rc.y1 - rc.y0) - 2 * inset).coerceAtLeast(8)
            colsList.forEachIndexed { idx, cStr ->
                val col = cStr.removePrefix("0x").toInt(16)
                val bandY0 = rc.y0 + inset + (idx * bh) / maxOf(1, colsList.size)
                val bandY1 = rc.y0 + inset + ((idx + 1) * bh) / maxOf(1, colsList.size)
                px.fillRect(rc.x0 + inset, bandY0, rc.x0 + inset + bw, bandY1, col)
            }
        }
        paintTopOverlays(px, obj, cell, cellRect)
        return balloons
    }

    @Suppress("UNCHECKED_CAST")
    private fun paintTopOverlays(
        px: MemoryPixels,
        obj: Map<String, Any?>,
        cell: Int,
        cellRect: (Int, Int) -> Rect
    ) {
        val origin = cellRect(0, 0)
        val cols = obj["cols"] as Int
        val boardW = cols * cell
        for (tb in obj["topBorderBalloons"] as? List<Map<String, Any?>> ?: emptyList()) {
            val leftPct = tb["leftPct"] as? Int ?: 48
            val rightPct = tb["rightPct"] as? Int ?: 100
            val topOffPx = tb["topOffPx"] as? Int ?: 24
            val coverPct = tb["coverPct"] as? Int ?: 45
            val col = (tb["color"] as? String)?.removePrefix("0x")?.toInt(16) ?: 0xF7F5FA
            px.fillRect(
                origin.x0 + (boardW * leftPct) / 100,
                origin.y0 - topOffPx,
                origin.x0 + (boardW * rightPct) / 100,
                origin.y0 + (cell * coverPct) / 100,
                col
            )
        }
        (obj["topBanner"] as? Map<String, Any?>)?.let { bn ->
            val topOffPx = bn["topOffPx"] as? Int ?: 18
            val coverPct = bn["coverPct"] as? Int ?: 80
            val col = (bn["color"] as? String)?.removePrefix("0x")?.toInt(16) ?: 0xF4E4C8
            px.fillRect(
                origin.x0 + 4,
                origin.y0 - topOffPx,
                origin.x0 + boardW - 4,
                origin.y0 + (cell * coverPct) / 100,
                col
            )
        }
    }

    @Test
    fun goldenBoardFixturesMatchParserSnapshots() {
        verifyGoldenBoard("boards/modern_5x7.json")
        verifyGoldenBoard("boards/classic_6x6.json")
        verifyGoldenBoard("boards/tablet_9x7_draft_edge.json")
        verifyGoldenBoard("boards/tablet_9x7_opp_balloon.json")
        verifyGoldenBoard("boards/tablet_9x7_picture_clues.json")
        verifyGoldenBoard("boards/tablet_9x7_54_top_balloon.json")
        verifyGoldenBoard("boards/tablet_9x7_19_endgame_banner.json")
    }

    @Test
    fun endToEndGoldenGamePipelineSolvesCluesAndPlansMove() {
        val raw = javaClass.classLoader!!.getResourceAsStream("boards/modern_5x7.json")!!.bufferedReader().use { it.readText() }
        @Suppress("UNCHECKED_CAST")
        val obj = MiniJson(raw).parse() as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val pal = obj["palette"] as Map<String, Any?>
        fun hex(k: String) = (pal[k] as String).removePrefix("0x").toInt(16)

        val px = MemoryPixels(obj["srcWidth"] as Int, obj["srcHeight"] as Int, hex("bg"))
        val rows = obj["rows"] as Int
        val cols = obj["cols"] as Int
        val cell = obj["cellSize"] as Int
        val left = obj["left"] as Int
        val top = obj["top"] as Int
        @Suppress("UNCHECKED_CAST")
        val gridRows = obj["grid"] as List<String>
        fun cellRect(r: Int, c: Int) = Rect(left + c * cell, top + r * cell, left + (c + 1) * cell, top + (r + 1) * cell)
        for (r in 0 until rows) for (c in 0 until cols) {
            val rc = cellRect(r, c)
            val color = when (gridRows[r][c]) {
                'C' -> hex("clue")
                'F' -> hex("filled")
                else -> hex("empty")
            }
            px.fillRect(rc.x0, rc.y0, rc.x1, rc.y1, color)
        }
        val border = hex("border")
        for (r in 0..rows) {
            val y = if (r == 0) top - 1 else top + r * cell
            px.fillRect(left - 1, y, left + cols * cell + 1, y + 1, border)
        }
        for (c in 0..cols) {
            val x = if (c == 0) left - 1 else if (c == cols) left + cols * cell else left + c * cell
            px.fillRect(x, top - 1, x + 1, top + rows * cell + 1, border)
        }
        @Suppress("UNCHECKED_CAST")
        for (a in obj["arrows"] as List<Map<String, Any?>>) {
            val rc = cellRect(a["r"] as Int, a["c"] as Int)
            if (a["dir"] == "ACROSS") px.drawRightArrow(rc, hex("arrow")) else px.drawDownArrow(rc, hex("arrow"))
        }

        val board = GridParser().parse(px)!!
        val tdkDb = TdkDb.fromLinesForTest(
            listOf(
                "KARŞIT\tzit anlam ters",
                "ELMA\tagac meyve kirmi",
                "ANKARA\tbaske turki sehir",
                "ORMAN\tagac toplu yesil"
            ) + (1..25).map { i -> "DOL$i\torne$i tanim$i" }
        )
        val joiner = ClueTextJoiner(tdkDb)
        val solver = ClueSolver(tdkDb)

        // Bölünmüş OCR ipucunu birleştir ve çöz: "TÜRKİYENİ" + "N BAŞKENTİ" -> "TÜRKİYENİN BAŞKENTİ" -> "ANKARA"
        val joinedClue = joiner.joinLines(
            listOf(
                ClueLine("TÜRKİYENİ", 10, 30, 10, 0.88f),
                ClueLine("N BAŞKENTİ", 40, 60, 10, 0.70f)
            )
        ).text
        assertEquals("TÜRKİYENİN BAŞKENTİ", joinedClue)

        val st = GameState(board)
        st.known[CellPos(1, 1)] = 'A'
        val across10 = board.slots.first { it.dir == Dir.ACROSS && it.clueCell == CellPos(1, 0) }
        val solved = solver.solve(joinedClue, across10.length, "A?????")
        assertNotNull(solved.candidates)
        assertEquals("ANKARA", solved.candidates!!.first().word)
        st.cands[across10] = solved.candidates!!

        val plan = Planner(st, isDictWord = { it in setOf("ANKARA", "ELMA") }, hasDictMatch = { true }).plan(
            rack = listOf('N', 'K', 'A', 'R', 'A'),
            ctx = TurnContext(endgame = false, myMovesLeft = 3, opponentMovesAfterMe = 3, poolSize = 6)
        )
        assertFalse(plan.pass)
        assertEquals(5, plan.placements.size)
        assertEquals('N', plan.placements.first { it.cell == CellPos(1, 2) }.letter)
        assertEquals('K', plan.placements.first { it.cell == CellPos(1, 3) }.letter)
        assertTrue("Expected positive EV after risk, got ${plan.expectedValue}", plan.expectedValue > 0.0)

        val truth = mapOf(
            CellPos(1, 1) to 'A', CellPos(1, 2) to 'N', CellPos(1, 3) to 'K',
            CellPos(1, 4) to 'A', CellPos(1, 5) to 'R', CellPos(1, 6) to 'A',
            CellPos(2, 2) to 'O', CellPos(2, 3) to 'R', CellPos(2, 4) to 'M',
            CellPos(2, 5) to 'A', CellPos(2, 6) to 'N',
            CellPos(3, 2) to 'S', CellPos(4, 2) to 'Z'
        )
        val snap = TurnStrategySnapshot(
            runNo = 1,
            emptyBefore = 5,
            filledBefore = setOf(CellPos(1, 1)),
            rack = listOf('N', 'K', 'A', 'R', 'A'),
            plannedCells = plan.placements.map { it.cell },
            isPreEndgameOrEndgame = false
        )
        val report = MatchStrategyAuditor.evaluate(board, listOf(snap), truth)
        assertEquals(1, report.turnsEvaluated)
        assertTrue("Golden strategy efficiency >= 95% olmalı, got %${report.efficiencyPct}", report.efficiencyPct >= 95)
    }
}
