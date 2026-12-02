plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api(project(":protocol"))
    api(project(":core-common"))
    // The desktop (host) builds of libsignal and Tink are used for compiling and for JVM tests.
    // The Android app supplies the Android builds of the same libraries.
    compileOnly(libs.libsignal.client)
    compileOnly(libs.tink.jvm)

    testImplementation(libs.libsignal.client)
    testImplementation(libs.tink.jvm)
    testImplementation(libs.junit)
    testImplementation(project(":core-testing"))
}
