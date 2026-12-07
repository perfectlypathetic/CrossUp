package com.example.crossup.ai

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import kotlin.math.sqrt

/**
 * Tek bir nöral ikon gömüsü girdisi (`label` + L2-normalize edilmiş [vec]).
 */
data class IconEmbeddingEntry(
    val label: String,
    val vec: FloatArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IconEmbeddingEntry) return false
        return label == other.label && vec.contentEquals(other.vec)
    }

    override fun hashCode(): Int = 31 * label.hashCode() + vec.contentHashCode()
}

/**
 * Saf JVM nöral vektör ikon indeksi (TFLite / MobileCLIP gömüleri için).
 *  - İkili biçim (`ICN1`): ön-hesaplanmış büyük etiket sözlüğü için hızlı okuma/yazma.
 *  - JSON biçimi: oturumlar arası öğrenilen resimli ipucu örneklerinin kalıcı saklanması için.
 */
class VectorIconIndex(
    private val maxPerLabel: Int = DEFAULT_MAX_PER_LABEL
) {
    private val entries = ArrayList<IconEmbeddingEntry>()

    @Volatile
    var dim: Int = 0
        private set

    val size: Int
        @Synchronized get() = entries.size

    @Synchronized
    fun add(label: String, rawVec: FloatArray, normalize: Boolean = true): Boolean {
        val clean = label.trim().uppercase(TR)
        if (clean.length < 2 || rawVec.isEmpty()) return false
        if (dim == 0) dim = rawVec.size else if (rawVec.size != dim) return false
        val norm = if (normalize) l2Normalize(rawVec) ?: return false else rawVec.copyOf()
        val sameLabel = entries.indices.filter { entries[it].label == clean }
        if (sameLabel.size >= maxPerLabel) {
            entries.removeAt(sameLabel.first())
        }
        entries.add(IconEmbeddingEntry(clean, norm))
        return true
    }

    @Synchronized
    fun clear() {
        entries.clear()
        dim = 0
    }

    @Synchronized
    fun search(queryVec: FloatArray, topK: Int = 8, minScore: Double = 0.55): List<Pair<String, Double>> {
        if (entries.isEmpty() || dim == 0 || queryVec.size != dim) return emptyList()
        val q = l2Normalize(queryVec) ?: return emptyList()
        val bestByLabel = HashMap<String, Double>()
        for (entry in entries) {
            val sim = dot(q, entry.vec).toDouble()
            if (sim >= minScore) {
                val prev = bestByLabel[entry.label]
                if (prev == null || sim > prev) bestByLabel[entry.label] = sim
            }
        }
        return bestByLabel.entries
            .sortedByDescending { it.value }
            .take(topK)
            .map { it.key to it.value }
    }

    @Synchronized
    fun writeBinary(out: OutputStream) {
        val d = DataOutputStream(out)
        d.writeByte('I'.code)
        d.writeByte('C'.code)
        d.writeByte('N'.code)
        d.writeByte('1'.code)
        d.writeInt(FORMAT_VERSION)
        d.writeInt(dim)
        d.writeInt(entries.size)
        for (entry in entries) {
            d.writeUTF(entry.label)
            for (v in entry.vec) d.writeFloat(v)
        }
        d.flush()
    }

    @Synchronized
    fun loadBinary(inp: InputStream): Int {
        val d = DataInputStream(inp)
        val b0 = d.readByte().toInt()
        val b1 = d.readByte().toInt()
        val b2 = d.readByte().toInt()
        val b3 = d.readByte().toInt()
        val headerErr = if (b0 != 'I'.code || b1 != 'C'.code || b2 != 'N'.code || b3 != '1'.code) {
            "Geçersiz ICN1 gömü başlığı"
        } else {
            val ver = d.readInt()
            if (ver != FORMAT_VERSION) "Desteklenmeyen ICN1 sürümü: $ver" else null
        }
        if (headerErr != null) throw IOException(headerErr)
        val fileDim = d.readInt()
        val count = d.readInt()
        if (fileDim <= 0 || count < 0) throw IOException("Geçersiz boyut: dim=$fileDim count=$count")
        for (i in 0 until count) {
            val label = d.readUTF()
            val vec = FloatArray(fileDim)
            for (k in 0 until fileDim) vec[k] = d.readFloat()
            add(label, vec, normalize = true)
        }
        return entries.size
    }

    @Synchronized
    fun toJson(): String {
        val sb = StringBuilder(entries.size * 64 + 32)
        sb.append("{\"dim\":").append(dim).append(",\"items\":[")
        entries.forEachIndexed { idx, entry ->
            if (idx > 0) sb.append(',')
            sb.append("{\"label\":\"").append(escapeJson(entry.label)).append("\",\"vec\":[")
            entry.vec.forEachIndexed { vi, vf ->
                if (vi > 0) sb.append(',')
                sb.append(String.format(Locale.US, "%.6f", vf))
            }
            sb.append("]}")
        }
        sb.append("]}")
        return sb.toString()
    }

    @Synchronized
    fun loadJson(raw: String): Int {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return 0
        var added = 0
        for (match in ITEM_REGEX.findAll(trimmed)) {
            val label = unescapeJson(match.groupValues[1])
            val vec = match.groupValues[2]
                .split(',')
                .mapNotNull { it.trim().toFloatOrNull() }
                .toFloatArray()
            if (add(label, vec, normalize = true)) added++
        }
        return added
    }

    companion object {
        const val FORMAT_VERSION = 1
        const val DEFAULT_MAX_PER_LABEL = 6
        private val TR = Locale.forLanguageTag("tr-TR")
        private val ITEM_REGEX = Regex("\\{\"label\":\"((?:\\\\.|[^\"\\\\])*)\",\"vec\":\\[([^\\]]*)\\]\\}")

        fun l2Normalize(raw: FloatArray): FloatArray? {
            if (raw.isEmpty()) return null
            var sumSq = 0.0
            for (v in raw) {
                if (!v.isFinite()) return null
                sumSq += v.toDouble() * v.toDouble()
            }
            if (sumSq <= 1e-12) return null
            val inv = (1.0 / sqrt(sumSq)).toFloat()
            return FloatArray(raw.size) { i -> raw[i] * inv }
        }

        fun dot(a: FloatArray, b: FloatArray): Float {
            var s = 0f
            val n = minOf(a.size, b.size)
            for (i in 0 until n) s += a[i] * b[i]
            return s
        }

        private fun escapeJson(s: String): String =
            s.replace("\\", "\\\\").replace("\"", "\\\"")

        private fun unescapeJson(s: String): String =
            s.replace("\\\"", "\"").replace("\\\\", "\\")
    }
}
