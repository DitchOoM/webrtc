plugins {
    // The convention applies KSP (shared classloader with KGP); this module supplies the
    // buffer-codec processor + generated srcDir wiring below to generate its @ProtocolMessage codecs.
    id("webrtc.multiplatform-library")
}

// Only this module's dependencies live here — targets, publishing, versioning, lint, and ABI
// validation all come from the webrtc.multiplatform-library convention (build-logic/).
kotlin {
    sourceSets {
        commonMain.dependencies {
            // Pure-Kotlin sans-io SCTP subset (ARCHITECTURE §3, §5.1): the chunk/DCEP wire codec is
            // commonMain-only, zero platform code, zero I/O — it runs everywhere including browsers,
            // exactly as webrtc-stun/webrtc-sdp do. Chunk values are zero-copy slice views over the
            // datagram (ARCHITECTURE §6), never extracted to arrays. The SCTP CRC32c checksum is self-contained
            // (Crc32c.kt) — a managed-ReadBuffer table (no primitive array, directive #1), so no
            // buffer-crypto dependency.
            api(libs.buffer)
            api(libs.buffer.pool)
            api(libs.socket.io)
            api(libs.socket.sans.io)
            api(libs.buffer.codec)
            // The W5 association layer above the codec floor: the sans-io SctpAssociation FSM is pure
            // (no coroutines/clock/RNG inside), but the DataChannel it drives IS a buffer-flow
            // StreamMux<ReadBuffer> (DESIGN §7 — the public consumer contract), and the SCTP driver runs
            // the association over an injected DatagramChannel transport (the DTLS-shaped seam) on an
            // injected CoroutineScope + clock. So buffer-flow (StreamMux/Connection/DatagramChannel) and
            // coroutines-core (the seamed driver loop, exactly as webrtc-ice's gathering drivers) enter
            // commonMain here. The transport seam is DatagramChannel-shaped so real DTLS (W4) slots in as
            // a swap, not a rewrite.
            api(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            // runTest virtual time drives the whole association end-to-end (handshake, retransmit,
            // shutdown) at zero wall-clock on every platform. kotlin("test") comes from the convention;
            // coroutines-test is per-module.
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies { implementation(libs.lincheck) }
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

// ── KSP (buffer-codec schema generation) ──
// KSP2 multiplatform shape: run the processor once on the common metadata compilation. Per-target
// runs would scatter generated sources across jvmMain/jsMain/… and break commonMain/commonTest
// references to the generated codecs. Mirrors webrtc-stun's wiring.
dependencies {
    add("kspCommonMainMetadata", libs.buffer.codec.processor)
    add("kspCommonMainMetadata", libs.buffer.codec)
}

kotlin.sourceSets.named("commonMain") {
    kotlin.srcDir("build/generated/ksp/metadata/commonMain/kotlin")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
    if (name != "kspCommonMainKotlinMetadata") {
        dependsOn("kspCommonMainKotlinMetadata")
    }
}

// commonMain pulls in the KSP-generated srcDir above; the convention's ktlint filter excludes
// generated code, but Gradle still sees the ktlint task reading a directory written by
// kspCommonMainKotlinMetadata and flags an implicit dependency. Declare it explicitly.
tasks
    .matching {
        it.name == "runKtlintCheckOverCommonMainSourceSet" ||
            it.name == "runKtlintFormatOverCommonMainSourceSet"
    }.configureEach {
        dependsOn("kspCommonMainKotlinMetadata")
    }

// Publishing tasks (`sourcesJar`, per-target `<target>SourcesJar`, the Dokka-backed `javadocJar`)
// package commonMain sources, which now include the KSP-generated srcDir — so they read
// kspCommonMainKotlinMetadata's output and Gradle reports the same implicit-dependency validation
// error at publish time (build/test/apiCheck don't hit it, only `publishToMavenLocal` does). Match by
// name — the KMP source Jars are the base Jar type that `withType<Jar>` misses. (Mirrors webrtc-stun.)
tasks
    .matching {
        it.name == "sourcesJar" ||
            it.name.endsWith("SourcesJar") ||
            it.name == "javadocJar" ||
            it.name.endsWith("JavadocJar")
    }.configureEach {
        dependsOn("kspCommonMainKotlinMetadata")
    }

// ── Coverage-guided fuzzing (Jazzer) — T0′ (ARCHITECTURE §7) ──
// `sctpCodecFuzz` drives SctpCodecFuzzer (src/jvmTest) — the pure-Kotlin SCTP packet + DCEP decoders —
// under Jazzer/libFuzzer. Because the parser is JVM bytecode (not opaque native), Jazzer gets REAL
// edge coverage of the common-header decode, the chunk TLV walk, the parameter/error-cause sub-TLV
// walks, the in-place CRC32c, and the DCEP field parse (ARCHITECTURE §7 T0′). Jazzer is runtime-only: the
// target uses the `byte[]` entry point, so nothing in jvmTest compiles against Jazzer — the driver
// comes from the dedicated `jazzer` configuration. The committed seed corpus (fuzz/corpus/sctp-codec)
// starts every run warm. Time-box with -PsctpFuzzSeconds=<n>.
val sctpJazzer =
    configurations.create("jazzer") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }
dependencies { add("jazzer", libs.jazzer) }

val sctpFuzzCorpusDir = projectDir.resolve("fuzz/corpus/sctp-codec")
val sctpFuzzWorkDir = layout.buildDirectory.dir("fuzz/sctp-codec")

tasks.register<JavaExec>("sctpCodecFuzz") {
    group = "verification"
    description = "Coverage-guided Jazzer fuzzing of the SCTP + DCEP decoders (SctpCodecFuzzer). " +
        "Configure runtime with -PsctpFuzzSeconds=<n> (default 60)."
    dependsOn("jvmTestClasses")

    // Classpath from the jvm test compilation (main+test output + runtime deps) WITHOUT referencing
    // the jvmTest *task*, so launching the fuzzer doesn't first run the whole suite.
    val jvmTestCompilation = kotlin.jvm().compilations["test"]
    classpath =
        files(
            jvmTestCompilation.output.allOutputs,
            jvmTestCompilation.runtimeDependencyFiles,
        ) + sctpJazzer

    mainClass.set("com.code_intelligence.jazzer.Jazzer")

    val maxSeconds = providers.gradleProperty("sctpFuzzSeconds").orElse("60")
    val corpusDir = sctpFuzzCorpusDir
    val workDir = sctpFuzzWorkDir

    doFirst {
        corpusDir.mkdirs()
        workDir
            .get()
            .asFile
            .resolve("corpus")
            .mkdirs()
    }

    // libFuzzer writes crash-*/oom-*/timeout-* repros to artifact_prefix and new interesting inputs
    // only to the FIRST positional corpus dir — a gitignored build/ dir, so the committed seed corpus
    // (passed second) stays pristine across local runs.
    argumentProviders.add {
        val work = workDir.get().asFile
        listOf(
            "--target_class=com.ditchoom.webrtc.sctp.fuzz.SctpCodecFuzzer",
            "--instrumentation_includes=com.ditchoom.webrtc.sctp.**",
            "-print_final_stats=1",
            "-artifact_prefix=${work.absolutePath}/",
            "-max_total_time=${maxSeconds.get()}",
            work.resolve("corpus").absolutePath,
            corpusDir.absolutePath,
        )
    }
}

// KSP 2.3.13 checks that the per-target ksp tasks name the metadata run whose output they read.
tasks
    .matching { it.name.startsWith("ksp") && it.name != "kspCommonMainKotlinMetadata" }
    .configureEach { dependsOn("kspCommonMainKotlinMetadata") }

// Datagram machines (socket's `DatagramMachine`) are written against socket's seam types, which are opt-in until beta, and tested
// on socket's virtual network with the shared driver in test-support/datagram-sim.
kotlin {
    compilerOptions {
        optIn.addAll("com.ditchoom.io.InternalIoApi", "com.ditchoom.sansio.ExperimentalSansIoApi", "com.ditchoom.sansio.InternalSansIoApi")
    }
    sourceSets {
        commonTest {
            kotlin.srcDir(rootProject.file("test-support/datagram-sim"))
            dependencies {
                implementation(libs.socket.io.testkit)
                implementation(project(":webrtc-dtls")) // the SCTP-over-DTLS stack test; dtls does not depend on sctp
            }
        }
    }
}
