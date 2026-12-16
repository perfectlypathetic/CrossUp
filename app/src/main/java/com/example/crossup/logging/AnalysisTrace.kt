package com.example.crossup.logging

import java.util.concurrent.atomic.AtomicInteger

/**
 * Her maç, servis çalışması ve analiz turuna korelasyon kimliği ("M#<m>" / "M#<m> A#<n>") atar.
 */
object AnalysisTrace {
    @Volatile
    var currentMatchNo: Int = 0
        private set

    @Volatile
    var currentId: String = ""
        private set

    @Volatile
    var lastShotName: String = ""
        private set

    @Volatile
    var currentServiceRun: Int = 0
        private set

    private val globalMatchSeq = AtomicInteger(0)
    private val globalServiceRun = AtomicInteger(0)

    fun startServiceRun(): Int {
        val run = globalServiceRun.incrementAndGet()
        currentServiceRun = run
        return run
    }

    fun allocateNextMatchNo(): Int {
        val next = globalMatchSeq.incrementAndGet()
        currentMatchNo = next
        lastShotName = ""
        return next
    }

    fun attachMatchToCurrentRun(matchNo: Int) {
        if (matchNo <= 0) return
        currentMatchNo = matchNo
        if (currentId.startsWith("A#")) {
            currentId = "M#$matchNo $currentId"
        }
    }

    fun nextMatch(matchNo: Int): String {
        currentMatchNo = matchNo
        lastShotName = ""
        return if (matchNo > 0) "M#$matchNo" else ""
    }

    fun nextRun(runNo: Int): String {
        val id = if (currentMatchNo > 0) "M#$currentMatchNo A#$runNo" else "A#$runNo"
        currentId = id
        lastShotName = ""
        return id
    }

    fun setLastShot(name: String) {
        lastShotName = name
    }

    /** Aktif analiz yoksa bile maç kimliğini log önekinde korur. */
    val tagPrefix: String
        get() = when {
            currentId.isNotEmpty() -> currentId
            currentMatchNo > 0 -> "M#$currentMatchNo"
            else -> ""
        }

    fun clear() {
        currentId = ""
        lastShotName = ""
    }

    fun resetMatch() {
        currentMatchNo = 0
        currentId = ""
        lastShotName = ""
    }
}
