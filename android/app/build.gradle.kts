import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing: RTHUMB_SIGNING is the path of a file with storeFile, storePassword and keyAlias.
// Keep that file and the key outside this folder. Without it, assembleRelease makes an unsigned APK.
val signing = System.getenv("RTHUMB_SIGNING")?.let { path -> Properties().apply { file(path).inputStream().use { load(it) } } }

android {
    namespace = "io.github.amsamms.remotethumb"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.amsamms.remotethumb"
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }
    signingConfigs {
        if (signing != null) create("release") {
            storeFile = file(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("storePassword")
        }
    }
    buildTypes {
        release { signingConfig = signingConfigs.findByName("release") }
    }
    dependenciesInfo { includeInApk = false }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
