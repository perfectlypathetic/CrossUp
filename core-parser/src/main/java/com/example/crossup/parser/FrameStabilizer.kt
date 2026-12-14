package com.example.crossup.parser

import kotlin.math.abs

/**
 * Ardışık iki ekran karesi arasındaki değişim oranları.
 */
data class FrameDiff(
    val boardDiffRatio: Double,
    val scoreDiffRatio: Double,
    val sampledBoard: Int,
    val sampledScore: Int
)

/**
 * İki kare arasındaki ekran skoru uzlaşma sonucu.
 */
data class ScoreConsensus(
    val myScore: Int?,
    val oppScore: Int?,
    val stable: Boolean,
    val note: String
)

/**
 * Hücre üzerindeki geçici görsel örtme (+1 rozeti veya rakip balonu) bilgisi.
 */
data class OcclusionInfo(
    val occluded: Boolean,
    val fraction: Double,
    val kind: String
)

/**
 * Tahta sabitlenene kadar kare kararsızlık koruması ve geçici örtme tespiti.
 * Tamamen [PixelSource] üzerinde çalışır; JVM birim testlerinde doğrudan koşar.
 */
object FrameStabilizer {

    fun computeDiff(
        a: PixelSource,
        b: PixelSource,
        stride: Int = 8,
        pixelDeltaThreshold: Int = 18
    ): FrameDiff {
        if (a.width != b.width || a.height != b.height || a.width <= 0 || a.height <= 0) {
            return FrameDiff(1.0, 1.0, 0, 0)
        }
        val step = stride.coerceAtLeast(1)
        val scoreBand = sampleBandDiff(
            a, b,
            x0 = (a.width * 0.10).toInt(),
            y0 = (a.height * 0.08).toInt(),
            x1 = (a.width * 0.90).toInt(),
            y1 = (a.height * 0.20).toInt(),
            step = step,
            threshold = pixelDeltaThreshold
        )
        val boardBand = sampleBandDiff(
            a, b,
            x0 = (a.width * 0.05).toInt(),
            y0 = (a.height * 0.20).toInt(),
            x1 = (a.width * 0.95).toInt(),
            y1 = (a.height * 0.80).toInt(),
            step = step,
            threshold = pixelDeltaThreshold
        )
        return FrameDiff(
            boardDiffRatio = boardBand.first,
            scoreDiffRatio = scoreBand.first,
            sampledBoard = boardBand.second,
            sampledScore = scoreBand.second
        )
    }

    fun isStable(
        diff: FrameDiff,
        boardThreshold: Double = 0.012,
        scoreThreshold: Double = 0.025
    ): Boolean = diff.boardDiffRatio <= boardThreshold && diff.scoreDiffRatio <= scoreThreshold

    fun reconcileScores(
        primary: Pair<Int?, Int?>,
        secondary: Pair<Int?, Int?>,
        prevMy: Int?,
        prevOpp: Int?
    ): ScoreConsensus {
        val my = reconcileSingle("ben", primary.first, secondary.first, prevMy)
        val opp = reconcileSingle("rakip", primary.second, secondary.second, prevOpp)
        val notes = listOfNotNull(my.third, opp.third)
        return ScoreConsensus(
            myScore = my.first,
            oppScore = opp.first,
            stable = my.second && opp.second,
            note = notes.joinToString("; ")
        )
    }

