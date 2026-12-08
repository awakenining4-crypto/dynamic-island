import java.util.Properties

plugins {
    id("com.android.application")
    id("app.cash.paparazzi")
}

val keyProps = Properties().apply {
    val f = file("/workspace/dynamic-island-keys/key.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.mai.dynamicisland"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.mai.dynamicisland"
        minSdk = 23
        targetSdk = 36
        versionCode = 8
        versionName = "1.4.1"
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
    }

    signingConfigs {
        create("release") {
            storeFile = file(keyProps.getProperty("storeFile"))
            storePassword = keyProps.getProperty("storePassword")
            keyAlias = keyProps.getProperty("keyAlias")
            keyPassword = keyProps.getProperty("keyPassword")
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }

    packaging { jniLibs { useLegacyPackaging = true } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
