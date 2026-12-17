plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Short git SHA (plus "-dirty" when the tree has uncommitted changes),
// resolved once per build. Surfaced in the app and used for the export
// envelope's app_version field, so an exported record traces to an exact build.
fun gitRevision(): String {
    // Bypass git's "dubious ownership" refusal when the repo is bind-mounted
    // into the build container (host uid != container root uid).
    fun git(vararg args: String): String = try {
        providers.exec {
            commandLine(listOf("git", "-c", "safe.directory=*") + args)
            isIgnoreExitValue = true
        }.standardOutput.asText.get().trim()
    } catch (_: Exception) { "" }

    val sha = git("rev-parse", "--short", "HEAD").ifBlank { return "unknown" }
    val dirty = git("status", "--porcelain").isNotBlank()
    return if (dirty) "$sha-dirty" else sha
}

// Signing key, passed in by the ./healthfire wrapper. Without it, debug builds
// use the default debug key and release builds are unsigned.
val keystorePath = providers.environmentVariable("ANDROID_KEYSTORE_PATH").orNull

android {
    namespace = "io.github.viyh.healthfire"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "io.github.viyh.healthfire"
        minSdk = 36
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "GIT_REVISION", "\"${gitRevision()}\"")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    signingConfigs {
        if (keystorePath != null) {
            create("app") {
                storeFile = file(keystorePath)
                storePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").orNull ?: storePassword
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            // The same key as release builds, so either installs over the other.
            signingConfigs.findByName("app")?.let { signingConfig = it }
        }
        release {
            // Minification stays off. The app leans on reflection in several
            // places (the payload serializer, WorkManager worker instantiation,
            // view models), where R8 renaming is a runtime-failure risk that is
            // tedious to debug. For a sideloaded build the size saving is not
            // worth that risk; revisit with full keep rules if it ever matters.
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.findByName("app")
        }
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)

    // AndroidX core and lifecycle
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")

    // Jetpack Compose
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Health Connect
    implementation("androidx.health.connect:connect-client:1.1.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    // Serialization and reflection (generic record-to-JSON payload)
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.jetbrains.kotlin:kotlin-reflect:2.5.0")

    // Firebase, initialized at runtime from imported configuration
    implementation(platform("com.google.firebase:firebase-bom:35.3.0"))
    implementation("com.google.firebase:firebase-common")
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-storage")

    // Google sign-in via Credential Manager
    implementation("androidx.credentials:credentials:1.6.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.6.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.2.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.11.0")

    // Local persistence
    implementation("androidx.datastore:datastore-preferences:1.3.0")

    // Background sync scheduling
    implementation("androidx.work:work-runtime:2.12.0")

    // Unit tests
    testImplementation("junit:junit:4.13.2")
}
