plugins {
    id("webrtc.multiplatform-library")
}

// Only this module's dependencies live here — targets, publishing, versioning, lint, and ABI
// validation all come from the webrtc.multiplatform-library convention (build-logic/).
kotlin {
    sourceSets {
        commonMain.dependencies {
            // Published consumer harness (ARCHITECTURE §7): withWebRtcHarness { natType(); relayOnly(); impaired() }.
            // Wired into validate-artifacts from its first release (the socket #188 lesson).
            api(project(":webrtc"))
            api(libs.kotlinx.coroutines.core)
            // The harness reads the clock of its caller's runTest scheduler, and runs on the virtual net and the machines of the
            // socket test kit; both are part of what a consumer's scenario compiles against.
            api(libs.kotlinx.coroutines.test)
            api(libs.socket.io.testkit)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

// The virtual network the harness stands on (VirtualIceNetwork, the NAT site, the impairment decorator, the TURN test server) is
// shared with the module tests as plain source: one physical copy, compiled into every module that uses it.
kotlin {
    compilerOptions {
        optIn.addAll(
            "com.ditchoom.io.InternalIoApi",
            "com.ditchoom.sansio.ExperimentalSansIoApi",
            "com.ditchoom.sansio.InternalSansIoApi",
            "com.ditchoom.webrtc.ice.InternalIceApi",
        )
    }
    sourceSets {
        commonMain {
            kotlin.srcDir(rootProject.file("test-support/datagram-sim"))
            kotlin.srcDir(rootProject.file("test-support/ice-net"))
        }
    }
}
