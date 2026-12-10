#!/usr/bin/env bash
# Rename this template to a new library name and package.
#
# Usage: scripts/rename.sh <new-kebab-name> <new-package-id>
# Example: scripts/rename.sh my-cool-lib com.example.mycoolib
#
# Replaces, everywhere in the repo (except .git/, target/ and build/):
#   android-library-template -> <new-kebab-name>
#   Android Library Template -> <New Title Case Name>
#   dev.auricvex.library -> <new-package-id>
#   io.github.auricvex -> <new-package-id> (the publication groupId,
#     which mirrors the package id in this template)
# and renames:
#   <module>/src/.../dev/auricvex/library -> <module>/src/.../<new package path>
#
# Run it once, before you add your own code, then run `just ci`.
#
# Note: the rename changes the repo name in the POM URL / SCM
# (github.com/auricvex/<new-name>) but keeps the github.com/auricvex
# user -- a fork under a different user still points at auricvex until
# the POM url / scm in library/build.gradle.kts is updated by hand.
set -euo pipefail

OLD_KEBAB="android-library-template"
OLD_TITLE="Android Library Template"
OLD_PACKAGE="dev.auricvex.library"
OLD_GROUPID="io.github.auricvex"

# Regex-escaped forms of the dotted names, for the grep/sed patterns
# below: an unescaped '.' matches ANY character, including '/', so
# `dev.auricvex.library` would also match the slash-separated package
# in library/api/*.api and rewrite it as `com.example.mycoolib/Foo`
# — which apiCheck then (correctly) rejects. Escape the dots so only
# the dotted form is replaced.
OLD_PACKAGE_RE="${OLD_PACKAGE//./\\.}"
OLD_GROUPID_RE="${OLD_GROUPID//./\\.}"

if [ "$#" -ne 2 ] || [ -z "$1" ] || [ -z "$2" ]; then
    echo "usage: $0 <new-kebab-name> <new-package-id>" >&2
    echo "example: $0 my-cool-lib com.example.mycoolib" >&2
    exit 1
fi

NEW_KEBAB="$1"
NEW_PACKAGE="$2"

# Validate before any replacement: a bad name/package must fail fast
# here, not later as a confusing compiler error on an invalid
# `package com.example.my-lib` or a `my-lib/` source dir.
if [[ ! "$NEW_KEBAB" =~ ^[a-z0-9]+(-[a-z0-9]+)*$ ]]; then
    echo "error: '$NEW_KEBAB' is not a valid kebab-case library name (lowercase letters, digits and single hyphens only, e.g. my-cool-lib)" >&2
    exit 1
fi
if [[ ! "$NEW_PACKAGE" =~ ^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$ ]]; then
    echo "error: '$NEW_PACKAGE' is not a valid package id (lowercase, dot-separated segments, no hyphens, no leading digits, e.g. com.example.mycoolib)" >&2
    exit 1
fi

# Title Case: split on '-', capitalize each word, join with spaces.
# The word split is intentional; the validation above already rejects
# non-ASCII names, so the byte-based `cut -c1` below is safe.
NEW_TITLE=""
read -r -a _words <<< "${NEW_KEBAB//-/ }"
for word in "${_words[@]}"; do
    first="$(printf '%s' "$word" | cut -c1 | tr '[:lower:]' '[:upper:]')"
    rest="$(printf '%s' "$word" | cut -c2-)"
    NEW_TITLE="${NEW_TITLE:+$NEW_TITLE }$first$rest"
done

if [ "$NEW_KEBAB" = "$OLD_KEBAB" ]; then
    echo "error: new name is the same as the template name" >&2
    exit 1
fi

if ! git rev-parse --show-toplevel >/dev/null 2>&1; then
    echo "error: run this script from the repository root" >&2
    exit 1
fi

echo "Renaming $OLD_KEBAB -> $NEW_KEBAB ($NEW_TITLE, $NEW_PACKAGE)"

# Replace in all files except .git/, target/, build/, .gradle/ and this
# script. Plain grep (not git grep) so the rename also works on a fresh
# checkout before the first commit — same approach as
# android-jetpack-compose-template. The script itself is excluded:
# rewriting it while it runs would corrupt the running script.
# GNU sed takes bare -i; BSD sed (macOS) requires an argument.
if sed --version >/dev/null 2>&1; then SED_I=(-i); else SED_I=(-i ""); fi
grep -rl -I -e "$OLD_KEBAB" -e "$OLD_TITLE" -e "$OLD_PACKAGE_RE" -e "$OLD_GROUPID_RE" \
    --exclude-dir=.git --exclude-dir=target --exclude-dir=build \
    --exclude-dir=.gradle --exclude-dir=.kotlin --exclude=rename.sh . | while IFS= read -r file; do
    sed "${SED_I[@]}" \
        -e "s/$OLD_TITLE/$NEW_TITLE/g" \
        -e "s/$OLD_GROUPID_RE/$NEW_PACKAGE/g" \
        -e "s/$OLD_PACKAGE_RE/$NEW_PACKAGE/g" \
        -e "s/$OLD_KEBAB/$NEW_KEBAB/g" \
        "$file"
done

# Move the Kotlin source trees to the new package path.
OLD_PATH="${OLD_PACKAGE//.//}"
NEW_PATH="${NEW_PACKAGE//.//}"
for src_root in library/src/main/kotlin library/src/test/kotlin sample/src/main/kotlin sample/src/androidTest/kotlin; do
    if [ -d "$src_root/$OLD_PATH" ]; then
        mkdir -p "$(dirname "$src_root/$NEW_PATH")"
        mv "$src_root/$OLD_PATH" "$src_root/$NEW_PATH"
    fi
done

# The BCV dump (library/api/*.api) carries the package slash-separated
# (dev/auricvex/library), which the dotted replacement above must not
# touch (see OLD_PACKAGE_RE). Rewrite it in slash form so apiCheck
# still passes after a rename. A stale dump here fails `just ci`.
for api_file in library/api/*.api; do
    [ -f "$api_file" ] || continue
    sed "${SED_I[@]}" -e "s|$OLD_PATH|$NEW_PATH|g" "$api_file"
done

echo "Done. Run 'just ci' to verify, then commit the rename."
