package com.example.crossup.security

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.example.crossup.BuildConfig
import java.security.MessageDigest

/**
 * APK bütünlük ve Play Integrity hazırlık raporu.
 */
data class IntegrityReport(
    val packageName: String,
    val versionName: String,
    val buildNumber: Int,
    val isDebuggable: Boolean,
    val installerSource: String,
    val signingCertSha256Prefix: String,
    val playIntegrityConfigured: Boolean,
    val playServicesInstalled: Boolean,
    val status: String,
    val checkedAtMs: Long
) {
    fun toJson(): String = buildString {
        append("{\n")
        append("  \"packageName\": \"").append(packageName).append("\",\n")
        append("  \"versionName\": \"").append(versionName).append("\",\n")
        append("  \"buildNumber\": ").append(buildNumber).append(",\n")
        append("  \"isDebuggable\": ").append(isDebuggable).append(",\n")
        append("  \"installerSource\": \"").append(installerSource).append("\",\n")
        append("  \"signingCertSha256Prefix\": \"").append(signingCertSha256Prefix).append("\",\n")
        append("  \"playIntegrityConfigured\": ").append(playIntegrityConfigured).append(",\n")
        append("  \"playServicesInstalled\": ").append(playServicesInstalled).append(",\n")
        append("  \"status\": \"").append(status).append("\",\n")
        append("  \"checkedAtMs\": ").append(checkedAtMs).append("\n")
        append("}")
    }

    fun summaryLabel(): String =
        "Bütünlük: $status · imza=${signingCertSha256Prefix.ifEmpty { "yok" }} · kaynak=$installerSource"
}

interface IntegrityProvider {
    fun evaluate(): IntegrityReport
}

/**
 * İmza sertifikası, yükleyici kaynağı, debuggable bayrağı ve Play Integrity hazırlığını denetler.
 */
class LocalApkIntegrityProvider(
    private val ctx: Context,
    private val cloudProjectNumber: Long = BuildConfig.INTEGRITY_CLOUD_PROJECT_NUMBER
) : IntegrityProvider {

    override fun evaluate(): IntegrityReport {
        val pkg = ctx.packageName
        val pm = ctx.packageManager
        val isDebuggable = (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val installer = runCatching {
            pm.getInstallSourceInfo(pkg).installingPackageName ?: "sideload"
        }.getOrDefault("unknown")
        val certPrefix = readSigningCertPrefix(pm, pkg)
        val playServices = isPlayServicesPresent(pm)
        val playConfigured = cloudProjectNumber > 0L
        val status = evaluateStatus(isDebuggable, certPrefix, playConfigured, playServices)
        return IntegrityReport(
            packageName = pkg,
            versionName = BuildConfig.VERSION_NAME,
            buildNumber = BuildConfig.BUILD_NUMBER,
            isDebuggable = isDebuggable,
            installerSource = installer,
            signingCertSha256Prefix = certPrefix,
            playIntegrityConfigured = playConfigured,
            playServicesInstalled = playServices,
            status = status,
            checkedAtMs = System.currentTimeMillis()
        )
    }

    @Suppress("DEPRECATION")
    private fun readSigningCertPrefix(pm: PackageManager, pkg: String): String = runCatching {
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageInfo(pkg, flags)
        }
        val signers = info.signingInfo?.apkContentsSigners
        val first = signers?.firstOrNull()?.toByteArray() ?: return@runCatching ""
        sha256HexPrefix(first)
    }.getOrDefault("")

    @Suppress("DEPRECATION")
    private fun isPlayServicesPresent(pm: PackageManager): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo("com.google.android.gms", PackageManager.PackageInfoFlags.of(0L))
        } else {
            pm.getPackageInfo("com.google.android.gms", 0)
        }
        true
    }.getOrDefault(false)
}

internal fun evaluateStatus(
    isDebuggable: Boolean,
    certSha256: String,
    playConfigured: Boolean,
    playServices: Boolean
): String = when {
    certSha256.isEmpty() -> "UNVERIFIED_SIGNATURE"
    isDebuggable -> "DEBUG_BUILD"
    playConfigured && playServices -> "PLAY_INTEGRITY_READY"
    else -> "OK_RELEASE"
}

internal fun sha256HexPrefix(bytes: ByteArray, chars: Int = 16): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val hex = digest.joinToString("") { "%02x".format(it) }
    return hex.take(chars.coerceIn(1, hex.length))
}

object AppIntegrityChecker {
    @Volatile
    private var cached: IntegrityReport? = null

    fun check(ctx: Context): IntegrityReport {
        val existing = cached
        if (existing != null) return existing
        val report = LocalApkIntegrityProvider(ctx.applicationContext).evaluate()
        cached = report
        return report
    }
}
