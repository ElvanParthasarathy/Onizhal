buildscript {
    dependencies {
        // Match the Kotlin 2.4.x metadata used by rtsp-client-android:7.1.1 without applying Compose.
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}

plugins {
    id("com.android.application") version "9.5.1" apply false
}
