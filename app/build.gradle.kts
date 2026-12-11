plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.carrisma1978.carpiradio"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.carrisma1978.carpiradio"
        minSdk = 26
        targetSdk = 34
        // CI builds use 100 + run number so they always install over local builds (versionCode 2).
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toInt()?.plus(100) ?: 2
        versionName = "0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
        buildConfigField("String", "BUILD_DATE", "\"" +
            java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", java.util.Locale.UK)) + "\"")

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
