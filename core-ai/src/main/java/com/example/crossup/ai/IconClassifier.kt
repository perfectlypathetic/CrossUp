package com.example.crossup.ai

import com.example.crossup.game.boardLetterFits
import com.example.crossup.parser.PixelSource
import java.io.File
import java.io.InputStream
import java.util.Locale
import kotlin.math.abs

/**
 * İsteğe bağlı harici TFLite / MobileCLIP gömücü uzantı arayüzü.
 */
interface ExternalIconEmbedder {
    fun predict(src: PixelSource): List<Pair<String, Double>>
}

/**
 * Doğrulanan resimli ipucu örneklerini kalıcı olarak öğrenebilen gömücü uzantısı.
 */
interface LearnableIconEmbedder : ExternalIconEmbedder {
    fun learn(src: PixelSource, label: String)
}

/**
 * Tek bir görsel ikon tahmin sonucu.
 */
data class IconPrediction(
    val word: String,
    val confidence: Double,
    val source: String
)

internal data class SemanticIconProto(
    val id: String,
    val words: List<String>,
    val hueWeights: Map<String, Double>,
    val aspectMin: Double,
    val aspectMax: Double,
    val minSymH: Double,
    val hollowBias: Double,
    val edgeBias: String,
    val minChroma: Double,
    val maxChroma: Double
)

private data class FewShotIconProto(
    val word: String,
    val vec: IconFeatureVector
)

/**
 * Resimli ipuçları için hafif, cihaz içi (on-device) görsel ikon sınıflandırıcı:
 *  1) Oturum içinde öğrenilen gerçek ikon örnekleri (48-boyutlu kosinüs benzerliği)
 *  2) Yerleşik Türkçe resimli ipucu prototip atlası (`assets/icon_prototypes.json`)
 *  3) Opsiyonel harici ML/CLIP gömücü kancası
 */
