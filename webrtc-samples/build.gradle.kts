@file:OptIn(ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

// Programs as an application writes them, against the public API and nothing else: this module opts in to none of the library's internal markers,
// so a sample that needs one does not compile. The README's Kotlin blocks are taken from here (ReadmeTest). Never published.
plugins {
    id("webrtc.samples")
}

kotlin {
    jvm()
    js { nodejs() }
    wasmJs { nodejs() }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":webrtc"))
        }
        // HTTP/3 beside WebRTC on one port, for a server.
        jvmMain.dependencies {
            implementation(libs.socket.http3)
            implementation(libs.socket.quic.quiche)
            // A socket published on one computer has the natives of that computer only: -PditchoomSocketNatives=macos-arm64.
            val natives = providers.gradleProperty("ditchoomSocketNatives").orNull
            if (natives ==
                null
            ) {
                runtimeOnly(libs.socket.quic.natives)
            } else {
                runtimeOnly("com.ditchoom:quic-quiche-natives-$natives:${libs.versions.socket.get()}")
            }
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(project(":webrtc-testsuite"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

tasks.named<Test>("jvmTest") {
    inputs
        .files(rootProject.file("README.md"), rootProject.file("webrtc/MODULE.md"), fileTree("src"))
        .withPropertyName("documentedCode")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
