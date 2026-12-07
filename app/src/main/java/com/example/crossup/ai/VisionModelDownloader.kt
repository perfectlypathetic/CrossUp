package com.example.crossup.ai

import com.example.crossup.GameLog
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * Cihaz içi Görsel AI TFLite modelini (Google MediaPipe EfficientNet-Lite0 INT8)
 * tek tıkla HTTPS üzerinden indirir ve SHA-256 ile doğrular.
 */
object VisionModelDownloader {
    private const val TAG = "VisionDl"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 3
    private const val BUFFER_BYTES = 16 * 1024

    const val MODEL_URL =
        "https://storage.googleapis.com/mediapipe-models/image_classifier/efficientnet_lite0/int8/1/efficientnet_lite0.tflite"
    const val MODEL_SHA256 =
        "bc2ffe19c1118de0c0c2a9088992da5589722656e0fba81421385300a4a34b16"
    const val MODEL_SIZE_LABEL = "5,2 MB"

    fun download(
        targetFile: File,
        urlString: String = MODEL_URL,
        expectedSha256: String = MODEL_SHA256,
        onProgress: (Int) -> Unit = {}
    ): Result<File> = runCatching {
        val initialUri = URI(urlString)
        require(initialUri.scheme.equals("https", ignoreCase = true)) {
            "Yalnızca HTTPS indirmeleri desteklenir"
        }
        val parent = targetFile.parentFile ?: error("Geçersiz hedef klasör: $targetFile")
        parent.mkdirs()
        val partFile = File(parent, "${targetFile.name}.part")
        partFile.delete()

        var conn: HttpURLConnection? = null
        try {
            conn = openHttpsWithRedirects(urlString)
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP $code")
            }
            val totalBytes = conn.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastPct = -1

            BufferedInputStream(conn.inputStream, BUFFER_BYTES).use { inp ->
                FileOutputStream(partFile).use { out ->
                    val buf = ByteArray(BUFFER_BYTES)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        downloaded += n
                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    out.flush()
                }
            }
            onProgress(100)
            val actualSha = digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
            verifyAndInstall(partFile, targetFile, actualSha, expectedSha256)
        } catch (err: Exception) {
            partFile.delete()
            GameLog.w(TAG, "model indirme hatası: ${err.message}")
            throw err
        } finally {
            conn?.disconnect()
        }
    }

    internal fun verifyAndInstall(
        partFile: File,
        targetFile: File,
        actualSha256: String,
        expectedSha256: String
    ): File {
        if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
            partFile.delete()
            throw IOException("SHA-256 doğrulaması başarısız")
        }
        targetFile.parentFile?.mkdirs()
        if (targetFile.exists() && !targetFile.delete()) {
            partFile.delete()
            throw IOException("Eski model dosyası değiştirilemedi")
        }
        if (!partFile.renameTo(targetFile)) {
            try {
                partFile.copyTo(targetFile, overwrite = true)
            } finally {
                partFile.delete()
            }
        }
        return targetFile
    }

    internal fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { inp ->
            val buf = ByteArray(BUFFER_BYTES)
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
    }

    private fun openHttpsWithRedirects(startUrl: String): HttpURLConnection {
        var curUrl = startUrl
        for (hop in 0..MAX_REDIRECTS) {
            val uri = URI(curUrl)
            require(uri.scheme.equals("https", ignoreCase = true)) {
                "Yönlendirme HTTPS olmalıdır: $curUrl"
            }
            val conn = (URL(curUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
            }
            val code = conn.responseCode
            val isRedirect = code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            if (!isRedirect) return conn
            val loc = conn.getHeaderField("Location")
            conn.disconnect()
            if (loc.isNullOrBlank()) throw IOException("Geçersiz yönlendirme ($code)")
            curUrl = uri.resolve(loc).toString()
        }
        throw IOException("Çok fazla yönlendirme")
    }
}
