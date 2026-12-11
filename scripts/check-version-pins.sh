#!/usr/bin/env bash
# Guard: the effective version pins for the AGP / Kotlin / publishing /
# BCV plugins live as literals in build-logic/convention/build.gradle.kts;
# the [versions] entries in gradle/libs.versions.toml only mirror them
# for Dependabot surface. A Dependabot PR that bumps only the catalog
# changes nothing and silently drifts -- this script fails on mismatch.
# Run by `just ci` (check-pins) and the CI Lint job.
set -euo pipefail

cd "$(dirname "$0")/.."

toml_version() {
    # Only the [versions] line has a quoted value; the [plugins] /
    # [libraries] entries share the key (`dokka = { id = ... }`) and
    # must not match, or the version comes back multi-line and grep -F
    # treats the extra line as an alternate pattern, masking a real
    # mismatch.
    grep -E "^$1 = \"" gradle/libs.versions.toml | head -n 1 | sed -E 's/^[^"]*"([^"]+)".*$/\1/'
}

fail=0
# check <label> <catalog-version> <file> <literal-prefix>...
# Each literal prefix + version must appear verbatim in the file.
check() {
    local label="$1" version="$2" file="$3"; shift 3
    local missing=()
    for literal in "$@"; do
        grep -Fq "${literal}${version}" "$file" || missing+=("$literal$version")
    done
    if [ "${#missing[@]}" -eq 0 ]; then
        echo "OK: $label $version"
    else
        echo "MISMATCH: $label is $version in gradle/libs.versions.toml but not pinned as such in $file (missing: ${missing[*]})" >&2
        fail=1
    fi
}

BL=build-logic/convention/build.gradle.kts
check "agp" "$(toml_version agp)" "$BL" \
    "com.android.application:com.android.application.gradle.plugin:" \
    "com.android.library:com.android.library.gradle.plugin:" \
    "com.android.tools.build:gradle:"
check "kotlin" "$(toml_version kotlin)" "$BL" \
    "org.jetbrains.kotlin.plugin.compose:org.jetbrains.kotlin.plugin.compose.gradle.plugin:" \
    "org.jetbrains.kotlin:kotlin-gradle-plugin:" \
    "org.jetbrains.kotlin:kotlin-metadata-jvm:"
check "vanniktech" "$(toml_version vanniktech)" "$BL" \
    "com.vanniktech.maven.publish:com.vanniktech.maven.publish.gradle.plugin:"
check "dokka" "$(toml_version dokka)" "$BL" \
    "org.jetbrains.dokka:org.jetbrains.dokka.gradle.plugin:"
check "bcv" "$(toml_version bcv)" "$BL" \
    "org.jetbrains.kotlinx:binary-compatibility-validator:"
check "asm" "$(toml_version asm)" "$BL" \
    "org.ow2.asm:asm:" "org.ow2.asm:asm-tree:"
# Patched transitive build-tooling deps, forced as literals in the same
# file (kept in step with the [libraries] buildtool-* catalog entries).
check "buildtool-guava" "$(toml_version buildtool-guava)" "$BL" \
    "com.google.guava:guava:"
check "buildtool-bouncycastle" "$(toml_version buildtool-bouncycastle)" "$BL" \
    "org.bouncycastle:bcprov-jdk18on:" "org.bouncycastle:bcpkix-jdk18on:"
check "buildtool-jose4j" "$(toml_version buildtool-jose4j)" "$BL" \
    "org.bitbucket.b_c:jose4j:"
check "buildtool-jdom2" "$(toml_version buildtool-jdom2)" "$BL" \
    "org.jdom:jdom2:"
check "buildtool-commons-lang3" "$(toml_version buildtool-commons-lang3)" "$BL" \
    "org.apache.commons:commons-lang3:"
check "buildtool-httpclient" "$(toml_version buildtool-httpclient)" "$BL" \
    "org.apache.httpcomponents:httpclient:"
# jackson is forced in build-logic and, for Dokka's runtime, in the
# library convention plugin; guard both literals.
check "buildtool-jackson" "$(toml_version buildtool-jackson)" "$BL" \
    "com.fasterxml.jackson.core:jackson-core:" \
    "com.fasterxml.jackson.core:jackson-databind:"
check "buildtool-jackson" "$(toml_version buildtool-jackson)" \
    build-logic/convention/src/main/kotlin/auricvex.android.library.gradle.kts \
    "com.fasterxml.jackson.core:jackson-core:" \
    "com.fasterxml.jackson.core:jackson-databind:"

exit "$fail"
