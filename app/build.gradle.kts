plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.gtek.gtekreceipt"
    compileSdk = 35

    defaultConfig {
        // Different from the Expo app (com.gtek.gtekreciept, old spelling) so both can be installed side by side.
        applicationId = "com.gtek.gtekreceipt"
        minSdk = 24
        targetSdk = 34
        // CI build number, so every new build counts as a newer version on the phone.
        val build = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionCode = build
        versionName = "0.1.$build"

        // Only 64-bit ARM phones (every phone from the last ~7 years). ML Kit's bundled model
        // ships native code per CPU type, so this alone cuts the APK by more than half.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // Keep only English and Portuguese strings from the libraries.
    androidResources { localeFilters += listOf("en", "pt") }

    signingConfigs {
        // A fixed debug key kept in the repo, so each new CI build installs over the last one
        // without having to uninstall. Test key only; not for a store release.
        getByName("debug") {
            storeFile = file("debug.p12")
            storeType = "pkcs12"
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
        getByName("release") {
            // R8: shrink, optimise and obfuscate code, then drop unused resources.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Same test key as debug, so release and debug builds install over each other.
            // Swap for a real key before any store release.
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
        }
    }

    packaging {
        resources {
            excludes += listOf(
                "META-INF/*.version",
                "META-INF/*.kotlin_module",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "kotlin/**",
                "DebugProbesKt.bin",
            )
        }
    }

    dependenciesInfo {
        // Don't embed the Google-only dependency metadata block in the APK.
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.1")
    implementation("androidx.exifinterface:exifinterface:1.4.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // Bundled ML Kit model: works without Google Play services and without a first-run download.
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    // Second decoder, used when ML Kit finds nothing.
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
