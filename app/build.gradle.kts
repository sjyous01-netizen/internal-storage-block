import java.io.File

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Optional CI release signing: the GitHub Actions workflow decodes
// ZCG_KEYSTORE_B64 into a file and exports ZCG_KEYSTORE_FILE / ZCG_KEYSTORE_PASSWORD /
// ZCG_KEY_ALIAS / ZCG_KEY_PASSWORD. When absent, release APKs fall back to the debug key
// so they are always installable.
val envKeystoreFile: String? = System.getenv("ZCG_KEYSTORE_FILE")
val envKeystorePassword: String? = System.getenv("ZCG_KEYSTORE_PASSWORD")
val envKeyAlias: String? = System.getenv("ZCG_KEY_ALIAS")
val envKeyPassword: String? = System.getenv("ZCG_KEY_PASSWORD")
val hasReleaseSigning: Boolean =
    !envKeystoreFile.isNullOrEmpty() && File(envKeystoreFile).isFile &&
        !envKeystorePassword.isNullOrEmpty() && !envKeyAlias.isNullOrEmpty()

android {
    namespace = "com.zerocache.guard"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.zerocache.guard"
        minSdk = 26 // StorageStatsManager / StorageManager.getUuidForPath require API 26
        targetSdk = 35
        // -PbuildNumber=NNN is passed by the GitHub Actions workflow.
        versionCode = (project.findProperty("buildNumber") as String?)?.toIntOrNull() ?: 1
        versionName = "1.0.0"
    }

    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = File(envKeystoreFile!!)
                storePassword = envKeystorePassword
                keyAlias = envKeyAlias
                keyPassword = envKeyPassword ?: envKeystorePassword
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            // Minification stays OFF: the Shizuku user service class is loaded
            // reflectively by the Shizuku server from this APK's dex, and R8
            // renaming would break that contract. Keep rules are still provided
            // in proguard-rules.pro for users who enable shrinking themselves.
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-opt-in=androidx.compose.material3.ExperimentalMaterial3Api", "-opt-in=androidx.compose.foundation.layout.ExperimentalLayoutApi")
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/DEPENDENCIES"
        }
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    // Core / lifecycle
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    // Compose (BOM keeps all compose artifacts aligned)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.core)
    debugImplementation(libs.compose.ui.tooling)

    // Media3 / ExoPlayer — RAM-only pipeline. NOTE: media3-datasource is included
    // explicitly, but SimpleCache / CacheDataSource / StandaloneDatabaseProvider are
    // intentionally NEVER referenced anywhere in this codebase.
    implementation(libs.media3.common)
    implementation(libs.media3.datasource)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.exoplayer.dash)
    implementation(libs.media3.ui)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // Background work
    implementation(libs.androidx.work.runtime.ktx)

    // Preferences (whitelist + thresholds + RAM budget)
    implementation(libs.androidx.datastore.preferences)

    // Shizuku (ADB / shell-uid privileged execution, no root required)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    // Coil — configured with disk cache disabled (see ZeroCacheApp.newImageLoader)
    implementation(libs.coil.compose)
}
