import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.sagnikdas53.sideeye"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.sagnikdas53.sideeye"
        minSdk = 30 // CONTROL_ZOOM_RATIO and getConcurrentCameraIds()
        targetSdk = 34 // 35 draws the app behind the system bars, which this screen does not need
        versionCode = 8
        versionName = "0.7"
    }

    signingConfigs {
        // A shared debug key, so a build from any machine installs over the last one.
        // It protects nothing. A release build needs its own private key.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        // Android runs a debuggable app without most of its speed-ups, and joining needs every one of them.
        debug { isDebuggable = false }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions.unitTests.isIncludeAndroidResources = true
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":pano"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
}
