// Transitive build-tooling dependencies, pinned to patched versions.
// AGP, the Kotlin plugin and friends pull old versions of these
// libraries onto the buildscript classpath, and Dependabot flags
// them (guava, Bouncy Castle, jose4j, JDOM, Commons Lang,
// HttpClient). Declaring the patched versions here as direct
// buildscript dependencies raises the resolved version by Gradle's
// highest-wins conflict resolution. None of these ships in the AAR.
// Remove a line once the tool that pulls it in ships a fixed version.
buildscript {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    dependencies {
        // KGP 2.5.0 on the buildscript classpath (NOT applied): AGP 9
        // bundles KGP 2.2.10; a newer KGP on the classpath replaces
        // it. Never apply org.jetbrains.kotlin.android under AGP 9.
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0")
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
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.vanniktech.maven.publish) apply false
    alias(libs.plugins.dokka) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.ktlint) apply false
}
