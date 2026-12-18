import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Optional release signing.
// Local builds: put storeFile/storePassword/keyAlias/keyPassword into <repo>/keystore.properties (git-ignored).
// CI: set env vars SILVERLAB_KEYSTORE_FILE, SILVERLAB_KEYSTORE_PASSWORD, SILVERLAB_KEY_ALIAS, SILVERLAB_KEY_PASSWORD.
// If no keystore is configured, release stays unsigned (app-release-unsigned.apk) exactly as before.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

fun signingProp(name: String, env: String): String? =
    keystoreProps.getProperty(name)?.takeIf { it.isNotBlank() }
        ?: System.getenv(env)?.takeIf { it.isNotBlank() }

val releaseStorePath = signingProp("storeFile", "SILVERLAB_KEYSTORE_FILE")
val releaseStoreFile = releaseStorePath?.let { rootProject.file(it) }
val hasReleaseKeystore = releaseStoreFile?.exists() == true

android {
    namespace = "com.silverlab.film"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        val deviceTest = providers.gradleProperty("silverlabDeviceTest").orNull == "true"
        applicationId = if (deviceTest) "com.silverlab.film.test042" else "com.silverlab.film"
        manifestPlaceholders["launcherLabel"] = if (deviceTest) "SilverLab 0.42 Test" else "@string/app_name"
        minSdk = 29
        targetSdk = 35
        versionCode = 46
        versionName = "0.42.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-O3")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = signingProp("storePassword", "SILVERLAB_KEYSTORE_PASSWORD")
                keyAlias = signingProp("keyAlias", "SILVERLAB_KEY_ALIAS")
                keyPassword = signingProp("keyPassword", "SILVERLAB_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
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
        compose = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
}
