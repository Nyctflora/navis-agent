# Navis

**An Android assistant with a large-model planner and on-screen verification.**

[Download the latest APK](https://github.com/Nyctflora/navis-agent/releases/latest) · [中文使用说明](docs/zh-CN.md) · [Architecture](docs/ARCHITECTURE.md) · [Release guide](docs/RELEASING.md)

Navis reads Android's accessibility tree, proposes a step, checks the target against your app scope, then reads the page again to verify what happened. The interface is in Simplified Chinese.

<p align="center">
  <img src="docs/images/tasks.png" alt="Prepare a task" width="23%">
  <img src="docs/images/floating.png" alt="Floating task input" width="23%">
  <img src="docs/images/recording.png" alt="Record a voice note" width="23%">
  <img src="docs/images/settings.png" alt="Settings and updates" width="23%">
</p>

## First run

1. Install the signed **ARM64** APK on Android 11 or newer. Open Navis and enable its accessibility service in system settings.
2. All launchable apps are in scope by default, except Navis and protected system components. To limit access, use **允许操作的应用**. Configure your provider under **设置 → 规划大模型**. With interface text sharing enabled, try `打开时钟，进入秒表` on a device with a Chinese-language Clock app. Tap **开始任务**.
3. Watch the target app. The floating controls and notification let you pause or stop. Navis asks you to pick a target when labels conflict. Sending and submitting are disabled by default.

Swipe between Tasks, Conversation and Settings, or tap and drag along the bottom bar. Turn on **设置 → 悬浮窗** for a draggable shortcut. Swipe it toward the edge to tuck it away. Tap the disc to type, hold it to record, or pull inward to bring the full bubble back. Size, opacity and dock position are remembered. Check **设置 → 版本更新** to download an update and open Android's installer.

## How it works

- **Planning.** All production tasks use the configured large-model endpoint. The model selects a bounded navigation tool or proposes a step from a compressed accessibility tree. The device checks scope, permission and screen freshness. No model weights or trainer ship with this version.
- **Opening a chat.** For a request such as `打开QQ，切换到晴岚的聊天界面`, the endpoint receives an app identifier and a private contact placeholder. The selected tool handles search on the phone. It checks the full title and message input area and never writes to the message field. An ambiguous contact requires a choice.
- **Voice notes.** Use the microphone on the task page or hold the floating disc. Stop and listen, save a WAV in `Music/Navis`, or explicitly transcribe it using a separately configured service. Review the draft before starting the task. Local recording requires no model key.
- **Providers.** The planner uses an OpenAI-compatible chat API. Vision, transcription, realtime microphone audio and screen sharing have independent controls. Credentials are stored with Android Keystore protection.
- **Conversation.** A compatible realtime WebSocket endpoint supports text and voice. External services require your own credentials. No credentials are included.
- **Updates.** A manual check reads a small manifest from this repository's latest release. Navis validates the download, package identity, version and signing certificate before handing it to the system installer.

## Build from source

Use JDK 21, Android SDK 37 and Build Tools 37.0.0. Point `ANDROID_HOME` or `local.properties` at the SDK. The Gradle wrapper is included.

```sh
./gradlew :app:testDebugUnitTest :app:lintRelease :app:assembleDebug
./gradlew :app:assembleRelease
```

On Windows use `gradlew.bat`. Debug uses `dev.navis.agent.debug` so it can coexist with the signed release. Release builds are unsigned until packaged with [the signing script](tools/package-release.ps1). A local build signed with another key cannot install over the official build.

| Directory | Role |
| --- | --- |
| [app](app) | Compose UI, task engine, accessibility service, realtime client and update client |
| [Planner](app/src/main/java/dev/navis/agent/planner) | Model requests, declarative navigation tools and contact matching |
| [Voice](app/src/main/java/dev/navis/agent/voice) | Recording, in-memory playback, WAV export and opt-in transcription |
| [fixture-catalog](fixture-catalog) and [fixture-draft](fixture-draft) | Standalone test targets for repeatable cross-app scenarios |

See [verification notes](docs/VERIFICATION.md) for test scope and benchmark methodology. The archived [v1.1.2 source](https://github.com/Nyctflora/navis-agent/tree/v1.1.2) contains the former offline experiment.

## License

[Apache License 2.0](LICENSE). See [third-party notices](THIRD_PARTY_NOTICES.md) for dependency and icon credits.
