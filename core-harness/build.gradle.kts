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
    if (providers.systemProperty("miloco.e2e100.enabled").orNull == "true" ||
        providers.systemProperty("miloco.homebench.enabled").orNull == "true"
    ) {
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("The CUDA benchmark measures each invocation") { true }
    }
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
        "miloco.e2e100.mode",
        "miloco.e2e100.shard",
        "miloco.e2e100.fixtures",
        "miloco.e2e100.out",
        "miloco.e2e100.allowFailures",
        "miloco.e2e100.report.dir",
        "miloco.homebench.enabled",
        "miloco.homebench.strict",
        "miloco.homebench.label",
        "miloco.homebench.fixtures",
        "miloco.homebench.report",
    ).forEach { prop ->
        System.getProperty(prop)?.takeIf { it.isNotBlank() }?.let {
            systemProperty(prop, it)
        }
    }
}

// Resolve/build once. The launcher starts ordinary JUnit JVMs so workers can overlap even
// when they share a checkout, without racing Gradle's test result and binary output files.
val e2e100Runtime = sourceSets["test"].runtimeClasspath
val e2e100ClasspathFile = layout.buildDirectory.file("e2e100/runtime-classpath.txt")
tasks.register("writeE2e100Classpath") {
    dependsOn("testClasses", e2e100Runtime)
    outputs.file(e2e100ClasspathFile)
    outputs.upToDateWhen { false }
    doLast {
        val target = e2e100ClasspathFile.get().asFile
        target.parentFile.mkdirs()
        target.writeText(e2e100Runtime.asPath)
    }
}
