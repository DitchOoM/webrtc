// The convention of `:webrtc-samples`: programs against the public API, compiled for the kinds of platform that differ in it. Not a library, so
// nothing of `webrtc.multiplatform-library` but its lint. The plugins come from here for the reason given in `webrtc.native-executable`.

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jlleitschuh.gradle.ktlint")
}

repositories {
    // A socket published to a local Maven folder (-PditchoomSocketRepository=<folder> with -PditchoomSocketVersion=<version>, see settings.gradle.kts); without one everything comes from Maven Central.
    providers.gradleProperty("ditchoomSocketRepository").orNull?.let { folder -> maven(url = uri(folder)) }
    google()
    mavenCentral()
}

kotlin {
    jvmToolchain(21)
}
