#!/usr/bin/env bash
set -euo pipefail

# Run in a clean checkout. Build in a second path to catch embedded absolute paths.
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT
git archive HEAD | tar -x -C "$tmp"
apk=app/build/outputs/apk/release/app-release-unsigned.apk
./gradlew --no-build-cache :app:assembleRelease
(cd "$tmp" && ./gradlew --no-build-cache :app:assembleRelease)
sha256sum "$apk" "$tmp/$apk"
cmp "$apk" "$tmp/$apk"
