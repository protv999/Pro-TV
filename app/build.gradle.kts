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
        versionCode = 12
        versionName = "0.7.0"

        // Адрес сервера с админ-панелью (задаётся в gradle.properties: proTvServer=...)
        val server = (project.findProperty("proTvServer") as String?) ?: "http://10.0.2.2:8787"
        buildConfigField("String", "SERVER_URL", "\"$server\"")
    }

    buildFeatures {
        buildConfig = true
    }

    // Постоянный ключ подписи. Важно для кода устройства: ANDROID_ID, из которого приложение
    // получает код, остаётся прежним после переустановки, только если APK подписан тем же ключом.
    // Путь и пароли берутся из ~/.gradle/gradle.properties или переменных окружения (в репозиторий не попадают):
    //   proTvKeystore=..., proTvKeystorePassword=..., proTvKeyAlias=..., proTvKeyPassword=...
    // Если их нет — подпись отладочным ключом этого компьютера.
    fun prop(name: String) = (project.findProperty(name) as String?) ?: System.getenv(name)
    val keystore = prop("proTvKeystore")?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        if (keystore != null) {
            create("permanent") {
                storeFile = keystore
                storePassword = prop("proTvKeystorePassword")
                keyAlias = prop("proTvKeyAlias")
                keyPassword = prop("proTvKeyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("permanent") ?: signingConfigs.getByName("debug")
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
