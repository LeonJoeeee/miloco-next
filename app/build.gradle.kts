import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.miloco.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.miloco.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 16
        versionName = "6.1.0"

        ndk {
            // Focused on Redmi K90 Pro Max (Snapdragon 8 Elite Gen 5) & flagship arm64-v8a Xiaomi/Redmi devices
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests.all { test ->
            val hostJniDir = file("${rootProject.projectDir}/build/host-jni")
            if (hostJniDir.isDirectory) {
                test.systemProperty("java.library.path", hostJniDir.absolutePath)
                test.systemProperty("miloco.host.jni.dir", hostJniDir.absolutePath)
            }
        }
    }

    packaging {
        jniLibs {
            // Required so Qualcomm FastRPC (`cdsprpcd`) can load extracted `libggml-htp-v*.so` Hexagon NPU kernels
            // directly from `applicationInfo.nativeLibraryDir` via `GGML_HEXAGON_LIBHTP_DIR` / `CDSP_LIBRARY_PATH`.
            useLegacyPackaging = true
            // Hexagon DSP (`QDSP6`) skel binaries must not be passed through aarch64 `llvm-strip`
            keepDebugSymbols += setOf("**/libggml-htp-*.so")
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/INDEX.LIST",
                "META-INF/io.netty.versions.properties",
            )
        }
    }
}

val ensureNativeInferenceLibs by tasks.registering(Exec::class) {
    inputs.files(
        file("src/main/cpp/CMakeLists.txt"),
        file("src/main/cpp/miloco_native_inference.cpp"),
        file("${rootProject.projectDir}/scripts/build-native-inference.sh"),
    )
    outputs.files(
        file("src/main/jniLibs/arm64-v8a/libmiloco_native_inference.so"),
        file("src/main/jniLibs/arm64-v8a/libmtmd.so"),
    )
    workingDir = rootProject.projectDir
    commandLine("bash", "${rootProject.projectDir}/scripts/build-native-inference.sh")
}

tasks.named("preBuild") {
    dependsOn(ensureNativeInferenceLibs)
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core-domain"))
    implementation(project(":core-storage"))
    implementation(project(":core-fusion"))
    implementation(project(":core-inference"))
    implementation(project(":core-harness"))
    implementation(project(":core-miot"))
    implementation(project(":core-media-android"))
    implementation(project(":core-server"))
    implementation(libs.androidx.sqlite.bundled)
    implementation(libs.zxing.core)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.fragment.ktx)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.window)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    testImplementation(libs.junit)
}
