# PicoCU (`v0.5.0`)

**English** | [简体中文](README.zh-CN.md)

**Spatial App Automated QA Testing Framework · Zero-Dependency MCP Server for AI Agents · Zero-ADB Wireless Bridge & Spatial Console** for PICO OS / Android XR headsets (and Android 12+ emulators).

> **Independent Community Project Notice**  
> PicoCU (`Lethewind/picocu`) is an independent open-source community project. It is **not affiliated with, sponsored by, or endorsed by PICO, Google, or any hardware vendor**.
>
> **Accessibility & Security Boundary (Read Before Enabling)**  
> PicoCU uses an Android `AccessibilityService` (`dev.lethewind.picocu`) that can inspect 2D window UI trees, capture screenshots, inject clicks/gestures/text, and install APKs when you explicitly enable it. Built-in guardrails enforce:
> - **LAN wireless bridge is OFF by default** and requires explicit opt-in + Bearer token setup (`pico-cu lan-bootstrap` or on-headset toggle).
> - **Automatic sensitive screen blocking (`SensitiveScreenGuard`)** denies screenshots and control on password fields, OTP prompts, lock screens, payment/banking windows, system installers/settings, and user blocklists (`403 SENSITIVE_SCREEN_BLOCKED`).
> - **Instant Emergency Stop** halts all remote/AI actions immediately (`423 CONTROL_STOPPED`) and can only be resumed on-headset or via loopback `127.0.0.1` (`403 LOOPBACK_ONLY` over LAN).

---

## 1. What It Is

PicoCU is a cross-app **Computer Use**, **Spatial UI QA Automation**, and **On-Device Companion** toolkit for PICO OS and Android XR devices:

- **On-headset app (`app/`, `dev.lethewind.picocu`)**: Native Kotlin Android `AccessibilityService` exposing an authenticated loopback (`127.0.0.1:18765`) and opt-in RFC 1918 LAN (`0.0.0.0:18768`) HTTP API, paired with a spatial glassmorphic console, side-by-side spatial companion window, Skydive acceleration engine, and DebugBridge v1 cross-app diagnostics.
- **Zero-dependency Python host suite (`bin/`, `mcp/`, `qa/`)**: Pure Python 3 standard library tools (`pico-qa`, `picocu_mcp.py`, `pico-cu`, `pico-type`, `pico-copilot-bridge`) requiring zero `pip install` steps.

---

## 2. Highlights & Demo

### Three Core Open-Source Pillars

1. **Spatial App Automated QA Framework (`pico-qa`)**
   - Record real interactions into semantic JSON v1 flows (`id` > `desc` > `text` > `contains` > `ref` > window-relative `rel_x`/`rel_y`) that replay cleanly across resized spatial windows.
   - Static 5-rule spatial layout auditor (`zero_size_interactive`, `window_clipping`, `small_touch_target`, `clickable_overlap`, `missing_a11y_label`) built for ray/hand-tracking XR ergonomics.
   - Generates **offline single-file HTML visual reports** with P1/P2 bounding-box overlays, baseline visual diff (stdlib SHA-256/dimensions + optional Pillow pixel diff), and CI gates (`--fail-on-p1`, `--fail-on-diff`).
2. **Zero-Dependency MCP Server for AI Agents (`picocu-mcp`)**
   - Standard **MCP `2024-11-05`** JSON-RPC 2.0 server over `stdio` (NDJSON + `Content-Length`) connecting **Claude Code**, **Codex CLI**, **Gemini / Antigravity**, or custom agents directly to a headset.
   - Native MCP `image` screenshot blocks with Skydive visual diff & lossless region zoom (`picocu_zoom_region`), batch execution (`picocu_run_steps`), deterministic UI settling (`pico_wait_stable`), controlled clipboard (`pico_clipboard`), and `bin/pico-type` cross-machine text injection.
3. **Zero-ADB Wireless Bridge & Spatial Console v0.5 (`pico-cu`)**
   - Direct local ADB (`127.0.0.1:18765`) and opt-in zero-ADB LAN control (`0.0.0.0:18768`) with V2 challenge-response HMAC-SHA256 UDP discovery (`18769`), streaming SHA-256 verified APK installs, and seamless ADB-to-LAN auto fallback.
   - Spatial glassmorphic dual-column console (`MainActivity`), PICO OS 6.x side-by-side spatial companion HUD (`CopilotCompanionActivity`), multi-turn Live Screen Copilot with user-supplied OpenAI / Anthropic / Webhook / local-rules bridge (`bin/pico-copilot-bridge`), and controlled outbox clipboard sync (`pico-cu clipboard watch`).

### Demo Workflow (60–90s End-to-End Flow)

> Note: Demo screencast assets will be published in GitHub Releases after clean-room device capture (see [docs/OPEN_SOURCE_CHECKLIST.md §6](docs/OPEN_SOURCE_CHECKLIST.md)). You can run the complete workflow locally right now:

