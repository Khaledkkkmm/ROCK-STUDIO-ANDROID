import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Runtime XOR-obfuscate sensitive build-time strings so they never appear plaintext in DEX
fun obfuscateToBase64(input: String, key: Int = 0x5A): String {
    if (input.isEmpty()) return ""
    val bytes = input.toByteArray(Charsets.UTF_8)
    val out = ByteArray(bytes.size) { i -> (bytes[i].toInt() xor ((key + i * 7) and 0xFF)).toByte() }
    return Base64.getEncoder().encodeToString(out)
}

val releaseKeystorePath = System.getenv("KEYSTORE_PATH") ?: ""
val releaseKeystorePass = System.getenv("KEYSTORE_PASSWORD") ?: ""
val releaseKeyAlias = System.getenv("KEY_ALIAS") ?: ""
val releaseKeyPass = System.getenv("KEY_PASSWORD") ?: ""
val expectedCertSha256 = (System.getenv("EXPECTED_CERT_SHA256") ?: "").replace(":", "").uppercase()

val hasReleaseSigning = releaseKeystorePath.isNotBlank() &&
    file(releaseKeystorePath).exists() &&
    releaseKeystorePass.isNotBlank() &&
    releaseKeyAlias.isNotBlank() &&
    releaseKeyPass.isNotBlank()

android {
    namespace = "com.khaled.rockstudio"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.khaled.rockstudio"
        minSdk = 26 // Android 8.0+ (cleanly covers Android 9 Huawei Y6s and modern devices)
        targetSdk = 35 // Full Google Play 2025/2026 targetSdk compliance
        versionCode = 1
        versionName = "1.0.0"

        // Support both 64-bit modern and 32-bit older ARM CPUs
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

        // Obfuscated metadata injected at build time (no plaintext secrets/URLs in source)
        val updateUrl = "https://raw.githubusercontent.com/Khaledkkkmm/ROCK-STUDIO-ANDROID/main/version.json"
        buildConfigField("String", "OBF_UPDATE_URL", "\"${obfuscateToBase64(updateUrl, 0x3D)}\"")
        buildConfigField("String", "OBF_CERT_HASH", "\"${obfuscateToBase64(expectedCertSha256, 0x5A)}\"")
        buildConfigField("String", "APP_VERSION_DISPLAY", "\"V1.0.0 /2027\"")
        buildConfigField("String", "DEVELOPER_NAME", "\"KHALED ABD EL MONIEM\"")
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = releaseKeystorePass
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPass
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        getByName("debug") {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += listOf(
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.kotlin_module"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Google Play Integrity API (gracefully checked at runtime on non-GMS/Huawei devices)
    implementation("com.google.android.play:integrity:1.4.0")
}
