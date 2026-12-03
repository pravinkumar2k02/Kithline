plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api(project(":core-crypto"))
    api(project(":core-engine"))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.websockets)
}

dependencies {
    // For running the test relay on its own; the desktop build of this library needs Java 21.
    runtimeOnly(libs.secp256k1.jni.jvm)
}

configurations.named("runtimeClasspath") { attributes.attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 21) }

// Prints what `java -cp` needs to start app.kithline.testing.TestRelayMainKt.
tasks.register("testRelayClasspath") {
    val classpath = sourceSets["main"].runtimeClasspath
    dependsOn(classpath)
    doLast { println(classpath.asPath) }
}
