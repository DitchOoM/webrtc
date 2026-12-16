plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

// TRIAL (a8/datagram-trial): runs webrtc's sans-io cores over socket's DatagramLink. JVM only, because the
// socket snapshot (5.0.0-dgram-SNAPSHOT) was published to mavenLocal for the jvm target only.
repositories {
    mavenLocal()
    mavenCentral()
}

kotlin {
    jvmToolchain(21)
    jvm {
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
    compilerOptions {
        freeCompilerArgs.addAll("-opt-in=com.ditchoom.io.InternalIoApi", "-opt-in=com.ditchoom.sansio.ExperimentalSansIoApi")
    }
    sourceSets {
        jvmMain.dependencies {
            api(project(":webrtc-stun"))
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            api("com.ditchoom:io-jvm:5.0.0-dgram-SNAPSHOT")
            api("com.ditchoom:sans-io-jvm:5.0.0-dgram-SNAPSHOT")
            api("com.ditchoom:buffer-jvm:7.0.0-alpha06")
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}
