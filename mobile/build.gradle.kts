plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun loadKeystoreProps(file: java.io.File): Map<String, String> {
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

val mobileKeystoreProps = loadKeystoreProps(rootProject.file("keystore.properties"))
val mobileSigningStoreFilePath = (System.getenv("MOBILE_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
    ?: System.getenv("ANDROID_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
    ?: mobileKeystoreProps["mobileStoreFile"]?.takeIf { it.isNotBlank() }
    ?: mobileKeystoreProps["storeFile"]?.takeIf { it.isNotBlank() })?.trim()
val mobileSigningStorePassword = (System.getenv("MOBILE_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: System.getenv("ANDROID_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: mobileKeystoreProps["mobileStorePassword"]?.takeIf { it.isNotBlank() }
    ?: mobileKeystoreProps["storePassword"]?.takeIf { it.isNotBlank() })?.trim()
val mobileSigningKeyAlias = (System.getenv("MOBILE_KEY_ALIAS")?.takeIf { it.isNotBlank() }
    ?: System.getenv("ANDROID_KEY_ALIAS")?.takeIf { it.isNotBlank() }
    ?: mobileKeystoreProps["mobileKeyAlias"]?.takeIf { it.isNotBlank() }
    ?: mobileKeystoreProps["keyAlias"]?.takeIf { it.isNotBlank() })?.trim()
val mobileSigningKeyPassword = (System.getenv("MOBILE_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: System.getenv("ANDROID_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: mobileKeystoreProps["mobileKeyPassword"]?.takeIf { it.isNotBlank() }
    ?: mobileKeystoreProps["keyPassword"]?.takeIf { it.isNotBlank() })?.trim()
val mobileSigningStoreFile = mobileSigningStoreFilePath
    ?.let { rootProject.file(it) }
    ?.takeIf { it.isFile }
val hasMobilePersistentSigning = mobileSigningStoreFile != null &&
    !mobileSigningStorePassword.isNullOrBlank() &&
    !mobileSigningKeyAlias.isNullOrBlank() &&
    !mobileSigningKeyPassword.isNullOrBlank()

android {
    namespace = "br.com.songplus.mobile"
    compileSdk = 34

    defaultConfig {
        applicationId = "br.com.songplus.mobile"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "1.2.0"
    }

    signingConfigs {
        if (hasMobilePersistentSigning) {
            create("persistent") {
                storeFile = mobileSigningStoreFile
                storePassword = mobileSigningStorePassword
                keyAlias = mobileSigningKeyAlias
                keyPassword = mobileSigningKeyPassword
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        debug {
            if (hasMobilePersistentSigning) {
                signingConfig = signingConfigs.getByName("persistent")
            }
        }
        release {
            isMinifyEnabled = false
            if (hasMobilePersistentSigning) {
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

    // Offline-capable OpenStreetMap viewer for GPS route details
    implementation("org.osmdroid:osmdroid-android:6.1.20")

    // Unit + Robolectric UI screenshot tests
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
