pluginManagement {
    repositories {
        google()
        gradlePluginPortal()
        mavenCentral()
    }
}

// The `webrtc.*` convention plugins (KMP targets, publishing, versioning) live in build-logic and
// are shared with the main build here — one place for all module build logic, no copy-paste.
includeBuild("build-logic")

rootProject.name = "webrtc"

// The DitchOoM siblings can be pointed at a locally published build without editing the catalog, e.g.
// `-PditchoomSocketVersion=5.0.0-alpha21-next2 -PditchoomSocketRepository=/path/to/folder`. A release sets neither.
dependencyResolutionManagement {
    versionCatalogs {
        create("libs") {
            for ((alias, property) in listOf("socket" to "ditchoomSocketVersion", "buffer" to "ditchoomBufferVersion")) {
                val override = providers.gradleProperty(property)
                if (override.isPresent) version(alias, override.get())
            }
        }
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
    id("com.gradle.develocity") version ("4.4.2")
}
develocity {
    buildScan {
        publishing.onlyIf { System.getenv("CI") != null }
        uploadInBackground.set(System.getenv("CI") != null)
        termsOfUseUrl.set("https://gradle.com/help/legal-terms-of-use")
        termsOfUseAgree.set("yes")
    }
}

// ── Module tree (ARCHITECTURE §3) ──
// Pure common-Kotlin codecs + sans-io cores; each layer depends only downward. Platform code exists in
// exactly two places: the UDP/mDNS actuals in webrtc-ice, and the network-monitor halves beside them.
include(":webrtc")            // PeerConnection + JSEP + DataChannel — the consumer API
include(":webrtc-sdp")        // SDP parse/serialize — hand-written text codec, no I/O
include(":webrtc-stun")       // STUN/TURN wire codec + sans-io transactions
include(":webrtc-ice")        // ICE agent (RFC 8445 + trickle) — sans-io core + gathering seams
include(":webrtc-dtls")       // DTLS 1.2/1.3 + SRTP exporter — pure Kotlin
include(":webrtc-sctp")       // SCTP subset over DTLS + DCEP — pure Kotlin, sans-io
include(":webrtc-testsuite")  // published consumer harness: vnet, timeline engine, control plane

// L2/L3 interop harness endpoint — a NON-published executable, not a library. It composes the real
// stack (:webrtc NativePeerConnection + PureKotlinDtls) over real UDP (socket-udp) and is driven as a
// container endpoint against coturn + real NAT kernels. Deliberately does NOT apply the
// webrtc.multiplatform-library convention (no publish/apiCheck/apple/js). See test-harness/README.md.
include(":webrtc-harness-endpoint")

// Programs written against the public API only, which the README quotes. NON-published.
include(":webrtc-samples")

// Gradle's `latest.release` picks the highest version whose status is "release", and Maven Central has no notion of a
// prerelease, so the status in the published Gradle Module Metadata is what keeps an alpha from being anyone's default.
// Gradle writes "release" for every non-SNAPSHOT Maven publication and ignores `project.status` (gradle/gradle#12600), so a
// prerelease's metadata is rewritten to "milestone" right after it is generated, before signing. A plain x.y.z is untouched.
gradle.afterProject {
    if (Regex("""-(alpha|beta|rc)""", RegexOption.IGNORE_CASE).containsMatchIn(version.toString())) {
        tasks.withType(org.gradle.api.publish.tasks.GenerateModuleMetadata::class.java).configureEach {
            doLast {
                val metadata = outputFile.get().asFile
                val rewritten = metadata.readText().replace("\"org.gradle.status\": \"release\"", "\"org.gradle.status\": \"milestone\"")
                check(rewritten != metadata.readText()) { "no release status to rewrite in $metadata" }
                metadata.writeText(rewritten)
            }
        }
    }
}
