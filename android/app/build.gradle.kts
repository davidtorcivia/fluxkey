import java.util.Properties

plugins {
    id("com.android.application")
}

val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use(::load)
}
val releaseStorePath: String = keystoreProps.getProperty("storeFile")
    ?: System.getenv("FLUXKEY_STORE_FILE")
    ?: "../fluxkey-release.jks"
val releaseStoreFile = file(releaseStorePath)
val releaseStorePass: String? = keystoreProps.getProperty("storePassword")
    ?: System.getenv("FLUXKEY_STORE_PASS")
val releaseKeyAlias: String = keystoreProps.getProperty("keyAlias")
    ?: System.getenv("FLUXKEY_KEY_ALIAS")
    ?: "fluxkey"
val releaseKeyPass: String? = keystoreProps.getProperty("keyPassword")
    ?: System.getenv("FLUXKEY_KEY_PASS")
val hasReleaseSigning = releaseStoreFile.exists() &&
    !releaseStorePass.isNullOrEmpty() &&
    !releaseKeyPass.isNullOrEmpty()

android {
    namespace = "dev.fluxkey.ime"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "dev.fluxkey.ime"
        minSdk = 29
        targetSdk = 36
        versionCode = 9
        versionName = "1.7.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePass
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPass
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    androidResources {
        // Keep lexicon.flx and ngram.fln uncompressed for zero-copy mmap via AssetFileDescriptor!
        noCompress += listOf("flx", "fln", "flm", "gguf")
    }
}

dependencies {
    // Pure Android framework + Kotlin stdlib: instant IME boot & tiny APK.
}
