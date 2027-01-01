plugins {
    id("webrtc.multiplatform-library")
}

val appleTargets =
    listOf("macosArm64", "iosArm64", "iosSimulatorArm64", "tvosArm64", "tvosSimulatorArm64", "watchosSimulatorArm64")

// Dokka takes a file in one source set only: what the Apple targets have in common is read from macOS.
dokka {
    dokkaSourceSets
        .matching { it.name.removeSuffix("Main") in appleTargets - "macosArm64" }
        .configureEach { suppress.set(true) }
}

// Only this module's dependencies live here — targets, publishing, versioning, lint, and ABI
// validation all come from the webrtc.multiplatform-library convention (build-logic/).
kotlin {
    sourceSets {
        commonMain.dependencies {
            // Sans-io agent core (ARCHITECTURE §5.1): handle(event, now) + nextDeadline. Gathering drivers ride
            // the DatagramChannel/NetworkMonitor seams; UDP/mDNS actuals arrive in W3.
            // buffer-flow carries the @ExperimentalDatagramApi DatagramChannel seam (buffer 6.11.0); the
            // core targets it, NOT socket-udp — socket-udp is real-socket only (no wasm/browser, ARCHITECTURE §1.1)
            // and is consumed at the platform-edge gathering driver, keeping the core all-platform.
            api(project(":webrtc-stun"))
            api(libs.socket.io)
            api(libs.socket.sans.io)
            api(libs.socket.transport) // Shutdown and ShutdownReport, which WebRtc.close(how) takes and answers
            // When a route is silent, which is taken instead, and which networks a connection may use: the same classes as QUIC's.
            api(libs.socket.transport.network)
            api(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            // runTest virtual time — the whole seam gate (VnetDatagramSeamTest) runs on it. kotlin("test")
            // comes from the convention; coroutines-test is per-module.
            implementation(libs.kotlinx.coroutines.test)
            // W5 composition proof (test-only, acyclic — webrtc-sctp does NOT depend on webrtc-ice): the
            // real sans-io SctpAssociation + DataChannel run over the actual W3 ICE selected pair via the
            // vnet here, where the tested vnet + IceDriver already live. The full ICE+DTLS+SCTP stack is
            // W6's job; this is the ICE⇄SCTP seam check (HANDOFF W5). Drop when W6 owns the composition.
            implementation(project(":webrtc-sctp"))
            implementation(project(":webrtc-dtls")) // the whole-stack test on the virtual network (machines only)
        }
        jvmTest.dependencies {
            implementation(libs.lincheck)
            implementation(libs.socket.udp)
        }

        // ── Real sockets ────────────────────────────────────────────────────────────────────────
        // `socketMain` holds what binds a UDP socket: UdpIceNetwork and systemIceGathering(). It compiles into every target that has
        // one, through two halves that differ in how a loop waits: `javaMain` (JVM and Android, a Selector) and `nativeMain` (Linux
        // and Apple, poll). js and wasm have no part in it: a browser has no UDP and delegates to its own RTCPeerConnection.
        //
        // A shared source set and not a source directory repeated in each leaf: Dokka wants every file in one source set only.
        val socketMain by creating {
            dependsOn(commonMain.get())
            // `api`: a port that is shared with other protocols is one of its types.
            dependencies { api(libs.socket.udp) }
        }
        named("nativeMain") { dependsOn(socketMain) }

        // Tests of it, run by every platform whose sockets differ. `androidDeviceTest` and not `androidHostTest`: a unit test runs on
        // the host's JVM and would prove the JVM's sockets a second time.
        val socketTest by creating {
            dependsOn(commonTest.get())
            dependencies { implementation(libs.socket.udp) }
        }
        for (leaf in listOf("jvmTest", "androidDeviceTest", "nativeTest")) {
            named(leaf) { dependsOn(socketTest) }
        }

        // The network monitor has two halves. Which ADDRESSES exist is read here, by `systemInterfaceEnumerator()`, because the
        // selected pair is compared with them. WHEN they may have changed is `com.ditchoom:network-monitor`'s, on every platform.
        socketMain.dependencies { implementation(libs.network.monitor) }
        val javaMain by creating { dependsOn(socketMain) }
        for (leaf in listOf("jvmMain", "androidMain")) {
            named(leaf) { dependsOn(javaMain) }
        }

        // `NetworkMonitor.apple()` of socket 5.0.0-alpha21 is in each Apple target's library and not in what a shared Apple source set sees.
        // So the one file that calls it is compiled with each target, and not with `appleMain`.
        matching { it.name in appleTargets.map { target -> "${target}Main" } }
            .configureEach { kotlin.srcDir("src/appleTargets/kotlin") }

        // A network flap recorded on a phone, replayed through our trigger. socket-testkit brings socket's core with it, so it stays in
        // tests and never reaches a published POM.
        val monitorReplayTest by creating {
            dependsOn(commonTest.get())
            dependencies { implementation(libs.socket.testkit) }
        }
        for (leaf in listOf("jvmTest", "nativeTest")) {
            named(leaf) { dependsOn(monitorReplayTest) }
        }

        // ── Android reactivity proof (#104) ──────────────────────────────────────────────────────
        // Android was the ONLY target whose trigger had no runtime proof: Linux asserts against real
        // AF_NETLINK, Apple against a real NWPathMonitor on the macOS runner, the JVM against the
        // JDK-21 FFM routing socket — and `androidHostTest` exercised the code path with no
        // ConnectivityManager behind it. That inversion is the whole of #104: Wi-Fi→cellular is the
        // canonical IceRestartPolicy.OnNetworkChange case and it is a *mobile* phenomenon.
        //
        // Robolectric runs the real framework classes on the host JVM, so this is an ordinary
        // `testAndroidHostTest` in the existing build-linux lane — no emulator, no new CI lane. It
        // proves the ADAPTER (a ConnectivityManager callback reaches our seam); it deliberately does
        // not claim to prove the RADIO (that a real handoff fires onLost), which is #102's job.
        named("androidHostTest") {
            dependencies {
                implementation(libs.robolectric)
                implementation(libs.socket.testkit)
                implementation(libs.androidx.test.core.ktx)
            }
        }
    }
}

// Datagram machines are written against socket's opt-in seam types and tested on the virtual network with the shared drivers in
// test-support.
kotlin {
    compilerOptions {
        optIn.addAll(
            "com.ditchoom.sansio.ExperimentalSansIoApi",
            "com.ditchoom.webrtc.ice.InternalIceApi",
        )
    }
    sourceSets {
        commonTest {
            // The tests run on the virtual network; its test support is shared with the other modules as plain source.
            kotlin.srcDir(rootProject.file("test-support/datagram-sim"))
            kotlin.srcDir(rootProject.file("test-support/ice-net"))
            kotlin.srcDir(rootProject.file("test-support/shared-port"))
            kotlin.srcDir(rootProject.file("test-support/leak"))
            kotlin.srcDir(rootProject.file("test-support/interfaces"))
            dependencies { implementation(libs.socket.io.testkit) }
        }
    }
}

// Model checking wants a JVM without other agents: a task of its own, run by `check`.
val jvmTestTask = tasks.named<Test>("jvmTest") { filter { excludeTestsMatching("*Lincheck*") } }
val lincheckTest =
    tasks.register<Test>("lincheckTest") {
        description = "Model checks the lock-free parts with Lincheck"
        group = "verification"
        testClassesDirs = jvmTestTask.get().testClassesDirs
        classpath = jvmTestTask.get().classpath
        filter { includeTestsMatching("*Lincheck*") }
    }
tasks.named("check") { dependsOn(lincheckTest) }
