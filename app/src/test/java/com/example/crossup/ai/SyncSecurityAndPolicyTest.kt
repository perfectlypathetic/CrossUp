package com.example.crossup.ai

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
}
