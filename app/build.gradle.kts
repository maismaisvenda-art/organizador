plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "br.com.organizador"
    compileSdk = 35

    defaultConfig {
        applicationId = "br.com.organizador"
        minSdk = 26
        targetSdk = 35
        versionCode = 11
        versionName = "2.0"
    }
    // Assinatura fixa: cada APK novo instala por cima do anterior sem apagar os dados
    signingConfigs {
        create("fixa") {
            storeFile = file("organizador.keystore")
            storePassword = "organizador"
            keyAlias = "organizador"
            keyPassword = "organizador"
        }
    }
    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("fixa") }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fixa")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { abortOnError = false }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("com.google.android.gms:play-services-auth:21.3.0")
}
