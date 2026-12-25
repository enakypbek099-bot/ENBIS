plugins {
    // AGP 9+ содержит встроенную поддержку Kotlin: плагин org.jetbrains.kotlin.android не нужен
    id("com.android.application") version "9.5.0"
}

android {
    namespace = "com.enbis.app"

    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.enbis.app"
        minSdk = 34      // Android 14: заводская версия Galaxy S24
        targetSdk = 37   // Android 17
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
