plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.sandalwood.arifrenggy"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.sandalwood.arifrenggy"
        minSdk = 26
        targetSdk = 35
        versionCode = 47
        versionName = "0.5.15"
        ndk { abiFilters += "arm64-v8a" }
    }
    signingConfigs {
        create("release") {
            val ks = file("sandalwood.jks")
            if (ks.exists()) {
                storeFile = ks
                storePassword = System.getenv("SANDALWOOD_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("SANDALWOOD_KEY_ALIAS") ?: "sandalwood"
                keyPassword = System.getenv("SANDALWOOD_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            signingConfig = if (file("sandalwood.jks").exists()) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    packaging { jniLibs { useLegacyPackaging = true } }
}
dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("com.github.termux.termux-app:terminal-view:v0.118.0")
    testImplementation("junit:junit:4.13.2")
}
