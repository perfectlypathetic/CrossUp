package com.example.crossup.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class VisionModelDownloaderTest {

    @Test
    fun verifyAndInstallSucceedsOnMatchingSha256() {
        val dir = Files.createTempDirectory("vision_dl_ok").toFile()
        try {
            val part = File(dir, "icon_embedder.tflite.part")
            val target = File(dir, "icon_embedder.tflite")
            part.writeBytes("sample-tflite-payload".toByteArray())
            val sha = VisionModelDownloader.sha256Hex(part)

            val installed = VisionModelDownloader.verifyAndInstall(part, target, sha, sha.uppercase())
            assertEquals(target, installed)
            assertTrue(target.isFile)
            assertFalse(part.exists())
            assertEquals(sha, VisionModelDownloader.sha256Hex(target))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun verifyAndInstallDeletesPartAndThrowsOnMismatch() {
        val dir = Files.createTempDirectory("vision_dl_bad").toFile()
        try {
            val part = File(dir, "icon_embedder.tflite.part")
            val target = File(dir, "icon_embedder.tflite")
            part.writeBytes("corrupted-payload".toByteArray())

            var threw = false
            try {
                VisionModelDownloader.verifyAndInstall(part, target, "0000", "ffff")
            } catch (_: IOException) {
                threw = true
            }
            assertTrue(threw)
            assertFalse(part.exists())
            assertFalse(target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloadRejectsNonHttpsUrlBeforeNetworkCall() {
        val dir = Files.createTempDirectory("vision_dl_http").toFile()
        try {
            val target = File(dir, "icon_embedder.tflite")
            val res = VisionModelDownloader.download(
                targetFile = target,
                urlString = "http://storage.googleapis.com/model.tflite"
            )
            assertTrue(res.isFailure)
            assertTrue(res.exceptionOrNull() is IllegalArgumentException)
            assertFalse(target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