```text
1. Unplug USB  -> pico-cu --target pico-lan doctor      (ADB offline, LAN authenticated)
2. Install APK -> pico-cu --target pico-lan install app-debug.apk --expected-pkg dev.lethewind.bilispace
3. Run QA Flow -> pico-qa replay examples/qa-flow.json --url http://192.0.2.10:18768 --out qa-output/report.html
4. Guard Check -> Open password screen -> screenshot/action denied with 403 SENSITIVE_SCREEN_BLOCKED
5. E-Stop      -> Tap Stop on headset -> remote requests immediately return 423 CONTROL_STOPPED
```

---

## 3. Release Status & Compatibility

- **Current Version**: `v0.5.0` (Public Beta / first open-source release).
- **Implemented in `v0.5.0`**:
  - Authenticated loopback & opt-in RFC 1918 LAN HTTP bridge, V2 HMAC UDP discovery, streaming SHA-256 APK install.
  - `SensitiveScreenGuard`, `EmergencyStopManager`, spatial glassmorphic console, PICO OS 6.x spatial companion window.
  - Skydive `POST /v1/run_steps`, `GET /v1/tree?sinceSnapshot=<id>`, `GET /v1/screenshot?diff=true&zoom=...`, `POST /v1/wait_stable`, `GET`/`POST /v1/clipboard`, clipboard outbox + `pico-cu clipboard watch`.
  - DebugBridge v1 (`GET /v1/debug/diagnostics`, `POST /v1/debug/diagnostics/reset`).
  - Zero-dependency `pico-qa` suite, `mcp/picocu_mcp.py`, `bin/pico-type`, `bin/pico-copilot-bridge`.
- **Planned for `v1.0.0`** (design documented in [docs/SECURITY.md](docs/SECURITY.md) & [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)):
  - Mutual TLS with certificate pinning on LAN, 6-digit SAS pairing flow, per-client scoped credentials, and removal of plaintext LAN HTTP.
- **Verification Matrix**:
  - **PICO OS 6.x headsets (API 34–36)**: Verified on real hardware (spatial companion window, wireless LAN bridge, QA replay, DebugBridge).
  - **Android 12–15 emulators (API 32–35)**: Verified via unit tests and ADB loopback (`TYPE_ACCESSIBILITY_OVERLAY` mode).
  - **Other Android XR headsets**: Untested; standard Android 12+ (`minSdk 32`) Accessibility APIs are used without root or hidden APIs.

---

## 4. Quick Start

### 1. Build & Install the Headset App

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 2. Enable Accessibility Service on the Headset

Open Accessibility Settings on the headset (or run `./bin/pico-cu open-settings`) and enable **PicoCU**.

### 3. Bootstrap Token & Optional LAN Wireless Mode (One-Time via USB/ADB)

```bash
# Syncs the 64-hex Bearer token via `adb shell run-as` into ~/.config/picocu/picocu.token (0600),
# enables the LAN bridge explicitly, and grants REQUEST_INSTALL_PACKAGES appops
./bin/pico-cu --target pico lan-bootstrap

# Discover headset over LAN (masks plaintext IP by default; pass --show-ip to display)
./bin/pico-cu --target pico-lan lan-discover

# Verify both ADB and LAN channels
./bin/pico-cu --target pico doctor
```

### 4. Run Your First Commands

```bash
./bin/pico-cu status
./bin/pico-cu windows
./bin/pico-cu tree --interactive
./bin/pico-cu shot -o qa-output/screen.png --mode window
```

Configuration defaults to `$PICOCU_CONFIG_DIR`, then `$XDG_CONFIG_HOME/picocu`, then `~/.config/picocu`. Remote SSH relaying is **disabled by default**; if your headset is attached to another machine, set `PICOCU_RELAY_HOST=relay-host` (or pass `--relay-host relay-host`).

---

## 5. Features & Limits

| Area | Supported in `v0.5.0` | Known Limits |
|---|---|---|
| **2D Spatial Windows** | Full window listing, `@ref` UI tree extraction, incremental diffs, clicks, UTF-8/CJK text input, gestures (`tap`/`double-tap`/`long-press`/`swipe`/`pinch`), `wait-stable`. | Custom-drawn canvases without Android accessibility semantics require coordinate/relative-ratio fallbacks. |
| **Immersive 3D / OpenXR Scenes** | Native PICO XR FOV capture (`--mode pico-xr` over ADB) and global navigation keys. | Pure OpenXR/Unity/Unreal 3D scenes do not expose Android Accessibility node trees; window screenshots may not capture 3D layers. |
| **Android API Levels** | `minSdk 32` (Android 12L), `targetSdk 35`, `compileSdk 37`. | `takeScreenshotOfWindow` requires Android 14+ (API 34); older APIs fall back to display capture when permitted by `SensitiveScreenGuard`. |
| **Wireless Transport** | Authenticated RFC 1918 LAN HTTP (`18768`) + V2 HMAC UDP discovery (`18769`). | Plaintext HTTP on LAN in `v0.5.0`—use only on trusted private networks or loopback ADB until TLS pinning lands in `v1.0.0`. |
| **No Root / No Hidden APIs** | Uses standard public Android Accessibility & PackageInstaller APIs only. | Does not bypass `FLAG_SECURE`, system lock screens, or OEM security prompts. |

