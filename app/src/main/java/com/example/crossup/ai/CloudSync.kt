package com.example.crossup.ai

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.example.crossup.GameLog
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Bulut eşitleme: kullanıcının seçtiği tek bir dosyaya (ör. Google Drive'da) kelimeleri ve harf şablonlarını yazar.
 * Hep birleştirir: önce dosyayı okuyup yerel veriye ekler, sonra birleşmiş halini geri yazar.
 */
object CloudSync {
    private const val PREF = "p"
    private const val KEY_URI = "sync_uri"
    private const val KEY_MSG = "sync_msg"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun uri(ctx: Context): Uri? = prefs(ctx).getString(KEY_URI, null)?.let { Uri.parse(it) }

    fun lastMessage(ctx: Context): String = prefs(ctx).getString(KEY_MSG, "") ?: ""

    /** Seçilen dosyayı hatırlar ve kalıcı erişim izni alır. */
    fun setUri(ctx: Context, uri: Uri, flags: Int) {
        val rw = flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        runCatching { ctx.contentResolver.takePersistableUriPermission(uri, rw) }
        prefs(ctx).edit().putString(KEY_URI, uri.toString()).apply()
        GameLog.i("CloudSync", "bulut dosyası seçildi: $uri (izin bayrakları=$flags)")
    }

    /** Kayıtlı bulut dosyası bağlantısını kaldırır. */
    @Synchronized
    fun clear(ctx: Context) {
        val app = ctx.applicationContext
        uri(app)?.let { u ->
            runCatching {
                app.contentResolver.releasePersistableUriPermission(
                    u,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }
        prefs(app).edit().remove(KEY_URI).remove(KEY_MSG).apply()
        GameLog.i("CloudSync", "bulut bağlantısı sıfırlandı")
    }

    private fun buildJson(ctx: Context): String =
        JSONObject()
            .put("v", 3)
            .put("clues", ClueDb.get(ctx).snapshot())
            .put("letters", LetterDb.get(ctx).snapshot())
            .toString()

    fun defaultExportName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        return "crossup_yedek_$stamp.json"
    }

    /** Veritabanını (kelimeler + harf şablonları) seçilen konuma tek seferlik kaydeder; bulut bağlantısını değiştirmez. */
    @Synchronized
    fun exportSnapshot(ctx: Context, uri: Uri): String {
        val app = ctx.applicationContext
        val clueCount = ClueDb.get(app).size()
        val letterCount = LetterDb.get(app).size()
        GameLog.i("CloudSync", "farklı kaydet başladı: $uri | $clueCount kelime, $letterCount harf şablonu")
        return try {
            val size = writeSnapshot(app, uri)
            GameLog.i("CloudSync", "farklı kaydet tamamlandı: $size bayt")
            "Veritabanı kaydedildi ($clueCount kelime, $letterCount harf şablonu)"
        } catch (e: Exception) {
            GameLog.e("CloudSync", "farklı kaydet HATASI", e)
            "Kaydetme hatası: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /**
     * Güncel veritabanını [uri]'ye yazar ve yazılan bayt sayısını döner.
     * Önce "wt" (truncate) denenir; bazı sağlayıcılar (ör. eski Drive sürümleri) desteklemezse "w"ye düşer.
     */
    private fun writeSnapshot(app: Context, uri: Uri): Int {
        val bytes = buildJson(app).toByteArray(Charsets.UTF_8)
        val out = try {
            app.contentResolver.openOutputStream(uri, "wt")
        } catch (e: Exception) {
            GameLog.d("CloudSync", "'wt' modu desteklenmiyor, 'w' deneniyor: ${e.message}")
            app.contentResolver.openOutputStream(uri, "w")
        } ?: error("Dosya yazılamadı")
        out.use { it.write(bytes); it.flush() }
        return bytes.size
    }

    /** Metni yerel veriye birleştirir. Eski yedek biçimini (sadece kelimeler) de tanır. Eklenen kayıt sayısını döner. */
    private fun mergeText(ctx: Context, text: String): Int {
        val o = JSONObject(text)
        val clues = if (o.has("clues")) o.getJSONObject("clues") else o
        var added = ClueDb.get(ctx).mergeJson(clues)
        o.optJSONArray("letters")?.let { added += LetterDb.get(ctx).mergeJson(it) }
        return added
    }

    /** Buluttan oku, birleştir, geri yaz. Mesaj döner (hata olsa da fırlatmaz). */
    @Synchronized
    fun sync(ctx: Context): String {
        val app = ctx.applicationContext
        val uri = uri(app) ?: return "Bulut bağlı değil"
        GameLog.i("CloudSync", "eşitleme başladı: $uri | yerel: ${ClueDb.get(app).size()} kelime, ${LetterDb.get(app).size()} harf şablonu")
        val msg = try {
            val text = app.contentResolver.openInputStream(uri)?.use {
                it.readBytes().toString(Charsets.UTF_8)
            } ?: ""
            val added = if (text.isNotBlank()) mergeText(app, text) else 0
            GameLog.i("CloudSync", "buluttan okundu: ${text.length} karakter, yeni kayıt=$added")

            val size = writeSnapshot(app, uri)
            GameLog.i("CloudSync", "buluta yazıldı: $size bayt")
            "Bulut eşitlendi (buluttan $added yeni kayıt)"
        } catch (e: Exception) {
            GameLog.e("CloudSync", "eşitleme HATASI", e)
            "Bulut hatası: ${e.message ?: e.javaClass.simpleName}"
        }
        val time = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date())
        prefs(app).edit().putString(KEY_MSG, "$time — $msg").apply()
        GameLog.i("CloudSync", "sonuç: $msg")
        return msg
    }
}
