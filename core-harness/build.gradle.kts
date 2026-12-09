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
    api(project(":core-domain"))
    api(project(":core-storage"))
    api(project(":core-fusion"))
    api(project(":core-inference"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.withType<Test>().configureEach {
    maxHeapSize = "4g"
    val hostJniDir = file("${rootProject.projectDir}/build/host-jni")
    systemProperty("java.library.path", hostJniDir.absolutePath)
    systemProperty("miloco.host.jni.dir", hostJniDir.absolutePath)
    listOf(
        "miloco.test.model.dir",
        "miloco.test.samples.dir",
        "miloco.test.wav.dir",
        "miloco.test.audio.wav",
        "miloco.test.control.wav",
        "miloco.test.accel",
        "miloco.e2e100.enabled",
        "miloco.e2e100.effort",
        "miloco.e2e100.study.jpeg",
        "miloco.e2e100.report.dir",
    ).forEach { prop ->
        System.getProperty(prop)?.takeIf { it.isNotBlank() }?.let {
            systemProperty(prop, it)
        }
    }
}
