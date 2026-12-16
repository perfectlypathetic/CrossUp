package com.example.crossup.service

import org.junit.Assert.assertEquals
import org.junit.Test

class LearnModalWatchPolicyTest {

    @Test
    fun classifyGridProbeDetectsModalReadyAndNewEmptyBoard() {
        assertEquals(
            ModalProbeState.MODAL_VISIBLE,
            LearnModalWatchPolicy.classifyGridProbe(parseSucceeded = false, emptyCells = 0, totalPlayCells = 40)
        )
        assertEquals(
            ModalProbeState.BOARD_READY,
            LearnModalWatchPolicy.classifyGridProbe(parseSucceeded = true, emptyCells = 4, totalPlayCells = 40)
        )
        assertEquals(
            ModalProbeState.BOARD_EMPTY_NEW_MATCH,
            LearnModalWatchPolicy.classifyGridProbe(parseSucceeded = true, emptyCells = 40, totalPlayCells = 40)
        )
    }

    @Test
    fun watchStateRequiresConsecutiveClearFramesBeforeTriggering() {
        val state = LearnModalWatchState(maxWatchMs = 10_000L, minClearStreak = 2)
        assertEquals(ModalWatchAction.CONTINUE_WAITING, state.onProbe(ModalProbeState.MODAL_VISIBLE, 350L))
        assertEquals(ModalWatchAction.CONTINUE_WAITING, state.onProbe(ModalProbeState.BOARD_READY, 700L))
        // Tek anlık titreşim modal tekrar görünürse sayacı sıfırlamalı.
        assertEquals(ModalWatchAction.CONTINUE_WAITING, state.onProbe(ModalProbeState.MODAL_VISIBLE, 1_050L))
        assertEquals(ModalWatchAction.CONTINUE_WAITING, state.onProbe(ModalProbeState.BOARD_READY, 1_400L))
        assertEquals(ModalWatchAction.TRIGGER_LEARN, state.onProbe(ModalProbeState.BOARD_READY, 1_750L))
        assertEquals(5, state.polls)
    }

    @Test
    fun watchStateAbortsCleanlyOnNewMatchBoardAndTimesOutAfterLimit() {
        val newMatchState = LearnModalWatchState(maxWatchMs = 10_000L, minClearStreak = 2)
        assertEquals(ModalWatchAction.CONTINUE_WAITING, newMatchState.onProbe(ModalProbeState.BOARD_EMPTY_NEW_MATCH, 500L))
        assertEquals(ModalWatchAction.ABORT_NEW_MATCH, newMatchState.onProbe(ModalProbeState.BOARD_EMPTY_NEW_MATCH, 900L))

        val timeoutState = LearnModalWatchState(maxWatchMs = 5_000L, minClearStreak = 2)
        assertEquals(ModalWatchAction.CONTINUE_WAITING, timeoutState.onProbe(ModalProbeState.MODAL_VISIBLE, 4_999L))
        assertEquals(ModalWatchAction.TIMED_OUT, timeoutState.onProbe(ModalProbeState.MODAL_VISIBLE, 5_000L))
    }
}
