plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mytv.player"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mytv.player"
        minSdk = 21
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"

        // Адрес сервера с админ-панелью (задаётся в gradle.properties: proTvServer=...)
        val server = (project.findProperty("proTvServer") as String?) ?: "http://10.0.2.2:8787"
        buildConfigField("String", "SERVER_URL", "\"$server\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Пока подписываем отладочным ключом, чтобы APK сразу ставился.
            // Перед публикацией в Google Play нужен свой ключ подписи.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    val media3 = "1.5.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
}
