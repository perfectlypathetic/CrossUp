package com.example.crossup.ai

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import com.example.crossup.GameLog
import com.example.crossup.di.AppContainer
import org.json.JSONException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Bulut eşitleme: kullanıcının seçtiği tek bir dosyaya (ör. Google Drive'da) kelimeleri,
 * harf şablonlarını, görsel AI gömülerini ve maç geçmişini GZIP sıkıştırmalı v5 biçiminde yazar.
 * Bölüm bazlı sürüm sayacı (`sectionRevs`) ve SHA-256 ile değişmeyen okuma/birleştirme/yazımları atlar.
 */
object CloudSync {
    private const val PREF = "p"
    private const val KEY_URI = "sync_uri"
    private const val KEY_MSG = "sync_msg"
    private const val KEY_LAST_REV = "sync_last_rev"
    private const val KEY_REMOTE_SHA = "sync_remote_sha"
    private const val KEY_REMOTE_SECTION_REVS = "sync_remote_section_revs"

    private data class WriteOutcome(val writtenBytes: Int, val plainBytes: Int, val sha256: String)

    private data class SyncOutcome(
        val message: String,
        val skippedBySha: Boolean = false,
        val mergeSkipped: Boolean = false,
        val addedCount: Int = 0,
        val writtenBytes: Int = 0,
        val plainBytes: Int = 0,
        val abortWithoutSavingMsg: Boolean = false
    )

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun uri(ctx: Context): Uri? = prefs(ctx).getString(KEY_URI, null)?.let { Uri.parse(it) }

    fun lastMessage(ctx: Context): String = prefs(ctx).getString(KEY_MSG, "") ?: ""

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Seçilen dosyayı hatırlar ve kalıcı erişim izni alır. */
    fun setUri(ctx: Context, uri: Uri, flags: Int) {
        val rw = flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        runCatching { ctx.contentResolver.takePersistableUriPermission(uri, rw) }
        prefs(ctx).edit()
            .putString(KEY_URI, uri.toString())
            .remove(KEY_LAST_REV)
            .remove(KEY_REMOTE_SHA)
            .remove(KEY_REMOTE_SECTION_REVS)
            .apply()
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
        prefs(app).edit()
            .remove(KEY_URI)
            .remove(KEY_MSG)
            .remove(KEY_LAST_REV)
            .remove(KEY_REMOTE_SHA)
            .remove(KEY_REMOTE_SECTION_REVS)
            .apply()
        GameLog.i("CloudSync", "bulut bağlantısı sıfırlandı")
    }

    private fun buildJson(ctx: Context, rev: Long): String =
        BackupSnapshotCodec.buildJson(ctx, rev)

    fun defaultExportName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        return "crossup_yedek_$stamp.json"
    }

    /** Tüm veritabanını (kelime + harf + görsel AI + maç geçmişi) seçilen konuma tek seferlik kaydeder. */
    @Synchronized
    fun exportSnapshot(ctx: Context, uri: Uri): String {
        val app = ctx.applicationContext
        val clueDb = ClueDb.get(app)
        val letterDb = LetterDb.get(app)
        val clueCount = clueDb.size()
        val letterCount = letterDb.size()
        val icons = AppContainer.from(app).iconEmbedder
        val iconCount = if (icons.isReady) icons.learnedCount else 0
        GameLog.i("CloudSync", "farklı kaydet başladı: $uri | $clueCount kelime, $letterCount harf, $iconCount görsel AI")
        return try {
            val rev = BackupSnapshotCodec.localRevision(app)
            val w = writeSnapshot(app, uri, rev, compress = false)
            GameLog.i("CloudSync", "farklı kaydet tamamlandı: ${w.writtenBytes} bayt")
            "Tam yedek kaydedildi ($clueCount kelime, $letterCount harf, $iconCount görsel AI)"
        } catch (e: Exception) {
            GameLog.e("CloudSync", "farklı kaydet HATASI", e)
            "Kaydetme hatası: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** Seçilen JSON veya `.json.gz` yedek dosyasından yerel veritabanıyla birleştirerek içe aktarır. */
    @Synchronized
    fun importSnapshot(ctx: Context, uri: Uri): String {
        val app = ctx.applicationContext
        GameLog.i("CloudSync", "yedekten içe aktarma başladı: $uri")
        return try {
            val bytes = app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return "Dosya okunamadı"
            if (bytes.isEmpty()) return "Seçilen yedek dosyası boş"
            val text = BackupSnapshotCodec.decodeBytesToText(bytes)
            val stats = BackupSnapshotCodec.mergeJson(app, text)
            GameLog.i("CloudSync", "yedekten içe aktarma tamamlandı: ${stats.formatTr()}")
            if (stats.totalAdded > 0) {
                "İçe aktarıldı: ${stats.formatTr()}"
            } else {
                "Yedekte yeni kayıt yok (yerel veriler zaten güncel)"
            }
        } catch (e: Exception) {
            GameLog.e("CloudSync", "içe aktarma HATASI", e)
            "İçe aktarma hatası: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /**
     * Güncel veritabanını [uri]'ye yazar ve sıkıştırılmış + ham bayt ile sha256 özetini döner.
     * Önce "wt" (truncate) denenir; bazı sağlayıcılar (ör. eski Drive sürümleri) desteklemezse "w"ye düşer.
     */
    private fun writeSnapshot(
        app: Context,
        uri: Uri,
        rev: Long,
        compress: Boolean = true
    ): WriteOutcome {
        val plainBytes = buildJson(app, rev).toByteArray(Charsets.UTF_8)
        val payload = if (compress) BackupSnapshotCodec.compressIfBeneficial(plainBytes) else plainBytes
        val out = try {
            app.contentResolver.openOutputStream(uri, "wt")
        } catch (e: Exception) {
            GameLog.d("CloudSync", "'wt' modu desteklenmiyor, 'w' deneniyor: ${e.message}")
            app.contentResolver.openOutputStream(uri, "w")
        } ?: error("Dosya yazılamadı")
        out.use { it.write(payload); it.flush() }
        return WriteOutcome(payload.size, plainBytes.size, sha256(payload))
    }

    internal fun shouldSkipWrite(remoteNotBlank: Boolean, lastRev: Long, localRevBefore: Long): Boolean =
        remoteNotBlank && lastRev >= 0L && localRevBefore == lastRev

    internal fun shouldSkipRemoteMerge(
        remoteNotBlank: Boolean,
        remoteSha: String,
        lastRemoteSha: String,
        lastRev: Long
    ): Boolean = remoteNotBlank && remoteSha.isNotEmpty() && remoteSha == lastRemoteSha && lastRev >= 0L

    private fun handleLocalOnlyPush(
        app: Context,
        uri: Uri,
        p: SharedPreferences,
        localRevBefore: Long
    ): SyncOutcome {
        val w = writeSnapshot(app, uri, localRevBefore, compress = true)
        val sectionJson = BackupSnapshotCodec.localSectionRevisions(app).toJsonString()
        p.edit()
            .putLong(KEY_LAST_REV, localRevBefore)
            .putString(KEY_REMOTE_SHA, w.sha256)
            .putString(KEY_REMOTE_SECTION_REVS, sectionJson)
            .apply()
        GameLog.i(
            "CloudSync",
            "uzak SHA aynı (birleştirme atlandı) → yerel fark buluta yazıldı: " +
                "${w.writtenBytes}B (ham=${w.plainBytes}B, rev=$localRevBefore)"
        )
        return SyncOutcome(
            message = "Bulut eşitlendi (buluttan 0 yeni kayıt)",
            mergeSkipped = true,
            writtenBytes = w.writtenBytes,
            plainBytes = w.plainBytes
        )
    }

    private fun handleRemoteChangedSync(
        app: Context,
        uri: Uri,
        p: SharedPreferences,
        bytes: ByteArray,
        remoteSha: String,
        lastRev: Long,
        localRevBefore: Long
    ): SyncOutcome {
        val text = if (bytes.isNotEmpty()) BackupSnapshotCodec.decodeBytesToText(bytes) else ""
        val lastRemoteSections = SectionRevisions.fromJsonString(p.getString(KEY_REMOTE_SECTION_REVS, null))
        val outcome = try {
            if (text.isNotBlank()) {
                BackupSnapshotCodec.mergeJsonWithMeta(app, text, lastRemoteSections)
            } else {
                BackupMergeOutcome(BackupMergeStats(), null)
            }
        } catch (e: JSONException) {
            GameLog.e("CloudSync", "bozuk bulut JSON'u — üzerine yazma atlandı", e)
            val time = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date())
            val errMsg = "Bulut dosyası bozuk (JSON okunamadı) — yerel veriler korundu"
            p.edit().putString(KEY_MSG, "$time — $errMsg").apply()
            return SyncOutcome(message = errMsg, abortWithoutSavingMsg = true)
        }
        val added = outcome.stats.totalAdded
        GameLog.i("CloudSync", "buluttan okundu: ${text.length} karakter, yeni kayıt=$added")

        val currentRev = BackupSnapshotCodec.localRevision(app)
        if (shouldSkipWrite(text.isNotBlank(), lastRev, localRevBefore)) {
            val edit = p.edit()
                .putLong(KEY_LAST_REV, currentRev)
                .putString(KEY_REMOTE_SHA, remoteSha)
            if (outcome.remoteSectionRevs != null) {
                edit.putString(KEY_REMOTE_SECTION_REVS, outcome.remoteSectionRevs.toJsonString())
            } else {
                edit.remove(KEY_REMOTE_SECTION_REVS)
            }
            edit.apply()
            GameLog.i("CloudSync", "yerel değişiklik yok (rev=$localRevBefore→$currentRev) → bulut yazımı atlandı")
            val msg = if (added > 0) "Buluttan $added yeni kayıt alındı" else "Bulut zaten güncel"
            return SyncOutcome(message = msg, addedCount = added)
        }
        val w = writeSnapshot(app, uri, currentRev, compress = true)
        val sectionJson = BackupSnapshotCodec.localSectionRevisions(app).toJsonString()
        p.edit()
            .putLong(KEY_LAST_REV, currentRev)
            .putString(KEY_REMOTE_SHA, w.sha256)
            .putString(KEY_REMOTE_SECTION_REVS, sectionJson)
            .apply()
        GameLog.i(
            "CloudSync",
            "buluta yazıldı: ${w.writtenBytes} bayt (ham=${w.plainBytes}B, rev=$currentRev)"
        )
        return SyncOutcome(
            message = "Bulut eşitlendi (buluttan $added yeni kayıt)",
            addedCount = added,
            writtenBytes = w.writtenBytes,
            plainBytes = w.plainBytes
        )
    }

    /** Buluttan oku, gerekirse birleştir, yerel değişiklik varsa sıkıştırıp geri yaz. */
    @Synchronized
    fun sync(ctx: Context): String {
        val app = ctx.applicationContext
        val uri = uri(app) ?: return "Bulut bağlı değil"
        val clueDb = ClueDb.get(app)
        val letterDb = LetterDb.get(app)
        val p = prefs(app)
        val lastRev = p.getLong(KEY_LAST_REV, -1L)
        val lastRemoteSha = p.getString(KEY_REMOTE_SHA, "") ?: ""
        val localRevBefore = BackupSnapshotCodec.localRevision(app)
        val t0 = System.currentTimeMillis()
        GameLog.i("CloudSync", "eşitleme başladı: $uri | yerel: ${clueDb.size()} kelime, ${letterDb.size()} harf şablonu")
        val outcome = try {
            val bytes = app.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
            val remoteSha = if (bytes.isNotEmpty()) sha256(bytes) else ""
            val unchangedRemote = shouldSkipRemoteMerge(bytes.isNotEmpty(), remoteSha, lastRemoteSha, lastRev)
            when {
                unchangedRemote && shouldSkipWrite(true, lastRev, localRevBefore) -> {
                    GameLog.i("CloudSync", "SHA-256 eşleşti & yerel değişiklik yok (rev=$localRevBefore) → ayrıştırma/yazım atlandı")
                    SyncOutcome(message = "Bulut zaten güncel", skippedBySha = true, mergeSkipped = true)
                }
                unchangedRemote -> handleLocalOnlyPush(app, uri, p, localRevBefore)
                else -> handleRemoteChangedSync(app, uri, p, bytes, remoteSha, lastRev, localRevBefore)
            }
        } catch (e: Exception) {
            GameLog.e("CloudSync", "eşitleme HATASI", e)
            SyncOutcome(message = "Bulut hatası: ${e.message ?: e.javaClass.simpleName}")
        }
        if (outcome.abortWithoutSavingMsg) return outcome.message
        val elapsedMs = System.currentTimeMillis() - t0
        GameLog.event(
            "cloud_sync_complete",
            mapOf(
                "skippedBySha" to outcome.skippedBySha,
                "mergeSkipped" to outcome.mergeSkipped,
                "added" to outcome.addedCount,
                "writtenBytes" to outcome.writtenBytes,
                "plainBytes" to outcome.plainBytes,
                "durationMs" to elapsedMs
            )
        )
        val time = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date())
        p.edit().putString(KEY_MSG, "$time — ${outcome.message}").apply()
        GameLog.i("CloudSync", "sonuç: ${outcome.message} (${elapsedMs}ms)")
        return outcome.message
    }
}
