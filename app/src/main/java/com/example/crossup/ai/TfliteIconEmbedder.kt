package com.example.crossup.ai

import android.content.Context
import com.example.crossup.GameLog
import com.example.crossup.parser.PixelSource
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * Cihaz içi TFLite / MobileCLIP görsel gömücü.
 *
 * Model ve etiket indeksi arama sırası:
 *  1. `filesDir/models/icon_embedder.tflite` ve `filesDir/models/icon_embeddings.bin`
 *  2. `assets/icon_embedder.tflite` ve `assets/icon_embeddings.bin`
 *  3. Oturumlar arası öğrenilen nöral prototipler (`filesDir/models/learned_icon_embeddings.json`)
 *
 * Model dosyası cihazda yoksa zarif biçimde devre dışı kalır (yalnızca prototip sınıflandırıcı çalışır).
 */
class TfliteIconEmbedder(ctx: Context) : LearnableIconEmbedder, AutoCloseable {
    private val appCtx = ctx.applicationContext
    private val modelsDir = File(appCtx.filesDir, "models")
    private val learnedStore = AtomicJsonFile(File(modelsDir, LEARNED_FILE), TAG)

    private val baseIndex = VectorIconIndex()
    private val learnedIndex = VectorIconIndex()

    @Volatile
    private var initialized = false

    @Volatile
    private var interpreter: Interpreter? = null

    @Volatile
    private var inputWidth = DEFAULT_INPUT_SIZE

    @Volatile
    private var inputHeight = DEFAULT_INPUT_SIZE

    @Volatile
    private var inputType: DataType = DataType.FLOAT32

    @Volatile
    private var embeddingDim = 0

    @Volatile
    var isModelAvailable: Boolean = false
        private set

    val labelCount: Int
        get() {
            ensureInitialized()
            return baseIndex.size
        }

    val learnedCount: Int
        get() {
            ensureInitialized()
            return learnedIndex.size
        }

    @Synchronized
    fun ensureInitialized() {
        if (initialized) return
        initialized = true
        loadLearnedEmbeddings()
        val buf = loadModelBuffer() ?: return
        runCatching {
            val opts = Interpreter.Options().apply { setNumThreads(2) }
            val interp = Interpreter(buf, opts)
            val inTensor = interp.getInputTensor(0)
            val inShape = inTensor.shape()
            val outShape = interp.getOutputTensor(0).shape()
            if (inShape.size == 4 && inShape[3] == 3 && outShape.size == 2 && outShape[1] > 0) {
                inputHeight = inShape[1]
                inputWidth = inShape[2]
                inputType = inTensor.dataType()
                embeddingDim = outShape[1]
                interpreter = interp
                isModelAvailable = true
                loadBaseEmbeddings()
                GameLog.i(
                    TAG,
                    "TFLite gömücü hazır: ${inputWidth}x$inputHeight ($inputType) dim=$embeddingDim etiket=${baseIndex.size} öğrenilen=${learnedIndex.size}"
                )
            } else {
                interp.close()
                GameLog.w(TAG, "beklenmeyen tensör biçimi: in=${inShape.contentToString()} out=${outShape.contentToString()}")
            }
        }.onFailure { err ->
            GameLog.w(TAG, "TFLite gömücü başlatılamadı: ${err.message}")
        }
    }

    override fun predict(src: PixelSource): List<Pair<String, Double>> {
        ensureInitialized()
        val emb = embed(src) ?: return emptyList()
        val learnedHits = learnedIndex.search(emb, topK = 6, minScore = LEARNED_MIN_SCORE)
        val baseHits = baseIndex.search(emb, topK = 8, minScore = BASE_MIN_SCORE)
        if (learnedHits.isEmpty()) return baseHits
        if (baseHits.isEmpty()) return learnedHits
        val merged = LinkedHashMap<String, Double>()
        for ((w, s) in learnedHits) merged[w] = (s + LEARNED_BONUS).coerceAtMost(0.99)
        for ((w, s) in baseHits) {
            val prev = merged[w]
            if (prev == null || s > prev) merged[w] = s
        }
        return merged.entries.sortedByDescending { it.value }.take(8).map { it.key to it.value }
    }

    @Synchronized
    override fun learn(src: PixelSource, label: String) {
        ensureInitialized()
        val emb = embed(src) ?: return
        if (learnedIndex.add(label, emb, normalize = false)) {
            runCatching {
                modelsDir.mkdirs()
                learnedStore.write(learnedIndex.toJson())
            }.onFailure { err ->
                GameLog.w(TAG, "öğrenilen ikon gömüsü yazılamadı: ${err.message}")
            }
        }
    }

