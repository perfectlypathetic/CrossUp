package com.example.crossup.service

/**
 * Rövanş / açılır pencere kapanmasını pasif olarak izlerken tek kare okuma sonucunu sınıflandırır.
 */
enum class ModalProbeState {
    MODAL_VISIBLE,
    BOARD_READY,
    BOARD_EMPTY_NEW_MATCH
}

/**
 * [LearnModalWatchState.onProbe] tarafından verilen sonraki adım kararı.
 */
enum class ModalWatchAction {
    CONTINUE_WAITING,
    TRIGGER_LEARN,
    ABORT_NEW_MATCH,
    TIMED_OUT
}

/**
 * Pasif pencere kapanma izleyicisinin sabitleri ve tahta sınıflandırma kuralları (saf Kotlin).
 */
object LearnModalWatchPolicy {
    const val POLL_INTERVAL_MS = 350L
    const val MAX_WATCH_MS = 30_000L
    const val SETTLE_DELAY_MS = 450L
    const val MIN_CLEAR_STREAK = 2
    const val MAX_CAPTURE_CYCLES = 3

    fun classifyGridProbe(
        parseSucceeded: Boolean,
        emptyCells: Int,
        totalPlayCells: Int
    ): ModalProbeState {
        if (!parseSucceeded) return ModalProbeState.MODAL_VISIBLE
        if (totalPlayCells > 0 && emptyCells >= totalPlayCells) {
            return ModalProbeState.BOARD_EMPTY_NEW_MATCH
        }
        return ModalProbeState.BOARD_READY
    }
}

/**
 * Ardışık [MIN_CLEAR_STREAK] temiz kare görünce `Öğren`i tetikleyen veya yeni boş tahta
 * algılayınca temiz biçimde durduran sonlu durum makinesi.
 */
class LearnModalWatchState(
    private val maxWatchMs: Long = LearnModalWatchPolicy.MAX_WATCH_MS,
    private val minClearStreak: Int = LearnModalWatchPolicy.MIN_CLEAR_STREAK
) {
    private var clearStreak = 0
    private var emptyStreak = 0

    var polls: Int = 0
        private set

    fun onProbe(state: ModalProbeState, elapsedMs: Long): ModalWatchAction {
        polls++
        when (state) {
            ModalProbeState.BOARD_READY -> {
                clearStreak++
                emptyStreak = 0
                if (clearStreak >= minClearStreak) return ModalWatchAction.TRIGGER_LEARN
            }
            ModalProbeState.BOARD_EMPTY_NEW_MATCH -> {
                emptyStreak++
                clearStreak = 0
                if (emptyStreak >= minClearStreak) return ModalWatchAction.ABORT_NEW_MATCH
            }
            ModalProbeState.MODAL_VISIBLE -> {
                clearStreak = 0
                emptyStreak = 0
            }
        }
        return if (elapsedMs >= maxWatchMs) {
            ModalWatchAction.TIMED_OUT
        } else {
            ModalWatchAction.CONTINUE_WAITING
        }
    }
}
