// Transitive build-tooling dependencies, pinned to patched versions.
// Same pins as the root build.gradle.kts buildscript block — a
// subproject's buildscript classpath does NOT inherit the root
// script's, so each script that applies plugins needs its own copy.
// AGP, the Kotlin plugin and friends pull old versions of these
// libraries onto the script classpath, and Dependabot flags them.
// None of these ships in the AAR. Keep in step with the root block.
buildscript {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    dependencies {
        classpath(libs.buildtool.guava)
        classpath(libs.buildtool.bcprov)
        classpath(libs.buildtool.bcpkix)
        classpath(libs.buildtool.jose4j)
        classpath(libs.buildtool.jdom2)
        classpath(libs.buildtool.commons.lang3)
        classpath(libs.buildtool.httpclient)
    }
}

plugins {
    // The library convention plugin applies com.android.library,
    // vanniktech maven-publish, Dokka and BCV (see
    // build-logic/convention/src/main/kotlin/auricvex.android.library.gradle.kts).
    id("auricvex.android.library")
    alias(libs.plugins.detekt)
    alias(libs.plugins.ktlint)
}

android {
    namespace = "tech.auricvex.spectro"

    lint {
        // lifecycle-runtime 2.9.3 ships a lint.jar built against a
        // newer lint API (KtLightModifierList#getKotlinOrigin), so
        // its checks are skipped with ObsoleteLintCustomCheck.
        // Nothing in our code is wrong — baseline it so that new
        // issues still fail the build.
        baseline = file("lint-baseline.xml")
    }
}

// Publishing: vanniktech gradle-maven-publish 0.37.0 + Dokka 2.3.0.
// vanniktech creates the release-variant publication (named `maven`)
// internally — AAR + sources jar + Javadoc jar (real Dokka HTML) +
// POM + .module — so there is no singleVariant block, no
// afterEvaluate and no hand-declared MavenPublication here. The
// hand-rolled pattern (maven-publish + singleVariant("release") +
// afterEvaluate publication, as in android-uniffi-template) is the
// documented fallback if vanniktech ever fights a future AGP.
// Coordinates mirror the template identity: groupId is the publishing
// namespace, artifactId the kebab-case name (both renamed by
// scripts/rename.sh), version the release version below — move them
// together.
mavenPublishing {
    coordinates("tech.auricvex.spectro", "spectro-kotlin", "0.2.1-spike")
    pom {
        name = "Spectro Kotlin"
        description = "Modern, modular observability helpers for Kotlin/Android — traces, " +
            "metrics, and logs via OTLP, behind one-call initialization."
        inceptionYear = "2026"
        url = "https://github.com/auricvex/spectro-kotlin"
        licenses {
            license {
                name = "The Apache License, Version 2.0"
                url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                distribution = "repo"
            }
            license {
                name = "The MIT License"
                url = "https://opensource.org/licenses/MIT"
                distribution = "repo"
            }
        }
        developers {
            developer {
                id = "auricvex"
                name = "Ade M Ramdani"
                url = "https://github.com/auricvex"
            }
        }
        scm {
            url = "https://github.com/auricvex/spectro-kotlin"
            connection = "scm:git:git://github.com/auricvex/spectro-kotlin.git"
            developerConnection = "scm:git:ssh://git@github.com/auricvex/spectro-kotlin.git"
        }
    }
    // Maven Central (manual release): publishToMavenCentral() uploads a
    // deployment that sits in the Central Portal until it is published
    // there by hand -- it never auto-releases. Automatic release is
    // deliberately NOT enabled: every release needs Ade's go-ahead in
    // the Portal after the deployment validates.
    // Credentials come from Gradle properties / env, never from the
    // repo: mavenCentralUsername + mavenCentralPassword are the Central
    // Portal user token (not the login password), signingInMemoryKey (+
    // signingInMemoryKeyId, signingInMemoryKeyPassword) is the GPG
    // private key. See RELEASING.md. Signing only when a key is
    // present, so local publishToMavenLocal works unsigned.
    publishToMavenCentral()
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }
}

