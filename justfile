# spectro-kotlin — task runner.
#
# Android lanes only: build, check (lint + detekt + ktlint +
# apiCheck), JVM unit tests. `just ci` is the single gate. Run
# `just setup` once after cloning (or after renaming).

# ANDROID_HOME for the Gradle runs below; the SDK lives at
# ~/Android/Sdk on the dev VM unless the environment says otherwise.
export ANDROID_HOME := env_var_or_default("ANDROID_HOME", home_directory() / "Android/Sdk")

default:
    @just --list

# Verify the host has what the template needs.
setup:
    ./scripts/check-prereqs.sh
    @echo "Setup done. Run 'just ci' to verify."

# Build the AAR and the sample APK.
android-build:
    ./gradlew :library:assembleRelease :sample:assembleDebug

# Lint, detekt, ktlint and the BCV binary-compatibility check on
# the Kotlin sources. apiCheck runs here (and inside :library:check)
# so `just ci` fails on any public ABI change not reflected in
# library/api/library.api.
android-check:
    ./gradlew :library:lintRelease :sample:lintDebug :library:detekt :sample:detekt :library:ktlintCheck :sample:ktlintCheck :library:apiCheck

# Guard that the version-catalog mirrors match the effective pins in
# build-logic (a Dependabot PR bumping only the catalog changes nothing).
check-pins:
    ./scripts/check-version-pins.sh

# JVM unit tests for the library (JUnit 5).
test:
    ./gradlew :library:testDebugUnitTest

# Publish the library to the local Maven repo, to verify the AAR,
# sources jar, Javadoc jar, POM and .module all land correctly.
publish-local:
    ./gradlew :library:publishToMavenLocal

# ---- Combined ----

ci: check-pins android-check android-build test

clean:
    ./gradlew clean

info:
    @echo "just: $(just --version)"
    @echo "java: $(java -version 2>&1 | head -1)"
    @echo "android home: $ANDROID_HOME"
