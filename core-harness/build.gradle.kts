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
    val hostJniDir = file("${rootProject.projectDir}/build/host-jni")
    systemProperty("java.library.path", hostJniDir.absolutePath)
    systemProperty("miloco.host.jni.dir", hostJniDir.absolutePath)
    System.getProperty("miloco.test.model.dir")?.takeIf { it.isNotBlank() }?.let {
        systemProperty("miloco.test.model.dir", it)
    }
    System.getProperty("miloco.test.samples.dir")?.takeIf { it.isNotBlank() }?.let {
        systemProperty("miloco.test.samples.dir", it)
    }
    System.getProperty("miloco.test.accel")?.takeIf { it.isNotBlank() }?.let {
        systemProperty("miloco.test.accel", it)
    }
}
