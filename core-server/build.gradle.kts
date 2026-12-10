import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":core-fusion"))
    api(project(":core-inference"))
    api(project(":core-ear"))
    api(project(":core-harness"))
    api(project(":core-miot"))
    api(libs.ktor.server.core)
    api(libs.ktor.server.netty)
    api(libs.ktor.network.tls)
    api(libs.ktor.server.sse)
    api(libs.ktor.server.websockets)
    api(libs.ktor.server.content.negotiation)
    api(libs.ktor.serialization.kotlinx.json)
    implementation(libs.mcp.kotlin.sdk.server)
    api(libs.okhttp)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.server.test.host)
}
