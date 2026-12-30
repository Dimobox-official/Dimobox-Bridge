import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.bridge.app"
    compileSdk = 34
    defaultConfig {
        // Separate install and data directory from the original GitHub release.
        applicationId = "com.dimobox.bridge.local"
        minSdk = 26
        targetSdk = 34
        versionCode = 4
        versionName = "1.4"
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake { arguments += listOf("-DZTS_ENABLE_JAVA=ON", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON") }
        }
    }
    ndkVersion = "27.2.12479018"
    // libzt (ZeroTier) собирается из исходников рядом с проектом
    externalNativeBuild { cmake { path = file("../libzt/CMakeLists.txt"); version = "3.22.1" } }
    sourceSets["main"].java.srcDir("../libzt/src/bindings/java")
    // Релизный ключ: release.jks + keystore.properties в корне проекта (храните резервную копию — без них не выпустить обновление).
    val ksFile = rootProject.file(providers.gradleProperty("bridgeKeystoreProperties").orElse("keystore.properties").get())
    val ks = Properties().apply { if (ksFile.exists()) ksFile.inputStream().use { load(it) } }
    signingConfigs {
        create("release") {
            if (ksFile.exists()) {
                storeFile = rootProject.file(ks.getProperty("storeFile"))
                storePassword = ks.getProperty("storePassword")
                keyAlias = ks.getProperty("keyAlias")
                keyPassword = ks.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (ksFile.exists()) "release" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    lint { checkReleaseBuilds = false }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(bom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation(files("libs/tsbridge.aar"))
    testImplementation("junit:junit:4.13.2")
}
