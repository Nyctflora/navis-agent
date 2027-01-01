# Verifying Navis 1.2.1

## Build and tests

```sh
./gradlew :app:testDebugUnitTest :app:lintRelease :app:assembleRelease \
  :fixture-catalog:assembleDebug :fixture-draft:assembleDebug
```

The **56 tests** cover coordination (12), policy and protocol (5), model clients (6), realtime behavior (5), scope and launch tools (8), chat navigation (15), voice clips (2) and releases (3). They use controlled provider responses. No commercial provider key is required to run them.

The signed package is built for ARM64, Android 11 or later. Android lint flags missing native x86-64 support for ChromeOS, which is outside the phone target. Verify APK Signature Scheme v3 and 16 KB alignment with the Android SDK:

```sh
apksigner verify --verbose --print-certs Navis-1.2.1-arm64-v8a.apk
zipalign -c -P 16 4 Navis-1.2.1-arm64-v8a.apk
```

Release signer SHA-256: `cb09fb014df6e77a7b4dda9bdacb0f47a08e2d38c43507e943f16a6187bfb761`. The APK digest changes with each release; use the matching `SHA256SUMS` asset.

## Android checks

The test environment was an isolated Android 15 emulator (API 35, Chinese locale, 900 × 2000, 360 dpi, x86-64 host with ARM64 translation). All screenshots use sample tasks in that environment.

| Case | What to check |
| --- | --- |
| Direct upgrade | Install the 1.0.0 release first, then install the signed APK over it. The package UID and first installation time must stay the same. |
| App targeting | With Weather and WeChat Books installed, try “打开微信” without WeChat, then install WeChat. Test both input surfaces, a restricted scope, and two test apps with the same label. Verify the foreground package and task result. |
| Scope | Start with a fresh install, change the scope, then select **全选 → 完成**. Install and remove a test app while Navis is open. |
| Chat navigation | Use a synthetic list with an exact match, a longer name, a message-history preview, a non-interactive label and multiple namesakes. Verify the selected conversation, untouched draft and zero sends. |
| Navigation | Swipe the content, tap a tab, then drag across two tabs in both directions. Check the pill, title and visible page together. |
| Model gate | Disable the planning endpoint or revoke interface text permission. Check that the task stops. Configure a test endpoint and verify that a package mismatch stops before dispatch. |
| Voice | Deny and grant microphone permission. Record and replay a short clip, export it, and verify the WAV using an independent decoder. Leave the activity during capture and check that the microphone is released. |
| Floating input | Change size and transparency, drag across the screen, expand the input, move it by its handle and submit a task. Swipe to tuck, drag inward to restore and tap the edge to expand. Check automatic docking and height restoration after opening and closing the keyboard on both sides. |
| Layout | Check the light and dark themes, a 320 dp wide viewport at 1.35 font scale, and rotation. |
| Update | From a lower version with the same production signer, check, download, grant installation permission, confirm in Android, and recheck the version. |

### 1.2.1 results

- The signed ARM64 APK (3,051,340 bytes, version code 10201) passed v3 signature, 16 KB alignment and update manifest checks. All 56 unit tests passed. Release lint reported only the ChromeOS ABI warning above.
- On an Android 15 emulator, installing over 1.2.0 preserved the app ID, first install time and accessibility binding. The installed APK matched the release SHA-256. The floating disc docked on both edges, opened the lavender input panel and folded back after closing.
- Checked the task, conversation and settings pages with swipe navigation. Verified the recording controls in light and dark themes on the debug build, where screenshots of the recording window are enabled.

### 1.2.0 evidence

- Signed in-place upgrades from 1.1.1 to 1.1.2 and then 1.2.0 preserved the application UID, original install time, service binding, all-app scope and submission guard. The signed ARM64 package is 3,067,724 bytes (25.85% smaller than 1.1.2). APK v3 verification, 16 KB alignment, package identity, version code 10200 and manifest digest checks passed. The only native library is AndroidX graphics path support.
- A test-only HTTPS endpoint on loopback handled synthetic model responses in an isolated debug build. A long press on the folded disc opened the microphone dialog. Both left and right docking positions were exercised. Explicit transcription uploaded one WAV, displayed a preview, and returned a draft to the originating surface. Opening the target required a separate start action.
- The synthetic conversation opened with its exact title, an existing draft intact and a send counter of zero. The provider saw one navigation call and no contact name. A reply substituting Weather for Settings stopped at zero dispatched steps. On retry the correct package opened Settings. Missing WeChat was rejected before planning.
- On the signed build a fast drag in each direction moved the folded disc to the release side. Long-pressing it requested microphone permission, started capture and produced a separately decoded 2.816-second, 90,156-byte WAV. Android reported playback, and recording ended after stop. The prior 107% size and 26% transparency values survived the upgrade.
- Recording worked without credentials. The independent decoder read 9.792 seconds of mono 16-bit PCM at 16 kHz from a 313,388-byte WAV in `Music/Navis`. Android's playback service reported a started media player. Backgrounding ended capture. Host audio input was disabled. Speech recognition quality and live provider latency were not measured.
- The test provider, its certificate and the simulated conversation are external to the source tree. The regular build uses no test trust anchors. The private capture dialog blocks screen capture in release builds; the recording screenshot uses the debug UI and a synthetic task.

### 1.1.2 results

