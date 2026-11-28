plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.pungcha.bookreader"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.pungcha.bookreader"
        minSdk = 28
        targetSdk = 34
        // GitHub에서 자동으로 빌드할 때는 번호가 저절로 올라간다 (PC에서 빌드하면 2 / 1.1)
        versionCode = (System.getenv("VERSION_CODE") ?: "2").toInt()
        versionName = System.getenv("VERSION_NAME") ?: "1.1"
        // 요즘 휴대폰(64비트)용만 넣어 설치 파일 크기를 줄인다
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // 항상 같은 키로 서명 → 새 APK를 덮어 설치하면 업데이트되고, 찍어 둔 페이지도 그대로 남음
    signingConfigs {
        create("family") {
            storeFile = file(System.getenv("KEYSTORE_FILE") ?: "bookreader.jks")
            storePassword = System.getenv("KEYSTORE_PASSWORD") ?: "pungcha1234"
            keyAlias = "bookreader"
            keyPassword = System.getenv("KEYSTORE_PASSWORD") ?: "pungcha1234"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("family")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("family")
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    // 자연스러운 목소리(Supertonic)를 휴대폰 안에서 돌리는 엔진
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.23.1")
    // 휴대폰 안에서 한국어 글자를 읽는 구글 ML Kit (인터넷 없이 동작)
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
}
