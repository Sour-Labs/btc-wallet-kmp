import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.vanniktech.mavenPublish)
    alias(libs.plugins.kotlinx.serialization)
}

group = "io.sourlabs.btc"
version = "0.7.1"

kotlin {
    @OptIn(ExperimentalAbiValidation::class)
    abiValidation {
        enabled = true
        // JVM dump only. The whole public API is in commonMain, so it lists every
        // declaration, but JVM signatures leave out nullability and type arguments.
        // The klib dump has them, and needs the Kotlin/Native toolchain.
        klib {
            enabled = false
        }
        // The secret scan (gitleaks) takes the dump's lines for these two classes for
        // API keys. They stay public, but the check does not see a change to them.
        filters {
            excluded {
                byNames.add("io.sourlabs.btc.wallet.api.PsbtException.KeyOriginMismatch")
                byNames.add("io.sourlabs.btc.wallet.api.PsbtException.MissingKeyOrigin")
            }
        }
    }

    jvm()
    androidLibrary {
        namespace = "io.sourlabs.btc.wallet.library"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()

        withHostTestBuilder {}.configure {}
        withDeviceTestBuilder {
            sourceSetTreeName = "test"
        }

        compilations.configureEach {
            compileTaskProvider.configure {
                compilerOptions {
                    jvmTarget.set(JvmTarget.JVM_11)
                }
            }
        }
    }
    iosX64()
    iosArm64()
    iosSimulatorArm64()
    linuxX64()
    linuxArm64()

    sourceSets {
        commonMain.dependencies {
            api(libs.acinq.bitcoin.kmp)
            api(libs.touchlab.kermit)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.client.auth)
            implementation(libs.ktor.serialization.kotlinx.json)
            implementation(libs.acinq.secp256k1.kmp)
        }

        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }

        jvmMain.dependencies {
            implementation(libs.ktor.client.okhttp)
            implementation(libs.acinq.secp256k1.jni.jvm)
        }

        jvmTest.dependencies {
            implementation(libs.acinq.secp256k1.jni.jvm)
        }

        androidMain.dependencies {
            implementation(libs.ktor.client.okhttp)
            implementation(libs.acinq.secp256k1.jni.android)
        }

        // Android host tests run on the JVM, so they need the JVM JNI library
        val androidHostTest by getting {
            dependencies {
                implementation(libs.acinq.secp256k1.jni.jvm)
            }
        }

        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }

        linuxMain.dependencies {
            implementation(libs.ktor.client.cio)
        }
    }
}

// EntropySourceTest reads the key-generation sources off disk, which Gradle
// cannot infer from the classpath. Without declaring them, a change to a
// platform SecureRandom actual leaves jvmTest UP-TO-DATE and the guard never
// runs, which is the one failure mode a guard must not have.
tasks.named<Test>("jvmTest") {
    inputs.files(
        fileTree("src") { include("*Main/kotlin/io/sourlabs/btc/wallet/keys/**/*.kt") }
    )
        .withPropertyName("keyGenerationSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

mavenPublishing {
    publishToMavenCentral()

    // Gated on signing credentials so forks and contributors can run
    // `publishToMavenLocal` without configuring GPG. The maintainer-only
    // Maven Central publish path requires `signing.keyId` /
    // `signing.password` / `signing.secretKey` (or `ORG_GRADLE_PROJECT_*`
    // env vars); when those are present the artifacts are signed.
    if (project.hasProperty("signing.keyId") ||
        System.getenv("ORG_GRADLE_PROJECT_signingInMemoryKey") != null ||
        System.getenv("ORG_GRADLE_PROJECT_signingKeyId") != null
    ) {
        signAllPublications()
    }

    coordinates(group.toString(), "library", version.toString())

    pom {
        name = "Bitcoin Wallet KMP Library"
        description = "Multiplatform library to manage a Bitcoin wallet."
        inceptionYear = "2026"
        url = "https://github.com/Sour-Labs/btc-wallet-kmp"
        licenses {
            license {
                name = "Apache License v2.0"
                url = "https://www.apache.org/licenses/LICENSE-2.0"
            }
        }
        issueManagement {
            system.set("Github")
            url.set("https://github.com/Sour-Labs/btc-wallet-kmp/issues")
        }
        developers {
            developer {
                name = "Sour Labs"
                email.set("hello@sourlabs.io")
            }
        }
        scm {
            url = "https://github.com/Sour-Labs/btc-wallet-kmp"
            connection = "https://github.com/Sour-Labs/btc-wallet-kmp.git"
        }
    }
}
