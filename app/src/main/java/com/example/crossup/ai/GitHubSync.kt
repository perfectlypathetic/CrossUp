package com.example.crossup.ai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.crossup.BuildConfig
import com.example.crossup.GameLog
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.KeyStore
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Haftalık GitHub ortak kelime eşitlemesi.
 *
 * - İndirme (herkes, şifresiz): `community/clues.json` dosyasını haftada bir çekip yerel [ClueDb] ile birleştirir.
 * - Yükleme (isteğe bağlı token ile): Fine-grained PAT girilmiş cihazlar haftada bir kendi [ClueDb] verisini
 *   `community/submissions/<deviceId>.json` olarak GitHub'a gönderir. GitHub Actions bunları ortak dosyada birleştirir.
 */
object GitHubSync {
    private const val TAG = "GitHubSync"
    private const val PREF = "gh_sync"
    private const val KEY_TOKEN = "token"
    private const val KEY_TOKEN_ENC = "token_enc"
    private const val KEYSTORE_ALIAS = "crossup_gh_token_v1"
    private const val KEY_DEVICE = "device_id"
    private const val KEY_LAST_PULL = "last_pull_ms"
    private const val KEY_LAST_PULL_BUILD = "last_pull_build"
    private const val KEY_LAST_PUSH = "last_push_ms"
    private const val KEY_ETAG = "last_etag"
    private const val KEY_MSG = "last_msg"
    private const val KEY_ENABLED = "enabled"

    /** Otomatik eşitleme aralığı: 7 gün. */
    const val WEEK_MS = 7L * 24 * 60 * 60 * 1000L

    /** Ağ hatası / çevrimdışı durumda arka arkaya denemeyi engellemek için kısa bekleme (10 dk). */
    private const val RETRY_COOLDOWN_MS = 10L * 60 * 1000L

