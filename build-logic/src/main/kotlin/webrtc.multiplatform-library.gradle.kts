@file:OptIn(ExperimentalWasmDsl::class, kotlinx.validation.ExperimentalBCVApi::class)

import com.ditchoom.webrtc.gradle.computeNextVersion
import org.gradle.api.publish.PublishingExtension
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.konan.target.HostManager

// ─────────────────────────────────────────────────────────────────────────────────────────────────
// The single convention every com.ditchoom:webrtc module applies:  plugins { id("webrtc.multiplatform-library") }
//
// It owns everything structural — the KMP target matrix, the JDK-21 toolchain, Android, ktlint, dokka,
// kover, binary-compatibility validation, Maven Central publishing, signing, and version derivation —
// so a module's own build.gradle.kts carries ONLY its dependencies. Structural facts are derived from
// the module name (artifactId, JS module name, Android namespace); prose (POM_NAME / POM_DESCRIPTION)
// comes from the module's gradle.properties. No copy-pasted publishing blocks.
// ─────────────────────────────────────────────────────────────────────────────────────────────────

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    // AGP 9's Kotlin-Multiplatform-native Android plugin: Android is a normal KMP target configured as
    // `kotlin { android { } }`, and it composes cleanly with the KMP plugin (no `android.newDsl`
    // opt-out, and no accessor-generation conflict inside this convention plugin).
    id("com.android.kotlin.multiplatform.library")
    id("org.jlleitschuh.gradle.ktlint")
    id("com.vanniktech.maven.publish")
    id("org.jetbrains.dokka")
    id("org.jetbrains.kotlinx.kover")
    id("org.jetbrains.kotlinx.binary-compatibility-validator")
    id("dev.detekt")
    // kotlinx-benchmark + allopen (JMH @State classes must be open). Benchmarks live in a shared
    // src/commonBenchmark/kotlin source set and run on demand; results tracked in PERFORMANCE.md.
    id("org.jetbrains.kotlin.plugin.allopen")
    id("org.jetbrains.kotlinx.benchmark")
    // KSP applied here (not via a module `alias`) so it shares the classloader with the Kotlin
    // Gradle plugin — a module-level alias against the included-build convention loads KGP twice.
    // Inert unless a module wires `kspCommonMainMetadata` deps + the generated srcDir (webrtc-stun).
    id("com.google.devtools.ksp")
    id("signing")
}

// detekt — the only static analyzer that sees the Native/JS/WASM actuals (CodeQL only traces JVM
// bytecode). Non-blocking, committed per-module baselines so only NEW findings surface. KMP sources
// live under src/<sourceSet>/kotlin, not detekt's default JVM layout, so point it at each src/*/kotlin.
detekt {
    buildUponDefaultConfig.set(true)
    baseline.set(layout.projectDirectory.file("config/detekt/baseline.xml"))
    parallel.set(true)
    ignoreFailures.set(true)
    val ktSourceRoots =
        layout.projectDirectory.dir("src").asFile
            .listFiles { f -> f.isDirectory }
            ?.map { layout.projectDirectory.dir("src/${it.name}/kotlin") }
            ?: emptyList()
    if (ktSourceRoots.isNotEmpty()) {
        source.setFrom(ktSourceRoots)
    }
}

group = "com.ditchoom"

val onGithub = System.getenv("GITHUB_REPOSITORY")?.isNotBlank() == true
if (version.toString() == "unspecified") {
    // Local builds get -SNAPSHOT; CI publishes release versions. -Pversion=x still wins (Gradle sets
    // `version` from it, so this guard is skipped).
    version = computeNextVersion(snapshot = !onGithub)
}

// Structural identity, derived — never restated per module.
val moduleArtifactId = name
val jsModuleName = "$name-kt"
val androidNamespace = "com.ditchoom." + name.replace('-', '.')