    fun statusSummary(): String {
        ensureInitialized()
        return if (!isModelAvailable) {
            "Görsel AI: pasif (model yok)"
        } else {
            "Görsel AI: TFLite (${baseIndex.size} etiket, ${learnedIndex.size} öğrenilen)"
        }
    }

    @Synchronized
    override fun close() {
        runCatching { interpreter?.close() }.getOrNull()
        interpreter = null
        isModelAvailable = false
    }

    private fun embed(src: PixelSource): FloatArray? {
        val interp = interpreter ?: return null
        val dim = embeddingDim
        if (dim <= 0 || src.width <= 0 || src.height <= 0) return null
        val inBuf = encodeInput(src, inputWidth, inputHeight, inputType)
        val outBuf = ByteBuffer.allocateDirect(dim * FLOAT_BYTES).order(ByteOrder.nativeOrder())
        return synchronized(interp) {
            runCatching {
                interp.run(inBuf, outBuf)
                outBuf.rewind()
                val raw = FloatArray(dim) { outBuf.float }
                VectorIconIndex.l2Normalize(raw)
            }.getOrNull()
        }
    }

    private fun loadModelBuffer(): MappedByteBuffer? {
        val local = File(modelsDir, MODEL_FILE)
        if (local.isFile && local.length() > 0L) {
            return runCatching {
                FileInputStream(local).channel.use { ch ->
                    ch.map(FileChannel.MapMode.READ_ONLY, 0L, local.length())
                }
            }.getOrNull()
        }
        return runCatching {
            appCtx.assets.openFd(MODEL_FILE).use { fd ->
                FileInputStream(fd.fileDescriptor).channel.use { ch ->
                    ch.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
        }.getOrNull()
    }

    private fun loadBaseEmbeddings() {
        val local = File(modelsDir, EMBEDDINGS_FILE)
        val inp = when {
            local.isFile && local.length() > 0L -> runCatching { local.inputStream() }.getOrNull()
            else -> runCatching { appCtx.assets.open(EMBEDDINGS_FILE) }.getOrNull()
        } ?: return
        runCatching {
            inp.use { stream -> baseIndex.loadBinary(BufferedInputStream(stream, 32 * 1024)) }
        }.onFailure { err ->
            GameLog.w(TAG, "ikon gömü indeksi okunamadı: ${err.message}")
        }
    }

    private fun loadLearnedEmbeddings() {
        val raw = learnedStore.read { it }.value ?: return
        runCatching { learnedIndex.loadJson(raw) }
            .onFailure { err -> GameLog.w(TAG, "öğrenilen ikon gömüleri okunamadı: ${err.message}") }
    }

    private fun encodeInput(src: PixelSource, w: Int, h: Int, type: DataType): ByteBuffer {
        val isUint8 = type == DataType.UINT8
        val bytesPerChannel = if (isUint8) 1 else FLOAT_BYTES
        val buf = ByteBuffer.allocateDirect(w * h * 3 * bytesPerChannel).order(ByteOrder.nativeOrder())
        val sxScale = src.width.toFloat() / w
        val syScale = src.height.toFloat() / h
        for (y in 0 until h) {
            val sy = ((y + 0.5f) * syScale).toInt().coerceIn(0, src.height - 1)
            for (x in 0 until w) {
                val sx = ((x + 0.5f) * sxScale).toInt().coerceIn(0, src.width - 1)
                val px = src.rgb(sx, sy)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (isUint8) {
                    buf.put(r.toByte())
                    buf.put(g.toByte())
                    buf.put(b.toByte())
                } else {
                    buf.putFloat((r / 255f - MEAN_R) / STD_R)
                    buf.putFloat((g / 255f - MEAN_G) / STD_G)
                    buf.putFloat((b / 255f - MEAN_B) / STD_B)
                }
            }
        }
        buf.rewind()
        return buf
    }

    companion object {
        private const val TAG = "TfliteIcon"
        private const val MODEL_FILE = "icon_embedder.tflite"
        private const val EMBEDDINGS_FILE = "icon_embeddings.bin"
        private const val LEARNED_FILE = "learned_icon_embeddings.json"
        private const val DEFAULT_INPUT_SIZE = 224
        private const val FLOAT_BYTES = 4
        private const val BASE_MIN_SCORE = 0.58
        private const val LEARNED_MIN_SCORE = 0.68
        private const val LEARNED_BONUS = 0.05
        private const val MEAN_R = 0.48145466f
        private const val MEAN_G = 0.4578275f
        private const val MEAN_B = 0.40821073f
        private const val STD_R = 0.26862954f
        private const val STD_G = 0.26130258f
        private const val STD_B = 0.27577711f
    }
}
