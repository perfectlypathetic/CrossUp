package com.example.crossup.ai

import com.example.crossup.logging.CoreLog
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Çökmeye dayanıklı atomik JSON dosya deposu.
 *
 * Yazma sırası: `.tmp` dosyasına yaz + `fd.sync()` ile diske boşalt → varsa mevcut dosyayı `.bak` olarak
 * yedekle → `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` ile yerine taşı. İşlem yarıda kesilse bile
 * ana dosya asla kısmi/bozuk kalmaz.
 * Okuma sırasında ana dosya bozuksa karantinaya (`.corrupt.<ts>.json`) alınır ve `.bak` yedeğinden kurtarılır.
 */
class AtomicJsonFile(val file: File, private val tag: String = "AtomicJsonFile") {

    data class ReadResult<T>(
        val value: T?,
        val primaryOk: Boolean,
        val fromBackup: Boolean,
        val quarantined: File? = null
    )

    private val tmp: File
        get() = File(file.parentFile, "${file.name}.tmp")

    private val bak: File
        get() = File(file.parentFile, "${file.name}.bak")

    /** [content] metnini UTF-8 olarak atomik biçimde [file] konumuna yazar. */
    fun write(content: String) {
        val dir = file.parentFile
        if (dir != null && !dir.exists()) dir.mkdirs()

        val bytes = content.toByteArray(Charsets.UTF_8)
        val staged = tmp
        try {
            FileOutputStream(staged).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }

            if (file.exists()) {
                runCatching { file.copyTo(bak, overwrite = true) }
            }

            moveReplacing(staged, file)
        } catch (t: Throwable) {
            runCatching { staged.delete() }
            throw t
        }
    }

    /** Ana dosyayı (bozuksa `.bak` yedeğini) okuyup [parser] ile çözer. */
    fun <T> read(parser: (String) -> T): ReadResult<T> {
        var primaryOk = false
        var quarantined: File? = null

        if (file.exists()) {
            val parsed = runCatching { parser(file.readText(Charsets.UTF_8)) }
            if (parsed.isSuccess) {
                return ReadResult(parsed.getOrNull(), primaryOk = true, fromBackup = false)
            }
            val err = parsed.exceptionOrNull()
            quarantined = quarantine(file)
            runCatching {
                CoreLog.w(tag, "${file.name} okunamadı/bozuk (${err?.message}), yedeğe bakılıyor")
            }
        }

        if (!primaryOk && bak.exists()) {
            val backupParsed = runCatching { parser(bak.readText(Charsets.UTF_8)) }
            if (backupParsed.isSuccess) {
                return ReadResult(
                    value = backupParsed.getOrNull(),
                    primaryOk = false,
                    fromBackup = true,
                    quarantined = quarantined
                )
            }
        }

        return ReadResult(value = null, primaryOk = false, fromBackup = false, quarantined = quarantined)
    }

    /** Ana dosyayı ve `.tmp`/`.bak` yan dosyalarını siler. */
    fun deleteAll() {
        runCatching { file.delete() }
        runCatching { tmp.delete() }
        runCatching { bak.delete() }
    }

    private fun quarantine(target: File): File? {
        val name = target.name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        val q = File(target.parentFile, "$base.corrupt.${System.currentTimeMillis()}$ext")
        return if (runCatching { target.renameTo(q) }.getOrDefault(false)) q else null
    }

    private fun moveReplacing(src: File, dst: File) {
        val srcPath = src.toPath()
        val dstPath = dst.toPath()
        val atomicOk = runCatching {
            Files.move(srcPath, dstPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }.isSuccess
        if (atomicOk) return

        val replaceOk = runCatching {
            Files.move(srcPath, dstPath, StandardCopyOption.REPLACE_EXISTING)
        }.isSuccess
        if (replaceOk) return

        if (dst.exists()) dst.delete()
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
    }
}
