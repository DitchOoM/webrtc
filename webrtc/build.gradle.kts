plugins {
    id("webrtc.multiplatform-library")
}

// Only this module's dependencies live here — targets, publishing, versioning, lint, and ABI
// validation all come from the webrtc.multiplatform-library convention (build-logic/).
kotlin {
    sourceSets {
        commonMain.dependencies {
            // The consumer API (ARCHITECTURE §3.1): PeerConnection as a Layer-2 session, DataChannel as StreamMux.
            // Browser/wasmJs peerConnectionSupport() delegates to RTCPeerConnection (added in W6).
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

        // `socketMain` holds nativePeerConnection(), and compiles where webrtc-ice's `socketMain` does: every target with UDP. js and
        // wasm delegate to RTCPeerConnection. It has no dependency on socket's udp: the sockets are webrtc-ice's.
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
            "com.ditchoom.io.InternalIoApi",
            "com.ditchoom.sansio.ExperimentalSansIoApi",
            "com.ditchoom.sansio.InternalSansIoApi",
            "com.ditchoom.webrtc.ice.InternalIceApi",
            "com.ditchoom.webrtc.dtls.InternalDtlsApi",
        )
    }
    sourceSets {
        commonTest {
            kotlin.srcDir(rootProject.file("test-support/datagram-sim"))
            kotlin.srcDir(rootProject.file("test-support/ice-net"))
            dependencies { implementation(libs.socket.io.testkit) }
        }
    }
}

// ReadmeQuickstartTest reads README.md and fails if the documented wiring has drifted from the code it
// runs. Declaring the file as a task input is what makes that guard honest: without it, editing only the
// README leaves `jvmTest` UP-TO-DATE and the check silently does not run — which is precisely the failure
// mode (an unnoticed edit to a snippet nothing compiles) the test exists to close.
tasks.named<Test>("jvmTest") {
    inputs
        .file(rootProject.file("README.md"))
        .withPropertyName("readme")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
