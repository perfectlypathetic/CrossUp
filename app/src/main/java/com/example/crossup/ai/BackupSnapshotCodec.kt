package com.example.crossup.ai

import android.content.Context
import com.example.crossup.di.AppContainer
import com.example.crossup.game.MatchHistoryStore
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Tek bir yedek birleştirme işleminin istatistik özeti.
 */
data class BackupMergeStats(
    val cluesAdded: Int = 0,
    val lettersAdded: Int = 0,
    val iconsAdded: Int = 0,
    val matchesAdded: Int = 0
) {
    val totalAdded: Int
        get() = cluesAdded + lettersAdded + iconsAdded + matchesAdded

    fun formatTr(): String = buildString {
        append("+").append(cluesAdded).append(" kelime")
        if (lettersAdded > 0) append(", +").append(lettersAdded).append(" harf")
        if (iconsAdded > 0) append(", +").append(iconsAdded).append(" görsel AI")
        if (matchesAdded > 0) append(", +").append(matchesAdded).append(" maç")
    }
}

/**
 * v5 tam yedekleme (kelimeler + harf şablonları + görsel AI öğrenilen gömüler + maç geçmişi)
 * kodlayıcı/çözücü ve GZIP sıkıştırma yardımcıları. Eski v1..v4 yedekleriyle tam uyumludur.
 */
object BackupSnapshotCodec {
    const val VERSION = 5

    fun localRevision(ctx: Context): Long {
        val app = ctx.applicationContext
        val c = AppContainer.from(app)
        return c.clueDb.localRevision() +
            c.letterDb.localRevision() +
            c.iconEmbedder.localRevision() +
            MatchHistoryStore.localRevision(app)
    }

    fun buildJson(ctx: Context, rev: Long, deviceId: String = ""): String {
        val app = ctx.applicationContext
        val container = AppContainer.from(app)
        val root = JSONObject()
            .put("v", VERSION)
            .put("rev", rev)
            .put("updatedAt", System.currentTimeMillis())
        if (deviceId.isNotBlank()) root.put("device", deviceId)
        root.put("clues", container.clueDb.snapshot())
        root.put("letters", container.letterDb.snapshot())
        val learnedRaw = container.iconEmbedder.exportLearnedJson()
        if (learnedRaw.isNotBlank()) {
            runCatching { JSONObject(learnedRaw) }.getOrNull()?.let { root.put("learnedIcons", it) }
        }
        val matchRaw = MatchHistoryStore.exportJson(app)
        if (matchRaw.isNotBlank()) {
            runCatching { JSONObject(matchRaw) }.getOrNull()?.let { root.put("matchHistory", it) }
        }
        return root.toString()
    }

    fun mergeJson(ctx: Context, text: String): BackupMergeStats {
        val app = ctx.applicationContext
        val container = AppContainer.from(app)
        val o = JSONObject(text)
        val clues = if (o.has("clues")) o.getJSONObject("clues") else o
        val cluesAdded = container.clueDb.mergeJson(clues)
        val lettersAdded = o.optJSONArray("letters")?.let { container.letterDb.mergeJson(it) } ?: 0
        val iconsAdded = o.optJSONObject("learnedIcons")?.let {
            container.iconEmbedder.mergeLearnedJson(it.toString())
        } ?: 0
        val matchesAdded = o.optJSONObject("matchHistory")?.let {
            MatchHistoryStore.mergeJson(app, it.toString())
        } ?: 0
        return BackupMergeStats(cluesAdded, lettersAdded, iconsAdded, matchesAdded)
    }

    fun isGzip(bytes: ByteArray): Boolean =
        bytes.size >= 2 && (bytes[0].toInt() and 0xFF) == 0x1F && (bytes[1].toInt() and 0xFF) == 0x8B

    fun decodeBytesToText(bytes: ByteArray): String {
        val plain = if (isGzip(bytes)) gunzip(bytes) else bytes
        return plain.toString(Charsets.UTF_8)
    }

    fun gzip(bytes: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream(maxOf(256, bytes.size / 3))
        GZIPOutputStream(baos).use { gz ->
            gz.write(bytes)
        }
        return baos.toByteArray()
    }

    fun gunzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(maxOf(512, bytes.size * 3))
        GZIPInputStream(ByteArrayInputStream(bytes)).use { gz ->
            gz.copyTo(out)
        }
        return out.toByteArray()
    }
}