    private val running = AtomicBoolean(false)
    @Volatile private var lastAutoAttemptMs = 0L

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, true)

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply()
        GameLog.i(TAG, "haftalık GitHub eşitleme: ${if (on) "AÇIK" else "KAPALI"}")
    }

    fun hasToken(ctx: Context): Boolean = !readToken(ctx).isNullOrBlank()

    fun setToken(ctx: Context, token: String?): Boolean {
        val clean = token?.trim().orEmpty()
        val ed = prefs(ctx).edit().remove(KEY_TOKEN)
        if (clean.isEmpty()) {
            ed.remove(KEY_TOKEN_ENC).apply()
            GameLog.i(TAG, "GitHub yükleme tokenı silindi")
            return true
        }
        val enc = encryptToken(clean)
        if (enc == null) {
            GameLog.e(TAG, "Keystore şifreleme başarısız — token güvenlik nedeniyle düz metin kaydedilmedi")
            return false
        }
        ed.putString(KEY_TOKEN_ENC, enc).apply()
        GameLog.i(TAG, "GitHub yükleme tokenı güvenli olarak kaydedildi")
        return true
    }

    private fun readToken(ctx: Context): String? {
        val p = prefs(ctx)
        val enc = p.getString(KEY_TOKEN_ENC, null)
        if (!enc.isNullOrBlank()) {
            return decryptToken(enc)
        }
        // Eski düz token varsa şifreli alana geçir
        val legacy = p.getString(KEY_TOKEN, null)?.trim()
        if (!legacy.isNullOrBlank()) {
            val migrated = encryptToken(legacy)
            if (migrated != null) {
                p.edit().putString(KEY_TOKEN_ENC, migrated).remove(KEY_TOKEN).apply()
            }
            return legacy
        }
        return null
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    private fun encryptToken(plain: String): String? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val out = ByteArray(1 + iv.size + ct.size)
        out[0] = iv.size.toByte()
        System.arraycopy(iv, 0, out, 1, iv.size)
        System.arraycopy(ct, 0, out, 1 + iv.size, ct.size)
        Base64.encodeToString(out, Base64.NO_WRAP)
    } catch (e: Exception) {
        GameLog.w(TAG, "token şifreleme hatası: ${e.message}")
        null
    }

    private fun decryptToken(encoded: String): String? {
        return try {
            val raw = Base64.decode(encoded, Base64.NO_WRAP)
            if (raw.size < 14) return null
            val ivLen = raw[0].toInt() and 0xFF
            if (raw.size <= 1 + ivLen) return null
            val iv = raw.copyOfRange(1, 1 + ivLen)
            val ct = raw.copyOfRange(1 + ivLen, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8).trim()
        } catch (e: Exception) {
            GameLog.w(TAG, "token çözme hatası: ${e.message}")
            null
        }
    }

    fun lastMessage(ctx: Context): String = prefs(ctx).getString(KEY_MSG, "") ?: ""

    fun deviceId(ctx: Context): String {
        val p = prefs(ctx)
        p.getString(KEY_DEVICE, null)?.let { if (it.isNotBlank()) return it }
        val bytes = ByteArray(4)
        SecureRandom().nextBytes(bytes)
        val id = bytes.joinToString("") { "%02x".format(it) }
        p.edit().putString(KEY_DEVICE, id).apply()
        return id
    }

    /**
     * Haftalık zamanı geldiyse arka planda eşitleme yapar (indirme + token varsa yükleme).
     * Zamanı gelmediyse ağ çağrısı yapmadan `false` döner.
     */
    fun syncIfDue(ctx: Context): Boolean {
        val app = ctx.applicationContext
        if (!isEnabled(app) || BuildConfig.GH_REPO.isBlank()) return false
        val now = System.currentTimeMillis()
        if (now - lastAutoAttemptMs < RETRY_COOLDOWN_MS) return false

        val p = prefs(app)
        val dbEmpty = ClueDb.get(app).size() == 0
        val appUpdated = BuildConfig.BUILD_NUMBER > 0 && p.getInt(KEY_LAST_PULL_BUILD, 0) != BuildConfig.BUILD_NUMBER
        val pullDue = dbEmpty || appUpdated || (now - p.getLong(KEY_LAST_PULL, 0L) >= WEEK_MS)
        val pushDue = hasToken(app) && ClueDb.get(app).size() > 0 &&
            (now - p.getLong(KEY_LAST_PUSH, 0L) >= WEEK_MS)
        if (!pullDue && !pushDue) return false

        if (!running.compareAndSet(false, true)) return false
        lastAutoAttemptMs = now
        try {
            runSync(app, doPull = pullDue, doPush = pushDue, useEtag = !dbEmpty)
            return true
        } finally {
            running.set(false)
        }
    }

    /** Kullanıcının elle tetiklediği tam eşitleme (7 gün beklemeden indirir ve token varsa yükler). */
    fun syncNow(ctx: Context): String {
        val app = ctx.applicationContext
        if (BuildConfig.GH_REPO.isBlank()) {
            return "Depo bilinmiyor (GitHub Actions derlemesi gerekli)"
        }
        if (!running.compareAndSet(false, true)) {
            return "GitHub eşitlemesi zaten sürüyor…"
        }
        return try {
            val dbSize = ClueDb.get(app).size()
            val canPush = hasToken(app) && dbSize > 0
            runSync(app, doPull = true, doPush = canPush, useEtag = dbSize > 0)
        } finally {
            running.set(false)
        }
    }

    private fun runSync(ctx: Context, doPull: Boolean, doPush: Boolean, useEtag: Boolean): String {
        val parts = ArrayList<String>(2)
        if (doPull) parts += pull(ctx, useEtag)
        if (doPush) parts += push(ctx)
        val msg = parts.joinToString(" | ").ifBlank { "İşlem yok" }
        val time = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date())
        prefs(ctx).edit().putString(KEY_MSG, "$time — $msg").apply()
        GameLog.i(TAG, "sonuç: $msg")
        return msg
    }

    private fun pull(ctx: Context, useEtag: Boolean): String {
        val repo = BuildConfig.GH_REPO
        val url = "https://raw.githubusercontent.com/$repo/main/community/clues.json"
        val p = prefs(ctx)
        val etag = if (useEtag) p.getString(KEY_ETAG, null) else null
        return try {
            val c = open(url)
            if (!etag.isNullOrBlank()) c.setRequestProperty("If-None-Match", etag)
            try {
                val code = c.responseCode
                when (code) {
                    304 -> {
                        p.edit()
                            .putLong(KEY_LAST_PULL, System.currentTimeMillis())
                            .putInt(KEY_LAST_PULL_BUILD, BuildConfig.BUILD_NUMBER)
                            .apply()
                        GameLog.i(TAG, "indirme: 304 değişmedi")
                        "Ortak liste güncel"
                    }
                    404 -> {
                        p.edit()
                            .putLong(KEY_LAST_PULL, System.currentTimeMillis())
                            .putInt(KEY_LAST_PULL_BUILD, BuildConfig.BUILD_NUMBER)
                            .apply()
                        GameLog.i(TAG, "indirme: 404 henüz ortak dosya yok")
                        "Henüz ortak kelime yok"
                    }
                    200 -> {
                        val text = c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                        val o = JSONObject(text)
                        val clues = if (o.has("clues")) o.getJSONObject("clues") else o
                        val added = ClueDb.get(ctx).mergeJson(clues)
                        val ed = p.edit()
                            .putLong(KEY_LAST_PULL, System.currentTimeMillis())
                            .putInt(KEY_LAST_PULL_BUILD, BuildConfig.BUILD_NUMBER)
                        c.getHeaderField("ETag")?.let { ed.putString(KEY_ETAG, it) }
                        ed.apply()
                        GameLog.i(TAG, "indirme tamam: +$added yeni kelime")
                        if (added > 0) "GitHub'dan +$added yeni kelime alındı" else "Ortak liste güncel"
                    }
                    else -> {
                        GameLog.w(TAG, "indirme HTTP $code")
                        "İndirme hatası (HTTP $code)"
                    }
                }
            } finally {
                c.disconnect()
            }
        } catch (e: Exception) {
            GameLog.e(TAG, "indirme HATASI", e)
            "İndirme hatası: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun push(ctx: Context): String {
        val repo = BuildConfig.GH_REPO
        val token = readToken(ctx)?.trim().orEmpty()
        if (token.isEmpty()) return "Yükleme tokenı yok"

        val db = ClueDb.get(ctx)
        val wordCount = db.size()
        if (wordCount == 0) return "Gönderilecek kelime yok"

        val devId = deviceId(ctx)
        val path = "community/submissions/$devId.json"
        val apiUrl = "https://api.github.com/repos/$repo/contents/$path"

        return try {
            // 1. Varsa mevcut dosyanın sha değerini al
            var existingSha: String? = null
            val getConn = open(apiUrl, token = token, json = true)
            try {
                when (val code = getConn.responseCode) {
                    200 -> {
                        val body = getConn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                        existingSha = JSONObject(body).optString("sha").ifBlank { null }
                    }
                    404 -> existingSha = null
                    401, 403 -> return "Yükleme yetkisiz (HTTP $code — tokenı kontrol et)"
                    else -> return "Yükleme hazırlık hatası (HTTP $code)"
                }
            } finally {
                getConn.disconnect()
            }

            // 2. Yerel ClueDb görüntüsünü hazırla ve yükle
            val isoNow = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date())
            val payload = JSONObject()
                .put("v", 3)
                .put("device", devId)
                .put("updatedAt", isoNow)
                .put("clues", db.snapshot())
                .toString()
            val b64 = Base64.encodeToString(payload.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

            val reqBody = JSONObject()
                .put("message", "community: weekly clues from $devId ($wordCount words)")
                .put("content", b64)
            if (existingSha != null) reqBody.put("sha", existingSha)

            val putConn = open(apiUrl, token = token, json = true).apply {
                requestMethod = "PUT"
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
            try {
                putConn.outputStream.use { it.write(reqBody.toString().toByteArray(Charsets.UTF_8)) }
                val code = putConn.responseCode
                when (code) {
                    200, 201 -> {
                        prefs(ctx).edit().putLong(KEY_LAST_PUSH, System.currentTimeMillis()).apply()
                        GameLog.i(TAG, "yükleme tamam: $wordCount kelime ($path)")
                        "$wordCount kelime GitHub'a gönderildi"
                    }
                    401, 403 -> "Yükleme yetkisiz (HTTP $code — tokenı kontrol et)"
                    else -> {
                        val err = runCatching {
                            putConn.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }
                        }.getOrNull().orEmpty().take(120)
                        GameLog.w(TAG, "yükleme HTTP $code: $err")
                        "Yükleme hatası (HTTP $code)"
                    }
                }
            } finally {
                putConn.disconnect()
            }
        } catch (e: Exception) {
            GameLog.e(TAG, "yükleme HATASI", e)
            "Yükleme hatası: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    internal fun isTrustedHost(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.userInfo != null || uri.rawAuthority?.contains('@') == true) return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        return host == "raw.githubusercontent.com" || host == "api.github.com"
    }

    private fun open(url: String, token: String? = null, json: Boolean = false): HttpURLConnection {
        require(isTrustedHost(url)) { "Güvenilmeyen GitHub adresi: $url" }
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        // Token taşıyan isteklerde Authorization başlığının başka alana sızmasını önlemek için yönlendirme kapalı.
        c.instanceFollowRedirects = token.isNullOrBlank()
        c.setRequestProperty("User-Agent", "CrossUp-Sync")
        if (json) c.setRequestProperty("Accept", "application/vnd.github+json")
        if (!token.isNullOrBlank()) c.setRequestProperty("Authorization", "Bearer $token")
        return c
    }
}
