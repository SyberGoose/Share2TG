plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Версия и ключ подписи передаются из GitHub Actions при релизной сборке; локально используются безопасные значения по умолчанию
val ciVersionName = System.getenv("APP_VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "1.0.0"
val ciVersionCode = System.getenv("APP_VERSION_CODE")?.toIntOrNull() ?: 10000
val releaseKeystoreFile = System.getenv("KEYSTORE_PATH")
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?.takeIf { it.exists() }

android {
    namespace = "com.local.mediasharer"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.local.mediasharer"
        minSdk = 26
        targetSdk = 35
        versionCode = ciVersionCode
        versionName = ciVersionName

        // Идентификатор публичного репозитория GitHub для встроенной проверки обновлений
        buildConfigField("String", "GITHUB_REPO", "\"SyberGoose/Share2TG\"")

                // Поддержка 64-битных и 32-битных устройств Android (включая Galaxy A13 SM-A135F)
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

    }

    if (releaseKeystoreFile != null) {
        signingConfigs {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // Отключение отладочного режима восстанавливает полную оптимизацию рендеринга ART
            isDebuggable = false
            // R8 оставлен выключенным для гарантированной совместимости с рефлексией и JNI youtubedl-android
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let {
                signingConfig = it
            }
        }
        debug {
            isDebuggable = true
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // Принудительная распаковка .so-архивов Python и ffmpeg при установке (обязательно для youtubedl-android)
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // HTTP-клиент для метаданных X (Twitter), загрузки аватаров, медиа и проверки обновлений GitHub
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Встроенные движки yt-dlp и ffmpeg с поддержкой обновления yt-dlp внутри устройства
    implementation("io.github.junkfood02.youtubedl-android:library:0.17.2")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.17.2")
}