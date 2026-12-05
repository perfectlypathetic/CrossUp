package com.example.crossup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpdaterChecksumTest {

    @Test
    fun parseSha256HandlesStandardSha256sumFormatsAndRejectsInvalid() {
        val hex = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
        assertEquals(hex, Updater.parseSha256("$hex  CrossUp.apk\n"))
        assertEquals(hex, Updater.parseSha256("  ${hex.uppercase()}  CrossUp.apk  \n"))
        assertEquals(hex, Updater.parseSha256(hex))
        assertEquals(hex, Updater.parseSha256("\n\n$hex *CrossUp.apk\n"))

        assertNull(Updater.parseSha256(""))
        assertNull(Updater.parseSha256("   \n  "))
        assertNull(Updater.parseSha256("abc123  CrossUp.apk"))
        assertNull(Updater.parseSha256("z1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"))
    }

    @Test
    fun sha256HexMatchesKnownDigests() {
        val emptyFile = File.createTempFile("crossup_empty", ".bin")
        val helloFile = File.createTempFile("crossup_hello", ".bin")
        try {
            assertEquals(
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                Updater.sha256Hex(emptyFile)
            )
            helloFile.writeText("hello\n", Charsets.UTF_8)
            assertEquals(
                "5891b5b522d5df086d0ff0b110fbd9d21bb4fc7163af34d08286a2e846f6be03",
                Updater.sha256Hex(helloFile)
            )
        } finally {
            emptyFile.delete()
            helloFile.delete()
        }
    }

    @Test
    fun isTrustedDownloadUrlAcceptsOfficialGithubAndRejectsSpoofed() {
        assertTrue(Updater.isTrustedDownloadUrl("https://github.com/perfectlypathetic/CrossUp/releases/download/v10/CrossUp.apk"))
        assertTrue(Updater.isTrustedDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/123/CrossUp.apk"))
        assertTrue(Updater.isTrustedDownloadUrl("https://release-assets.githubusercontent.com/123/CrossUp.apk.sha256"))
        assertTrue(Updater.isTrustedDownloadUrl("https://api.github.com/repos/perfectlypathetic/CrossUp/releases/latest"))

        assertFalse(Updater.isTrustedDownloadUrl(""))
        assertFalse(Updater.isTrustedDownloadUrl("   "))
        assertFalse(Updater.isTrustedDownloadUrl("not a url"))
        assertFalse(Updater.isTrustedDownloadUrl("http://github.com/perfectlypathetic/CrossUp/releases/download/v10/CrossUp.apk"))
        assertFalse(Updater.isTrustedDownloadUrl("https://evil.com/github.com/CrossUp.apk"))
        assertFalse(Updater.isTrustedDownloadUrl("https://github.com.evil.com/CrossUp.apk"))
        assertFalse(Updater.isTrustedDownloadUrl("https://githubusercontent.com/CrossUp.apk"))
        assertFalse(Updater.isTrustedDownloadUrl("https://attacker@github.com/CrossUp.apk"))
    }

    @Test
    fun findCachedApkInDirReusesVerifiedFileAndInvalidatesMismatch() {
        val dir = java.nio.file.Files.createTempDirectory("crossup_apk_cache").toFile()
        try {
            val url = "https://github.com/perfectlypathetic/CrossUp/releases/download/v300/CrossUp.apk"
            val rel = Updater.Release(build = 300, tag = "v300", apkUrl = url, notes = "")
            val apk = Updater.apkFile(dir, 300)
            apk.writeText("fake-apk-bytes-v300", Charsets.UTF_8)
            val sha = Updater.sha256Hex(apk)
            val size = apk.length()

            // Geçerli önbellek eşleşmesi → yeniden indirmeden aynı dosyayı döner.
            val hit = Updater.findCachedApkInDir(dir, rel, 300, url, sha, size)
            assertEquals(apk, hit)

            // Farklı build veya farklı URL → önbellek atlanır.
            assertNull(Updater.findCachedApkInDir(dir, rel, 299, url, sha, size))
            assertNull(Updater.findCachedApkInDir(dir, rel, 300, "$url?alt=1", sha, size))

            // Bozulmuş / değiştirilmiş APK baytları → önbellekten reddedilir ve dosya silinir.
            apk.writeText("tampered-apk-bytes!", Charsets.UTF_8)
            assertNull(Updater.findCachedApkInDir(dir, rel, 300, url, sha, apk.length()))
            assertFalse(apk.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
