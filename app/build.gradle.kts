plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.screentranslator"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.screentranslator"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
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
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // OCR (อ่านตัวอักษรจากภาพ) - โมเดลฝังอยู่ในแอป ใช้ออฟไลน์ได้
    implementation("com.google.mlkit:text-recognition:16.0.0")            // อังกฤษ/ละติน
    implementation("com.google.mlkit:text-recognition-japanese:16.0.0")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.0")
    implementation("com.google.mlkit:text-recognition-korean:16.0.0")
    // แปลภาษาบนเครื่อง (โหลดโมเดลครั้งแรกต้องใช้อินเทอร์เน็ต)
    implementation("com.google.mlkit:translate:17.0.3")
}