// Lock the published public ABI so additive minors are proven non-breaking by `apiCheck`. Validate
// the JVM dump only: it is host-independent and the common public surface is wholly contained in it,
// whereas klib validation diverges between partial-target dev hosts and CI runners.
//
// The klib dumps must be on before the beta. They are to be made and checked on macOS only: this build configures the Apple targets nowhere
// else, so a dump made on Linux replaces them instead of keeping them. What is missing is a socket release on a repository the Mac can
// resolve every target from, Linux included.
apiValidation {
    // What is marked is no part of what this library promises, so it is in no dump.
    nonPublicMarkers.addAll(listOf("Stun", "Sdp", "Dtls", "Ice", "Sctp").map { "com.ditchoom.webrtc.${it.lowercase()}.Internal${it}Api" })
    nonPublicMarkers.addAll(listOf("com.ditchoom.webrtc.InternalWebRtcApi", "com.ditchoom.webrtc.testsuite.InternalTestsuiteApi"))
    // Written by the codec generator, which cannot mark them. Their signatures name marked types, so using one takes the opt-in all the same.
    ignoredClasses.addAll(
        listOf("SctpCommonHeader", "Tsn", "VerificationTag", "ReConfigRequestSequenceNumber").map { "com.ditchoom.webrtc.sctp.${it}Codec" } +
            listOf("StunHeader", "StunMessageType", "TransactionId").map { "com.ditchoom.webrtc.stun.${it}Codec" },
    )
    klib {
        enabled = false
    }
}

// JMH @State classes must be open for subclassing by the generated benchmark harness.
allOpen {
    annotation("org.openjdk.jmh.annotations.State")
}

// The convention has no `libs` accessor (it is not part of the main build), so reach the shared
// catalog explicitly for the dependencies the generated source sets need.
private val sharedCatalog =
    extensions
        .getByType(org.gradle.api.artifacts.VersionCatalogsExtension::class.java)
        .named("libs")

val benchmarkRuntime = sharedCatalog.findLibrary("kotlinx-benchmark-runtime").get()

// The instrumentation runner named by `withDeviceTestBuilder` below has to be ON the device-test
// classpath, or the APK builds and the run fails at launch with "Unable to find instrumentation
// info" — a failure that reads as an emulator problem rather than a missing dependency.
val androidTestRunner = sharedCatalog.findLibrary("androidx-test-runner").get()

repositories {
    // A socket published to a local Maven folder (-PditchoomSocketRepository=<folder> with -PditchoomSocketVersion=<version>, see settings.gradle.kts); without one everything comes from Maven Central.
    providers.gradleProperty("ditchoomSocketRepository").orNull?.let { folder -> maven(url = uri(folder)) }
    google()
    mavenCentral()
}

val withLinuxTargets = providers.gradleProperty("webrtc.linux").orNull != "false"

// The markers of what the modules share and an application does not need. Every module of this library opts in to those it can see.
val internalMarkers =
    mapOf(
        "webrtc-stun" to listOf("webrtc-stun"),
        "webrtc-sdp" to listOf("webrtc-sdp"),
        "webrtc-dtls" to listOf("webrtc-dtls"),
        "webrtc-ice" to listOf("webrtc-stun", "webrtc-ice"),
        "webrtc-sctp" to listOf("webrtc-sctp"),
        "webrtc" to listOf("webrtc-stun", "webrtc-sdp", "webrtc-dtls", "webrtc-ice", "webrtc-sctp", "webrtc"),
        "webrtc-testsuite" to listOf("webrtc-stun", "webrtc-sdp", "webrtc-dtls", "webrtc-ice", "webrtc-sctp", "webrtc", "webrtc-testsuite"),
    ).mapValues { (_, modules) -> modules.map(::internalMarkerOf) }

fun internalMarkerOf(module: String): String =
    when (module) {
        "webrtc" -> "com.ditchoom.webrtc.InternalWebRtcApi"
        "webrtc-testsuite" -> "com.ditchoom.webrtc.testsuite.InternalTestsuiteApi"
        else -> module.removePrefix("webrtc-").let { "com.ditchoom.webrtc.$it.Internal${it.replaceFirstChar(Char::uppercase)}Api" }
    }

