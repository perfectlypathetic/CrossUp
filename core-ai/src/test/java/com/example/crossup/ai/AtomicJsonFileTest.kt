package com.example.crossup.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AtomicJsonFileTest {

    private fun tempDir(): File = Files.createTempDirectory("crossup_atomic_test").toFile()

    @Test
    fun writeAndReadRoundTripCreatesBackupOnOverwrite() {
        val dir = tempDir()
        try {
            val target = File(dir, "clues3.json")
            val store = AtomicJsonFile(target, "Test")

            store.write("{\"v\":1}")
            val r1 = store.read { it }
            assertTrue(r1.primaryOk)
            assertFalse(r1.fromBackup)
            assertEquals("{\"v\":1}", r1.value)
            assertFalse(File(dir, "clues3.json.bak").exists())

            store.write("{\"v\":2}")
            val r2 = store.read { it }
            assertTrue(r2.primaryOk)
            assertEquals("{\"v\":2}", r2.value)
            assertEquals("{\"v\":1}", File(dir, "clues3.json.bak").readText())
            assertFalse(File(dir, "clues3.json.tmp").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptPrimaryQuarantinesFileAndFallsBackToBackup() {
        val dir = tempDir()
        try {
            val target = File(dir, "letters.json")
            val store = AtomicJsonFile(target, "Test")

            store.write("[\"A\"]")
            store.write("[\"A\",\"B\"]")
            target.writeText("{corrupt json")

            val res = store.read { txt ->
                if (!txt.startsWith("[")) error("bad json")
                txt
            }
            assertFalse(res.primaryOk)
            assertTrue(res.fromBackup)
            assertEquals("[\"A\"]", res.value)
            assertNotNull(res.quarantined)
            assertTrue(res.quarantined!!.name.startsWith("letters.corrupt."))
            assertTrue(res.quarantined!!.name.endsWith(".json"))
            assertTrue(res.quarantined!!.exists())
            assertFalse(target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun deleteAllRemovesPrimaryBackupAndTmp() {
        val dir = tempDir()
        try {
            val target = File(dir, "pending.json")
            val store = AtomicJsonFile(target, "Test")
            store.write("{\"a\":1}")
            store.write("{\"a\":2}")
            File(dir, "pending.json.tmp").writeText("leftover")

            store.deleteAll()
            assertFalse(target.exists())
            assertFalse(File(dir, "pending.json.bak").exists())
            assertFalse(File(dir, "pending.json.tmp").exists())

            val empty = store.read { it }
            assertNull(empty.value)
            assertFalse(empty.primaryOk)
            assertFalse(empty.fromBackup)
        } finally {
            dir.deleteRecursively()
        }
    }
}
