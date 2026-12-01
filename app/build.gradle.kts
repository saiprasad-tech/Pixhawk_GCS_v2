import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing key, created once with tools/make_release_key.ps1, which keeps its settings next
// to the key in ~/.android (outside the project, so never committed or cloud-synced with it). A
// git-ignored keystore.properties in the project root also works. Without either, release builds
// fall back to the debug key so anyone can still build.
val keystoreProps = Properties().apply {
    listOf(
        rootProject.file("keystore.properties"),
        File(System.getProperty("user.home"), ".android/pixhawk-gcs-keystore.properties"),
    ).firstOrNull { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "com.pixhawk.gcslab"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.pixhawk.gcslab"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "2.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }
    }

    signingConfigs {
        if (keystoreProps.getProperty("storeFile") != null) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // R8: strips unused code (most of the 295 generated MAVLink classes stay, see proguard-rules.pro)
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all { test ->
            // Point the flight tests at a running vehicle, e.g. GCS_TARGET=tcp:127.0.0.1:5760 for ArduPilot
            // SITL, optionally through tools/radio_sim.py (GCS_SLOW_LINK, GCS_RADIO_CONTROL).
            for (name in listOf("GCS_TARGET", "GCS_SLOW_LINK", "GCS_RADIO_CONTROL", "GCS_SITL_RESTART", "SITL_DIR")) {
                val value = System.getenv(name) ?: ""
                test.inputs.property(name, value)
                if (value.isNotBlank()) test.environment(name, value)
            }
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.navigation:navigation-compose:2.8.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Maps (OpenStreetMap, no API key)
    implementation("org.osmdroid:osmdroid-android:6.1.20")
    // HTTP for the Raspberry Pi companion API + MJPEG
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // USB OTG serial (SiK radios, FTDI/CP210x/CH340, Pixhawk CDC-ACM)
    implementation("com.github.mik3y:usb-serial-for-android:3.8.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.json:json:20240303")
}
