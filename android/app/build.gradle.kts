import java.util.Properties
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent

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
        versionCode = 17
        versionName = "1.12.2"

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

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Lets JVM tests drive the real engine: build it for the host first with
        // `cargo build --release -p fluxkey-ffi` in core/.
        unitTests.all {
            it.systemProperty("java.library.path", rootProject.file("../core/target/release").path)
            it.systemProperty("fluxkey.assets", file("src/main/assets").path)
            // A native library belongs to the first class loader that asks, and Robolectric has one for each kind of test.
            it.setForkEvery(1L)
            it.maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)
            it.testLogging {
                events(TestLogEvent.FAILED, TestLogEvent.SKIPPED)
                exceptionFormat = TestExceptionFormat.FULL
            }
        }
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
    // Nothing below ships in the APK.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    // The reference for the hand-written style in InlineSuggestionStyle.
    testImplementation("androidx.autofill:autofill:1.3.0")
}

if (!hasReleaseSigning) {
    val releasePackagingTasks = setOf("packageRelease", "packageReleaseBundle", "installRelease")
    val reason = if (releaseStoreFile.exists()) {
        "no store/key password configured for $releaseStoreFile"
    } else {
        "keystore not found: $releaseStoreFile"
    }
    gradle.taskGraph.whenReady {
        if (allTasks.any { it.project == project && it.name in releasePackagingTasks }) {
            logger.warn(
                """
                |
                |WARNING: this release build is signed with the DEBUG key ($reason).
                |  Android refuses to update an installed app whose signing key changed. Moving to a real key
                |  (or building on another machine) later means uninstalling FluxKey, which deletes everything
                |  it has learned unless you export a brain backup first. Create a release key before daily use;
                |  see README.md.
                |
                """.trimMargin()
            )
        }
    }
}
