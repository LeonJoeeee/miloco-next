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
    mainClass.set("com.miloco.eval.EvalRunnerKt")
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}

tasks.register<JavaExec>("runLiveDebug") {
    group = "verification"
    description = "Run local Linux host Mi Home QR + live diagnostic & Butler Agent harness"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.miloco.eval.LiveMiotDebugMainKt")
    workingDir = rootProject.projectDir
}

dependencies {
    implementation(project(":core-domain"))
    implementation(project(":core-storage"))
    implementation(project(":core-fusion"))
    implementation(project(":core-inference"))
    implementation(project(":core-harness"))
    implementation(project(":core-miot"))
    implementation(project(":core-server"))
    implementation(libs.zxing.core)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
}
