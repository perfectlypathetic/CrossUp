package com.example.crossup.game

import java.util.Locale
import kotlin.math.abs

/** Overlay HUD rozeti için renk/durum tonu. */
enum class HudTone { NEUTRAL, POSITIVE, WARNING, DANGER }

/**
 * Overlay kontrol panelinin üst şeridinde gösterilen kompakt canlı durum rozeti.
 * Adil bölüşüm rezervi (`Rezerv: Sen X · Rakip Y`) ve Son4 / Ön-Son4 kazanma olasılığını taşır.
 */
data class HudBadge(
    val reserveText: String = "",
    val outcomeText: String = "",
    val tone: HudTone = HudTone.NEUTRAL
) {
    val isEmpty: Boolean
        get() = reserveText.isEmpty() && outcomeText.isEmpty()

    fun formatCompact(): String = when {
        reserveText.isNotEmpty() && outcomeText.isNotEmpty() -> "$reserveText   ·   $outcomeText"
        reserveText.isNotEmpty() -> reserveText
        else -> outcomeText
    }
}

/**
 * [BagEstimate] ve [Plan] verilerinden saf Kotlin ile [HudBadge] üretir (Android bağımsız).
 */
object HudBadgeFormatter {
    const val PHASE_PRE_ENDGAME = "Ön-Son4"
    const val PHASE_ENDGAME = "Son4"

    fun build(
        fairSplitActive: Boolean,
        myReserve: Int,
        oppReserve: Int,
        plan: Plan,
        oppLivePreview: Boolean = false
    ): HudBadge {
        if (oppLivePreview) return HudBadge()
        val reserveText = if (fairSplitActive) "Rezerv: Sen $myReserve · Rakip $oppReserve" else ""
        val (outcomeText, tone) = formatOutcome(plan)
        return HudBadge(reserveText = reserveText, outcomeText = outcomeText, tone = tone)
    }

    private fun formatOutcome(plan: Plan): Pair<String, HudTone> {
        val winPct = plan.winProbabilityPct
        if (plan.phaseTag == PHASE_PRE_ENDGAME && winPct != null) {
            val pct = winPct.coerceIn(0, 100)
            val diffSuffix = plan.endgameDiff?.let { " (${formatSignedDiff(it)})" }.orEmpty()
            val tone = when {
                pct >= 60 -> HudTone.POSITIVE
                pct >= 40 -> HudTone.WARNING
                else -> HudTone.DANGER
            }
            return "$PHASE_PRE_ENDGAME %$pct$diffSuffix" to tone
        }
        val diff = plan.endgameDiff
        if (plan.phaseTag == PHASE_ENDGAME && diff != null) {
            return when {
                diff > 0.05 -> "$PHASE_ENDGAME ${formatSignedDiff(diff)} KAZANIRSIN" to HudTone.POSITIVE
                diff < -0.05 -> "$PHASE_ENDGAME ${formatSignedDiff(diff)} GERİDE" to HudTone.DANGER
                else -> "$PHASE_ENDGAME 0 BERABERE" to HudTone.WARNING
            }
        }
        return "" to HudTone.NEUTRAL
    }

    fun formatSignedDiff(diff: Double): String {
        if (abs(diff) < 0.05) return "0"
        val rounded = diff.toInt()
        if (abs(diff - rounded) < 0.05) {
            return if (rounded > 0) "+$rounded" else rounded.toString()
        }
        return String.format(Locale.US, "%+.1f", diff)
    }
}