---

## 6. Architecture

```mermaid
flowchart TB
    subgraph HOST["Host Workstation (Pure Python 3 Stdlib)"]
        QA["pico-qa\nAudit / Record / Replay / HTML Report"]
        MCP["mcp/picocu_mcp.py\nMCP 2024-11-05 (Claude / Codex / Gemini)"]
        CLI["bin/pico-cu & bin/pico-type\nDirect Local ADB / LAN + Optional Relay"]
        BR["bin/pico-copilot-bridge\nSigned LAN Webhook (OpenAI / Anthropic / Rules)"]
    end

    subgraph DEVICE["Headset App (dev.lethewind.picocu)"]
        HTTP["LocalHttpServer\n127.0.0.1:18765 & opt-in LAN :18768"]
        GUARD["SensitiveScreenGuard & EmergencyStopManager"]
        CORE["ActionExecutor / StepBatchExecutor\nUiTreeExtractor / TreeDiffEngine\nScreenshotCapture / ScreenDiffTracker\nApkInstaller / ClipboardOutbox"]
        UI["Spatial Glass Console & Companion HUD"]
        DBG["DebugBridgeClient (v1)"]
    end

    APP["Target Spatial App\n(e.g. BiliSpace Debug)"]

    QA --> HTTP
    MCP --> HTTP
    CLI --> HTTP
    HTTP --> GUARD --> CORE
    UI --> GUARD
    UI -. "Signed POST /ask" .-> BR
    HTTP --> DBG --> APP
```

Detailed design docs:
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — layered architecture and contracts
- [docs/SECURITY.md](docs/SECURITY.md) — threat model, guardrails, and `v1.0` TLS/SAS roadmap
- [docs/COPILOT_DESIGN.md](docs/COPILOT_DESIGN.md) — on-device safety indicator, emergency stop, and companion copilot
- [docs/MCP.md](docs/MCP.md) — full MCP tool reference, `pico-type`, and `pico-copilot-bridge`
- [docs/QA.md](docs/QA.md) — `pico-qa` audit rules, flow JSON v1 schema, and HTML reporter

---

## 7. CLI, MCP & Spatial QA Examples

### CLI (`bin/pico-cu` & `bin/pico-type`)

```bash
# Deterministic UI wait, Skydive batch steps, visual diff, and wireless clipboard sync
./bin/pico-cu --target pico-lan wait-stable --stable-ms 400 --timeout 5000
./bin/pico-cu --target pico-lan run-steps --file examples/steps.json
./bin/pico-cu --target pico-lan shot -o qa-output/zoom.png --zoom 100,200,400,300
./bin/pico-cu --target pico-lan clipboard watch --client-id workstation

# Push text, URLs, or host clipboard straight into the headset's focused input
PICOCU_URL="http://192.0.2.10:18768" PICOCU_TOKEN_FILE="$HOME/.config/picocu/picocu.token" \
  ./bin/pico-type --clipboard --submit
```

### MCP Server (`mcp/picocu_mcp.py`)

Register in Claude Code, Codex CLI, or Antigravity (full configs in [docs/MCP.md](docs/MCP.md) and [examples/mcp.json](examples/mcp.json)):

```bash
claude mcp add picocu \
  -e PICOCU_URL="http://192.0.2.10:18768" \
  -e PICOCU_TOKEN_FILE="$HOME/.config/picocu/picocu.token" \
  -- python3 /path/to/picocu/mcp/picocu_mcp.py
```

### Spatial App Automated QA (`bin/pico-qa`)

```bash
# 1. Single-screen spatial layout audit + annotated offline HTML report
./bin/pico-qa audit \
  --url http://192.0.2.10:18768 \
  --token-file ~/.config/picocu/picocu.token \
  --pkg com.example.spatialapp \
  --out qa-output/audit.html \
  --fail-on-p1

# 2. Record semantic flow -> Replay with visual regression baseline
./bin/pico-qa record --url http://127.0.0.1:18765 --pkg com.example.spatialapp --duration 30 --out recordings/smoke.json
./bin/pico-qa replay examples/qa-flow.json \
  --url http://127.0.0.1:18765 \
  --baseline ./baselines/v1 \
  --report-json qa-output/run_report.json \
  --out qa-output/report.html \
  --fail-on-diff
```

