pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal {
            content {
                includeGroup("io.gitlab.arturbosch.detekt")
            }
        }
    }
}
rootProject.name = "CrossUp"
include(":core-parser", ":core-game", ":core-ai", ":app")
