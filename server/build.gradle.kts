plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

application {
    applicationName = "kithline-server"
    mainClass.set("app.kithline.server.MainKt")
}

// Windows limits a command line to about 8000 characters. A list of every library exceeds that when
// the server is unpacked in a deep folder ("The input line is too long"), so use a wildcard instead.
tasks.named<CreateStartScripts>("startScripts") {
    doLast {
        val script = windowsScript.readText()
        windowsScript.writeText(script.replace(Regex("(?m)^set CLASSPATH=.*$")) { "set CLASSPATH=%APP_HOME%\\lib\\*" })
    }
}

dependencies {
    implementation(project(":protocol"))
    implementation(project(":core-common"))

    implementation(libs.coroutines.core)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.websockets)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.metrics.micrometer)
    implementation(libs.ktor.serialization.json)
    implementation(libs.ktor.server.body.limit)
    implementation(libs.zxing.core)
    implementation(libs.micrometer.prometheus)
    implementation(libs.hikari)
    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)
    implementation(libs.postgresql)
    implementation(libs.logback)
    implementation(libs.bouncycastle.pkix)
    implementation(libs.jedis)

    // A bundled PostgreSQL, used when KITHLINE_DB_URL is not set (laptop use without Docker).
    implementation(libs.embedded.postgres)
    implementation(platform(libs.embedded.postgres.bom))
    runtimeOnly("io.zonky.test.postgres:embedded-postgres-binaries-windows-amd64")
    runtimeOnly("io.zonky.test.postgres:embedded-postgres-binaries-linux-amd64")

    testImplementation(libs.junit)
}
