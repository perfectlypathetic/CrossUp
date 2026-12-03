plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// GitHub Actions bu iki değeri otomatik verir. Yerelde verilmezse varsayılanlar kullanılır.
val buildNumber: Int = (providers.gradleProperty("buildNumber").orNull ?: "1").toInt()
val ghRepo: String = providers.gradleProperty("ghRepo").orNull?.ifBlank { null } ?: "perfectlypathetic/CrossUp"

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

        // APK küçültme 1: sadece modern telefon (arm64) için derle.
        // ML Kit her işlemci türü için ayrı büyük kütüphane koyuyordu (4 kopya).
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // APK küçültme 2: kütüphaneleri APK içinde sıkıştırılmış tut (indirme boyutu düşer).
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("crossup") {
            storeFile = file(System.getenv("KEYSTORE_PATH")?.ifBlank { null } ?: "crossup.jks")
            storePassword = System.getenv("KEYSTORE_PASS")?.ifBlank { null }
                ?: providers.gradleProperty("keystorePass").orNull?.ifBlank { null }
                ?: "crossup123"
            keyAlias = System.getenv("KEY_ALIAS")?.ifBlank { null }
                ?: providers.gradleProperty("keyAlias").orNull?.ifBlank { null }
                ?: "crossup"
            keyPassword = System.getenv("KEY_PASS")?.ifBlank { null }
                ?: providers.gradleProperty("keyPass").orNull?.ifBlank { null }
                ?: "crossup123"
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("crossup")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        getByName("debug") {
            signingConfig = signingConfigs.getByName("crossup")
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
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
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    testImplementation("junit:junit:4.13.2")
}
