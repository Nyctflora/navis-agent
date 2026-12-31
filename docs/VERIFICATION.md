# Verifying Navis 1.0.0

## Build and tests

```sh
./gradlew :app:testDebugUnitTest :app:lintRelease :app:assembleRelease \
  :fixture-catalog:assembleDebug :fixture-draft:assembleDebug
```

The local test run covered **37 cases**: coordinator (12), policy and protocol (5), provider clients (5), realtime behavior (5), on-device planning (7), and releases (3). Provider tests use controlled responses. Live, credentialed provider inference and microphone quality are outside this run.

The signed package is built for ARM64, Android 11 or later. Android lint flags missing native x86-64 support for ChromeOS, which is outside the phone target. Verify APK Signature Scheme v3 and 16 KB alignment with the Android SDK:

```sh
apksigner verify --verbose --print-certs Navis-1.0.0-arm64-v8a.apk
zipalign -c -P 16 4 Navis-1.0.0-arm64-v8a.apk
```

Release signer SHA-256: `cb09fb014df6e77a7b4dda9bdacb0f47a08e2d38c43507e943f16a6187bfb761`. The APK digest changes with each release; use the matching `SHA256SUMS` asset.

## Android checks

The test environment was an isolated Android 15 emulator (API 35, Chinese locale, 900 × 2000, 360 dpi, x86-64 host with ARM64 translation). All screenshots use sample tasks in that environment.

| Case | What to check |
| --- | --- |
| Direct upgrade | Install the compatible 0.4.0 build first, then install the signed APK over it. The package UID and first installation time must stay the same. |
| Navigation | Swipe the content, tap a tab, then drag across two tabs in both directions. Check the pill, title and visible page together. |
| Local task | Allow Clock and Settings. Start on a different tab in Clock and enter “打开时钟，进入秒表”. Check the selected tab and task result. Repeat with “打开设置，进入电池”. |
| Floating input | Change size and transparency, drag across the screen, expand the input, move it by its handle and submit a task. Check docking after reopening. |
| Layout | Check the light and dark themes, a 320 dp wide viewport at 1.35 font scale, and rotation. |
| Update | From a lower version with the same production signer, check, download, grant installation permission, confirm in Android, and recheck the version. |

### Results for the signed 1.0.0 build

- **Direct upgrade:** installed over the project's compatible 0.4.0 APK on a separate emulator disk. The app UID and original install time were preserved.
- **In-app upgrade:** a private 0.9.9 test build found [1.0.0 on GitHub](https://github.com/Nyctflora/navis-agent/releases/tag/v1.0.0), downloaded it and launched the Android installer. After confirmation, the installed APK matched the published SHA-256 digest, the UID and first install time stayed the same, and another check reported the current version.
- **After installation:** Android 15 disabled the accessibility service on the in-app path. We reviewed the [restricted setting](https://support.google.com/android/answer/12623953) in App info and enabled the service again through Android's accessibility settings. After a cold boot the shortcut retained its size, transparency and position. With Wi-Fi and cellular data disabled, we entered “打开设置” using the Pinyin keyboard and verified that Settings opened.
- **Offline navigation:** Clock reached Stopwatch from the clock tab. A separate task submitted from the floating panel reached the Battery page in Settings. Both destinations were checked against the task result.

## Performance and size

The comparison is against the local 0.4.0 source snapshot. On a Windows x64 host running JDK 21, the median feature-building time per observation fell from **0.952 ms to 0.576 ms** (39.5% lower). This measures the JVM feature extractor only. It excludes device input, accessibility polling, native inference, provider calls and app launch time.

- The same JVM ran both implementations with 70 synthetic visible nodes, 10 installed apps and the same read-and-navigate goal. No nodes were selected.
- Context, node and app feature arrays had to match exactly before timing started.
- Each implementation ran three warm-up batches of 250 calls. Ten measured pairs alternated run order. Each measurement divided elapsed nanoseconds by 250 and consumed the node matrix hash. The figures above are the medians of those batch means. Timing varies with hardware and load.

Main Kotlin and C++ sources went from 12,429 to 11,633 nonblank lines after excluding lines beginning with `//`, `/**` or `*` after trimming. The UI directory plus the activity went from 2,644 to 1,436 by the same measure. Generated files, tests and third-party code are excluded.