val karmaConfigDir = rootProject.layout.projectDirectory.dir("karma.config.d").asFile

kotlin {
    jvmToolchain(21)

    // Nothing becomes public by leaving a word out.
    explicitApi()

    compilerOptions {
        optIn.addAll(internalMarkers.getValue(project.name))
        optIn.add("com.ditchoom.sansio.EngineApi") // every layer here is a protocol on socket's machines
    }

    // Android as a first-class KMP target (new AGP KMP-library DSL). namespace / compileSdk / minSdk
    // are the only Android facts a library needs; the plugin publishes the release variant itself, so
    // there is no separate `android {}` block. commonTest also runs on the Android host JVM.
    android {
        namespace = androidNamespace
        compileSdk = 37 // socket 5 asks it of everybody who depends on it
        // 28, and every level below it is excluded by evidence rather than by preference. Two separate
        // floors stack here; 28 is the higher, but both are real and removing either one alone changes
        // nothing.
        //
        // RUNTIME floor — 24. Android 7.0 is where libcore became OpenJDK-derived (`core-oj`), and both
        // primitives this library is built on arrived with it:
        //   * `sun.misc.Unsafe.allocateMemory` — absent from ART's Unsafe until 24 (a dexdump of the
        //     API-21 class lists only the CAS / field-offset / park set; `copyMemory`, `addressSize`
        //     and `getByte(long)` are missing too). buffer's `BufferFactory.secure()` allocates
        //     through it for every key schedule, so DTLS could not generate a keypair at all.
        //   * `java.nio.channels.DatagramChannel.bind(SocketAddress)` — added in 24; before that only
        //     `channel.socket().bind(...)` exists. socket's `UdpSocket.bind` calls the former, so no
        //     UDP socket could be opened.
        // Both surfaced as `NoSuchMethodError` on the API-21 emulator leg — measured, not assumed.
        //
        // DEPENDENCY floor — 28, and this is the binding one. `buffer-crypto-android` has declared
        // `minSdkVersion="28"` in its published manifest since at least 6.22.0, and `webrtc-dtls`
        // takes it as `api`, so it is in every consumer's graph. An app below 28 fails the manifest
        // merge on it no matter what we declare. Note AGP does NOT propagate that into our own
        // modules: on the API-21 leg `:webrtc-dtls:connectedAndroidDeviceTest` ran rather than being
        // skipped, which is exactly how we shipped a floor our own dependency graph could not honour —
        // the merge error lands on the consumer, where our CI cannot see it.
        //
        // So this can only drop to 24 if buffer-crypto lowers its own floor, and below 24 only if the
        // two upstream defects above are fixed as well. Raise the leg in `android-emulator.yaml` in
        // lockstep with this.
        minSdk = 28
        // Robolectric resolves the Android framework through the merged manifest + resources, so the
        // host-test compilation has to package them; without this it fails at startup rather than
        // skipping. Set here rather than in one module's build file because this convention is the
        // single place structural Android facts are stated. The modules that never load Robolectric
        // pay only the resource-merge tasks, which are trivially incremental — measurably so: a full
        // `allTests` sweep across all seven host lanes is unchanged.
        withHostTest { isIncludeAndroidResources = true }
        // ── The instrumented (on-device/emulator) compilation ────────────────────────────────
        // An Android *host* test is a host-JVM test: it runs our bytecode on the developer's JDK, not
        // on ART, and `socketTest` excludes Android for exactly that reason. So until this existed,
        // NOTHING in this repo had ever executed on an Android runtime — the pooled buffer hot paths
        // least of all, which is the part with a documented ART-specific hazard (buffer's
        // ANDROID_ART_ALLOCATOR.md: `allocateDirect` counts against the Large Object Space and
        // fragments there in a way no other target reproduces).
        //
        // `sourceSetTreeName = "test"` is the load-bearing line: it grafts the device-test compilation
        // onto the **commonTest** tree, so the whole common suite runs on the emulator rather than only
        // whatever lives in `androidDeviceTest/`. Without it this lane would compile an empty APK and
        // pass, which is the failure mode the tvOS lane taught us to design against — a suite that
        // silently ran zero tests is indistinguishable from one that passed.
        withDeviceTestBuilder { sourceSetTreeName = "test" }
            .configure { instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    }
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        // Benchmark compilation associated with main so benchmarks see the module's classes.
        compilations.create("benchmark") {
            associateWith(this@jvm.compilations.getByName("main"))
        }
    }
    js {
        outputModuleName.set(jsModuleName)
        browser {
            testTask {
                useKarma {
                    useChromeHeadless()
                    useConfigDirectory(karmaConfigDir)
                }
            }
        }
        // Sweeps of thousands of handshakes take seconds; mocha's own limit is two of them for each test (karma.config.d says it for browsers).
        nodejs { testTask { useMocha { timeout = "60s" } } }
    }
    wasmJs {
        browser {
            testTask {
                useKarma {
                    useChromeHeadless()
                    useConfigDirectory(karmaConfigDir)
                }
            }
        }
        nodejs { testTask { useMocha { timeout = "60s" } } }
    }
    // Apple targets register on macOS hosts only (compile-faithful locally, runtime-validated on the
    // macOS runner). Linux K/N always registers — the server-side lane and a downstream consumer.
    // Each is one that buffer-crypto and socket have as well, or a module would not resolve. None of them is for an Intel Mac or its simulators.
    if (HostManager.hostIsMac) {
        macosArm64()
        iosArm64()
        iosSimulatorArm64()
        watchosSimulatorArm64()
        tvosArm64()
        tvosSimulatorArm64()
    }
    // -Pwebrtc.linux=false leaves the Linux targets out. A socket that was published to a local Maven folder has root
    // metadata with the targets of that host only; a build that resolves Linux variants it does not list fails.
    if (withLinuxTargets) {
        linuxX64 {
            compilations.create("benchmark") {
                associateWith(this@linuxX64.compilations.getByName("main"))
            }
        }
        linuxArm64()
    }

    applyDefaultHierarchyTemplate()

    sourceSets {
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        // Created by `withDeviceTestBuilder` above. Named rather than `getting` because the set only
        // exists once that builder has run, and `named` defers the lookup until it has.
        named("androidDeviceTest") {
            dependencies { implementation(androidTestRunner) }
        }
        // Shared benchmark sources compiled into both the JVM and Linux-K/N benchmark compilations.
        val jvmBenchmark by getting {
            kotlin.srcDir("src/commonBenchmark/kotlin")
            dependencies {
                implementation(benchmarkRuntime)
            }
        }
        if (withLinuxTargets) {
            val linuxX64Benchmark by getting {
                kotlin.srcDir("src/commonBenchmark/kotlin")
                dependencies {
                    implementation(benchmarkRuntime)
                }
            }
        }
    }
}