- Use fictional entries to exercise short names, identical suffixes, group members, message hits and search shortcuts. Keep the result list empty for two reads. Only one search edit is allowed. Require the full selected title, including its prefix, on the conversation page.
- Repeat the same search after opening a contact once. In a mixed section, change the selected row's badge to a group, a history item or no badge while leaving a contact badge on the next row. All three must stop without a click.
- Reject an advertised contact click and cover the title, move a different contact into its place, or transition to the chat before a second action. None of these cases should result in a tap. An unchanged, unobstructed row permits a single policy-checked touch. Also test a second person appearing in a later batch of results.
- **Signed build:** two consecutive runs on an Android 17 ARM64 phone with QQ 9.5.0 signed in. Each started from Navis with QQ on its main screen, local planning selected and submission disabled. Both reached the requested conversation in six steps (4.3 s and 3.6 s on the task results screen). The full title matched, the message field remained empty, and no send action was issued. The installed package matched the signed APK by SHA-256. No contact names or chat content are included here.

### 1.1.1 results

- **Installation:** the signed 4,136,999-byte package upgraded the 1.1.0 installation in place, retaining its application UID, first install time, scope and floating preferences. The APK matched the release manifest, passed signature v3 and 16 KB alignment checks, and contained the 1.1.1 changelog.
- **Conversation:** an offline fixture with fictional contacts provided a static label, a longer name, a history hit and one exact match separated from its clickable row by ten nested layouts. From the Navis home screen the signed build opened the conversation in four actions (2.9 s on this run). The prefilled draft stayed intact; the simulated send counter remained zero. Selecting the second of two namesakes opened the second conversation.
- **Recovery:** a development build also exercised a touch-only row in a short list, pausing on a missing name, and resuming after opening the correct conversation manually. A changed list invalidates a pending choice. The unit suite covers rejected clicks, nonempty searches and application, title, composer and send-counter checks.
- **Interface:** checked the restored task card, the start button, bottom navigation, large text at 320 dp, dark theme and rotation. On the signed build, opened and folded the floating panel, checked the changelog and opened Clock's Stopwatch without starting it.
- **Official QQ boundary:** removed the fixture, installed the official Android QQ 9.5.5 package (`com.tencent.mobileqq`) on the same air-gapped emulator and repeated the request. Navis opened QQ, recognized its first-run agreement and handed control back in two steps. Neither choice was pressed. No account was signed in; contact navigation inside an authenticated QQ session remains unverified.

### 1.1.0 results

- **Direct upgrade:** installing the signed 1.1.0 APK (4,120,615 bytes) over 1.0.0 retained the application UID, first install time and a three-app custom scope. The installed file matched the signed artifact by SHA-256.
- **Wrong application:** in 1.0.0, “打开微信” launched the Weather test package when WeChat was outside the selected scope. The signed 1.1.0 build displayed an in-place scope prompt and kept the text. After **全选 → 完成**, sending the same instruction opened WeChat 8.0.81 (`com.tencent.mm`, `WelcomeActivity`) with no active network. Navis recorded a completed task. No account was used.
- **Cold start:** one run under ARM64 translation and concurrent screen recording hit an Android ANR in WeChat’s process service. After restarting the virtual device, a cold run was checked through to the visible login and registration screen. The package can be in the foreground before the welcome screen is ready; the Navis task duration measures the package check.
- **Launch checks:** on a separate development build, removed WeChat while leaving Weather and WeChat Books installed. The floating input reported the missing app. Installing WeChat cleared the message without discarding the draft; sending it reached the same welcome screen. Two test apps with identical labels required a package-specific choice.
- **Display and docking:** checked color transitions, both themes, navigation by swipe and by tab drag, opening a tucked handle, manual and idle folding, and restoring its height on both edges. The right handle returned to the same location on three successive keyboard cycles. The left handle also moved clear of the Android Settings search keyboard and returned after dismissal.

### Results for the signed 1.0.0 build

- **Direct upgrade:** installed over the project's compatible 0.4.0 APK on a separate emulator disk. The app UID and original install time were preserved.
- **In-app upgrade:** a private 0.9.9 test build found [1.0.0 on GitHub](https://github.com/Nyctflora/navis-agent/releases/tag/v1.0.0), downloaded it and launched the Android installer. After confirmation, the installed APK matched the published SHA-256 digest, the UID and first install time stayed the same, and another check reported the current version.
- **After installation:** Android 15 disabled the accessibility service on the in-app path. We reviewed the [restricted setting](https://support.google.com/android/answer/12623953) in App info and enabled the service again through Android's accessibility settings. After a cold boot the shortcut retained its size, transparency and position. With Wi-Fi and cellular data disabled, we entered “打开设置” using the Pinyin keyboard and verified that Settings opened.
- **Offline navigation:** Clock reached Stopwatch from the clock tab. A separate task submitted from the floating panel reached the Battery page in Settings. Both destinations were checked against the task result.

## Historical measurements: 1.0.0 vs 0.4.0

The comparison is against the local 0.4.0 source snapshot. On a Windows x64 host running JDK 21, the median feature-building time per observation fell from **0.952 ms to 0.576 ms** (39.5% lower). This measures the JVM feature extractor only. It excludes device input, accessibility polling, native inference, provider calls and app launch time.

- The same JVM ran both implementations with 70 synthetic visible nodes, 10 installed apps and the same read-and-navigate goal. No nodes were selected.
- Context, node and app feature arrays had to match exactly before timing started.
- Each implementation ran three warm-up batches of 250 calls. Ten measured pairs alternated run order. Each measurement divided elapsed nanoseconds by 250 and consumed the node matrix hash. The figures above are the medians of those batch means. Timing varies with hardware and load.

Main Kotlin and C++ sources went from 12,429 to 11,633 nonblank lines after excluding lines beginning with `//`, `/**` or `*` after trimming. The UI directory plus the activity went from 2,644 to 1,436 by the same measure. Generated files, tests and third-party code are excluded.
