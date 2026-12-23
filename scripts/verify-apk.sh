#!/usr/bin/env bash
set -euo pipefail

# Compare an official APK with an independent build, including the ZIP layout.
signed=${1:?Pass the official signed APK}
unsigned=${2:-app/build/outputs/apk/release/app-release-unsigned.apk}
tools="${ANDROID_HOME:?}/build-tools/36.0.0"
cert=a56a213c5d9028382639065f5e57d595dc753cad023893f429a343af732a9a15
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT

"$tools/apksigner" verify --verbose --print-certs "$signed" | tee "$tmp/certificate"
grep -Fxq "Number of signers: 1" "$tmp/certificate"
grep -Fxq "Signer #1 certificate SHA-256 digest: $cert" "$tmp/certificate"
"$tools/zipalign" -c -P 16 4 "$signed"
apksigcopier copy "$signed" "$unsigned" "$tmp/rebuilt.apk"
cmp "$signed" "$tmp/rebuilt.apk"
"$tools/apksigner" verify "$tmp/rebuilt.apk"
sha256sum "$unsigned" "$signed"
