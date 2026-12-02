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
    // BIP-340 signatures for relay events (libsecp256k1). The platform supplies the native part.
    implementation(libs.secp256k1)
    // The desktop (host) builds of libsignal and Tink are used for compiling and for JVM tests.
    // The Android app supplies the Android builds of the same libraries.
    compileOnly(libs.libsignal.client)
    compileOnly(libs.tink.jvm)

    testImplementation(libs.libsignal.client)
    testImplementation(libs.tink.jvm)
    testImplementation(libs.secp256k1.jni.jvm)
    testImplementation(libs.junit)
    testImplementation(project(":core-testing"))
}

// The desktop build of the secp256k1 library, used only by tests, is published for Java 21.
listOf("testCompileClasspath", "testRuntimeClasspath").forEach { name ->
    configurations.named(name) { attributes.attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 21) }
}
