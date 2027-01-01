plugins {
    id("webrtc.multiplatform-library")
}

// Only this module's dependencies live here — targets, publishing, versioning, lint, and ABI
// validation all come from the webrtc.multiplatform-library convention (build-logic/).
kotlin {
    sourceSets {
        commonMain.dependencies {
            // The consumer API (ARCHITECTURE §3.1): WebRtc makes RtcPeerConnections, and those make DataChannels.
            // In a browser it is the page's own RTCPeerConnection.
            api(project(":webrtc-ice"))
            api(project(":webrtc-sctp"))
            api(project(":webrtc-sdp"))
            // The DTLS transport `PureKotlinDtls` drives. Pure Kotlin in commonMain on EVERY non-browser
            // target — there is no platform whose actual reports a missing backend. (This comment used to
            // say Native-Linux had BoringSSL and everyone else got a typed BackendUnavailable; that stopped
            // being true when the engine moved to commonMain, and BoringSSL survives only as a linuxTest
            // differential oracle.)
            api(project(":webrtc-dtls"))
            api(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            // runTest virtual time drives the whole session round-trip (offer/answer → ICE → SCTP → data)
            // at zero wall-clock on every platform. kotlin("test") comes from the convention.
            implementation(libs.kotlinx.coroutines.test)
        }

        // `socketMain` holds what makes a session of our own over sockets, and compiles where webrtc-ice's `socketMain` does: every target with UDP. js and
        // wasm delegate to RTCPeerConnection. Of socket's udp, which comes with webrtc-ice, it uses the port an application shares (`WebRtcClaim`).
        val socketMain by creating { dependsOn(commonMain.get()) }
        for (leaf in listOf("jvmMain", "androidMain", "nativeMain")) named(leaf) { dependsOn(socketMain) }

        // `engineTest`: whole sessions on the virtual network, on every target whose DTLS engine runs. In a browser it never does: it
        // needs blocking signatures, and the session is the browser's own.
        val engineTest by creating { dependsOn(commonTest.get()) }
        named("androidHostTest") { dependsOn(engineTest) }
        // `socketTest`: a session over real sockets, on every platform whose sockets differ. `androidDeviceTest` and not
        // `androidHostTest`: a unit test runs on the host's JVM.
        val socketTest by creating { dependsOn(engineTest) }
        for (leaf in listOf("jvmTest", "androidDeviceTest", "nativeTest")) named(leaf) { dependsOn(socketTest) }
    }
}

kotlin {
    compilerOptions {
        optIn.addAll(
            "com.ditchoom.sansio.ExperimentalSansIoApi",
            "com.ditchoom.webrtc.ice.InternalIceApi",
            "com.ditchoom.webrtc.dtls.InternalDtlsApi",
        )
    }
    sourceSets {
        commonTest {
            kotlin.srcDir(rootProject.file("test-support/datagram-sim"))
            kotlin.srcDir(rootProject.file("test-support/ice-net"))
            kotlin.srcDir(rootProject.file("test-support/shared-port"))
            dependencies { implementation(libs.socket.io.testkit) }
        }
        // A phone under test and its peer on a computer (scripts/phone-two-networks.sh).
        for (side in listOf("jvmTest", "androidDeviceTest")) named(side) { kotlin.srcDir(rootProject.file("test-support/phone")) }
        jvmTest.dependencies {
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
    }
}

// Two thousand sessions at the same time (SharedPortThousandPeersTest). Their memory is not of the heap, whose limit would be this one's as well.
tasks.named<Test>("jvmTest") { jvmArgs("-XX:MaxDirectMemorySize=2g") }
