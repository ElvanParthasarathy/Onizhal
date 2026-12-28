import java.util.Properties

plugins {
    id("com.android.application")
}

// Machine-local, never committed. Optional keys:
//   onvif.user / onvif.password = login pre-filled when adding a discovered camera
// Build with -PpublicBuild to leave them out, e.g. for an APK that will be shared.
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists() && !project.hasProperty("publicBuild")) file.inputStream().use { load(it) }
}

fun quoted(key: String, fallback: String): String {
    val value = localProperties.getProperty(key, fallback)
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

kotlin {
    jvmToolchain(17)
}

android {
    namespace = "dev.andreyneto.camerinha"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.elvan.onizhal"
        minSdk = 26
        targetSdk = 36
        versionCode = 7
        versionName = "1.1.3"

        buildConfigField("String", "ONVIF_USER", quoted("onvif.user", "admin"))
        buildConfigField("String", "ONVIF_PASSWORD", quoted("onvif.password", ""))
    }

    flavorDimensions += "dist"
    productFlavors {
        create("play") {
            dimension = "dist"
            buildConfigField("boolean", "IS_PLAY_STORE_BUILD", "true")
            buildConfigField("String", "UPDATE_CHANNEL", "\"play\"")
            buildConfigField("String", "UPDATE_REPO", "\"\"")
            buildConfigField("String", "UPDATE_URL", "\"\"")
        }
        create("direct") {
            dimension = "dist"
            buildConfigField("boolean", "IS_PLAY_STORE_BUILD", "false")
            buildConfigField("String", "UPDATE_CHANNEL", "\"github\"")
            buildConfigField(
                "String",
                "UPDATE_REPO",
                quoted("update.repo", (project.findProperty("updateRepo") as? String) ?: "ElvanParthasarathy/Onizhal")
            )
            buildConfigField(
                "String",
                "UPDATE_URL",
                quoted("update.url", (project.findProperty("updateUrl") as? String).orEmpty())
            )
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Sideload/dev signing with debug key; switch to release keystore before Play upload.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.core:core:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Low-latency RTSP: RTP straight into MediaCodec, no jitter buffer.
    implementation("com.github.alexeyvasilyev:rtsp-client-android:7.1.1")
}