// Benchmark targets + run profiles (the buffer pattern): `main` for real numbers, `quick` for a fast
// validation pass. Invoke on demand, e.g. `./gradlew :webrtc-stun:jvmBenchmarkBenchmark`.
benchmark {
    targets {
        register("jvmBenchmark")
        if (withLinuxTargets) register("linuxX64Benchmark")
    }
    configurations {
        named("main") {
            warmups = 3
            iterations = 5
            iterationTime = 1000
            iterationTimeUnit = "ms"
        }
        register("quick") {
            warmups = 1
            iterations = 2
            iterationTime = 500
            iterationTimeUnit = "ms"
        }
    }
}

ktlint {
    verbose.set(true)
    outputToConsole.set(true)
    android.set(true)
    filter {
        // KSP writes generated codecs into build/generated/ksp/** and that dir is added as a
        // commonMain srcDir (webrtc-stun). The Ant glob alone doesn't match the absolute build path
        // ktlint sees, so also exclude by path predicate (the buffer-codec-test convention).
        exclude("**/generated/**")
        exclude { it.file.path.contains("/generated/") || it.file.path.contains("/build/") }
    }
}

// kotlinx-benchmark generates JMH sources into build/benchmarks/** and registers them as source sets;
// ktlint auto-creates a check task over that generated set, which (a) we never want to lint and
// (b) trips Gradle 9's implicit-dependency validation (consumes the *Generate task's output without a
// declared dependency). Disable ktlint on every benchmark source set — benchmark code is non-production.
tasks.matching { it.name.contains("Benchmark") && it.name.lowercase().contains("ktlint") }
    .configureEach { enabled = false }

