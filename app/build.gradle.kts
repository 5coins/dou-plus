plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.xposed.douyinhelper"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.xposed.douyinhelper"
        minSdk = 28
        targetSdk = 34
        versionCode = 13
        versionName = "1.6.6"
    }

    buildTypes {
        release {
            // 个人模块：release 暂用 debug 签名保证 assembleRelease 可直接安装；
            // 正式分发请替换为自己的 release keystore。
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets {
        getByName("main") {
            assets.srcDirs("src/main/assets")
            res.srcDirs("src/main/res")
        }
    }
}

dependencies {
    // Xposed API - compileOnly, provided at runtime by LSPosed
    compileOnly(libs.xposed.api)

    // AndroidX
    implementation(libs.appcompat)
    implementation(libs.material)
    implementation(libs.core)
    implementation("com.squareup:gifencoder:0.10.1")
    implementation("org.luckypray:dexkit:2.3.1")
}
