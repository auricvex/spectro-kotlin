plugins {
    `kotlin-dsl`
}

dependencies {
    // Plugin markers are pinned HERE, not in the version catalog:
    // Dependabot PRs that touch only libs.versions.toml do not change
    // the effective AGP / Compose versions. Move the AGP marker and
    // libs.versions.toml [versions] agp together.
    implementation("com.android.application:com.android.application.gradle.plugin:9.5.3")
    implementation("com.android.library:com.android.library.gradle.plugin:9.5.3")
    implementation("org.jetbrains.kotlin.plugin.compose:org.jetbrains.kotlin.plugin.compose.gradle.plugin:2.5.0")
    // vanniktech maven-publish 0.37.0 + Dokka 2.3.0: the publication
    // plugins, applied by the library convention plugin. Mirror the
    // versions in libs.versions.toml and move them together.
    implementation("com.vanniktech.maven.publish:com.vanniktech.maven.publish.gradle.plugin:0.37.0")
    implementation("org.jetbrains.dokka:org.jetbrains.dokka.gradle.plugin:2.3.0")
    // Binary-compatibility-validator 0.18.2 and its runtime needs (see
    // the library convention plugin). AGP 9.5.3 itself is declared
    // explicitly so the convention plugin can rely on it.
    implementation("com.android.tools.build:gradle:9.5.3")
    implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0")
    implementation("org.jetbrains.kotlinx:binary-compatibility-validator:0.18.2")
    // BCV's ABI worker needs kotlin-metadata-jvm and ASM at runtime,
    // but its POM declares neither; the worker falls back to the
    // build-logic classloader. kotlin-metadata-jvm tracks the compiler
    // version, not BCV's.
    implementation("org.jetbrains.kotlin:kotlin-metadata-jvm:2.5.0")
    // Transitive through AGP today; declared so an AGP bump can't break
    // the gate.
    implementation("org.ow2.asm:asm:9.11.1")
    implementation("org.ow2.asm:asm-tree:9.11.1")
}

// The AGP/Kotlin plugin markers above pull old versions of these
// libraries into this project's own dependency tree, and GitHub's
// dependency graph captures it — that is where the remaining
// Dependabot alerts come from (the main build's pins do not reach
// here). Force the patched versions on every configuration.
// Keep in step with the pins in the root build.gradle.kts.
configurations.configureEach {
    resolutionStrategy {
        force(
            "com.google.guava:guava:33.8.0-jre",
            "org.bouncycastle:bcprov-jdk18on:1.87",
            "org.bouncycastle:bcpkix-jdk18on:1.87",
            "org.bitbucket.b_c:jose4j:0.9.7",
            "org.jdom:jdom2:2.0.6.1",
            "org.apache.commons:commons-lang3:3.22.0",
            "org.apache.httpcomponents:httpclient:4.5.14",
            "com.fasterxml.jackson.core:jackson-core:2.22.3",
            "com.fasterxml.jackson.core:jackson-databind:2.22.3",
            "com.fasterxml.jackson.dataformat:jackson-dataformat-xml:2.22.3",
            "com.fasterxml.jackson.module:jackson-module-kotlin:2.22.3",
            "com.fasterxml.jackson:jackson-bom:2.22.3",
        )
    }
}
