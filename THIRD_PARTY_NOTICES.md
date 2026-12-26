# Third-Party Notices

PicoCU (`Lethewind/picocu`) is licensed under the MIT License (see [LICENSE](LICENSE)).

Because Android APK packaging (`app/build.gradle`) excludes duplicate `META-INF/LICENSE*` and `META-INF/NOTICE*` resource entries to avoid merge collisions, this file lists the third-party open-source components used at runtime, build time, and test time, and is distributed alongside every source and binary release.

## Android Runtime Dependencies

| Component | Coordinate / Package | Version | License | Source |
|---|---|---|---|---|
| kotlinx.coroutines (Android) | `org.jetbrains.kotlinx:kotlinx-coroutines-android` | `1.11.0` | Apache-2.0 | https://github.com/Kotlin/kotlinx.coroutines |
| kotlinx.serialization (JSON) | `org.jetbrains.kotlinx:kotlinx-serialization-json` | `1.8.0` | Apache-2.0 | https://github.com/Kotlin/kotlinx.serialization |
| Kotlin Standard Library | `org.jetbrains.kotlin:kotlin-stdlib` (via Kotlin Gradle Plugin) | `2.4.21` | Apache-2.0 | https://github.com/JetBrains/kotlin |

## Build & Test Dependencies

| Component | Coordinate / Package | Version | License | Source |
|---|---|---|---|---|
| Android Gradle Plugin | `com.android.tools.build:gradle` | `9.5.0` | Apache-2.0 | https://android.googlesource.com/platform/tools/base |
| Kotlin Gradle Plugin | `org.jetbrains.kotlin:kotlin-gradle-plugin` | `2.4.21` | Apache-2.0 | https://github.com/JetBrains/kotlin |
| Kotlin Serialization Plugin | `org.jetbrains.kotlin:kotlin-serialization` | `2.4.21` | Apache-2.0 | https://github.com/JetBrains/kotlin |
| Gradle Wrapper | `gradle-wrapper.jar` (Gradle 9.4.1) | `9.4.1` | Apache-2.0 | https://github.com/gradle/gradle |
| JUnit 4 | `junit:junit` | `4.13.2` | EPL-1.0 | https://github.com/junit-team/junit4 |
| kotlinx.coroutines Test | `org.jetbrains.kotlinx:kotlinx-coroutines-test` | `1.11.0` | Apache-2.0 | https://github.com/Kotlin/kotlinx.coroutines |

## Host Python Tools (`bin/`, `mcp/`, `qa/`)

- **Zero required third-party dependencies**: `bin/pico-cu`, `bin/pico-qa`, `bin/pico-type`, `bin/pico-copilot-bridge`, `mcp/`, and `qa/` run exclusively on the Python 3 standard library.
- **Optional enhancement**: `qa/reporter.py` optionally imports [Pillow](https://github.com/python-pillow/Pillow) (MIT-CMU / HPND license) when installed in the user's Python environment to compute pixel-level diff overlays. Pillow is not bundled or redistributed by PicoCU.

## Apache License 2.0 Notice

Components licensed under the Apache License, Version 2.0 are distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. Full license text: https://www.apache.org/licenses/LICENSE-2.0

## No Bundled Proprietary SDKs or Assets

PicoCU does not bundle or redistribute any PICO proprietary SDKs, system APKs, proprietary fonts, or third-party trademarked media assets.