class IconClassifier private constructor(
    private val protos: List<SemanticIconProto>,
    private val embedder: ExternalIconEmbedder? = null
) {
    private val learned = ArrayDeque<FewShotIconProto>(MAX_LEARNED)

    @Synchronized
    fun registerLearnedExample(src: PixelSource, word: String) {
        val clean = word.trim().uppercase(TR)
        if (clean.length < 2) return
        val vec = IconFeatureExtractor.extract(src) ?: return
        while (learned.size >= MAX_LEARNED) learned.removeFirst()
        learned.addLast(FewShotIconProto(clean, vec))
        (embedder as? LearnableIconEmbedder)?.learn(src, clean)
    }

    @Synchronized
    fun learnedCount(): Int = learned.size

    fun prototypeCount(): Int = protos.size

    fun classify(
        src: PixelSource,
        targetLength: Int,
        pattern: String,
        isDictWord: ((String) -> Boolean)? = null,
        maxResults: Int = 4,
        includeBuiltInProtos: Boolean = true
    ): List<IconPrediction> {
        if (targetLength < 2 || pattern.length != targetLength) return emptyList()
        val vec = IconFeatureExtractor.extract(src) ?: return emptyList()
        val bestByWord = LinkedHashMap<String, IconPrediction>()
        scoreFewShot(vec, targetLength, pattern, isDictWord, bestByWord)
        if (includeBuiltInProtos) {
            scoreBuiltInProtos(vec, targetLength, pattern, isDictWord, bestByWord)
        }
        if (embedder != null) {
            for ((w, score) in embedder.predict(src)) {
                if (score >= 0.60) considerCandidate(w, targetLength, pattern, isDictWord, score, "embedder", bestByWord)
            }
        }
        return bestByWord.values
            .sortedByDescending { it.confidence }
            .take(maxResults.coerceAtLeast(1))
    }

    private fun considerCandidate(
        rawWord: String,
        targetLength: Int,
        pattern: String,
        isDictWord: ((String) -> Boolean)?,
        score: Double,
        source: String,
        bestByWord: MutableMap<String, IconPrediction>
    ) {
        val w = rawWord.uppercase(TR)
        if (w.length != targetLength || !matchesPattern(w, pattern)) return
        if (targetLength >= 3 && isDictWord != null && !isDictWord(w)) return
        val cap = if (score >= 0.85) 0.64 else 0.56
        val clamped = score.coerceIn(0.35, cap)
        val prev = bestByWord[w]
        if (prev == null || clamped > prev.confidence) {
            bestByWord[w] = IconPrediction(w, clamped, source)
        }
    }

    private fun scoreFewShot(
        vec: IconFeatureVector,
        targetLength: Int,
        pattern: String,
        isDictWord: ((String) -> Boolean)?,
        bestByWord: MutableMap<String, IconPrediction>
    ) {
        val snapshot = synchronized(this) { learned.toList() }
        for (ex in snapshot) {
            if (ex.word.length != targetLength || !matchesPattern(ex.word, pattern)) continue
            val sim = IconFeatureExtractor.cosineSimilarity(vec.values, ex.vec.values)
            if (sim >= 0.86) {
                considerCandidate(ex.word, targetLength, pattern, isDictWord, 0.54 + (sim - 0.86) * 1.2, "few_shot", bestByWord)
            }
        }
    }

    private fun scoreBuiltInProtos(
        vec: IconFeatureVector,
        targetLength: Int,
        pattern: String,
        isDictWord: ((String) -> Boolean)?,
        bestByWord: MutableMap<String, IconPrediction>
    ) {
        for (p in protos) {
            if (p.words.none { it.length == targetLength && matchesPattern(it, pattern) }) continue
            val score = scoreSemanticProto(vec, p)
            if (score >= 0.55) {
                val conf = 0.36 + (score - 0.55) * 0.72
                for (w in p.words) considerCandidate(w, targetLength, pattern, isDictWord, conf, "proto:${p.id}", bestByWord)
            }
        }
    }

    internal fun scoreSemanticProto(vec: IconFeatureVector, p: SemanticIconProto): Double {
        val v = vec.values
        val chroma = v[16].toDouble()
        if (chroma < p.minChroma - 0.12 || chroma > p.maxChroma + 0.12) return 0.0

        var colorScore = 0.0
        for ((bucket, weight) in p.hueWeights) {
            colorScore += weight * bucketResponse(v, bucket)
        }
        val aspect = vec.aspect.toDouble()
        val aspectScore = when {
            aspect in p.aspectMin..p.aspectMax -> 1.0
            aspect < p.aspectMin -> (1.0 - (p.aspectMin - aspect) * 1.4).coerceIn(0.0, 1.0)
            else -> (1.0 - (aspect - p.aspectMax) * 0.9).coerceIn(0.0, 1.0)
        }
        val symH = v[20].toDouble()
        val symScore = if (p.minSymH <= 0.0) 1.0 else (symH / p.minSymH).coerceIn(0.0, 1.0)
        val hollow = v[22].toDouble()
        val hollowScore = if (p.hollowBias <= 0.0) 1.0 else (1.0 - abs(hollow - p.hollowBias) * 1.1).coerceIn(0.0, 1.0)
        val edgeScore = edgeMatch(v, p.edgeBias)

        return (0.48 * colorScore + 0.18 * aspectScore + 0.14 * symScore + 0.12 * hollowScore + 0.08 * edgeScore)
            .coerceIn(0.0, 1.0)
    }

    private fun bucketResponse(v: FloatArray, bucket: String): Double {
        val chrom = v[16].toDouble()
        val achro = 1.0 - chrom
        return when (bucket) {
            "red" -> chrom * (v[0] + v[11] + 0.35 * v[10]).coerceAtMost(1.0)
            "orange" -> chrom * (v[1] + 0.4 * v[0] + 0.3 * v[2]).coerceAtMost(1.0)
            "yellow" -> chrom * (v[2] + 0.45 * v[1] + 0.25 * v[3]).coerceAtMost(1.0)
            "green" -> chrom * (v[3] + v[4] + v[5]).toDouble().coerceAtMost(1.0)
            "cyan" -> chrom * (v[6] + 0.6 * v[7] + 0.4 * v[5]).coerceAtMost(1.0)
            "blue" -> chrom * (v[7] + v[8] + 0.35 * v[6]).coerceAtMost(1.0)
            "purple" -> chrom * (v[9] + v[10] + 0.35 * v[8]).coerceAtMost(1.0)
            "brown" -> (chrom * (v[0] + v[1]) + 0.5 * v[12]).coerceAtMost(1.0)
            "dark" -> (v[12].toDouble() + 0.25 * achro).coerceAtMost(1.0)
            "gray" -> (v[13].toDouble() + 0.35 * achro).coerceAtMost(1.0)
            "white" -> (v[14].toDouble() + 0.30 * achro).coerceAtMost(1.0)
            else -> 0.0
        }
    }

    private fun edgeMatch(v: FloatArray, bias: String): Double {
        val hv = (v[32] + v[34]).toDouble()
        val diag = (v[33] + v[35]).toDouble()
        return when (bias) {
            "diag" -> (diag * 1.4).coerceIn(0.0, 1.0)
            "hv" -> (hv * 1.35).coerceIn(0.0, 1.0)
            "iso" -> (1.0 - abs(hv - diag) * 1.2).coerceIn(0.0, 1.0)
            else -> 0.8
        }
    }

    private fun matchesPattern(word: String, pattern: String): Boolean {
        for (i in word.indices) {
            val p = pattern[i]
            if (p == '?' || p == '_') continue
            if (!boardLetterFits(p, word[i])) return false
        }
        return true
    }

    companion object {
        private const val MAX_LEARNED = 256
        private val TR = Locale.forLanguageTag("tr-TR")

        fun empty(embedder: ExternalIconEmbedder? = null): IconClassifier =
            IconClassifier(emptyList(), embedder)

        fun fromFile(file: File, embedder: ExternalIconEmbedder? = null): IconClassifier =
            if (file.isFile) fromStream(file.inputStream(), embedder) else IconClassifier(emptyList(), embedder)

        fun fromStream(stream: InputStream, embedder: ExternalIconEmbedder? = null): IconClassifier {
            val json = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return IconClassifier(parseProtos(json), embedder)
        }

        @Suppress("UNCHECKED_CAST")
        internal fun parseProtos(raw: String): List<SemanticIconProto> {
            val arr = ProtoJsonParser(raw).parseArray()
            return arr.mapNotNull { item ->
                val m = item as? Map<String, Any?> ?: return@mapNotNull null
                val id = m["id"] as? String ?: return@mapNotNull null
                val words = (m["words"] as? List<*>)?.mapNotNull { it as? String } ?: return@mapNotNull null
                val hwRaw = m["hueWeights"] as? Map<String, Any?> ?: emptyMap()
                val hw = hwRaw.entries.associate { (k, v) -> k to ((v as? Number)?.toDouble() ?: 0.0) }
                SemanticIconProto(
                    id = id,
                    words = words,
                    hueWeights = hw,
                    aspectMin = (m["aspectMin"] as? Number)?.toDouble() ?: 0.5,
                    aspectMax = (m["aspectMax"] as? Number)?.toDouble() ?: 2.0,
                    minSymH = (m["minSymH"] as? Number)?.toDouble() ?: 0.0,
                    hollowBias = (m["hollowBias"] as? Number)?.toDouble() ?: 0.0,
                    edgeBias = (m["edgeBias"] as? String) ?: "any",
                    minChroma = (m["minChroma"] as? Number)?.toDouble() ?: 0.0,
                    maxChroma = (m["maxChroma"] as? Number)?.toDouble() ?: 1.0
                )
            }
        }
    }
}

