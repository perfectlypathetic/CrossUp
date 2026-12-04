plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// ---------------------------------------------------------------------------------------------
// Build metadata — GitHub Actions passes these (-PbuildNumber / -PghRepo). Local defaults below.
// ---------------------------------------------------------------------------------------------
val buildNumber: Int = providers.gradleProperty("buildNumber").orNull?.toIntOrNull() ?: 1
val ghRepo: String = providers.gradleProperty("ghRepo").orNull?.ifBlank { null } ?: "perfectlypathetic/CrossUp"
val isCi: Boolean = System.getenv("CI").equals("true", ignoreCase = true)

// ---------------------------------------------------------------------------------------------
// Signing — credentials are NEVER stored in the repo.
// Resolution order: environment variable (CI secrets) → Gradle property (~/.gradle/gradle.properties).
// ---------------------------------------------------------------------------------------------
fun secret(env: String, prop: String): String? =
    System.getenv(env)?.ifBlank { null } ?: providers.gradleProperty(prop).orNull?.ifBlank { null }

val keystoreFile: File = file(secret("KEYSTORE_PATH", "keystorePath") ?: "crossup.jks")
val keystorePass: String? = secret("KEYSTORE_PASS", "keystorePass")
val keyAliasName: String = secret("KEY_ALIAS", "keyAlias") ?: "crossup"
val keyPass: String? = secret("KEY_PASS", "keyPass") ?: keystorePass
val hasReleaseKey: Boolean = keystoreFile.isFile && keystorePass != null && keyPass != null

if (!hasReleaseKey) {
    if (isCi && gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }) {
        throw GradleException(
            "Release signing key missing in CI. Set KEYSTORE_B64 / KEYSTORE_PASS / KEY_ALIAS / KEY_PASS secrets."
        )
    }
    logger.warn("CrossUp: release keystore not configured → falling back to the Android debug key (local build only).")
}

android {
    namespace = "com.example.crossup"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.crossup"
        minSdk = 30
        targetSdk = 34
        versionCode = buildNumber
        versionName = "1.$buildNumber"

        buildConfigField("int", "BUILD_NUMBER", buildNumber.toString())
        buildConfigField("String", "GH_REPO", "\"$ghRepo\"")

        // Only arm64 devices are supported: ML Kit otherwise ships one native lib per ABI (4x size).
        ndk { abiFilters += "arm64-v8a" }
    }

    // Keep native libs compressed inside the APK → smaller download.
    packaging {
        jniLibs { useLegacyPackaging = true }
        resources { excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "DebugProbesKt.bin") }
    }

    buildFeatures { buildConfig = true }

    signingConfigs {
        if (hasReleaseKey) {
            create("crossup") {
                storeFile = keystoreFile
                storePassword = keystorePass
                keyAlias = keyAliasName
                keyPassword = keyPass
            }
        }
    }

    buildTypes {
        // Debug & release share the same key (when available) so a debug build can update a release install.
        val signing = if (hasReleaseKey) signingConfigs.getByName("crossup") else signingConfigs.getByName("debug")
        getByName("release") {
            signingConfig = signing
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        getByName("debug") {
            signingConfig = signing
        }
    }

    lint {
        // Lint runs as a separate, non-blocking CI job (report uploaded as an artifact).
        checkReleaseBuilds = false
        abortOnError = false
        htmlReport = true
        xmlReport = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.mlkit.text.recognition)
    testImplementation(libs.junit)
}
