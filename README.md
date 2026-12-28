# PicoCU v0.6.4

[简体中文](README.zh-CN.md)

## What it is

PicoCU connects Python automation and a screen assistant to Android apps on a PICO headset. **Its accessibility service can read and control other apps.** Use a test profile and stop control from the device when needed.

## Demo

The diagram below shows the local test setup. A recorded demo awaits headset testing and permission to publish footage.

## Status

Debug preview, versionCode 12. Targets PICO OS 6.4 and Android API 32+ including emulators. This version has host and JVM regression coverage. Headset, emulator and other XR device validation are pending.

## Quick start

Use an authorized USB test device, set `USB_SERIAL` to its ADB identifier and follow the build prerequisites below.

```bash
./gradlew --offline assembleDebug
adb -s "$USB_SERIAL" install -r app/build/outputs/apk/debug/app-debug.apk
./bin/pico-cu --target local --serial "$USB_SERIAL" open-settings
```

Enable PicoCU in accessibility settings, open an app and check the authenticated bridge. With the debug APK the CLI can obtain the device token through ADB and save it locally (0600 on Unix).

```bash
./bin/pico-cu --target local --serial "$USB_SERIAL" status
```

## Features and limits

Inspect windows and trees, act on snapshot-bound references, run batches, compare frames, sync clipboard text and test APK installs. Window capture requires API 34+. Immersive surfaces can yield empty or transparent frames. Experimental `pico-xr` uses the system's current capture mode. Aspect ratio estimates window or field of view. Code pairing and encrypted LAN remain planned.

## Architecture

```mermaid
flowchart LR
    CLI --> ADB
    MCP --> ADB
    QA --> ADB
    ADB --> PicoCU
    PicoCU --> AccessibilityService
    PicoCU -->|Copilot| Backend
```

Local ADB forwards host port 18767 to the device loopback service on 18765. An optional Windows SSH relay uses `PICOCU_SSH_HOST` with explicit `--target pico`, `pico-lan` or `emulator`. [Architecture roadmap](docs/ARCHITECTURE.md) · [CLI reference](docs/CLI.md)

## CLI, MCP and QA

After `status`, export `PICOCU_TOKEN_FILE` pointing to the resulting `picocu-local.token` in your configuration directory. Run the stdio command from your MCP client, or use EOF to end an interactive run.

```bash
./bin/pico-cu --serial "$USB_SERIAL" tree --interactive
export PICOCU_URL=http://127.0.0.1:18767
python3 mcp/picocu_mcp.py
```

```bash
./bin/pico-qa audit --url "$PICOCU_URL" --out qa-output/audit.html
```

See [MCP](docs/MCP.md) and [QA](docs/QA.md) for request examples and offline reporting.

## Security and privacy

LAN starts disabled. `lan-bootstrap` enables plaintext HTTP on port 18768, synchronizes the token and grants install permission. Use only an isolated, trusted network. Sensitive-screen detection can block control and screenshots. Use Stop on the device. Resume on-device or through authenticated loopback. Preview Copilot context before sending to the selected backend. Native captures can remain in the gallery. [Security policy](SECURITY.md) · [Copilot](docs/COPILOT_DESIGN.md)

## App integration

DebugBridge reads redacted diagnostics from compatible debug providers such as BiliSpace. Install the provider and allow access. Updates require matching signing certificates. Fresh installs and automatic confirmation are restricted to `dev.lethewind.*`.

## Build and test

Use JDK 21, SDK 37, Build Tools 37.0.0, the Gradle wrapper and Python 3.13 for tests. Offline builds require the cached distribution and dependencies. Device commands require ADB. Keep `bin/` and `mcp/` together.

```bash
python3 -B -m unittest discover -s tests
python3 -B tools/oss_preflight.py
./gradlew --offline test lintDebug assembleDebug
```

## Troubleshooting

For local XR capture, `BRIDGE_UNREACHABLE` means the forwarded port refused the connection. `BRIDGE_CONNECTION_CLOSED` means the connection closed before a complete response arrived. Check `bridge.phase` and `bridge.forwardMapping`. If the mapping matches, verify PicoCU and its accessibility service on the headset, then run `health` with the same serial. If the connection closed during `action`, check the album before trying again. [CLI diagnostics](docs/CLI.md)

Check ADB authorization and accessibility settings first. For `ACCESSIBILITY_WINDOWS_EMPTY`, wake and unlock the device, open an app and retry. Re-enable the service if needed. Inspect `serviceLifecycle` via `health`. For LAN, check the toggle, network and token. For installation, check permission, package and signer. To upgrade, point `PICOCU_CONFIG_DIR` at your existing directory and select the relay explicitly if used. To uninstall, disable LAN and accessibility, rotate the token, revoke ADB authorizations, remove host credentials, captures and reports, then uninstall the app.

## Contributing and license

Community project independent of PICO and Google. Trademarks belong to their owners. [Contribute](CONTRIBUTING.md) · [Conduct](CODE_OF_CONDUCT.md) · [MIT](LICENSE) · [Third-party notices](THIRD_PARTY_NOTICES.md) · [Changes](CHANGELOG.md) · [Release checklist](docs/OPEN_SOURCE_CHECKLIST.md)
