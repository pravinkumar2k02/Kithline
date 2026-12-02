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
    api(project(":core-model"))
    api(project(":core-common"))
    api(project(":core-crypto"))
    api(project(":core-network"))
    api(libs.coroutines.core)

    testImplementation(libs.libsignal.client)
    testImplementation(libs.tink.jvm)
    testImplementation(libs.junit)
    testImplementation(project(":core-testing"))
    // End-to-end tests run two real clients against the real server in one process.
    testImplementation(project(":server"))
}