dependencies {
    // OpenTelemetry Kotlin SDK 0.11.0, pinned exactly. No OTel type
    // leaks into spectro-kotlin's public API (everything public is a
    // spectro type), so these are implementation scope — but they are
    // runtime dependencies of the AAR and land in the published POM.
    implementation(libs.otel.kotlin.api)
    implementation(libs.otel.kotlin.implementation)
    implementation(libs.otel.kotlin.exporters.otlp)
    implementation(libs.otel.kotlin.exporters.core)
    implementation(libs.otel.kotlin.exporters.inmemory)
    // B3 propagation is opt-in (Propagation.B3): the artifact is
    // present so the propagator can be built when asked for.
    implementation(libs.otel.kotlin.propagator.b3)
    // OkHttp is api scope: SpectroOkHttpInterceptor is public API and
    // consumers add it to their own OkHttpClient.
    api(libs.okhttp)
    // Coroutines: the SDK is suspend-based (forceFlush/shutdown) and
    // runs its batch processors on Dispatchers.IO. The OTel Kotlin
    // modules keep coroutines implementation-scoped, so spectro
    // declares it directly. Not in the public API.
    implementation(libs.kotlinx.coroutines.core)
    // ProcessLifecycleOwner for autoFlushOnBackground(); also
    // implementation scope — no lifecycle type is public API.
    implementation(libs.androidx.lifecycle.process)
    // JUnit 5 (Jupiter) for the JVM unit tests.
    testImplementation(libs.junit.jupiter)
    // The JUnit Platform launcher: Gradle's test executor needs it on
    // the test runtime classpath (the junit-jupiter aggregator does
    // not include it).
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // The relay tests decode the exporter's protobuf bodies with the
    // SDK's own Wire-generated types. exporters-protobuf is only a
    // runtime dependency of exporters-otlp, so tests declare it
    // directly (the -jvm substitution below applies to it too).
    testImplementation(libs.otel.kotlin.exporters.protobuf)
}

// JVM unit tests run on JUnit Platform (JUnit 5).
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    useJUnitPlatform()
}

// The OTel Kotlin SDK is a KMP library, and AGP resolves its modules
// to the -android AAR variants on the unit-test classpath — whose
// android.os calls throw "not mocked" on plain JVM (the Android
// clock's SystemClock.elapsedRealtimeNanos fails class init, so every
// span/log silently fails). Substitute every io.opentelemetry.kotlin
// module with its -jvm artifact for unit tests only. The main
// (Android) build keeps the -android variants, and the published POM
// is untouched.
configurations.configureEach {
    if (name.endsWith("UnitTestCompileClasspath") || name.endsWith("UnitTestRuntimeClasspath")) {
        resolutionStrategy.dependencySubstitution {
            all {
                val requested =
                    requested as? org.gradle.api.artifacts.component.ModuleComponentSelector
                        ?: return@all
                if (requested.group == "io.opentelemetry.kotlin" &&
                    !requested.module.endsWith("-jvm") &&
                    !requested.module.endsWith("-android")
                ) {
                    useTarget(
                        "io.opentelemetry.kotlin:${requested.module}-jvm:${requested.version}",
                    )
                }
            }
        }
    }
}

// detekt and ktlint are applied per-module, never from a convention
// plugin or the root build file: either breaks configuration with
// NoClassDefFoundError for Kotlin Gradle plugin classes.
detekt {
    config.setFrom(files("../config/detekt/detekt.yml"))
    buildUponDefaultConfig = true
}

// ktlint 1.5.0 still bundles logback 1.3.14, which Dependabot flags
// (8 alerts). Force the patched line; ktlint 1.5 runs on slf4j 2.x,
// which logback 1.5.x requires.
configurations.named("ktlint") {
    resolutionStrategy {
        force("ch.qos.logback:logback-classic:1.6.8", "ch.qos.logback:logback-core:1.6.8")
    }
}

ktlint {
    android.set(true)
    filter {
        exclude("**/generated/**")
    }
}
