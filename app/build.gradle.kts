import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing is optional: if keystore.properties is absent the release build
// falls back to the debug key so `assembleRelease` still works on a fresh machine.
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}

// CI overrides these (from the GitHub Actions run number) so every published release has a
// strictly higher versionCode than the one installed on the phone. Local builds keep 1.0 / 1.
val appVersionCode = providers.gradleProperty("appVersionCode").orNull?.toIntOrNull() ?: 1
val appVersionName = providers.gradleProperty("appVersionName").orNull ?: "1.0"

// Self-update channel: the public GitHub repo the app polls for new releases. UPDATE_TOKEN
// is optional (rate-limit only) and is read from the workflow's secret if one is ever set.
val updateOwner = "mikhaeelatefrizk"
val updateRepo = "mediagrab"
// Only the environment variable is read (set from the workflow secret in CI); never store a
// token in gradle.properties or the repo.
val updateToken = (providers.environmentVariable("UPDATE_TOKEN").orNull ?: "").trim()

android {
    namespace = "com.mikhaeel.mediagrab"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.mikhaeel.mediagrab"
        // 29+: scoped-storage MediaStore writes need no runtime permission, which removes an
        // entire legacy branch. The one target device is a Galaxy S25 on Android 17.
        minSdk = 29
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "UPDATE_OWNER", "\"$updateOwner\"")
        buildConfigField("String", "UPDATE_REPO", "\"$updateRepo\"")
        buildConfigField(
            "String",
            "UPDATE_TOKEN",
            "\"${updateToken.replace("\\", "\\\\").replace("\"", "\\\"")}\"",
        )

        // Galaxy S25 is arm64. Restricting to one ABI keeps the APK ~90 MB instead of ~250 MB,
        // since youtubedl-android ships a full Python + ffmpeg payload per ABI.
        ndk { abiFilters += "arm64-v8a" }
    }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // R8 is off: the youtubedl-android payload extraction is sensitive to resource
            // shrinking, and this is a personal-use app where build simplicity beats a few
            // MB. With minification off, ProGuard rules would be inert, so there are none.
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = if (keystoreProps.isNotEmpty()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            isMinifyEnabled = false
        }
    }

    packaging {
        jniLibs {
            // CRITICAL: extractNativeLibs=true. The Python, ffmpeg and qjs payloads
            // are real executables that must exist as files on disk in nativeLibraryDir --
            // the only directory Android permits executing binaries from. With the modern
            // default (false) they stay mmap'd inside the APK and cannot be exec'd.
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "META-INF/*.kotlin_module",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        // youtubedl-android ships its payload as raw zip assets; never compress them again.
        noCompress += listOf("zip.so", "so")
    }

    lint {
        abortOnError = true
        // Both are deliberate for a sideloaded, single-device app and would otherwise be
        // permanent noise in every lint run:
        disable += setOf(
            // arm64-only by design - the one target device is a Galaxy S25, and each extra
            // ABI adds ~60 MB of Python/ffmpeg payload.
            "ChromeOsAbiSupport",
            // The battery-optimisation exemption is what stops One UI killing long downloads.
            // The Play Store policy this warns about does not apply to an app that is not on it.
            "BatteryLife",
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")

    // --- yt-dlp engine (bundles Python 3, yt-dlp, ffmpeg and QuickJS as native payloads) ---
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")

    // --- Compose UI ---
    // Library versions are the newest that build on the AGP 8.x line with compileSdk 36.
    // Compose 1.12 / core 1.19 / lifecycle 2.11 declare AGP 9.1+ and compileSdk 37 as hard
    // requirements, so taking them means an AGP 9 migration - deliberately not done here.
    // Lint's "newer version available" notes for these five are therefore expected.
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")

    // --- Background downloads ---
    // LifecycleService gives the foreground service a lifecycleScope to collect the queue in.
    implementation("androidx.lifecycle:lifecycle-service:2.10.0")

    // --- Networking / images ---
    // OkHttp 5.5+ (its Android artifact) also demands compileSdk 37; this is the newest that
    // builds against 36.
    implementation("com.squareup.okhttp3:okhttp:5.4.0")
    implementation("io.coil-kt:coil-compose:2.7.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    // --- Self-update ---
    // Periodic background check of the public GitHub release feed while the phone is online.
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    // --- Unit tests (pure Kotlin parsing/classification logic) ---
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")

    // --- Instrumentation tests (on-device Android APIs: SAF/MediaStore-adjacent storage,
    //     SharedPreferences, diagnostics files). Run with `connectedDebugAndroidTest`, which
    //     targets the separate `.debug` applicationId and never touches the release app.
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
