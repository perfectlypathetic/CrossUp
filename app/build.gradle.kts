import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.util.Locale
import kotlin.math.ln

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt.android)
    alias(libs.plugins.detekt)
}

// ---------------------------------------------------------------------------------------------
// Build-time TDK binary index generator (TDK1): eliminates cold-start 57k-line text parsing.
// ---------------------------------------------------------------------------------------------
@CacheableTask
abstract class GenerateTdkIndexTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inputFile: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val tr = Locale.forLanguageTag("tr-TR")
        val maxLen = 12

        fun foldTr(s: String): String {
            val low = s.lowercase(tr)
            val sb = StringBuilder(low.length)
            for (ch in low) {
                sb.append(
                    when (ch) {
                        'ç' -> 'c'
                        'ğ' -> 'g'
                        'ı' -> 'i'
                        'ö' -> 'o'
                        'ş' -> 's'
                        'ü' -> 'u'
                        'â' -> 'a'
                        'î' -> 'i'
                        'û' -> 'u'
                        else -> ch
                    }
                )
            }
            return sb.toString()
        }

        val bucketWords = Array(maxLen + 1) { ArrayList<String>() }
        val bucketStems = Array(maxLen + 1) { ArrayList<IntArray>() }
        val stemIds = LinkedHashMap<String, Int>()
        val dfList = ArrayList<Int>()
        val canonicalMap = LinkedHashMap<String, String>()
        var wordCount = 0

        inputFile.get().asFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                if (line.isEmpty() || line[0] == '#') continue
                val tab = line.indexOf('\t')
                if (tab <= 0) continue
                val word = line.substring(0, tab)
                if (word.length !in 1..maxLen) continue
                val parts = line.substring(tab + 1).trim().split(' ')
                val tmp = IntArray(parts.size)
                var k = 0
                for (p in parts) {
                    if (p.isEmpty()) continue
                    var id = stemIds[p]
                    if (id == null) {
                        id = dfList.size
                        stemIds[p] = id
                        dfList.add(0)
                    }
                    dfList[id] = dfList[id] + 1
                    tmp[k++] = id
                }
                val folded = foldTr(word)
                if (folded !in canonicalMap) canonicalMap[folded] = word
                bucketWords[word.length].add(word)
                bucketStems[word.length].add(tmp.copyOf(k))
                wordCount++
            }
        }
        require(wordCount > 0) { "TDK source file produced 0 entries" }

        val outDir = outputDir.get().asFile
        outDir.mkdirs()
        val outFile = File(outDir, "tdk.bin")
        val total = wordCount.toDouble()

        DataOutputStream(BufferedOutputStream(outFile.outputStream(), 64 * 1024)).use { out ->
            out.writeByte('T'.code)
            out.writeByte('D'.code)
            out.writeByte('K'.code)
            out.writeByte('1'.code)
            out.writeInt(wordCount)
            out.writeInt(dfList.size)
            for ((stem, id) in stemIds) {
                out.writeUTF(stem)
                out.writeDouble(ln(1.0 + total / dfList[id]))
            }
            out.writeInt(canonicalMap.size)
            for ((folded, canonical) in canonicalMap) {
                out.writeUTF(folded)
                out.writeUTF(canonical)
            }
            for (len in 1..maxLen) {
                val words = bucketWords[len]
                val stems = bucketStems[len]
                out.writeInt(words.size)
                if (words.isEmpty()) continue

                var totalStems = 0L
                val counts = HashMap<Int, Int>()
                for (st in stems) {
                    totalStems += maxOf(1, st.size)
                    for (id in st) counts[id] = (counts[id] ?: 0) + 1
                }
                val avgDocLen = maxOf(1.0, totalStems.toDouble() / words.size)
                out.writeDouble(avgDocLen)

                for (i in words.indices) {
                    out.writeUTF(words[i])
                    val st = stems[i]
                    out.writeInt(st.size)
                    for (id in st) out.writeInt(id)
                }

                val postings = LinkedHashMap<Int, IntArray>(counts.size * 2)
                val cursors = HashMap<Int, Int>(counts.size * 2)
                for ((id, cnt) in counts) {
                    postings[id] = IntArray(cnt)
                    cursors[id] = 0
                }
                for (i in stems.indices) {
                    for (id in stems[i]) {
                        val arr = postings[id] ?: continue
                        val pos = cursors[id] ?: 0
                        if (pos == 0 || arr[pos - 1] != i) {
                            arr[pos] = i
                            cursors[id] = pos + 1
                        }
                    }
                }
                out.writeInt(postings.size)
                for ((id, arr) in postings) {
                    val actualLen = cursors[id] ?: arr.size
                    out.writeInt(id)
                    out.writeInt(actualLen)
                    for (idx in 0 until actualLen) out.writeInt(arr[idx])
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Build metadata — GitHub Actions passes these (-PbuildNumber / -PghRepo). Local defaults below.
// ---------------------------------------------------------------------------------------------
val buildNumber: Int = providers.gradleProperty("buildNumber").orNull?.toIntOrNull() ?: 1
val ghRepo: String = providers.gradleProperty("ghRepo").orNull?.ifBlank { null } ?: "perfectlypathetic/CrossUp"
val playIntegrityProjectNumber: Long =
    (System.getenv("PLAY_INTEGRITY_PROJECT_NUMBER")?.ifBlank { null }
        ?: providers.gradleProperty("playIntegrityProjectNumber").orNull?.ifBlank { null })
        ?.toLongOrNull() ?: 0L
val isCi: Boolean = System.getenv("CI").equals("true", ignoreCase = true)
val versionMajor = 2
val versionMinor = 0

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
        applicationId = "io.github.perfectlypathetic.crossup"
        minSdk = 30
        targetSdk = 35
        versionCode = buildNumber
        versionName = "$versionMajor.$versionMinor.$buildNumber"

        buildConfigField("int", "BUILD_NUMBER", buildNumber.toString())
        buildConfigField("String", "GH_REPO", "\"$ghRepo\"")
        buildConfigField("long", "INTEGRITY_CLOUD_PROJECT_NUMBER", "${playIntegrityProjectNumber}L")

        // Only arm64 devices are supported: ML Kit otherwise ships one native lib per ABI (4x size).
        ndk { abiFilters += "arm64-v8a" }
    }

    // Keep native libs compressed inside the APK → smaller download.
    packaging {
        jniLibs { useLegacyPackaging = true }
        resources { excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "DebugProbesKt.bin") }
    }

    androidResources {
        noCompress += "tflite"
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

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
        baseline = file("lint-baseline.xml")
        checkReleaseBuilds = false
        abortOnError = true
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

val generateTdkIndex = tasks.register<GenerateTdkIndexTask>("generateTdkIndex") {
    inputFile.set(layout.projectDirectory.file("src/main/assets/tdk.txt"))
    outputDir.set(layout.buildDirectory.dir("generated/assets/tdk"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            generateTdkIndex,
            GenerateTdkIndexTask::outputDir
        )
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

detekt {
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    baseline = rootProject.file("config/detekt/baseline.xml")
    buildUponDefaultConfig = true
    autoCorrect = false
}

dependencies {
    implementation(project(":core-parser"))
    implementation(project(":core-game"))
    implementation(project(":core-ai"))

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.mlkit.text.recognition)
    implementation(libs.tensorflow.lite)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    detektPlugins(libs.detekt.formatting)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
