plugins {
    // AGP 9 自带内置 Kotlin 支持，无需再应用 org.jetbrains.kotlin.android
    id("com.android.application")
}

android {
    namespace = "com.hellcat.wxfriendcheck"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.hellcat.wxfriendcheck"
        minSdk = 36
        targetSdk = 37
        versionCode = 13
        versionName = "2.2.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // 自签名，方便直接安装；不发布到应用商店
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = false
    }

    lint {
        abortOnError = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
}