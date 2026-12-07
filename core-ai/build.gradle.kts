import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.detekt)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

detekt {
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    baseline = rootProject.file("config/detekt/baseline-core-ai.xml")
    buildUponDefaultConfig = true
    autoCorrect = false
}

dependencies {
    implementation(project(":core-parser"))
    implementation(project(":core-game"))
    detektPlugins(libs.detekt.formatting)
    testImplementation(libs.junit)
}
