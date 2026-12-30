# PicoCU v0.6.5 third-party notices

PicoCU's own code uses [MIT](LICENSE). The Android runtime libraries retain their
upstream licenses. The app bundles the [Apache License 2.0](app/src/main/assets/licenses/Apache-2.0.txt)
and [attribution](app/src/main/assets/licenses/NOTICE.txt) under `assets/licenses/`.
The packaging rules merge dependency license and notice resources.

| Scope | Resolved module or tool | Version | License | Source |
|---|---|---|---|---|
| Android | org.jetbrains.kotlin:kotlin-stdlib | 2.4.21 | Apache-2.0 | [Kotlin](https://github.com/JetBrains/kotlin) |
| Android | org.jetbrains:annotations | 23.0.0 | Apache-2.0 | [JetBrains annotations](https://github.com/JetBrains/java-annotations) |
| Android | org.jetbrains.kotlinx:kotlinx-coroutines-android, kotlinx-coroutines-core-jvm | 1.11.0 | Apache-2.0 | [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) |
| Android | org.jetbrains.kotlinx:kotlinx-serialization-json, kotlinx-serialization-json-jvm, kotlinx-serialization-core-jvm | 1.8.0 | Apache-2.0 | [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) |
| Tests | org.jetbrains.kotlinx:kotlinx-coroutines-test, kotlinx-coroutines-test-jvm | 1.11.0 | Apache-2.0 | [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) |
| Optional host QA | Pillow (externally supplied, tested version) | 12.2.0 | MIT-CMU | [Pillow](https://github.com/python-pillow/Pillow) |
| Tests | junit:junit | 4.13.2 | EPL-1.0 | [JUnit](https://github.com/junit-team/junit4) |
| Tests | org.hamcrest:hamcrest-core | 1.3 | BSD-3-Clause | [Hamcrest](https://github.com/hamcrest/JavaHamcrest) |
| Build | com.android.tools.build:gradle | 9.5.0 | Apache-2.0 | [Android tools](https://android.googlesource.com/platform/tools/base/) |
| Build | org.jetbrains.kotlin:kotlin-gradle-plugin, org.jetbrains.kotlin:kotlin-serialization | 2.4.21 | Apache-2.0 | [Kotlin](https://github.com/JetBrains/kotlin) |
| Build | Gradle distribution, wrapper JAR and launch script | 9.8.2 | Apache-2.0 | [Gradle](https://github.com/gradle/gradle) |

The Gradle wrapper and script are Copyright the original authors, distributed
under Apache-2.0. Preserve the headers in `gradlew`. The Android SDK, JDK,
Python interpreter, ADB, optional FFmpeg, SSH, PowerShell, clipboard tools and
optional QA image library are operator-supplied tools. The host tools require
only the Python standard library. The APK contains no PICO SDK or system apps.

The checked-in visual assets are Android XML drawables in `app/src/main/res/drawable/`.
The project uses platform fonts. No recorded video, device screenshot, logo pack,
test account dump or audio is included. Record provenance and obtain rights
confirmation for all contributed assets before public distribution.

To reproduce the dependency inventory, run `./gradlew --offline :app:dependencies --configuration debugRuntimeClasspath`
and repeat with `debugUnitTestRuntimeClasspath`. The [checksum inventory](gradle/dependencies.sha256)
covers the wrapper, declared build plugins and the resolved runtime and test JARs.
