plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.safrota.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.safrota.app"
        minSdk = 26
        // Play için 36 gerekiyor; SDK 36 kurulunca compileSdk ile birlikte yükseltilecek.
        targetSdk = 35
        versionCode = 22
        versionName = "0.8.14"
    }
    androidResources {
        noCompress += listOf("pbf")
    }
    buildTypes {
        // Gerçek hızı ölçmek ve arkadaşlara denetmek için: hata ayıklama kapalı, test imzalı.
        create("preview") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.04.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("org.maplibre.gl:android-sdk-opengl:13.8.0")
    testImplementation("junit:junit:4.13.2")
}
