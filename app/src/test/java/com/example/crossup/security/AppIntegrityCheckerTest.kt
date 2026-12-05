package com.example.crossup.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppIntegrityCheckerTest {

    @Test
    fun evaluateStatusCoversAllStates() {
        assertEquals("UNVERIFIED_SIGNATURE", evaluateStatus(false, "", true, true))
        assertEquals("DEBUG_BUILD", evaluateStatus(true, "abcd1234", true, true))
        assertEquals("PLAY_INTEGRITY_READY", evaluateStatus(false, "abcd1234", true, true))
        assertEquals("OK_RELEASE", evaluateStatus(false, "abcd1234", false, true))
        assertEquals("OK_RELEASE", evaluateStatus(false, "abcd1234", true, false))
    }

    @Test
    fun sha256HexPrefixAndReportJsonFormat() {
        val prefix = sha256HexPrefix("crossup".toByteArray(), chars = 16)
        assertEquals(16, prefix.length)
        assertTrue(prefix.all { it in '0'..'9' || it in 'a'..'f' })

        val report = IntegrityReport(
            packageName = "io.github.perfectlypathetic.crossup",
            versionName = "2.0.1",
            buildNumber = 1,
            isDebuggable = false,
            installerSource = "com.android.vending",
            signingCertSha256Prefix = prefix,
            playIntegrityConfigured = true,
            playServicesInstalled = true,
            status = "PLAY_INTEGRITY_READY",
            checkedAtMs = 12345L
        )
        val json = report.toJson()
        assertTrue(json.contains("\"status\": \"PLAY_INTEGRITY_READY\""))
        assertTrue(json.contains("\"playIntegrityConfigured\": true"))
        assertTrue(report.summaryLabel().contains("PLAY_INTEGRITY_READY"))
    }
}
