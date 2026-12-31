# Third-Party Notices

This project is originally authored and licensed under the Apache License 2.0 (`LICENSE`).
All direct runtime and test dependencies used in the Android app are listed below with their upstream licenses.

| Library | Group / Artifact | Version | License |
| --- | --- | --- | --- |
| AndroidX Core KTX | `androidx.core:core-ktx` | 1.19.1 | Apache-2.0 |
| AndroidX Lifecycle Runtime | `androidx.lifecycle:lifecycle-runtime-ktx` / `lifecycle-runtime-compose` | 2.11.0 | Apache-2.0 |
| AndroidX Activity Compose | `androidx.activity:activity-compose` | 1.13.0 | Apache-2.0 |
| Jetpack Compose UI / Graphics / Foundation | `androidx.compose.ui:*`, `androidx.compose.foundation:foundation` | 1.12.1 | Apache-2.0 |
| Jetpack Compose Material 3 | `androidx.compose.material3:material3` | 1.4.0 | Apache-2.0 |
| Kotlin Coroutines | `org.jetbrains.kotlinx:kotlinx-coroutines-core` / `android` / `test` | 1.11.0 | Apache-2.0 |
| Kotlinx Serialization JSON | `org.jetbrains.kotlinx:kotlinx-serialization-json` | 1.11.0 | Apache-2.0 |
| OkHttp | `com.squareup.okhttp3:okhttp` | 4.12.0 | Apache-2.0 |
| OkHttp MockWebServer (test only) | `com.squareup.okhttp3:mockwebserver` | 4.12.0 | Apache-2.0 |
| JUnit 4 (test only) | `junit:junit` | 4.13.2 | EPL-1.0 |

The GitHub link uses [mark-github-24](https://github.com/primer/octicons/blob/main/icons/mark-github-24.svg)
from Primer Octicons. The SVG path is embedded in an Android vector drawable.
The [MIT license](app/src/main/assets/Octicons-LICENSE.txt) accompanies the app.

The bundled INT8 weights are produced by the NumPy training script. The optional
Colab experiment downloads its own dependencies and base model separately.
Those weights and services are not distributed in the Android application.
