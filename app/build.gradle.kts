plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.phoneshare.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.phoneshare.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 57
        versionName = "0.5-status-ui2-sign1-logout-pdiag2-pinE2E-live-f1-remote3-r3a-r3b-r3c-sched-s1-mark-sched2-slog-s2-taskrm-splash-fix1-fixtimes-fix2-edge1-ui1-ui2"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    // 固定签名：CI 通过环境变量提供密钥；本地无环境变量时回退 debug，避免本地构建失败
    signingConfigs {
        create("phoneshare") {
            val ksPath = System.getenv("KEYSTORE_FILE") ?: "${rootProject.projectDir}/app/phoneshare.keystore"
            val ksFile = file(ksPath)
            val storePass = System.getenv("KEYSTORE_PASSWORD")
            val alias = System.getenv("KEY_ALIAS")
            val keyPass = System.getenv("KEY_PASSWORD")
            if (ksFile.isFile && !storePass.isNullOrBlank() && !alias.isNullOrBlank() && !keyPass.isNullOrBlank()) {
                storeFile = ksFile
                storePassword = storePass
                keyAlias = alias
                keyPassword = keyPass
            }
        }
    }
    buildTypes {
        getByName("debug") {
            val ps = signingConfigs.getByName("phoneshare")
            if (ps.storeFile != null && ps.storeFile!!.isFile) {
                signingConfig = ps
            }
        }
        getByName("release") {
            val ps = signingConfigs.getByName("phoneshare")
            if (ps.storeFile != null && ps.storeFile!!.isFile) {
                signingConfig = ps
            }
            isMinifyEnabled = false
        }
    }

}

dependencies {
    implementation("io.github.webrtc-sdk:android:125.6422.06.1")
    // 旧壳 NotificationCompat 等（任务包5允许的唯一新增依赖）
    implementation("androidx.core:core:1.12.0")
    // 扫码连接：离线二维码扫描（ZXing，不依赖 Google 服务，华为等无 GMS 机型也能用）。minSdk 26 满足它的最低要求（24）
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