// ── Publishing / signing (POM prose from module gradle.properties; shared fields from root) ──
// NB: use findProperty (not providers.gradleProperty) for the per-module fields — the provider API
// deliberately ignores *subproject* gradle.properties, so POM_NAME/POM_DESCRIPTION (which live in each
// module's gradle.properties) are only visible via findProperty. Central rejects a POM with no
// <description>, so an empty value here would fail publishing (it did, on the first draft run).
val pomName = (findProperty("POM_NAME") as String?)?.takeIf { it.isNotBlank() } ?: moduleArtifactId
val pomDescription = (findProperty("POM_DESCRIPTION") as String?)?.takeIf { it.isNotBlank() }
    ?: error("POM_DESCRIPTION missing for :$name — add it to $name/gradle.properties (Central requires a POM description)")
val publishedGroupId = providers.gradleProperty("publishedGroupId").get()
val siteUrl = providers.gradleProperty("siteUrl").get()
val gitUrl = providers.gradleProperty("gitUrl").get()
val licenseName = providers.gradleProperty("licenseName").get()
val licenseUrl = providers.gradleProperty("licenseUrl").get()
val developerOrg = providers.gradleProperty("developerOrg").get()
val developerName = providers.gradleProperty("developerName").get()
val developerEmail = providers.gradleProperty("developerEmail").get()
val developerId = providers.gradleProperty("developerId").get()

// Sign + publish to Central only on the main branch of CI with the key present; local and PR builds
// publish unsigned to mavenLocal.
val signingKey = findProperty("signingInMemoryKey")
val signingPassword = findProperty("signingInMemoryKeyPassword")
val isMainBranchGithub = System.getenv("GITHUB_REF") == "refs/heads/main"
val shouldSignAndPublish = isMainBranchGithub && signingKey is String && signingPassword is String

if (shouldSignAndPublish) {
    signing {
        useInMemoryPgpKeys(signingKey as String, signingPassword as String)
        sign(extensions.getByType(PublishingExtension::class.java).publications)
    }
}

mavenPublishing {
    if (shouldSignAndPublish) {
        publishToMavenCentral()
        signAllPublications()
    }
    coordinates(publishedGroupId, moduleArtifactId, version.toString())
    pom {
        name.set(pomName)
        description.set(pomDescription)
        url.set(siteUrl)
        licenses {
            license {
                name.set(licenseName)
                url.set(licenseUrl)
            }
        }
        developers {
            developer {
                id.set(developerId)
                name.set(developerName)
                email.set(developerEmail)
            }
        }
        organization {
            name.set(developerOrg)
        }
        scm {
            connection.set(gitUrl)
            developerConnection.set(gitUrl)
            url.set(siteUrl)
        }
    }
}

// Codecs are generated once, for the common metadata compilation. The KSP tasks of the single targets have no processor; from
// 2.3.13 on they run all the same and read generated sources (codecs, benchmarks) that other tasks write.
tasks
    .matching { it.name.startsWith("ksp") && it.name != "kspCommonMainKotlinMetadata" }
    .configureEach { enabled = false }
