import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}
val releaseStorePath = keystoreProps.getProperty("storeFile")?.trim().orEmpty()
val releaseKeystoreFile = releaseStorePath.takeIf { it.isNotEmpty() }?.let { rootProject.file(it) }
val hasReleaseKeystore = releaseKeystoreFile?.isFile == true
if (keystorePropsFile.exists()) {
    val missing = buildList {
        if (releaseStorePath.isEmpty()) {
            add("storeFile")
        } else if (!hasReleaseKeystore) {
            add("storeFile (file not found: $releaseStorePath)")
        }
        if (keystoreProps.getProperty("storePassword").isNullOrBlank()) add("storePassword")
        if (keystoreProps.getProperty("keyAlias").isNullOrBlank()) add("keyAlias")
        if (keystoreProps.getProperty("keyPassword").isNullOrBlank()) add("keyPassword")
    }
    if (missing.isNotEmpty()) {
        throw GradleException("android/keystore.properties is incomplete: missing ${missing.joinToString()}")
    }
}

android {
    namespace = "com.vtuli8709.nookstead.tv"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.vtuli8709.nookstead.tv"
        minSdk = 21
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    buildFeatures {
        compose = true
    }

    signingConfigs {
        if (hasReleaseKeystore) {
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
            if (hasReleaseKeystore) signingConfig = signingConfigs.getByName("release")
            // Public builds must never be debuggable.
            isDebuggable = false
            isJniDebuggable = false
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.androidx.media3.ui)
    implementation(libs.zxing.core)
}

// Refuse to produce an unsigned/debug release artifact by accident (see
// RELEASE_SIGNING.md). Debug builds are unaffected.
tasks.matching { it.name == "assembleRelease" || it.name == "bundleRelease" }.configureEach {
    doFirst {
        if (!hasReleaseKeystore) {
            throw GradleException(
                "Release signing is not configured. Create android/keystore.properties " +
                    "with storeFile/storePassword/keyAlias/keyPassword (see RELEASE_SIGNING.md). " +
                    "Use :tv:assembleDebug for local testing builds."
            )
        }
    }
}