    fun detectTransientOcclusion(src: PixelSource, cellRect: Rect): OcclusionInfo {
        val marginX = ((cellRect.x1 - cellRect.x0) * 0.08).toInt().coerceAtLeast(1)
        val marginY = ((cellRect.y1 - cellRect.y0) * 0.08).toInt().coerceAtLeast(1)
        val x0 = (cellRect.x0 + marginX).coerceIn(0, src.width - 1)
        val y0 = (cellRect.y0 + marginY).coerceIn(0, src.height - 1)
        val x1 = (cellRect.x1 - marginX).coerceIn(x0 + 1, src.width)
        val y1 = (cellRect.y1 - marginY).coerceIn(y0 + 1, src.height)
        val step = maxOf(1, minOf(x1 - x0, y1 - y0) / 24)
        var total = 0
        var greenBadge = 0
        var balloonPx = 0
        for (y in y0 until y1 step step) {
            for (x in x0 until x1 step step) {
                val p = src.rgb(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                total++
                when {
                    g > 70 && g > r + 25 && g > b + 20 -> greenBadge++
                    isBalloonOverlayColor(r, g, b) -> balloonPx++
                }
            }
        }
        if (total == 0) return OcclusionInfo(false, 0.0, "")
        val greenFrac = greenBadge.toDouble() / total
        val balloonFrac = balloonPx.toDouble() / total
        return when {
            balloonFrac >= 0.08 -> OcclusionInfo(true, balloonFrac, "rakip_balonu")
            greenFrac >= 0.06 -> OcclusionInfo(true, greenFrac, "rozet")
            else -> OcclusionInfo(false, maxOf(greenFrac, balloonFrac), "")
        }
    }

    fun isBalloonOverlayColor(r: Int, g: Int, b: Int): Boolean {
        val blueBubble = b > r + 28 && b > 105
        val purpleBubble = b > g + 25 && r > g + 18 && b > 110
        val coralBubble = r > g + 40 && r > b + 40 && g < 130 && r > 150
        return blueBubble || purpleBubble || coralBubble
    }

    /**
     * Üst skor şeridini örten "Harf havuzunda harf kalmadı, son K hamle! /
     * Hamleler bitince en yüksek puanı alan kazanır." bildirimini OCR metninden algılar.
     */
    fun isSon4BannerText(leftText: String, rightText: String): Boolean {
        val raw = "$leftText $rightText"
        if (raw.isBlank()) return false
        val folded = foldAsciiLower(raw)
        val hasEndText = folded.contains("bitince") &&
            (folded.contains("kazan") || folded.contains("yuksek") || folded.contains("puan"))
        val hasPoolEmpty = folded.contains("havuz") && folded.contains("kalma")
        val hasSonN = parseSon4Remaining(raw) != null
        val hasSonFuzzy = Regex("""\b(?:son|soii|s0n|s0ii)\s*[1-4li]\b""").containsMatchIn(folded) &&
            (folded.contains("hamle") || folded.contains("namie") || folded.contains("ilail") || folded.contains("bitince"))
        return hasEndText || hasPoolEmpty || hasSonN || hasSonFuzzy
    }

    /**
     * Bildirim metninden kalan hamle sayısını ("son 4/3/2/1 hamle!") okur.
     * Rakam güvenilir biçimde seçilemezse `null` döner.
     */
    fun parseSon4Remaining(text: String): Int? {
        if (text.isBlank()) return null
        val folded = foldAsciiLower(text)
        val m = SON_REMAINING_RX.find(folded)
        return when {
            m != null -> when (m.groupValues[1]) {
                "1", "l" -> 1
                "2" -> 2
                "3" -> 3
                "4" -> 4
                else -> null
            }
            SON_ONE_OCR_RX.containsMatchIn(folded) -> 1
            else -> null
        }
    }

    /** Üst ortadaki tur sayacı dairesinden kalan saniyeyi (`0..45`) okur. */
    fun parseTurnTimerSec(text: String): Int? {
        if (text.isBlank()) return null
        val trimmed = text.trim()
        val m = TIMER_NUM_RX.find(trimmed) ?: return null
        return m.value.toIntOrNull()?.takeIf { it in 0..45 }
    }

    /**
     * İki ardışık analiz arasındaki tur sayacı ve duvar saatinden yeni tura geçilip
     * geçilmediğini anlar (çift `Pas` durumunda tahta/skor değişmese bile yakalar).
     */
    fun isTurnAdvancedByTimer(
        prevTimerSec: Int?,
        prevWallMs: Long?,
        nowTimerSec: Int?,
        nowWallMs: Long
    ): Boolean {
        val prev = prevTimerSec ?: return false
        val wall = prevWallMs ?: return false
        val now = nowTimerSec ?: return false
        val elapsedSec = (nowWallMs - wall) / 1000.0
        return when {
            elapsedSec < 2.0 -> false
            now > prev + 1 -> true
            else -> elapsedSec > (prev - now) + 5.0
        }
    }

    private val SON_REMAINING_RX = Regex(
        """\b(?:son|soii|s0n|s0ii|som)\s*([1-4l])\s*(?:hamle|namie|ilail|hamie|hanle)?"""
    )
    private val SON_ONE_OCR_RX = Regex(
        """\b(?:son|soii|s0n|s0ii|som)\s*[il]\s*(?:hamle|namie|ilail|hamie|hanle)"""
    )
    private val TIMER_NUM_RX = Regex("""^\d{1,2}$""")

    private fun foldAsciiLower(s: String): String = buildString(s.length) {
        for (ch in s) {
            append(
                when (ch) {
                    'Ç', 'ç' -> 'c'
                    'Ğ', 'ğ' -> 'g'
                    'İ', 'I', 'ı', 'i' -> 'i'
                    'Ö', 'ö' -> 'o'
                    'Ş', 'ş' -> 's'
                    'Ü', 'ü' -> 'u'
                    else -> ch.lowercaseChar()
                }
            )
        }
    }

    private fun reconcileSingle(
        side: String,
        primary: Int?,
        secondary: Int?,
        prev: Int?
    ): Triple<Int?, Boolean, String?> {
        if (primary == secondary) return Triple(primary, true, null)
        if (primary == null || secondary == null) {
            val chosen = primary ?: secondary
            if (chosen != null && prev != null && (chosen < prev || chosen - prev > 60)) {
                return Triple(null, false, "$side tek-kare skoru tutarsız ($chosen vs önce=$prev)")
            }
            return Triple(chosen, true, "$side tek-kare yedeği=$chosen")
        }
        val newerMatchesProgress = prev != null && secondary == prev && primary in (prev + 1)..(prev + 45)
        return if (newerMatchesProgress) {
            Triple(primary, false, "$side animasyon güncellendi ($secondary→$primary)")
        } else {
            Triple(null, false, "$side skor kararsız ($secondary vs $primary)")
        }
    }

    private fun sampleBandDiff(
        a: PixelSource,
        b: PixelSource,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        step: Int,
        threshold: Int
    ): Pair<Double, Int> {
        var total = 0
        var changed = 0
        for (y in y0 until y1 step step) {
            for (x in x0 until x1 step step) {
                val p1 = a.rgb(x, y)
                val p2 = b.rgb(x, y)
                val dr = abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF))
                val dg = abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF))
                val db = abs((p1 and 0xFF) - (p2 and 0xFF))
                total++
                if (dr + dg + db > threshold * 3) changed++
            }
        }
        val ratio = if (total == 0) 0.0 else changed.toDouble() / total
        return ratio to total
    }
}
