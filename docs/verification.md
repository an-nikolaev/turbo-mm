# Verify a Turbo MM release

Для проверки APK из релизов с 0.56.0 используйте команды ниже. Сначала проверьте, что файл выпустил указанный процесс GitHub Actions для нужного тега. Затем можно повторить сборку самостоятельно. Закрытый ключ для этого не нужен.

The public Android signing certificate has SHA-256 fingerprint
`a56a213c5d9028382639065f5e57d595dc753cad023893f429a343af732a9a15`.
Compare it with a previously trusted release. Version 0.56.0 uses the same package and key in both repositories. Verify that APK against the **new** repository even if your phone downloaded it from the old one.

## Check the published file

Use a current [GitHub CLI](https://cli.github.com/manual/gh_attestation_verify) signed in to GitHub. Run in a new directory, changing the version for subsequent releases. Stop on any failed check.

```bash
set -euo pipefail
repo=an-nikolaev/turbo-mm
version=0.56.0
tag=v$version
apk=turbo-mm-$version.apk
gh release download "$tag" -R "$repo" -p "$apk" -p SHA256SUMS
sha256sum -c --ignore-missing SHA256SUMS
gh release verify-asset "$tag" "$apk" -R "$repo"
gh attestation verify "$apk" -R "$repo" \
  --signer-workflow "$repo/.github/workflows/release.yml" \
  --source-ref "refs/tags/$tag" --deny-self-hosted-runners
```

The checksum detects download errors. The [immutable release](https://docs.github.com/en/code-security/concepts/supply-chain-security/immutable-releases) binds the file to the published tag. The build attestation links the exact APK to its workflow, source revision and GitHub-hosted runner. Check the revision and workflow before trusting them.

## Rebuild and compare

Use Linux, Git with SHA-256 repository support, JDK 21, Android SDK platform 36, Build Tools 36.0.0, Python 3 and Bash. Set `ANDROID_HOME`. Continue in the same shell. Inspect the checkout and its dependencies before running build scripts, preferably in a disposable environment.

```bash
git clone --branch "$tag" --depth 1 "https://github.com/$repo.git" source
cd source
git rev-parse HEAD
gh attestation verify "../$apk" -R "$repo" \
  --signer-workflow "$repo/.github/workflows/release.yml" \
  --source-ref "refs/tags/$tag" --source-digest "$(git rev-parse HEAD)" \
  --deny-self-hosted-runners
python3 -m venv ../tools
source ../tools/bin/activate
pip install --require-hashes --only-binary=:all: -r scripts/apk-tools.txt
./gradlew --no-build-cache :app:assembleRelease
bash scripts/verify-apk.sh "../$apk"
```

The [comparison script](../scripts/verify-apk.sh) checks the Android certificate and ZIP alignment. It applies the release's public signature to your unsigned build using [apksigcopier](https://github.com/obfusk/apksigcopier), compares every byte and verifies the resulting APK with Android's `apksigner`. A match establishes reproducibility for that toolchain. Auditing the source, build scripts and dependencies remains necessary to assess what the app does.

## How the maintainer releases

1. The [release workflow](../.github/workflows/release.yml) builds and attests an unsigned APK for a push to main. The separate [Android checks](../.github/workflows/android.yml) run tests and compare two clean builds. Review both runs and compare the unsigned APK with a separate local build of the same revision.
2. Tag that exact revision. Verify the unsigned artifact's attestation for main and the commit before signing it locally. Keep the signing key and its password off GitHub. Use Build Tools 36.0.0 with `apksigner sign --alignment-preserved true --v1-signing-enabled false --v4-signing-enabled false`. The minimum Android version supports v2 signatures. Run the comparison script.
3. Extract the public signature with `apksigcopier extract`. Dispatch the release workflow on the tag with only the base64-encoded APKSigningBlock, its decimal offset and the signed APK's SHA-256. A fresh runner rebuilds the app, applies the signature and checks the resulting APK, version, package and certificate. A separate job attests the output without checking out or executing project code.
4. Verify the tag attestation and compare the downloaded Actions APK against the locally signed file. Publish the Actions artifact, source and specification archives and checksums together from a draft. Repeat the public checks above.
