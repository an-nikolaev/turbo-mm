# Verify a Turbo MM release

[Русский](verification.md) · [Install and update](../README.en.md#verify-and-update)

Starting with 0.56.0, you can check which GitHub Actions workflow produced a particular APK, rebuild the app from the same commit and compare the two files byte for byte. You can do all of this without the developer’s private key.

This guide uses [release 0.56.0](https://github.com/an-nikolaev/turbo-mm/releases/tag/v0.56.0). [GitHub Actions](https://github.com/an-nikolaev/turbo-mm/actions/runs/51412437913) built it from [commit `93771c0`](https://github.com/an-nikolaev/turbo-mm/commit/93771c0fe933ab3821c479429ccece05b347e8d8193561c93e4f7e78981aa341). Both repositories host the same APK for this release. Verify it against the new repository regardless of where you downloaded it.

## 1. Check your download

Use Bash, GNU `sha256sum` and a recent [GitHub CLI](https://cli.github.com/) signed in with `gh auth login`.

Start in an empty directory. If you already have the APK, put it there as `turbo-mm-0.56.0.apk`. The `--skip-existing` flag keeps your copy and downloads any missing files. Change `version` for another release. If a check fails, stop and investigate before installing the app.

```bash
set -euo pipefail
repo=an-nikolaev/turbo-mm
version=0.56.0
tag=v$version
apk=turbo-mm-$version.apk
gh release download "$tag" -R "$repo" -p "$apk" -p SHA256SUMS --skip-existing
sha256sum -c --ignore-missing SHA256SUMS
gh release verify-asset "$tag" "$apk" -R "$repo"
gh attestation verify "$apk" -R "$repo" \
  --signer-workflow "$repo/.github/workflows/release.yml" \
  --source-ref "refs/tags/$tag" --deny-self-hosted-runners
```

- **The checksum** helps detect download errors. Make sure `sha256sum` reports success for the APK itself.
- **Release verification** confirms that GitHub recorded this file in the [immutable release](https://docs.github.com/en/code-security/concepts/supply-chain-security/immutable-releases) for the specified tag.
- **The [build attestation](https://docs.github.com/en/actions/concepts/security/artifact-attestations)** links the file’s SHA-256 digest to a specific run of [release.yml](../.github/workflows/release.yml). The command checks the repository, tag and workflow path and requires a GitHub-hosted runner for the attestation job.

These checks establish the file’s origin. To check that the source produces the same file, continue to step 2. Assessing the safety of the app itself still requires reviewing its code, dependencies and build scripts.

## 2. Rebuild and compare every byte

Use Linux, Git 2.30 or later with SHA-256 repository support, JDK 21, Android SDK Platform 36, Build Tools 36.0.0 and Python 3 with `venv`. Set `ANDROID_HOME` to your Android SDK directory and continue in the same Bash session. Inspect the build scripts and dependencies before running them, preferably in an isolated environment.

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

The `--source-digest` flag checks that the attestation names the commit you checked out. Your new build is unsigned, so its SHA-256 digest differs from the published APK’s digest.

The [verification script](../scripts/verify-apk.sh) checks the Android certificate and ZIP alignment, applies the existing release signature to your build with [apksigcopier](https://github.com/obfusk/apksigcopier), compares both files with `cmp` and verifies the reconstructed APK with `apksigner`. A change to the contents will fail verification. On success, `cmp` prints nothing and the script exits with code 0.

The SHA-256 fingerprint of the Turbo MM signing certificate is `a56a213c5d9028382639065f5e57d595dc753cad023893f429a343af732a9a15`. Compare it with a previously trusted release. The certificate fingerprint can stay the same across app versions.

## How the maintainer releases

1. On a push to `main`, GitHub Actions builds and attests an unsigned APK. The separate [Android checks](../.github/workflows/android.yml) run tests and compare two clean builds. The maintainer reviews both runs and compares the unsigned APK with a local build of the same commit.
2. The maintainer tags that exact commit and verifies the unsigned artifact’s attestation for `main` and the commit before signing locally and running the comparison script. Signing uses Build Tools 36.0.0 with `apksigner sign --alignment-preserved true --v1-signing-enabled false --v4-signing-enabled false`. The signing key and password stay off GitHub.
3. The maintainer extracts the public signature with `apksigcopier extract` and dispatches the workflow on the tag with only the Base64-encoded `APKSigningBlock`, its byte offset and the signed APK’s SHA-256 digest. A fresh GitHub runner rebuilds the app, applies the signature and checks the file, version, package and certificate. A separate job attests the output without running project code.
4. The maintainer verifies the tag attestation and compares the APK from Actions with the locally signed file. The Actions APK, source and specification archives and checksums go into a draft release. After publication, the maintainer repeats the checks on the public downloads.
