import kotlinx.validation.KotlinApiBuildTask
import kotlinx.validation.KotlinApiCompareTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    // AGP 9 has Kotlin built in: never apply org.jetbrains.kotlin.android.
    id("com.android.library")
    // Publishing: vanniktech maven-publish + Dokka. vanniktech creates
    // the release-variant publication (named `maven`) internally, with
    // sources + Javadoc (Dokka) jars; no singleVariant block and no
    // hand-declared MavenPublication needed. Coordinates and POM live
    // in library/build.gradle.kts.
    id("com.vanniktech.maven.publish")
    id("org.jetbrains.dokka")
    // BCV, applied so the `apiValidation` extension exists (the task
    // types below read its nonPublicMarkers from it). BCV's own
    // apiDump/apiCheck registration never fires under AGP 9: it
    // listens for `kotlin-android`, which AGP 9 blocks (BCV#312, still
    // open in 0.18.2). The tasks below are hand-rolled replacements,
    // named exactly what upstream would register.
    id("org.jetbrains.kotlinx.binary-compatibility-validator")
}

android {
    compileSdk = 37
    // Compose 1.13.1 needs 37.1+; compileSdk is an Int in AGP 9, the
    // minor version is a separate property and is NOT auto-picked.
    compileSdkMinor = 2

    defaultConfig {
        // NOTE: no targetSdk — a library defaultConfig has no
        // targetSdk under AGP 9.5.3. targetSdk 37 applies to the
        // sample app only.
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
            // The whole OpenTelemetry Kotlin SDK is @ExperimentalApi.
            // spectro-kotlin opts in module-wide so its public API
            // never exposes an OTel type (and never forces the opt-in
            // on consumers); the opt-in lives here, not per file.
            optIn.add("io.opentelemetry.kotlin.ExperimentalApi")
            // SPIKE: emit Kotlin 2.4 metadata so Hilt 2.61 (metadata
            // cap 2.4.0) consumers can read spectro classes, while
            // still compiling with the Kotlin 2.5.0 compiler.
            freeCompilerArgs.add("-Xmetadata-version=2.4.0")
        }
        // Strict explicit API mode: every public declaration needs
        // an explicit visibility modifier and return type. This is
        // the first binary-compatibility gate; the second is the
        // BCV apiCheck wired below, which fails the build on any
        // public ABI change not reflected in library/api/library.api.
        explicitApi()
    }

    lint {
        warningsAsErrors = true
        // Version-nag checks: versions are pinned deliberately, and
        // Dependabot already reports newer ones.
        disable += "GradleDependency"
    }
}

// ---- Binary-compatibility-validator, manual wiring (BCV#312 / AGP 9) ----
// Pattern from https://nivelais.com/articles/frak/native-sdk-abi-freeze-kotlin/
// (okhttp / elastic/apm-agent-android did the same): drive BCV's own task
// types from the AGP release compile tasks. Proven on this exact stack
// (Gradle 9.9.3, AGP 9.5.3, BCV 0.18.2, KGP 2.5.0, JDK 17) by the probe
// in /tmp/bcv-probe on the dev VM: apiDump writes the .api file, a
// deliberate API break fails apiCheck with a clear diff, and a missing
// .api file fails apiCheck closed (never vacuously green).
//
// Rules:
// - NEVER run apiDump and apiCheck in one Gradle invocation: apiCheck
//   reads the committed file with no declared dependency on apiDump,
//   so the two are unordered in a single invocation.
// - If a future BCV/KGP release fixes #312, register("apiCheck") will
//   collide with upstream's own apiCheck ("a task with that name
//   already exists"). That build failure is the signal to delete this
//   hand-rolled block.
val apiFile = layout.projectDirectory.file("api/${project.name}.api")

val apiBuild = tasks.register<KotlinApiBuildTask>("apiBuild") {
    description = "Extracts the public ABI of the release variant."
    // These `tasks.named` calls must stay inside this configuration
    // action: it runs at task realisation, after AGP created the
    // compile tasks, and `named` fails eagerly otherwise.
    inputClassesDirs.from(tasks.named("compileReleaseKotlin").map { it.outputs.files })
    inputClassesDirs.from(tasks.named("compileReleaseJavaWithJavac").map { it.outputs.files })
    outputApiFile.set(layout.buildDirectory.file("bcv/${project.name}.api"))
    // `nonPublicMarkers` / `runtimeClasspath` are unset on purpose:
    // BCV reads the former from the root `apiValidation` extension,
    // and the worker's classloader falls back to build-logic's.
}

val apiCheck = tasks.register<KotlinApiCompareTask>("apiCheck") {
    group = "verification"
    description = "Fails if the public ABI differs from the committed api/*.api dump."
    projectApiFile.set(apiFile)
    generatedApiFile.set(apiBuild.flatMap { it.outputApiFile })
}

// `apiDump` is a plain copy task whose output `apiCheck` reads with no
// declared dependency, so the two must never run in a single Gradle
// invocation.
tasks.register<Copy>("apiDump") {
    group = "verification"
    description = "Dumps the public ABI to the committed api/*.api file."
    from(apiBuild)
    into(layout.projectDirectory.dir("api"))
}

tasks.named("check") { dependsOn(apiCheck) }

// Dependabot flags the same transitive build-tooling deps on the
// androidLintTool classpath, where AGP's lint tooling resolves them at
// old versions. Force the patched versions; lint never ships in the AAR.
configurations.named("androidLintTool") {
    resolutionStrategy {
        force(
            "com.google.guava:guava:33.7.2-jre",
            "org.bouncycastle:bcprov-jdk18on:1.85",
            "org.bouncycastle:bcpkix-jdk18on:1.85",
            "org.bitbucket.b_c:jose4j:0.9.6",
            "org.jdom:jdom2:2.0.6.1",
            "org.apache.commons:commons-lang3:3.18.0",
            "org.apache.httpcomponents:httpclient:4.5.14",
        )
    }
}

// Dokka's HTML generator runtime resolves jackson at the version Dokka
// was built against; force the patched line (the weekly Audit
// workflow flags the old one). Build tooling only -- nothing here
// ships in the AAR. Keep in step with buildtool-jackson in the
// version catalog.
configurations.configureEach {
    resolutionStrategy {
        force(
            "com.fasterxml.jackson.core:jackson-core:2.22.3",
            "com.fasterxml.jackson.core:jackson-databind:2.22.3",
            "com.fasterxml.jackson.dataformat:jackson-dataformat-xml:2.22.3",
            "com.fasterxml.jackson.module:jackson-module-kotlin:2.22.3",
            "com.fasterxml.jackson:jackson-bom:2.22.3",
        )
    }
}
