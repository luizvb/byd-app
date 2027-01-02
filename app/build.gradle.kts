plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun loadDotEnv(file: java.io.File): Map<String, String> {
    if (!file.isFile) return emptyMap()
    return file.readLines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains("=") }
        .associate { line ->
            val idx = line.indexOf('=')
            val key = line.substring(0, idx).trim()
            val rawVal = line.substring(idx + 1).trim()
            val value = if (rawVal.length >= 2 &&
                ((rawVal.startsWith("\"") && rawVal.endsWith("\"")) ||
                    (rawVal.startsWith("'") && rawVal.endsWith("'")))
            ) {
                rawVal.substring(1, rawVal.length - 1)
            } else {
                rawVal
            }
            key to value
        }
}

val dotEnv = loadDotEnv(rootProject.file(".env"))
val keystoreProps = loadDotEnv(rootProject.file("keystore.properties"))
val signingStoreFilePath = (System.getenv("ANDROID_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
    ?: keystoreProps["storeFile"]?.takeIf { it.isNotBlank() })?.trim()
val signingStorePassword = (System.getenv("ANDROID_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: keystoreProps["storePassword"]?.takeIf { it.isNotBlank() })?.trim()
val signingKeyAlias = (System.getenv("ANDROID_KEY_ALIAS")?.takeIf { it.isNotBlank() }
    ?: keystoreProps["keyAlias"]?.takeIf { it.isNotBlank() })?.trim()
val signingKeyPassword = (System.getenv("ANDROID_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: keystoreProps["keyPassword"]?.takeIf { it.isNotBlank() })?.trim()
val signingStoreFile = signingStoreFilePath
    ?.let { rootProject.file(it) }
    ?.takeIf { it.isFile }
val hasPersistentSigning = signingStoreFile != null &&
    !signingStorePassword.isNullOrBlank() &&
    !signingKeyAlias.isNullOrBlank() &&
    !signingKeyPassword.isNullOrBlank()

val geminiApiKey = (System.getenv("GEMINI_API_KEY")?.takeIf { it.isNotBlank() }
    ?: (project.findProperty("GEMINI_API_KEY") as? String)?.takeIf { it.isNotBlank() }
    ?: dotEnv["GEMINI_API_KEY"]?.takeIf { it.isNotBlank() }
    ?: "").trim()
val allowEmbeddedGeminiKey = System.getenv("ALLOW_EMBEDDED_GEMINI_KEY")?.equals("true", ignoreCase = true) == true
val escapedGeminiApiKey = geminiApiKey
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")

android {
    namespace = "br.com.songplus.companion"
    compileSdk = 34

    defaultConfig {
        applicationId = "br.com.songplus.companion"
        // DiLink 3.0 (13.1.32.2608) runs Android 10 (API 29)
        minSdk = 29
        targetSdk = 29
        versionCode = 25
        versionName = "3.5.0"
        buildConfigField("String", "GEMINI_API_KEY", "\"\"")
    }

    signingConfigs {
        if (hasPersistentSigning) {
            create("persistent") {
                storeFile = signingStoreFile
                storePassword = signingStorePassword
                keyAlias = signingKeyAlias
                keyPassword = signingKeyPassword
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        debug {
            // Chave local opcional apenas em builds debug de desenvolvimento
            buildConfigField("String", "GEMINI_API_KEY", "\"$escapedGeminiApiKey\"")
            if (hasPersistentSigning) {
                signingConfig = signingConfigs.getByName("persistent")
            }
        }
        release {
            // Nunca embutir GEMINI_API_KEY em APK público de release; opt-in local explícito apenas
            buildConfigField(
                "String",
                "GEMINI_API_KEY",
                if (allowEmbeddedGeminiKey) "\"$escapedGeminiApiKey\"" else "\"\""
            )
            isMinifyEnabled = false
            if (hasPersistentSigning) {
                signingConfig = signingConfigs.getByName("persistent")
            }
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

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    lint {
        // Sideloaded APK specifically targeting BYD DiLink 3.0 (Android 10 / API 29), not Google Play.
        disable += "ExpiredTargetSdkVersion"
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/INDEX.LIST",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE.md",
                "META-INF/LICENSE-notice.md",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1"
            )
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.systemProperty("robolectric.graphicsMode", "NATIVE")
                it.systemProperty("robolectric.dependency.repo.id", "alimaven")
                it.systemProperty("robolectric.dependency.repo.url", "https://maven.aliyun.com/repository/public")
            }
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Pure-Kotlin ADB client to connect to localhost:5555 on DiLink 3.0 without root
    implementation("dev.mobile:dadb:1.2.9")

    // Reliable RFC 6455 WebSocket + TLS for Gemini Live BidiGenerateContent API
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Offline-capable OpenStreetMap viewer for internal route & consumption mapping (no Play Services)
    implementation("org.osmdroid:osmdroid-android:6.1.20")

    // Automated unit + UI screenshot tests (Robolectric native graphics)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
