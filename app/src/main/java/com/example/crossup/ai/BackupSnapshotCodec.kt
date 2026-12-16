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
 * Her veri bölümü için bağımsız sürüm damgası (artımlı/delta birleştirme için).
 */
data class SectionRevisions(
    val clues: Long = 0L,
    val letters: Long = 0L,
    val icons: Long = 0L,
    val matches: Long = 0L
) {
    val total: Long
        get() = clues + letters + icons + matches

    fun toJsonObject(): JSONObject = JSONObject()
        .put("clues", clues)
        .put("letters", letters)
        .put("icons", icons)
        .put("matches", matches)

    fun toJsonString(): String =
        "{\"clues\":$clues,\"letters\":$letters,\"icons\":$icons,\"matches\":$matches}"

    companion object {
        private fun extractLongField(raw: String, key: String): Long? {
            val m = Regex("\"$key\"\\s*:\\s*(-?\\d+)").find(raw) ?: return null
            return m.groupValues[1].toLongOrNull()
        }

        fun fromJsonObject(o: JSONObject?): SectionRevisions? {
            if (o == null) return null
            return SectionRevisions(
                clues = o.optLong("clues", 0L),
                letters = o.optLong("letters", 0L),
                icons = o.optLong("icons", 0L),
                matches = o.optLong("matches", 0L)
            )
        }

        fun fromJsonString(raw: String?): SectionRevisions? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
            val c = extractLongField(trimmed, "clues")
            val l = extractLongField(trimmed, "letters")
            val i = extractLongField(trimmed, "icons")
            val m = extractLongField(trimmed, "matches")
            if (c == null && l == null && i == null && m == null) return null
            return SectionRevisions(c ?: 0L, l ?: 0L, i ?: 0L, m ?: 0L)
        }
    }
}

/**
 * Uzak yedeğin değişmeyen bölümlerini birleştirmeden atlamak için bölüm filtresi.
 */
data class RemoteSectionFilter(
    val skipClues: Boolean = false,
    val skipLetters: Boolean = false,
    val skipIcons: Boolean = false,
    val skipMatches: Boolean = false
) {
    val skippedCount: Int
        get() = listOf(skipClues, skipLetters, skipIcons, skipMatches).count { it }
}

/**
 * Yedek birleştirme sonucu + uzak anlık görüntüdeki bölüm sürüm damgaları.
 */
data class BackupMergeOutcome(
    val stats: BackupMergeStats,
    val remoteSectionRevs: SectionRevisions?
)

/**
 * v5 tam yedekleme (kelimeler + harf şablonları + görsel AI öğrenilen gömüler + maç geçmişi)
 * kodlayıcı/çözücü ve GZIP sıkıştırma yardımcıları. Eski v1..v4 yedekleriyle tam uyumludur.
 */
object BackupSnapshotCodec {
    const val VERSION = 5
    const val GZIP_MIN_BYTES = 1024

    fun localSectionRevisions(ctx: Context): SectionRevisions {
        val app = ctx.applicationContext
        val c = AppContainer.from(app)
        return SectionRevisions(
            clues = c.clueDb.localRevision(),
            letters = c.letterDb.localRevision(),
            icons = c.iconEmbedder.localRevision(),
            matches = MatchHistoryStore.localRevision(app)
        )
    }

    fun localRevision(ctx: Context): Long = localSectionRevisions(ctx).total

    fun computeSectionFilter(
        remoteRevs: SectionRevisions?,
        lastSyncedRemoteRevs: SectionRevisions?
    ): RemoteSectionFilter {
        if (remoteRevs == null || lastSyncedRemoteRevs == null) return RemoteSectionFilter()
        return RemoteSectionFilter(
            skipClues = remoteRevs.clues == lastSyncedRemoteRevs.clues,
            skipLetters = remoteRevs.letters == lastSyncedRemoteRevs.letters,
            skipIcons = remoteRevs.icons == lastSyncedRemoteRevs.icons,
            skipMatches = remoteRevs.matches == lastSyncedRemoteRevs.matches
        )
    }

    fun compressIfBeneficial(plainBytes: ByteArray): ByteArray =
        if (plainBytes.size >= GZIP_MIN_BYTES) gzip(plainBytes) else plainBytes

    fun buildJson(ctx: Context, rev: Long, deviceId: String = ""): String {
        val app = ctx.applicationContext
        val container = AppContainer.from(app)
        val sectionRevs = localSectionRevisions(app)
        val root = JSONObject()
            .put("v", VERSION)
            .put("rev", rev)
            .put("updatedAt", System.currentTimeMillis())
            .put("sectionRevs", sectionRevs.toJsonObject())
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

    fun mergeJson(ctx: Context, text: String): BackupMergeStats =
        mergeJsonWithMeta(ctx, text, null).stats

    fun mergeJsonWithMeta(
        ctx: Context,
        text: String,
        lastSyncedRemoteRevs: SectionRevisions? = null
    ): BackupMergeOutcome {
        val app = ctx.applicationContext
        val container = AppContainer.from(app)
        val o = JSONObject(text)
        val remoteRevs = SectionRevisions.fromJsonObject(o.optJSONObject("sectionRevs"))
        val filter = computeSectionFilter(remoteRevs, lastSyncedRemoteRevs)
        val cluesAdded = if (!filter.skipClues) {
            val clues = if (o.has("clues")) o.getJSONObject("clues") else o
            container.clueDb.mergeJson(clues)
        } else {
            0
        }
        val lettersAdded = if (!filter.skipLetters) {
            o.optJSONArray("letters")?.let { container.letterDb.mergeJson(it) } ?: 0
        } else {
            0
        }
        val iconsAdded = if (!filter.skipIcons) {
            o.optJSONObject("learnedIcons")?.let {
                container.iconEmbedder.mergeLearnedJson(it.toString())
            } ?: 0
        } else {
            0
        }
        val matchesAdded = if (!filter.skipMatches) {
            o.optJSONObject("matchHistory")?.let {
                MatchHistoryStore.mergeJson(app, it.toString())
            } ?: 0
        } else {
            0
        }
        return BackupMergeOutcome(
            stats = BackupMergeStats(cluesAdded, lettersAdded, iconsAdded, matchesAdded),
            remoteSectionRevs = remoteRevs
        )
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
