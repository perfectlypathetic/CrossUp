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
    fun addIfDistinct(
        label: String,
        rawVec: FloatArray,
        normalize: Boolean = true,
        dupCosineThreshold: Float = DEFAULT_DUP_COSINE_THRESHOLD
    ): Boolean {
        val clean = label.trim().uppercase(TR)
        if (clean.length < 2 || rawVec.isEmpty()) return false
        if (dim != 0 && rawVec.size != dim) return false
        val norm = if (normalize) l2Normalize(rawVec) ?: return false else rawVec.copyOf()
        for (entry in entries) {
            if (entry.label == clean && dot(norm, entry.vec) >= dupCosineThreshold) {
                return false
            }
        }
        return add(clean, norm, normalize = false)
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
        val parsed = parseJsonEntries(raw)
        var added = 0
        for (entry in parsed) {
            if (add(entry.label, entry.vec, normalize = true)) added++
        }
        return added
    }

    @Synchronized
    fun mergeJson(raw: String, dupCosineThreshold: Float = DEFAULT_DUP_COSINE_THRESHOLD): Int {
        val parsed = parseJsonEntries(raw)
        var added = 0
        for (entry in parsed) {
            if (addIfDistinct(entry.label, entry.vec, normalize = true, dupCosineThreshold = dupCosineThreshold)) {
                added++
            }
        }
        return added
    }

    companion object {
        const val FORMAT_VERSION = 1
        const val DEFAULT_MAX_PER_LABEL = 6
        const val DEFAULT_DUP_COSINE_THRESHOLD = 0.995f
        private val TR = Locale.forLanguageTag("tr-TR")

        internal fun parseJsonEntries(raw: String): List<IconEmbeddingEntry> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith("{")) return emptyList()
            val out = ArrayList<IconEmbeddingEntry>()
            var pos = 0
            while (pos < trimmed.length) {
                val next = parseNextEntry(trimmed, pos) ?: break
                out.add(next.first)
                pos = next.second
            }
            return out
        }

        private fun parseNextEntry(src: String, startPos: Int): Pair<IconEmbeddingEntry, Int>? {
            val labelKey = src.indexOf("\"label\"", startPos)
            if (labelKey < 0) return null
            val colon1 = src.indexOf(':', labelKey + 7)
            if (colon1 < 0) return null
            val qOpen = src.indexOf('"', colon1 + 1)
            if (qOpen < 0) return null
            val (label, afterLabel) = readJsonString(src, qOpen + 1) ?: return null
            val vecKey = src.indexOf("\"vec\"", afterLabel)
            if (vecKey < 0) return null
            val arrOpen = src.indexOf('[', vecKey + 5)
            if (arrOpen < 0) return null
            val arrClose = src.indexOf(']', arrOpen + 1)
            if (arrClose < 0) return null
            val vec = parseFloatArraySlice(src, arrOpen + 1, arrClose)
            return IconEmbeddingEntry(label, vec) to (arrClose + 1)
        }

        private fun readJsonString(src: String, start: Int): Pair<String, Int>? {
            val sb = StringBuilder()
            var i = start
            while (i < src.length) {
                val c = src[i++]
                if (c == '"') return sb.toString() to i
                if (c == '\\' && i < src.length) {
                    val esc = src[i++]
                    sb.append(
                        when (esc) {
                            '"', '\\', '/' -> esc
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            else -> esc
                        }
                    )
                } else {
                    sb.append(c)
                }
            }
            return null
        }

        private fun parseFloatArraySlice(src: String, start: Int, end: Int): FloatArray {
            if (start >= end) return FloatArray(0)
            var cap = 1
            for (k in start until end) if (src[k] == ',') cap++
            val tmp = FloatArray(cap)
            var count = 0
            var tokStart = start
            var i = start
            while (i <= end) {
                if (i == end || src[i] == ',') {
                    val piece = src.substring(tokStart, i).trim()
                    val f = piece.toFloatOrNull()
                    if (f != null) tmp[count++] = f
                    tokStart = i + 1
                }
                i++
            }
            return if (count == tmp.size) tmp else tmp.copyOf(count)
        }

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
    }
}
