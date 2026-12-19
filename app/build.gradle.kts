import java.security.MessageDigest
import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun obfuscateForBuild(raw: String): String {
    val clean = raw.trim()
    if (clean.isEmpty()) return ""
    val mask = byteArrayOf(0x53, 0x6D, 0x32, 0x35, 0x7A, 0x4B, 0x19, 0x61)
    val input = clean.toByteArray(Charsets.UTF_8)
    val out = ByteArray(input.size)
    for (i in input.indices) {
        out[i] = (input[i].toInt() xor mask[i % mask.size].toInt()).toByte()
    }
    return Base64.getEncoder().encodeToString(out)
}

fun sha256Lower(raw: String): String {
    val clean = raw.trim().lowercase()
    if (clean.isEmpty()) return ""
    return MessageDigest.getInstance("SHA-256")
        .digest(clean.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

android {
    namespace = "com.smartcomm.app"
    compileSdk = 35

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.smartcomm.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 13
        versionName = "2.5.5"

        val defaultRelayUrlEnc = obfuscateForBuild(System.getenv("MEDIA_RELAY_URL") ?: "")
        val defaultRelayKeyEnc = obfuscateForBuild(System.getenv("MEDIA_RELAY_KEY") ?: "")
        val ownerEmailHash = sha256Lower(System.getenv("OWNER_GMAIL") ?: "")

        buildConfigField("String", "DEFAULT_RELAY_URL_ENC", "\"$defaultRelayUrlEnc\"")
        buildConfigField("String", "DEFAULT_RELAY_KEY_ENC", "\"$defaultRelayKeyEnc\"")
        buildConfigField("String", "OWNER_EMAIL_HASH", "\"$ownerEmailHash\"")
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    signingConfigs {
        create("release") {
            storeFile = file("smartcomm-release.keystore")
            storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
            keyAlias = System.getenv("KEY_ALIAS") ?: ""
            keyPassword = System.getenv("KEY_PASSWORD") ?: ""
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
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
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("com.google.code.gson:gson:2.11.0")
}
