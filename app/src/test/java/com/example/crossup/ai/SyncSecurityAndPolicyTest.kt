package com.example.crossup.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncSecurityAndPolicyTest {

    @Test
    fun cloudSyncSkipsWriteWhenLocalRevisionUnchanged() {
        assertTrue(CloudSync.shouldSkipWrite(remoteNotBlank = true, lastRev = 5L, localRevBefore = 5L))
        assertFalse(CloudSync.shouldSkipWrite(remoteNotBlank = true, lastRev = 5L, localRevBefore = 6L))
        assertFalse(CloudSync.shouldSkipWrite(remoteNotBlank = true, lastRev = -1L, localRevBefore = 0L))
        assertFalse(CloudSync.shouldSkipWrite(remoteNotBlank = false, lastRev = 5L, localRevBefore = 5L))
    }

    @Test
    fun gitHubSyncAllowsOnlyTrustedHttpsHostsWithoutUserInfo() {
        assertTrue(GitHubSync.isTrustedHost("https://api.github.com/repos/a/b/contents/c.json"))
        assertTrue(GitHubSync.isTrustedHost("https://raw.githubusercontent.com/a/b/main/community/clues.json"))

        assertFalse(GitHubSync.isTrustedHost("http://api.github.com/repos/a/b"))
        assertFalse(GitHubSync.isTrustedHost("https://evil.example.com/api.github.com"))
        assertFalse(GitHubSync.isTrustedHost("https://api.github.com@evil.example.com/path"))
        assertFalse(GitHubSync.isTrustedHost("https://fakeapi.github.com/repos/a/b"))
        assertFalse(GitHubSync.isTrustedHost(""))
    }

    @Test
    fun backupCodecGzipRoundTripAndVisualKeyFilter() {
        val sample = "{\"v\":5,\"clues\":{\"TXT:deneme\":[\"TEST\"]}}"
        val gz = BackupSnapshotCodec.gzip(sample.toByteArray(Charsets.UTF_8))
        assertTrue(BackupSnapshotCodec.isGzip(gz))
        assertFalse(BackupSnapshotCodec.isGzip(sample.toByteArray(Charsets.UTF_8)))
        assertEquals(sample, BackupSnapshotCodec.decodeBytesToText(gz))
        assertEquals(sample, BackupSnapshotCodec.decodeBytesToText(sample.toByteArray(Charsets.UTF_8)))

        assertEquals(BackupInterval.HOURS_6, BackupInterval.fromHours(6L))
        assertEquals(BackupInterval.DAILY, BackupInterval.fromHours(999L))

        val visualKey = "0".repeat(256) + "@100"
        assertFalse(ClueDb.isVisualKey("TXT:damali kumas"))
        assertTrue(ClueDb.isVisualKey(visualKey))
    }

    @Test
    fun tdkDbNotifiesListenersImmediatelyAndAfterLoad() {
        val tdk = TdkDb.fromLinesForTest(listOf("ELMA\tarmut meyve"))
        var calls = 0
        tdk.addOnLoadedListener { calls++ }
        assertEquals(1, calls)

        val deferred = TdkDb { db ->
            db.loadTextStream("KALE\thisar burc".byteInputStream(Charsets.UTF_8)) > 0
        }
        var deferredCalls = 0
        deferred.addOnLoadedListener { deferredCalls++ }
        assertEquals(0, deferredCalls)
        assertTrue(deferred.ensureLoaded())
        assertEquals(1, deferredCalls)
    }
}
