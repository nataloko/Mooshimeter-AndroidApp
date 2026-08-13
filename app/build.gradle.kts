import java.util.Properties

// AGP 9 ships built-in Kotlin support; applying org.jetbrains.kotlin.android alongside it
// is an error. See https://kotl.in/gradle/agp-built-in-kotlin
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// versionCode from the git commit count. Monotonic, reproducible, and — unlike the
// old app/version.properties scheme — writes nothing during configuration.
val gitCommitCount: Provider<Int> = providers.exec {
    commandLine("git", "rev-list", "--count", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.map { it.trim().toIntOrNull() ?: 1 }

// Release signing, from a properties file that is not in git (see .gitignore). Absent on a
// machine without the key, in which case the release build simply comes out unsigned rather
// than failing — a contributor should be able to build it without holding the release key.
val keystoreProperties = rootProject.file("keystore.properties").takeIf { it.exists() }?.let {
    Properties().apply { it.inputStream().use(::load) }
}

android {
    namespace = "com.mooshim.mooshimeter"
    compileSdk = 37

    signingConfigs {
        keystoreProperties?.let { props ->
            create("release") {
                storeFile = rootProject.file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
                // v1 is pointless above API 24 and this app is minSdk 31. v3 is worth having
                // even though nothing verifies it here: it is what makes rotating the signing
                // key possible later without orphaning every installed copy.
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    defaultConfig {
        // Deliberately NOT com.mooshim.mooshimeter: the vendor's shipping v1.0.55 is signed
        // with their key, so a self-signed build sharing its id cannot be installed alongside
        // it — and M5 verifies readings side by side against that build.
        applicationId = "com.mooshim.mooshimeter.kt"
        minSdk = 31
        targetSdk = 37
        versionCode = gitCommitCount.get()
        versionName = libs.versions.appVersion.get()

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Never the debug signing config: a release signed with the debug key would be
            // installable and look legitimate while being signed by a key everyone has.
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":protocol"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.android)

    val composeBom = platform(libs.compose.bom)
    implementation(composeBom)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
}
