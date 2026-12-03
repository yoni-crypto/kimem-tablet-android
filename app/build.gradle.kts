plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Set by GitHub Actions (.github/workflows/apk.yml): the run number orders the app's builds. Local builds
// are "dev" (build 1).
val build = (System.getenv("KIMEM_BUILD") ?: "1").toInt()
val version = System.getenv("KIMEM_VERSION") ?: "dev"
val keystore = System.getenv("KIMEM_KEYSTORE")

android {
    namespace = "app.kimem.tablet"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.kimem.tablet"
        minSdk = 26
        targetSdk = 35
        versionCode = build
        versionName = version
        // The web app inside (scripts/fetch-bundle.mjs): its own build number, from kimem.app.
        buildConfigField("int", "WEB_BUILD", System.getenv("KIMEM_WEB_BUILD") ?: build.toString())
        buildConfigField("String", "WEB_VERSION", "\"${System.getenv("KIMEM_WEB_VERSION") ?: version}\"")
        buildConfigField("String", "CLOUD", "\"${System.getenv("KIMEM_CLOUD") ?: "https://kimem.app"}\"")
    }

    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = System.getenv("KIMEM_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KIMEM_KEY_ALIAS") ?: "kimem"
                keyPassword = System.getenv("KIMEM_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        // Testing on a real tablet: its screen can be inspected from a laptop (chrome://inspect over adb).
        // Installs next to the real app; never published.
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (keystore != null) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    buildFeatures { buildConfig = true }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    // PGlite's files are already compressed or must be read as they are.
    androidResources { noCompress += listOf("wasm", "data", "gz", "tgz") }

    // "Kimem on this tablet" (scripts/fetch-runtime.mjs): node and its libraries, PGlite, the launcher.
    // Android runs a program only from the app's own native folder, so those files are unpacked there
    // at install (not kept inside the APK).
    sourceSets {
        getByName("main") {
            jniLibs.srcDir("runtime/jniLibs")
            assets.srcDir("runtime/assets")
        }
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            // Exactly the files make-runtime.sh made and we tested (no stripping on the build machine).
            keepDebugSymbols += "**/*.so"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.java-websocket:Java-WebSocket:1.5.7")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    implementation("com.google.android.gms:play-services-nearby:19.3.0")
}
