// LiteRT-LM, vendored (see VENDORED.md): the Kotlin API of google-ai-edge/LiteRT-LM main a1aec81f and our Bazel
// build of the same commit with YNNPACK and LiteRT's 2-bit GPU support (arm64 only). Google's release
// (com.google.ai.edge.litertlm:litertlm-android) can't run Bonsai's exact 2-bit files fast; switch back to it once a
// release can.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.google.ai.edge.litertlm"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        minSdk = 31
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
        // The vendored API marks parts of itself @ExperimentalApi and uses kotlin.io.encoding.Base64.
        freeCompilerArgs += listOf("-opt-in=kotlin.io.encoding.ExperimentalEncodingApi")
    }
    lint {
        // Google's code, kept as published; the app's own lint covers the app.
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation(libs.gson)
    implementation(libs.kotlin.reflect)
    // The app resolves kotlinx-coroutines to 1.10.1 (other libraries ask for it), so compile against the same.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
}
