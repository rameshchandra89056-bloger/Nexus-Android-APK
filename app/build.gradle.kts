plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services")
}

android {
    namespace = "com.nexus.community.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.nexus.community.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 112
        versionName = "1.9.72"
    }

    signingConfigs {
        create("release") {
            val ksFile = file("nexus-release.jks")
            if (ksFile.exists()) {
                storeFile = ksFile
                storePassword = System.getenv("NEXUS_KS_PASS") ?: "NexusOfficial2026"
                keyAlias = System.getenv("NEXUS_KEY_ALIAS") ?: "nexuskey"
                keyPassword = System.getenv("NEXUS_KEY_PASS") ?: "NexusOfficial2026"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            val relSign = signingConfigs.findByName("release")
            if (relSign != null && file("nexus-release.jks").exists()) {
                signingConfig = relSign
            } else {
                signingConfig = signingConfigs.getByName("debug")
            }
        }
        debug {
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("com.google.firebase:firebase-messaging-ktx:24.0.0")
}
