import org.jetbrains.kotlin.gradle.dsl.JvmTarget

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
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

application {
    mainClass.set("com.miloco.host.MilocoServerMainKt")
}

dependencies {
    implementation(project(":core-domain"))
    implementation(project(":core-storage"))
    implementation(project(":core-fusion"))
    implementation(project(":core-inference"))
    implementation(project(":core-harness"))
    implementation(project(":core-miot"))
    implementation(project(":core-server"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
}

distributions {
    main {
        contents {
            // Configure unconditionally so a fresh build producing `build/host-jni` mid-run still packages `lib/native`!
            from(file("${rootProject.projectDir}/build/host-jni")) {
                include("*.so", "*.so.*")
                into("lib/native")
            }
        }
    }
}

tasks.withType<Test>().configureEach {
    val hostJniDir = file("${rootProject.projectDir}/build/host-jni")
    systemProperty("java.library.path", hostJniDir.absolutePath)
    systemProperty("miloco.host.jni.dir", hostJniDir.absolutePath)
}
