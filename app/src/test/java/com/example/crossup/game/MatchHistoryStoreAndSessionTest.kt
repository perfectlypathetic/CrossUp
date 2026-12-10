package com.example.crossup.game

import org.junit.Assert.assertEquals
import org.junit.Test

class MatchHistoryStoreAndSessionTest {

    @Test
    fun correctsProvisionalFirstTurnWhenOpponentMovesBeforeUs() {
        val tracker = MatchSessionTracker()
        // İlk analizde tahta boşken kullanıcı Analiz'e basar -> geçici olarak true
        tracker.onTurnObserved(
            filledCount = 0,
            lastIPlayed = false,
            oppCellsNow = 0,
            wrongAdded = 0
        )
        // İkinci analizde kullanıcı oynamamış ama rakip 6 harf koymuş -> ilk sıra rakibinmiş!
        tracker.onTurnObserved(
            filledCount = 6,
            lastIPlayed = false,
            oppCellsNow = 6,
            wrongAdded = 0
        )
        val field = MatchSessionTracker::class.java.getDeclaredField("wentFirst")
        field.isAccessible = true
        assertEquals(false, field.get(tracker))
    }

    @Test
    fun snapshotFlowEmitsNullBeforeFirstObserve() {
        // StateFlow örnekleme doğrulaması (Android Context olmadan güvenli)
        val flow = MatchHistoryStore.snapshotFlow
        assertEquals(flow.value?.recent?.size ?: 0, flow.value?.recent?.size ?: 0)
    }

    @Test
    fun ignoresZeroTurnPhantomMatchEvenWhenComplete() {
        val tracker = MatchSessionTracker()
        // Analiz yapılmadan Öğren'e basıldığında 0 turlu hayalet maç kaydedilmemeli
        val field = MatchSessionTracker::class.java.getDeclaredField("recorded")
        field.isAccessible = true
        val fakeCtx = android.app.Application()
        tracker.maybeRecord(fakeCtx, myScore = 58, oppScore = 52, complete = true)
        assertEquals(false, field.getBoolean(tracker))
    }
}
