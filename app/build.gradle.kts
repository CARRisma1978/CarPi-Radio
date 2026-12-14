import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val buildDate: String = LocalDate.now().format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK))

android {
    namespace = "io.github.carrisma1978.carpiradio"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.carrisma1978.carpiradio"
        minSdk = 26
        targetSdk = 34
        // CI builds use 100 + build number so they always install over local builds (versionCode 2).
        // BUILD_NUMBER is set by the workflow (run number + 68, as the repo was recreated after build 68).
        versionCode = System.getenv("BUILD_NUMBER")?.toInt()?.plus(100) ?: 2
        // Version 1.0 + build number, e.g. build 52 -> "1.052"
        versionName = "1.0" + (System.getenv("BUILD_NUMBER") ?: "0")
        buildConfigField("String", "BUILD_DATE", "\"$buildDate\"")

        // DAB decoder (welle.io, C++). The Pi 4 runs 64-bit Android only.
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_static" } }
    }

    buildFeatures { buildConfig = true }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // A fixed key kept in the repo, so every build can be installed over the
    // previous one (adb install -r) without losing presets. Personal use only.
    signingConfigs {
        create("carpi") {
            storeFile = file("carpi-debug.keystore")
            storePassword = "android"
            keyAlias = "carpi"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("carpi")
        }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("carpi")
        }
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
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.24")
}
