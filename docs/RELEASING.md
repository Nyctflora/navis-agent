# Publishing a Navis release

## Prepare

1. Set the semantic version in [app/build.gradle.kts](../app/build.gradle.kts). Use three numeric components in the range 0–99. Android's version code is `major × 10000 + minor × 100 + patch`; it must increase.
2. Add the newest Chinese entry to [changelog.json](../app/src/main/assets/changelog.json). The in-app history and update manifest use the same source.
3. Run `./gradlew :app:testDebugUnitTest :app:lintRelease :app:assembleRelease`. Check the release on a disposable ARM64 device or an emulator with ARM64 translation. Confirm that it can upgrade the preceding signed build without uninstalling it.
4. Use the same production signing key for all versions. Keep the key, its backup and any signing lineage outside the checkout. Provide the store path via `NAVIS_RELEASE_STORE`, its password via `NAVIS_KEY_PASS` and the optional lineage path via `NAVIS_SIGNING_LINEAGE`. The store and private key use the same password. Set `ANDROID_HOME` to the Android SDK.

## Package

In PowerShell 7, from the repository root:

```powershell
./tools/package-release.ps1 -Alias navis
```

The script builds, signs using APK Signature Scheme v3, verifies the signature and checks 16 KB native library alignment. It generates three files in `build/release/<version>/`:

- `Navis-<version>-arm64-v8a.apk`
- `update.json` with version, exact size in bytes, lowercase SHA-256 and notes
- `SHA256SUMS`

`-SkipBuild` is intended for an already tested release output. The optional signing lineage allows the first production version to upgrade compatible earlier installations. Never add signing material, system paths or credentials to release assets.

## Publish and verify

Create a tag `v<version>` at the tested commit. Upload all three files to one draft GitHub release. Publish it as the latest stable release only after the assets are present.

Test the public link without credentials:

```sh
curl -fL https://github.com/Nyctflora/navis-agent/releases/latest/download/update.json
```

Check the package digest against both the manifest and the local signed output. On a preceding version, exercise **版本更新 → 检查更新 → 下载更新 → 安装更新**. Android may first request permission for this source. After installation verify the version, saved settings and **已是最新版本** on the new build. A failed or interrupted transfer must leave no installable partial APK.

A fork needs its own project URL, application identity, signing key and release feed. Debug builds have a different package name and are intentionally unable to install the official APK as an in-place debug update.
