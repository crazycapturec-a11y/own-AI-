import java.util.Properties

plugins {
    id("com.android.application")
}

// Extra ABIs can be added for emulators, e.g.
// ./gradlew assembleRelease -Pluna.abis=arm64-v8a,armeabi-v7a,x86_64,x86
val lunaAbis = (providers.gradleProperty("luna.abis").orNull ?: "arm64-v8a,armeabi-v7a")
    .split(",")
    .map { it.trim() }
    .filter { it.isNotEmpty() }

android {
    namespace = "io.luna.android"
    compileSdk = 37

    dependenciesInfo {
        includeInApk = false
    }

    defaultConfig {
        applicationId = "io.luna.android"
        minSdk = 30
        targetSdk = 36
        versionCode = 19
        versionName = "1.7.3"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += lunaAbis
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        aidl = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        dex {
            useLegacyPackaging = true
        }
    }

    // Release signing: reads keystore.properties at the project root (not committed).
    // Environment variables LUNA_KEYSTORE / LUNA_KEYSTORE_PASSWORD / LUNA_KEY_ALIAS / LUNA_KEY_PASSWORD override it.
    val keystorePropsFile = rootProject.file("keystore.properties")
    val keystoreProps = Properties().apply {
        if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
    }
    val releaseStore = providers.environmentVariable("LUNA_KEYSTORE").orNull
        ?: keystoreProps.getProperty("storeFile")
    val releaseStoreFile = releaseStore?.let { rootProject.file(it) }
    val hasReleaseKeystore = releaseStoreFile != null && releaseStoreFile.exists()
    if (hasReleaseKeystore) {
        signingConfigs.create("release") {
            storeFile = releaseStoreFile
            storePassword = providers.environmentVariable("LUNA_KEYSTORE_PASSWORD").orNull
                ?: keystoreProps.getProperty("storePassword")
            keyAlias = providers.environmentVariable("LUNA_KEY_ALIAS").orNull
                ?: keystoreProps.getProperty("keyAlias")
            keyPassword = providers.environmentVariable("LUNA_KEY_PASSWORD").orNull
                ?: keystoreProps.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            it.testLogging {
                events("failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                showStackTraces = true
            }
        }
    }
}

dependencies {
    implementation("androidx.activity:activity:1.10.1")
    implementation("androidx.core:core:1.20.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.21.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
