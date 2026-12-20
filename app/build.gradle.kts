import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The signing material is not in this repository: the keystore and the
// signing.properties that describes it arrive together from the private
// Tulipskun/droidime-key repo -- CI stages them over a read-only deploy key,
// and a local build copies them by hand. Neither the alias nor the password is
// a repository secret any more, so one build script describes both apps in the
// family.
//
// No key material means an unsigned build, as before. A keystore without its
// properties would mean signing with a key nobody described, so that stops
// instead: an APK signed by the wrong key forces every phone to uninstall
// first, and that is not something to discover after a release.
val signing: Properties? =
    file("signing.properties").takeIf { it.exists() }?.let { f ->
        Properties().apply { f.inputStream().use { load(it) } }
    }

if (file("release.keystore").exists() && signing == null) {
    throw GradleException(
        "release.keystore is present but signing.properties is not. Both come " +
            "from the private Tulipskun/droidime-key repo; copy them together."
    )
}

android {
    namespace = "com.tulipskun.droidime"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tulipskun.droidime"
        minSdk = 24
        targetSdk = 35
        // CI sets VERSION_CODE/VERSION_NAME from the workflow run number; local builds use the fallback.
        versionCode = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 5
        versionName = System.getenv("VERSION_NAME") ?: "1.0.dev"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            // cloudflared is downloaded on first tunnel start and published as a separate
            // release asset; bundling all three ABIs made the APK 56 MB.
            excludes += setOf("**/libcloudflared.so")
        }
    }

    signingConfigs {
        create("release") {
            if (signing != null) {
                storeFile = file(signing.getProperty("storeFile"))
                storeType = signing.getProperty("storeType")
                storePassword = signing.getProperty("storePassword")
                keyAlias = signing.getProperty("keyAlias")
                keyPassword = signing.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        getByName("release") {
            if (signing != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.maxHeapSize = "2g"
            }
        }
    }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // Latin-script OCR, bundled so the model is on the device: canvas games
    // expose no accessibility nodes, so screen reading has to come from pixels.
    implementation("com.google.mlkit:text-recognition:16.0.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14")
}
