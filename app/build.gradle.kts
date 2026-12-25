plugins {
    // Версия AGP (9.3 или новее) задаётся в корневом проекте.
    // Kotlin встроен в AGP 9, отдельный плагин org.jetbrains.kotlin.android не нужен.
    id("com.android.application")
}
plugins {
    id("com.android.application") version "9.5.3" apply false
}
android {
    namespace = "com.enbis.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.enbis.app"
        // Android 14: версия, с которой вышел Galaxy S24.
        minSdk = 34
        // Android 17 / One UI 9.
        targetSdk = 37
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
