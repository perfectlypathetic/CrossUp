package com.example.crossup.ai

import java.io.InputStream
import java.util.Locale

/**
 * ImageNet-1000 sınıf indekslerini (0..999) Türkçe bulmaca kelimelerine eşler ve
 * sınıflandırıcı olasılık dağılımından kelime adayları üretir.
 *
 * İnce ayrıntılı sınıfları (ör. ~120 köpek ırkı, ~7 kedi ırkı) aynı Türkçe kelime altında
 * toplayarak toplam olasılığı hesaplar.
 */
class ImageNetTrLabels(private val byIndex: Map<Int, List<String>>) {

    val classCount: Int get() = byIndex.size

    val wordCount: Int by lazy {
        val unique = HashSet<String>(byIndex.size)
        for (words in byIndex.values) unique.addAll(words)
        unique.size
    }

    fun predictFromProbabilities(
        probs: FloatArray,
        topK: Int = 12,
        minProb: Double = DEFAULT_MIN_PROB
    ): List<Pair<String, Double>> {
        if (probs.isEmpty() || byIndex.isEmpty()) return emptyList()
        val summed = HashMap<String, Double>()
        for (i in probs.indices) {
            val p = probs[i]
            val words = if (p.isFinite() && p > NOISE_FLOOR) byIndex[i] else null
            if (words != null) {
                for (w in words) {
                    summed[w] = (summed[w] ?: 0.0) + p.toDouble()
                }
            }
        }
        if (summed.isEmpty()) return emptyList()
        val denom = (1.0 - minProb).coerceAtLeast(1e-6)
        return summed.entries
            .asSequence()
            .filter { it.value >= minProb }
            .map { (word, prob) ->
                val clamped = prob.coerceIn(minProb, 1.0)
                val conf = MIN_CONF + (MAX_CONF - MIN_CONF) * ((clamped - minProb) / denom)
                word to conf
            }
            .sortedByDescending { it.second }
            .take(topK.coerceAtLeast(1))
            .toList()
    }

    companion object {
        private val TR = Locale.forLanguageTag("tr-TR")
        const val CLASS_COUNT = 1000
        const val DEFAULT_MIN_PROB = 0.08
        private const val NOISE_FLOOR = 0.005f
        private const val MIN_CONF = 0.60
        private const val MAX_CONF = 0.92

        fun load(stream: InputStream): ImageNetTrLabels =
            parse(stream.bufferedReader(Charsets.UTF_8).readText())

        fun parse(text: String): ImageNetTrLabels {
            val map = LinkedHashMap<Int, List<String>>()
            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                val tab = if (line.isNotEmpty() && !line.startsWith("#")) line.indexOf('\t') else -1
                val idx = if (tab > 0) line.substring(0, tab).trim().toIntOrNull() else null
                if (idx != null && idx in 0 until CLASS_COUNT) {
                    val words = line.substring(tab + 1)
                        .split(',')
                        .asSequence()
                        .map { it.trim().uppercase(TR) }
                        .filter { it.length >= 2 }
                        .distinct()
                        .toList()
                    if (words.isNotEmpty()) map[idx] = words
                }
            }
            return ImageNetTrLabels(map)
        }
    }
}
