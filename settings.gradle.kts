pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "Mooshimeter"

// :protocol is deliberately a plain JVM module with no Android dependencies, so the
// device protocol can be unit-tested without an emulator. Keep it that way.
include(":protocol")
include(":app")
