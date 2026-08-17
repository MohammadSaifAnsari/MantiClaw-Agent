import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    // AGP 9.0 provides built-in Kotlin support — org.jetbrains.kotlin.android
    // must not be applied. Compiler plugins (compose, serialization) still apply.
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    alias(libs.plugins.detekt)
}

android {
    namespace = "com.manticlaw.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.manticlaw.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "1.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }
    }

    signingConfigs {
        // Debug builds use AGP's auto-generated debug keystore (default behavior).
        // Release builds read signing config from a gitignored `keystore.properties`
        // at the project root — see the `release` block below.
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
            // Signing: read from a keystore.properties file (gitignored) or env vars.
            // To create a keystore: keytool -genkey -v -keystore release.keystore -alias manticlaw -keyalg RSA -keysize 2048 -validity 10000
            // Then create keystore.properties with:
            //   storeFile=release.keystore
            //   storePassword=...
            //   keyAlias=manticlaw
            //   keyPassword=...
            // FIX #3 (CRITICAL): Log a warning when keystore.properties is missing
            // or malformed instead of silently producing an unsigned release APK.
            signingConfig = try {
                val ksFile = rootProject.file("keystore.properties")
                if (ksFile.exists()) {
                    val ks = Properties().apply { load(ksFile.inputStream()) }
                    signingConfigs.create("release") {
                        storeFile = file(ks["storeFile"] as String)
                        storePassword = ks["storePassword"] as String
                        keyAlias = ks["keyAlias"] as String
                        keyPassword = ks["keyPassword"] as String
                    }
                } else {
                    logger.warn("WARNING: keystore.properties not found at ${ksFile.absolutePath}. Release build will be UNSIGNED.")
                    null
                }
            } catch (e: Exception) {
                logger.warn("WARNING: Failed to load keystore.properties: ${e.message}. Release build will be UNSIGNED.", e)
                null
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
        // LiteRT ships native libs (.so) for multiple ABIs.
        // Modern Android (API 23+, our minSdk is 26) loads .so directly from the
        // APK via mmap — no need for `useLegacyPackaging = true`, which would
        // extract them to /data/app at install time and bloat install size.
    }

    // ---- ABI splits — halve the APK size by building per-ABI APKs ----
    // LiteRT native libs (~20MB) ship for all ABIs by default. arm64-v8a covers
    // ~99% of modern devices; armeabi-v7a covers the remaining ~1%. x86_64 is
    // only needed for emulators. Splits are currently disabled (AGP 9 removed
    // the density-split API; ABI splits are configured per-variant when enabled).

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

ksp {
    // Room schema export — validated against app/schemas/ on every KSP run.
    arg("room.schemaLocation", "$projectDir/schemas")
}

composeCompiler {
    reportsDestination = layout.buildDirectory.dir("compose_compiler")
    metricsDestination = layout.buildDirectory.dir("compose_compiler")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.profileinstaller)
    debugImplementation(libs.androidx.ui.tooling)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.work.runtime.ktx)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)
    implementation(libs.hilt.work)
    ksp(libs.androidx.hilt.compiler)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)

    implementation(libs.coil.compose)

    // ---- Room (persistence for sessions + memory) ----
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // ---- EncryptedSharedPreferences (API key storage) & Biometric Prompt ----
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.biometric)

    // ---- LiteRT (on-device ML runtime, formerly TensorFlow Lite) ----
    // Pure on-device inference for the local-LLM fallback path. Models live
    // in app/src/main/assets/models/ and are loaded via LiteRtEngine.
    //   - litert:     core interpreter (CPU + NNAPI delegate)
    //   - litert-gpu: GPU delegate (optional — improves throughput on Adreno/Mali)
    // Both artifacts must use the SAME version. `litert-support` (Task Library)
    // is intentionally NOT pulled in — `LocalLlmClient` implements its own
    // `Tokenizer` interface.
    // Versions are centralized in libs.versions.toml under `liteRt`.
    implementation(libs.litert)
    implementation(libs.litert.gpu)

    // ---- Google GenAI (Gemini) SDK ----
    // Native Gemini API client for cloud inference. Used when the user picks
    // "gemini-*" as the model — bypasses the OpenAI-compat shim and talks
    // directly to generativelanguage.googleapis.com via x-goog-api-key.
    // Implementation-only (we wrap the REST API directly via OkHttp), so we
    // don't pull in the full google-genai client to keep the APK small.
    // The GeminiClient class implements the wire protocol itself.

    // ---- Test dependencies ----
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // ---- Detekt formatting rules ----
    detektPlugins(libs.detekt.formatting)
}

detekt {
    config.setFrom(files("${rootProject.projectDir}/config/detekt/detekt.yml"))
    buildUponDefaultConfig = true
    allRules = false
    autoCorrect = true
    parallel = true
    ignoreFailures = true
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}
