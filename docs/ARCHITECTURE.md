# Runtime architecture

Navis runs in one Android process. `NavisRuntime` owns the selected app directory, task coordinator, provider configuration and lazy instances of inference, networking, audio and updates. A Compose activity and an accessibility-service window observe that state independently.

## One task, one dispatch path

```text
Task page / Floating input / Realtime task
                    |
              TaskCoordinator <--------- pause, stop, change or confirm
                    |
              ObservationSource
                    |
          Local or cloud planner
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

A newly opened activity can temporarily have no root window or a single empty layout. A bounded read waits for the actual contents before planning or checking the effect of an action. Interactive, protected and password windows bypass that wait. Navigation waits for the new page instead of tapping the old coordinates. For a custom key that ignores accessibility input, a bounded center tap requires two extra identical observations, no explicit navigation expectation, submit disabled and a fresh policy check. The local planner and feature extractor follow up to five ancestors from a label to its clickable row, stopping at a scrolling boundary.

## Local inference

[AppLaunch](../app/src/main/java/dev/navis/agent/planner/AppLaunch.kt) resolves explicit requests locally for both planners. It compares full labels and known package aliases, checks scope, asks about duplicate labels and verifies the foreground package. A name outside the catalog or the authorized set stops the launch. The default scope follows launchable apps through package changes. Manual selections stay separate, including an explicitly empty selection. The remote prompt lists only relevant apps within scope.

[ChatTarget](../app/src/main/java/dev/navis/agent/planner/ChatTarget.kt) handles explicit open-conversation requests before either model runs. The planner distinguishes search fields, contact rows, profile links and chat composers. Recognized first-run agreement prompts go directly to the user before any row matching. QQ's combined search results also contain group members, message previews and web links. Contact titles must appear under a contact heading or carry a contact badge on their own clickable row in the mixed Frequent section. After a matching query, a unique suffix of at least two characters may resolve to a full title. This binding lives in the current navigation attempt and never relaxes the final title check. It issues each navigation stage once per attempt. A fresh screen comparison guards each targeted action, and a second read verifies the application, title and input area. Ambiguous rows are bound to the screen the user saw. An unsupported action normally yields immediately. For a verified QQ contact whose row rejected a click with submission disabled, the coordinator first checks whether the conversation is already open. It may make one policy-checked touch only on the same unchanged screen and unique, unobstructed row. The Android executor checks window identity and covering windows at dispatch. Resuming clears only retry counters, preserving the task's step and time limits. Terminal task state releases the screen snapshot.

[EdgeFeatureExtractor](../app/src/main/java/dev/navis/agent/edge/EdgeFeatureExtractor.kt) builds a 64-dimensional context, up to 70 visible non-password node candidates and candidates bound to the requested app name. The classifier chooses among eight actions. Only an open-app step needs the app ranker; only a click needs the node ranker. Missing or low-confidence output hands control back to the user.

The bundled `NAVISNN1` file contains nine layers with per-channel scales, FP32 biases and INT8 weights. A temporary file is renamed into place after extraction. The native loader checks the header, tensor shapes and payload checksum. The ARM64 library uses NEON; the JVM backend also permits host-side tests with the same weights.

The [NumPy trainer](../training/train_navis_nano.py) generates synthetic families and overwrites both the model asset and evaluation report when run at the repository root. The [LoRA experiment](../training/train_lora_0_6b_colab.py) is independent and does not ship with the APK.

## User interface

The three primary destinations share a horizontal pager. The selected indicator follows the drag offset. Screen-local input survives tab changes. Secondary routes use a separate back stack.

The optional floating entry is a `TYPE_ACCESSIBILITY_OVERLAY` owned by the accessibility service. The bubble, narrow edge handle and task controls never take keyboard focus. The folded window is only 22 dp wide. It can be pulled out or tapped directly, with an optional idle timer on the bubble. The expanded panel supports an IME, rounded window blur where supported, a translucent gradient fallback, and a drag handle. Dock position uses a fraction of the usable screen height. Appearance and app scope are stored separately from the text draft. The service removes the window on disconnect and clears the draft on lock.

The bottom bar accepts a tap or a continuous drag. The page and the pill share one fractional position, including the release point of a fast swipe. The task screen uses the classic light and dark surfaces, an outlined input card and a separate start button.

Interaction references: [FlClash navigation](https://github.com/chen08209/FlClash/blob/main/lib/pages/home.dart), [community discussion of color motion](https://www.reddit.com/r/GeminiAI/comments/1mcjsjk/), [Android UI walkthrough](https://www.androidauthority.com/gemini-neural-expressive-android-app-hands-on-3668985/) and [Android window blur support](https://source.android.com/docs/core/display/window-blurs).

## Data boundaries

- **Local task:** observation, ranking and verification are local. Checking for releases is a separate user action.
- **Cloud planning:** a compressed accessibility tree is sent to the configured endpoint after consent. Image sharing is controlled separately. Changing the endpoint invalidates the saved credential.
- **Realtime:** microphone and screen projection use platform permissions and foreground service types. Screen projection requires a system consent flow. The transport is separate from task execution.
- **Secrets:** endpoint keys are encrypted using Android Keystore-backed AES-GCM. Backups are disabled. The UI queries key presence without decrypting on every render.
- **Updates:** the client accepts only project release artifacts, enforces bounded reads, and checks SHA-256, package, version and signers. Only a verified file is exposed through a read-only URI grant. Android owns the installation decision.
