# Runtime architecture

Navis runs in one Android process. `NavisRuntime` owns the selected app directory, task coordinator, provider configuration and lazy instances of networking, audio and updates. A Compose activity and an accessibility-service window observe that state independently.

## One task, one dispatch path

```text
Task page / Floating input / Realtime task
                    |
              TaskCoordinator <--------- pause, stop, change or confirm
                    |
              ObservationSource
                    |
          Large-model planner
                    |
             ActionEnvelope
                    |
         Freshness + PolicyEngine
                    |
           AndroidActionExecutor
                    |
               ResultVerifier ---------> next observation or result
```

- The coordinator creates a new revision when execution is interrupted. Responses from an older revision cannot dispatch a new step. The active-time budget excludes time spent waiting for a person.
- Screen snapshots contain window identity, geometry, a tree and semantic labels. Password nodes have their values removed. Navis excludes its own control windows. A position chosen among repeated labels is valid only while the interactive page matches the original observation.
- A planner returns a proposal, a clarification, a handoff or a candidate result. Only the local coordinator constructs envelopes. A proposal from a remote endpoint cannot approve its own action.
- Policy checks include allowed packages, screen freshness, step identity, protected content and submission restrictions. A one-use confirmation is tied to the proposed action and page. A changed page requires another decision.
- The executor uses accessibility actions first. Sensitive targets and ambiguous matches can stop execution. Verification compares the resulting page or field with the expected result.

A newly opened activity can temporarily have no root window or a single empty layout. A bounded read waits for the actual contents before planning or checking the effect of an action. Interactive, protected and password windows bypass that wait. Navigation waits for the new page instead of tapping the old coordinates. For a custom key that ignores accessibility input, a bounded center tap requires two extra identical observations, no explicit navigation expectation, submit disabled and a fresh policy check. The navigation tool resolves a label to a clickable ancestor only within its row.

## Planning and execution

One configured large-model endpoint makes planning decisions. A missing key, unavailable provider or revoked permission results in a handoff. A secondary vision endpoint is opt-in. There is no bundled inference engine.

- [DSH Go's Android runtime](https://github.com/ccch1mneyyy/dsh-Go/blob/main/docs/design/phone-runtime.md) separates tool selection from phone-side permissions and effects. Navis uses a narrow, typed Kotlin boundary in the existing process. It requires no guest OS or embedded server.
- [miniDive's architecture](https://github.com/jusert/miniDive/blob/main/docs/ARCHITECTURE.md) separates observation and execution, and rejects work superseded by a new user intent. Navis keeps one planner, a task revision, a provider configuration revision and a live scope check. A changed context invalidates a reply before dispatch.

[AppLaunch](../app/src/main/java/dev/navis/agent/planner/AppLaunch.kt) binds explicit app names to installed packages. A missing, disallowed or ambiguous binding pauses the task before any external call. [NavigationProtocol](../app/src/main/java/dev/navis/agent/planner/NavigationProtocol.kt) asks the model for a single operation and package name. Only an exact match opens a bounded tool. For a recognized conversation request the contact stays on the phone. The tool verifies the full name, rejects ambiguous or unrelated search rows, and never writes to the conversation composer. A compound task returns to the general planner after its launch.

The general planner sends compressed interface text. A sparse or stalled page can trigger vision when the app is in scope, the page allows capture, and a request remains for planning. Only the last image digest and a short description are reused within a session, and only for identical pixels in the same window. No screen bitmap is retained by this cache.

## Voice notes

A non-exported foreground dialog starts only from the microphone button or a long press. A single microphone owner excludes simultaneous realtime recording. PCM16 mono at 16 kHz is held in memory for up to 120 seconds. Leaving the foreground ends capture and playback. Saving explicitly writes a WAV through MediaStore; a failed write is discarded. The optional [transcription request](https://developers.openai.com/api/docs/guides/speech-to-text/) uploads one file only on demand through a dedicated endpoint and key. A result populates a reviewable draft, never an execution request.

## User interface

The three primary destinations share a horizontal pager. The selected indicator follows the drag offset. Screen-local input survives tab changes. Secondary routes use a separate back stack.

The optional floating entry is a `TYPE_ACCESSIBILITY_OVERLAY` owned by the accessibility service. The bubble, narrow edge handle and task controls never take keyboard focus. The folded window fits a half-disc plus a 6 dp grip. It can be pulled out or tapped directly, with an optional idle timer on the bubble. The expanded panel supports an IME, rounded window blur where supported, a translucent gradient fallback, and a drag handle. Dock position uses a fraction of the usable screen height. Appearance and app scope are stored separately from the text draft. The service removes the window on disconnect and clears the draft on lock.

The bottom bar accepts a tap or a continuous drag. The page and the pill share one fractional position, including the release point of a fast swipe. The task screen uses the classic light and dark surfaces, an outlined input card and a separate start button.

Interaction references: [FlClash navigation](https://github.com/chen08209/FlClash/blob/main/lib/pages/home.dart), [community discussion of color motion](https://www.reddit.com/r/GeminiAI/comments/1mcjsjk/), [Android UI walkthrough](https://www.androidauthority.com/gemini-neural-expressive-android-app-hands-on-3668985/) and [Android window blur support](https://source.android.com/docs/core/display/window-blurs).

## Data boundaries

- **Local tools:** observation, policy, contact matching and verification stay on the phone. Checking for releases is a separate user action.
- **Cloud planning:** a compressed accessibility tree is sent to the configured endpoint after consent. Image sharing is controlled separately. Changing the endpoint invalidates the saved credential.
- **Realtime:** microphone and screen projection use platform permissions and foreground service types. Screen projection requires a system consent flow. The transport is separate from task execution.
- **Secrets:** endpoint keys are encrypted using Android Keystore-backed AES-GCM. Backups are disabled. The UI queries key presence without decrypting on every render.
- **Updates:** the client accepts only project release artifacts, enforces bounded reads, and checks SHA-256, package, version and signers. Only a verified file is exposed through a read-only URI grant. Android owns the installation decision.
