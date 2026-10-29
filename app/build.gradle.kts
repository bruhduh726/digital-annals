plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "cz.inknotes"
    compileSdk = 36

    // One shared debug key (committed) so builds from any computer can update the installed app
    // without uninstalling it (which would lose its settings and Nextcloud login).
    signingConfigs {
        getByName("debug") {
            storeFile = file("signing/inknotes-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    defaultConfig {
        applicationId = "cz.inknotes"
        minSdk = 31
        targetSdk = 36
        versionCode = 5
        versionName = "0.5"
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        // The build to use: shrunk, optimized and not debuggable (much faster), signed with the
        // same key as debug builds so either installs over the other.
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    // PdfBox-Android ships fonts, font metrics and CJK character maps for drawing text. InkNotes
    // never draws or measures text with PdfBox (pages are rendered by Android's PdfRenderer).
    androidResources {
        ignoreAssetsPatterns += listOf("!<dir>cmap", "!<dir>ttf", "!<dir>afm", "!<dir>unicode")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    // Lets PdfBox-Android run in JVM unit tests (its android.util.Log calls become no-ops).
    testOptions {
        unitTests.isReturnDefaultValues = true
        // Small like the tablet's app heap (512 MB), so memory regressions show up in tests.
        unitTests.all { it.maxHeapSize = System.getenv("TEST_HEAP") ?: "256m" }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

// BouncyCastle (~10 MB) is only needed for certificate-encrypted PDFs, which are not supported.
configurations.configureEach { exclude(group = "org.bouncycastle") }

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.ink.authoring)
    implementation(libs.ink.brush)
    implementation(libs.ink.geometry)
    implementation(libs.ink.rendering)
    implementation(libs.ink.strokes)
    // Newer than ink pulls in: fixes render stalls when surfaces are recreated (window stuck after screen-off).
    implementation(libs.graphics.core)
    implementation(libs.input.motionprediction)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.commonmark)
    implementation(libs.commonmark.tables)
    implementation(libs.commonmark.strikethrough)
    implementation(libs.commonmark.tasklist)
    implementation(libs.pdfbox.android)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
}