---

## 8. Security & Privacy

- **Default-off LAN & RFC 1918 boundary**: LAN HTTP (`18768`) and UDP discovery (`18769`) are disabled by default and reject non-RFC 1918 / non-loopback peers with `403`.
- **Constant-time auth & anti-CSRF**: Both loopback and LAN ports require `Authorization: Bearer <64-hex-token>` verified with `MessageDigest.isEqual`; requests with browser `Origin`, cross-site `Referer`, or non-IP/non-localhost `Host` headers are rejected with `403`.
- **Sensitive Screen Guard**: Automatically blocks screenshots and actions on lock screens, password/OTP inputs, payment/banking apps, system installers/settings, and custom user blocklists, and redacts sensitive fields from UI trees and events.
- **Emergency Stop**: Triggered via on-headset overlay, companion HUD, hardware keys, or `pico-cu safety stop`; persists across restarts and can only be resumed locally on-headset or via loopback `127.0.0.1`.
- **Zero telemetry & strict redaction**: No built-in analytics or crash uploads; `allowBackup=false`; backend API keys use Android Keystore AES-256-GCM; CLI/QA/MCP redact tokens, cookies, and private IPs from logs and reports.

See [SECURITY.md](SECURITY.md) for vulnerability reporting and [docs/SECURITY.md](docs/SECURITY.md) for the full threat model.

---

## 9. App Integration & Ecosystem

### DebugBridge v1 (Zero-ADB App Diagnostics)

Debug builds of allowlisted spatial apps can expose a read-only `ContentProvider` (`content://<pkg>.diagnostics`) returning sanitized `summary`, `events`, and `last_crash` JSON payloads over `GET /v1/debug/diagnostics`, eliminating `adb logcat` during wireless QA runs:

```bash
./bin/pico-cu --target pico-lan diagnostics --pkg dev.lethewind.bilispace --kind summary
```

### Related Open-Source Projects

- **[BiliSpace](https://github.com/Lethewind/bilispace)** — Spatial Bilibili client for PICO OS / Android XR, integrating DebugBridge v1 and serving as PicoCU's reference spatial QA & wireless automation target.
- **[pico-type](https://github.com/Lethewind/pico-type)** — Lightweight cross-machine text & clipboard input companion for PICO headsets.

---

## 10. Build & Test

### Prerequisites

- **Python**: 3.8 – 3.12 (no third-party packages required; optional `Pillow` for pixel-level QA diffs).
- **Android**: JDK 21 (compatible with JDK 17+) and Android SDK (`compileSdk 37`, `build-tools 37.0.0`).

### Run All Checks

```bash
# 1. Host Python unit test suite (CLI, MCP, QA, Copilot Bridge, v0.4/v0.5 contracts)
python3 -m unittest discover -s tests -v

# 2. Android unit tests and debug APK build
./gradlew :app:testDebugUnitTest :app:assembleDebug

# 3. Privacy, secret-leak, and bilingual README consistency check
python3 scripts/check_privacy.py
```

---

## 11. Troubleshooting

- **Accessibility service shows disconnected**: Re-open Android Accessibility Settings (`./bin/pico-cu open-settings`), toggle **PicoCU** off and on, and check `./bin/pico-cu doctor`.
- **LAN discovery returns 0 devices**: Confirm the headset and workstation share the same RFC 1918 Wi-Fi subnet without AP client isolation, verify LAN is enabled in the headset console or via `pico-cu lan-bootstrap`, and verify the token in `~/.config/picocu/picocu.token` matches the headset.
- **`423 CONTROL_STOPPED` on remote calls**: Emergency Stop is active on the headset. Tap **Resume** on the headset UI or run `./bin/pico-cu --transport adb safety resume` over USB/loopback ADB (LAN resume is intentionally blocked with `403 LOOPBACK_ONLY`).
- **`403 SENSITIVE_SCREEN_BLOCKED`**: A protected window (password, payment, lockscreen, system installer/settings, or user-blocked app) is foregrounded. Dismiss it on-headset before retrying.
- **Wireless APK install fails**: Verify `canRequestPackageInstalls` is `true` in `pico-cu doctor`, or grant it once via `pico-cu lan-bootstrap` / headset system settings. `--auto-confirm` is intentionally restricted to allowlisted packages.

---

## 12. Contributing & License

- Contributions are welcome! Please read [CONTRIBUTING.md](CONTRIBUTING.md) and our [Code of Conduct](CODE_OF_CONDUCT.md) before opening a pull request.
- Licensed under the **MIT License** — see [LICENSE](LICENSE) and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
- **Trademark Notice**: PICO, Android, Google, Claude, and other names mentioned in documentation are trademarks of their respective owners. PicoCU is an independent community project with no official affiliation.
