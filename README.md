# Navis

**A small Android assistant for tasks you can check on screen.**

[Download the latest APK](https://github.com/Nyctflora/navis-agent/releases/latest) · [中文使用说明](docs/zh-CN.md) · [Architecture](docs/ARCHITECTURE.md) · [Release guide](docs/RELEASING.md)

Navis reads Android's accessibility tree, proposes a step, checks the target against your app scope, then reads the page again to verify what happened. The interface is in Simplified Chinese.

<p align="center">
  <img src="docs/images/tasks.png" alt="Start a local task" width="30%">
  <img src="docs/images/floating.png" alt="Floating task input" width="30%">
  <img src="docs/images/settings.png" alt="Settings and updates" width="30%">
</p>

## First run

1. Install the signed **ARM64** APK on Android 11 or newer. Open Navis and enable its accessibility service in system settings.
2. All launchable apps are in scope by default, except Navis and protected system components. To limit access, use **允许操作的应用**. Start in **本机** (on device). On a Chinese-language device with Clock installed, try `打开时钟，进入秒表` and tap **开始任务**.
3. Watch the target app. The floating controls and notification let you pause or stop. Navis asks you to pick a target when labels conflict. Sending and submitting are disabled by default.

Swipe between Tasks, Conversation and Settings, or tap and drag along the bottom bar. Turn on **设置 → 悬浮窗** for a draggable shortcut. Swipe it toward the edge to tuck it away. Tap the handle to type, or pull inward to bring the bubble back. Size, opacity and dock position are remembered. Check **设置 → 版本更新** to download an update and open Android's installer.

## How it works

- **Local.** Navis Nano is a bundled INT8 ranker. Explicit launch requests resolve against the installed catalog before inference. A missing or blocked target never falls back to another app. The model handles subsequent actions and visible nodes. It works best with short, explicit Chinese instructions and accessible labels. A missing or uncertain target can require a manual step.
- **Opening a chat.** For a request like `打开QQ，切换到晴岚的聊天界面`, both planners use the same local route. Navis prefers exact contact names. After a QQ search it can also match a unique suffix in the Contacts section. It checks the full title and the message input area before reporting success. The route never types in a message field.
- **Cloud.** Configure an OpenAI-compatible endpoint and enable tree sharing to use a remote planner. Vision, realtime microphone audio and screen sharing have separate controls. Credentials are stored locally with Android Keystore protection.
- **Conversation.** A compatible realtime WebSocket endpoint supports text and voice. External services require your own credentials. No credentials are included.
- **Updates.** A manual check reads a small manifest from this repository's latest release. Navis validates the download, package identity, version and signing certificate before handing it to the system installer.

## Build from source

Use JDK 21, Android SDK 37, Build Tools 37.0.0, NDK 27.0.12077973 and CMake 3.22.1. Point `ANDROID_HOME` or `local.properties` at the SDK. The Gradle wrapper is included.

```sh
./gradlew :app:testDebugUnitTest :app:lintRelease :app:assembleDebug
./gradlew :app:assembleRelease
```

On Windows use `gradlew.bat`. Debug uses `dev.navis.agent.debug` so it can coexist with the signed release. Release builds are unsigned until packaged with [the signing script](tools/package-release.ps1). A local build signed with another key cannot install over the official build.

| Directory | Role |
| --- | --- |
| [app](app) | Compose UI, task engine, accessibility service, realtime client and update client |
| [app/src/main/cpp](app/src/main/cpp) | JNI inference and ARM64 NEON kernels |
| [training](training) | Synthetic training data generator, NumPy trainer and a separate experimental LoRA script |
| [fixture-catalog](fixture-catalog) and [fixture-draft](fixture-draft) | Standalone test targets for repeatable cross-app scenarios |

See [verification notes](docs/VERIFICATION.md) for test scope and benchmark methodology. The historical [training metrics](training/navis_nano_eval.json) describe synthetic examples, not a phone task success rate.

## License

[Apache License 2.0](LICENSE). See [third-party notices](THIRD_PARTY_NOTICES.md) for dependency and icon credits.