private class ProtoJsonParser(private val src: String) {
    private var pos = 0

    fun parseArray(): List<Any?> = runCatching {
        skipWs()
        if (pos >= src.length || src[pos] != '[') return emptyList()
        readArray()
    }.getOrDefault(emptyList())

    private fun skipWs() {
        while (pos < src.length && src[pos].isWhitespace()) pos++
    }

    private fun readValue(): Any? {
        skipWs()
        if (pos >= src.length) return null
        return when (src[pos]) {
            '{' -> readObject()
            '[' -> readArray()
            '"' -> readString()
            't', 'f' -> readBool()
            'n' -> { pos += 4; null }
            else -> readDouble()
        }
    }

    private fun readObject(): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        pos++
        skipWs()
        var done = pos < src.length && src[pos] == '}'
        if (done) pos++
        while (!done && pos < src.length) {
            skipWs()
            val key = readString()
            skipWs()
            if (pos < src.length && src[pos] == ':') pos++
            map[key] = readValue()
            skipWs()
            done = pos >= src.length || src[pos++] == '}'
        }
        return map
    }

    private fun readArray(): List<Any?> {
        val list = ArrayList<Any?>()
        pos++
        skipWs()
        var done = pos < src.length && src[pos] == ']'
        if (done) pos++
        while (!done && pos < src.length) {
            list.add(readValue())
            skipWs()
            done = pos >= src.length || src[pos++] == ']'
        }
        return list
    }

    private fun readString(): String {
        if (pos < src.length && src[pos] == '"') pos++
        val sb = StringBuilder()
        while (pos < src.length) {
            val c = src[pos++]
            if (c == '"') return sb.toString()
            if (c == '\\' && pos < src.length) {
                val esc = src[pos++]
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
        return sb.toString()
    }

    private fun readBool(): Boolean = if (src.startsWith("true", pos)) { pos += 4; true } else { pos += 5; false }

    private fun readDouble(): Double {
        val start = pos
        if (src[pos] == '-') pos++
        while (pos < src.length && (src[pos].isDigit() || src[pos] == '.')) pos++
        return src.substring(start, pos).toDoubleOrNull() ?: 0.0
    }
}
