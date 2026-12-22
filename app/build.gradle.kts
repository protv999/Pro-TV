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
        versionCode = 27
        versionName = "0.9.4"

        // РђРґСЂРµСЃ СЃРµСЂРІРµСЂР° СЃ Р°РґРјРёРЅ-РїР°РЅРµР»СЊСЋ (Р·Р°РґР°С‘С‚СЃСЏ РІ gradle.properties: proTvServer=...)
        val server = (project.findProperty("proTvServer") as String?) ?: "http://10.0.2.2:8787"
        buildConfigField("String", "SERVER_URL", "\"$server\"")
    }

    buildFeatures {
        buildConfig = true
    }

    // РџРѕСЃС‚РѕСЏРЅРЅС‹Р№ РєР»СЋС‡ РїРѕРґРїРёСЃРё. Р’Р°Р¶РЅРѕ РґР»СЏ РєРѕРґР° СѓСЃС‚СЂРѕР№СЃС‚РІР°: ANDROID_ID, РёР· РєРѕС‚РѕСЂРѕРіРѕ РїСЂРёР»РѕР¶РµРЅРёРµ
    // РїРѕР»СѓС‡Р°РµС‚ РєРѕРґ, РѕСЃС‚Р°С‘С‚СЃСЏ РїСЂРµР¶РЅРёРј РїРѕСЃР»Рµ РїРµСЂРµСѓСЃС‚Р°РЅРѕРІРєРё, С‚РѕР»СЊРєРѕ РµСЃР»Рё APK РїРѕРґРїРёСЃР°РЅ С‚РµРј Р¶Рµ РєР»СЋС‡РѕРј.
    // РџСѓС‚СЊ Рё РїР°СЂРѕР»Рё Р±РµСЂСѓС‚СЃСЏ РёР· ~/.gradle/gradle.properties РёР»Рё РїРµСЂРµРјРµРЅРЅС‹С… РѕРєСЂСѓР¶РµРЅРёСЏ (РІ СЂРµРїРѕР·РёС‚РѕСЂРёР№ РЅРµ РїРѕРїР°РґР°СЋС‚):
    //   proTvKeystore=..., proTvKeystorePassword=..., proTvKeyAlias=..., proTvKeyPassword=...
    // Р•СЃР»Рё РёС… РЅРµС‚ вЂ” РїРѕРґРїРёСЃСЊ РѕС‚Р»Р°РґРѕС‡РЅС‹Рј РєР»СЋС‡РѕРј СЌС‚РѕРіРѕ РєРѕРјРїСЊСЋС‚РµСЂР°.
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
    // связь с сервером: запасные пути и защищённый DNS (см. Net.kt)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
}
