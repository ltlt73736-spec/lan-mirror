import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 签名信息放在 android/keystore.properties（不进仓库，见根 .gitignore）。
// 文件不存在时不影响 debug 构建，release 只是产出未签名包。
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.isFile) keystorePropsFile.inputStream().use { load(it) }
}

android {
    namespace = "com.sleepeveryday.lanmirror"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.sleepeveryday.lanmirror"
        minSdk = 26
        targetSdk = 35
        versionCode = 10
        versionName = "0.3.0"
    }

    signingConfigs {
        if (keystorePropsFile.isFile) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            if (keystorePropsFile.isFile) {
                signingConfig = signingConfigs.getByName("release")
            }
            // 没有反射和 JNI，R8 可以放心开；规则见 app/proguard-rules.pro
            isMinifyEnabled = true
            isShrinkResources = true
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

    sourceSets["main"].java.srcDirs("src/main/kotlin")

    buildFeatures {
        buildConfig = true
    }
}

dependencies {
}
