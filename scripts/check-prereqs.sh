#!/usr/bin/env bash
# Check the host has everything the template build needs.
# Run it after `just setup`, or any time the build complains about a
# missing tool. It only checks; it installs nothing.
set -uo pipefail

source "$HOME/.android_env" 2>/dev/null || true

fail=0
ok() { echo "OK: $1"; }
bad() { echo "MISSING: $1" >&2; fail=1; }

command -v just >/dev/null && ok "just $(just --version | cut -d' ' -f2)" || bad "just (install from https://github.com/casey/just)"
command -v java >/dev/null && ok "java $(java -version 2>&1 | head -1)" || bad "java 17"
ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
# Platform and build-tools versions pinned here; move together with the
# compileSdk/targetSdk in the convention plugins and the sdkmanager
# lines of the CI workflows.
if [ -d "$ANDROID_HOME/platforms/android-37.2" ]; then
    ok "platform android-37.2 at $ANDROID_HOME/platforms/android-37.2"
else
    bad "platform android-37.2 (sdkmanager \"platforms;android-37.2\")"
fi
if [ -d "$ANDROID_HOME/build-tools/37.0.0" ]; then
    ok "build-tools 37.0.0 at $ANDROID_HOME/build-tools/37.0.0"
else
    bad "build-tools 37.0.0 (sdkmanager \"build-tools;37.0.0\")"
fi

exit "$fail"
