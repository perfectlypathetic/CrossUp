package com.example.crossup.ai

import android.content.Context
import android.os.SystemClock
import com.example.crossup.GameLog
import com.example.crossup.parser.PixelSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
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
    private val learnedBinFile = File(modelsDir, LEARNED_BIN_FILE)
    private val learnedStore = AtomicJsonFile(File(modelsDir, LEARNED_FILE), TAG)

    private val baseIndex = VectorIconIndex()
    private val learnedIndex = VectorIconIndex()
    private val interpLock = Any()

    private val _readyFlow = MutableStateFlow(false)
    val readyFlow: StateFlow<Boolean> = _readyFlow.asStateFlow()

    val isReady: Boolean
        get() = _readyFlow.value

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
    private var outputType: DataType = DataType.FLOAT32

    @Volatile
    private var outputScale: Float = 1f

    @Volatile
    private var outputZeroPoint: Int = 0

    @Volatile
    private var embeddingDim = 0

    @Volatile
    private var classifierLabels: ImageNetTrLabels? = null

    @Volatile
    var isModelAvailable: Boolean = false
        private set

    fun modelFile(): File = File(modelsDir, MODEL_FILE)

    @Synchronized
    fun reload() {
        synchronized(interpLock) {
            runCatching { interpreter?.close() }.getOrNull()
            interpreter = null
        }
        initialized = false
        _readyFlow.value = false
        isModelAvailable = false
        embeddingDim = 0
        outputType = DataType.FLOAT32
        outputScale = 1f
        outputZeroPoint = 0
        classifierLabels = null
        baseIndex.clear()
        learnedIndex.clear()
        ensureInitialized()
    }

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
        val t0 = SystemClock.elapsedRealtime()
        initialized = true
        loadLearnedEmbeddings()
        val buf = loadModelBuffer()
        if (buf == null) {
            _readyFlow.value = true
            GameLog.i(TAG, "TFLite model yok (${SystemClock.elapsedRealtime() - t0}ms, öğrenilen=${learnedIndex.size})")
            return
        }
        runCatching {
            val opts = Interpreter.Options().apply { setNumThreads(2) }
            val interp = Interpreter(buf, opts)
            val inTensor = interp.getInputTensor(0)
            val inShape = inTensor.shape()
            val outTensor = interp.getOutputTensor(0)
            val outShape = outTensor.shape()
            val outType = outTensor.dataType()
            val validOutType = outType == DataType.FLOAT32 || outType == DataType.UINT8
            if (inShape.size == 4 && inShape[3] == 3 && outShape.size == 2 && outShape[1] > 0 && validOutType) {
                inputHeight = inShape[1]
                inputWidth = inShape[2]
                inputType = inTensor.dataType()
                outputType = outType
                if (outType == DataType.UINT8) {
                    val qp = outTensor.quantizationParams()
                    outputScale = if (qp.scale > 0f) qp.scale else (1f / 255f)
                    outputZeroPoint = qp.zeroPoint
                } else {
                    outputScale = 1f
                    outputZeroPoint = 0
                }
                embeddingDim = outShape[1]
                synchronized(interpLock) {
                    interpreter = interp
                }
                isModelAvailable = true
                loadBaseEmbeddings()
                if (baseIndex.size == 0 && embeddingDim == ImageNetTrLabels.CLASS_COUNT) {
                    loadClassifierLabels()
                }
                val elapsed = SystemClock.elapsedRealtime() - t0
                GameLog.i(
                    TAG,
                    "TFLite hazır (${elapsed}ms): ${inputWidth}x$inputHeight ($inputType→$outputType) dim=$embeddingDim " +
                        "etiket=${baseIndex.size} sınıf=${classifierLabels?.wordCount ?: 0} öğrenilen=${learnedIndex.size}"
                )
            } else {
                interp.close()
                GameLog.w(
                    TAG,
                    "beklenmeyen tensör biçimi: in=${inShape.contentToString()} out=${outShape.contentToString()} ($outType)"
                )
            }
        }.onFailure { err ->
            GameLog.w(TAG, "TFLite gömücü başlatılamadı: ${err.message}")
        }
        _readyFlow.value = true
    }

    override fun predict(src: PixelSource): List<Pair<String, Double>> {
        ensureInitialized()
        val raw = runRawOutput(src) ?: return emptyList()
        val normVec = VectorIconIndex.l2Normalize(raw)
        val learnedHits = if (normVec != null) {
            learnedIndex.search(normVec, topK = 6, minScore = LEARNED_MIN_SCORE)
        } else {
            emptyList()
        }
        val labels = classifierLabels
        val baseHits = when {
            baseIndex.size > 0 && normVec != null ->
                baseIndex.search(normVec, topK = 8, minScore = BASE_MIN_SCORE)
            labels != null -> labels.predictFromProbabilities(raw, topK = 12)
            else -> emptyList()
        }
        if (learnedHits.isEmpty()) return baseHits
        if (baseHits.isEmpty()) return learnedHits
        val merged = LinkedHashMap<String, Double>()
        for ((w, s) in learnedHits) merged[w] = (s + LEARNED_BONUS).coerceAtMost(0.99)
        for ((w, s) in baseHits) {
            val prev = merged[w]
            if (prev == null || s > prev) merged[w] = s
        }
        return merged.entries.sortedByDescending { it.value }.take(10).map { it.key to it.value }
    }

    @Synchronized
    override fun learn(src: PixelSource, label: String) {
        ensureInitialized()
        val raw = runRawOutput(src) ?: return
        val emb = VectorIconIndex.l2Normalize(raw) ?: return
        if (learnedIndex.add(label, emb, normalize = false)) {
            saveLearnedEmbeddings()
        }
    }

    fun localRevision(): Long =
        appCtx.getSharedPreferences(META_PREF, Context.MODE_PRIVATE).getLong(KEY_LEARNED_REV, 0L)

    @Synchronized
    fun exportLearnedJson(): String {
        ensureInitialized()
        return learnedIndex.toJson()
    }

    @Synchronized
    fun mergeLearnedJson(raw: String): Int {
        ensureInitialized()
        val added = learnedIndex.mergeJson(raw)
        if (added > 0) {
            saveLearnedEmbeddings()
            _readyFlow.value = true
            GameLog.i(TAG, "öğrenilen ikon gömüleri birleştirildi: +$added (toplam=${learnedIndex.size})")
        }
        return added
    }

    @Synchronized
    fun clearLearned() {
        ensureInitialized()
        learnedIndex.clear()
        runCatching { learnedBinFile.delete() }
        learnedStore.deleteAll()
        bumpRevision()
        GameLog.i(TAG, "öğrenilen ikon gömüleri sıfırlandı")
    }

    fun peekStatusSummary(): String =
        if (!_readyFlow.value) "Görsel AI: yükleniyor…" else formatStatusSummary()

    fun statusSummary(): String {
        ensureInitialized()
        return formatStatusSummary()
    }

    private fun formatStatusSummary(): String {
        val cls = classifierLabels
        return when {
            !isModelAvailable -> "Görsel AI: pasif (model yok)"
            baseIndex.size > 0 -> "Görsel AI: TFLite (${baseIndex.size} etiket, ${learnedIndex.size} öğrenilen)"
            cls != null -> "Görsel AI: aktif (${cls.wordCount} nesne, ${learnedIndex.size} öğrenilen)"
            else -> "Görsel AI: TFLite (${learnedIndex.size} öğrenilen)"
        }
    }

    @Synchronized
    override fun close() {
        synchronized(interpLock) {
            runCatching { interpreter?.close() }.getOrNull()
            interpreter = null
        }
        isModelAvailable = false
    }

    private fun runRawOutput(src: PixelSource): FloatArray? {
        val dim = embeddingDim
        if (dim <= 0 || src.width <= 0 || src.height <= 0) return null
        val isUint8Out = outputType == DataType.UINT8
        val outBytes = dim * (if (isUint8Out) 1 else FLOAT_BYTES)
        val inBuf = encodeInput(src, inputWidth, inputHeight, inputType)
        val outBuf = ByteBuffer.allocateDirect(outBytes).order(ByteOrder.nativeOrder())
        return synchronized(interpLock) {
            val interp = interpreter ?: return@synchronized null
            runCatching {
                interp.run(inBuf, outBuf)
                outBuf.rewind()
                if (isUint8Out) {
                    val scale = if (outputScale > 0f) outputScale else (1f / 255f)
                    val zp = outputZeroPoint
                    FloatArray(dim) { ((outBuf.get().toInt() and 0xFF) - zp) * scale }
                } else {
                    FloatArray(dim) { outBuf.float }
                }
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

    private fun loadClassifierLabels() {
        val inp = runCatching { appCtx.assets.open(IMAGENET_LABELS_ASSET) }.getOrNull() ?: return
        runCatching {
            inp.use { stream -> classifierLabels = ImageNetTrLabels.load(BufferedInputStream(stream, 16 * 1024)) }
        }.onFailure { err ->
            GameLog.w(TAG, "Türkçe sınıf etiketleri okunamadı: ${err.message}")
        }
    }

    private fun loadLearnedEmbeddings() {
        if (learnedBinFile.isFile && learnedBinFile.length() > 0L) {
            val loaded = runCatching {
                learnedBinFile.inputStream().use { inp ->
                    learnedIndex.loadBinary(BufferedInputStream(inp, 32 * 1024))
                }
            }
            if (loaded.isSuccess) return
            GameLog.w(TAG, "ikili öğrenilen gömü okunamadı, JSON'dan deneniyor: ${loaded.exceptionOrNull()?.message}")
            learnedIndex.clear()
        }
        val raw = learnedStore.read { it }.value ?: return
        val cnt = runCatching { learnedIndex.loadJson(raw) }
            .onFailure { err -> GameLog.w(TAG, "öğrenilen ikon gömüleri okunamadı: ${err.message}") }
            .getOrDefault(0)
        if (cnt > 0) {
            writeLearnedBinary()
            GameLog.i(TAG, "öğrenilen ikon gömüleri ikili biçime geçirildi ($cnt adet)")
        }
    }

    private fun saveLearnedEmbeddings() {
        writeLearnedBinary()
        bumpRevision()
    }

    private fun writeLearnedBinary() {
        runCatching {
            modelsDir.mkdirs()
            val tmp = File(modelsDir, "$LEARNED_BIN_FILE.tmp")
            BufferedOutputStream(FileOutputStream(tmp), 32 * 1024).use { out ->
                learnedIndex.writeBinary(out)
            }
            if (learnedBinFile.exists()) learnedBinFile.delete()
            if (!tmp.renameTo(learnedBinFile)) {
                tmp.copyTo(learnedBinFile, overwrite = true)
                tmp.delete()
            }
        }.onFailure { err ->
            GameLog.w(TAG, "öğrenilen ikon gömüsü yazılamadı: ${err.message}")
        }
    }

    private fun bumpRevision() {
        val prefs = appCtx.getSharedPreferences(META_PREF, Context.MODE_PRIVATE)
        val next = prefs.getLong(KEY_LEARNED_REV, 0L) + 1L
        prefs.edit().putLong(KEY_LEARNED_REV, next).apply()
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
        private const val META_PREF = "vision_meta"
        private const val KEY_LEARNED_REV = "learned_rev"
        private const val MODEL_FILE = "icon_embedder.tflite"
        private const val EMBEDDINGS_FILE = "icon_embeddings.bin"
        private const val LEARNED_BIN_FILE = "learned_icon_embeddings.bin"
        private const val LEARNED_FILE = "learned_icon_embeddings.json"
        private const val IMAGENET_LABELS_ASSET = "imagenet_tr.tsv"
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
