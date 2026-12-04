import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use(::load)
}

/** Reads a build setting from -P / gradle.properties first, then local.properties. */
fun setting(name: String): String = (providers.gradleProperty(name).orNull ?: localProps.getProperty(name) ?: "").trim()

android {
    namespace = "app.kithline"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "app.kithline"
        minSdk = 26
        targetSdk = 36
        versionCode = 4
        versionName = "0.3.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // One universal APK for any device, plus much smaller ones per processor type.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            isUniversalApk = true
        }
    }

    val storeFilePath = setting("kl.release.storeFile")
    if (storeFilePath.isNotEmpty()) {
        signingConfigs.create("release") {
            storeFile = file(storeFilePath)
            storePassword = setting("kl.release.storePassword")
            keyAlias = setting("kl.release.keyAlias")
            keyPassword = setting("kl.release.keyPassword")
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (storeFilePath.isNotEmpty()) signingConfig = signingConfigs.getByName("release")
        }
        // Shrunk exactly like a release, but allowed to use a test relay on the emulator's host.
        // Shrinking has broken calls before, so they are tried on this build.
        create("minifiedTest") {
            initWith(getByName("release"))
            applicationIdSuffix = ".minified"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }

    sourceSets.getByName("minifiedTest").res.srcDir("src/debug/res")

    compileOptions {
        // Required by libsignal.
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            // The libsignal Java artifact also carries desktop builds of its native library.
            excludes += setOf("libsignal_jni*.so", "libsignal_jni*.dylib", "signal_jni*.dll", "/META-INF/{AL2.0,LGPL2.1}")
        }
        jniLibs {
            excludes += "**/libsignal_jni_testing.so"
        }
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":core-engine"))
    implementation(project(":core-database"))
    implementation(project(":core-designsystem"))
    implementation(project(":feature-onboarding"))
    implementation(project(":feature-contacts"))
    implementation(project(":feature-chat"))
    implementation(project(":feature-calls"))
    implementation(project(":feature-settings"))

    coreLibraryDesugaring(libs.desugar)

    // The Android builds of the libraries that core-crypto compiles against.
    implementation(libs.libsignal.android)
    implementation(libs.secp256k1.jni.android)
    implementation(libs.tink.android)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)
    implementation(libs.androidx.hilt.viewmodel.compose)
    implementation(libs.navigation.compose)
    implementation(libs.lifecycle.process)
    implementation(libs.work.runtime)
    implementation(libs.biometric)
    implementation(libs.fragment.ktx)
    implementation(libs.appcompat)
    implementation(libs.coroutines.android)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.junit)
}
