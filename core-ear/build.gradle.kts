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
    api(project(":core-inference"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.withType<Test>().configureEach {
    maxHeapSize = "4g"
    if (providers.systemProperty("miloco.ear.bench.enabled").orNull == "true") {
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("Real local Gemma 4 ear benchmark runs fresh each invocation") { true }
    }
    val hostJniDir = file("${rootProject.projectDir}/build/host-jni")
    systemProperty("java.library.path", hostJniDir.absolutePath)
    systemProperty("miloco.host.jni.dir", hostJniDir.absolutePath)
    listOf(
        "miloco.test.model.dir",
        "miloco.test.accel",
        "miloco.ear.bench.enabled",
        "miloco.ear.gen.dir",
        "miloco.homebench.fixtures",
        "miloco.ear.bench.report",
    ).forEach { prop ->
        System.getProperty(prop)?.takeIf { it.isNotBlank() }?.let {
            systemProperty(prop, it)
        }
    }
}
