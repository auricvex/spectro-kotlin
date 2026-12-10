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
    coordinates("tech.auricvex.spectro", "spectro-kotlin", "0.1.0")
    pom {
        name = "Spectro Kotlin"
        description = "A pure-Kotlin Android library template: zero runtime dependencies " +
            "(kotlin-stdlib only), shipped as an AAR."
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
    // Maven Local only: no publishToMavenCentral(), no credentials.
    // Signing only when a key is present (CI passes one in for a
    // release); Maven Central claiming + credentials is a separate,
    // credentialled step.
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }
}

dependencies {
    // Zero runtime dependencies: kotlin-stdlib only, via AGP's
    // built-in Kotlin. JUnit 5 (Jupiter) for the JVM unit tests.
    testImplementation(libs.junit.jupiter)
    // The JUnit Platform launcher: Gradle's test executor needs it on
    // the test runtime classpath (the junit-jupiter aggregator does
    // not include it).
    testRuntimeOnly(libs.junit.platform.launcher)
}

// JVM unit tests run on JUnit Platform (JUnit 5).
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    useJUnitPlatform()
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
        force("ch.qos.logback:logback-classic:1.6.8", "ch.qos.logback:logback-core:1.5.34")
    }
}

ktlint {
    android.set(true)
    filter {
        exclude("**/generated/**")
    }
}
