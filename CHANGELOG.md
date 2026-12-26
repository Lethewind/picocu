# Changelog

All notable changes to **PicoCU** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.5.0] - 2026-12-26

First public open-source release of **PicoCU** (`Lethewind/picocu`), bringing together the Spatial App Automated QA Framework, Zero-Dependency MCP Server for AI Agents, and Zero-ADB Wireless Bridge & Spatial Console.

### Highlights

- **Spatial App Automated QA Framework (`pico-qa`)**
  - Pure Python stdlib suite (`qa/auditor.py`, `qa/recorder.py`, `qa/replayer.py`, `qa/reporter.py`, `bin/pico-qa`).
  - 5-rule spatial layout static auditor (`zero_size_interactive`, `window_clipping`, `small_touch_target`, `clickable_overlap`, `missing_a11y_label`).
  - Semantic event recording & cross-size adaptive replay (`id` > `desc` > `text` > `contains` > `ref` > window-relative `rel_x`/`rel_y`), with `schema_version=1` contract validation and input redaction by default.
  - Self-contained offline single-file HTML visual reports with P1/P2 bounding-box overlays, baseline visual diff (stdlib SHA-256/dimensions + optional Pillow pixel diff), strict CSP, and `--fail-on-p1` / `--fail-on-diff` CI gates.

- **MCP Server for AI Agents (`picocu-mcp`) & Cross-Machine Text Injection (`pico-type`)**
  - Zero-dependency JSON-RPC 2.0 stdio MCP server (`2024-11-05`) supporting both NDJSON and `Content-Length` framing for Claude Code, Codex CLI, Gemini/Antigravity, and custom MCP clients.
  - Full perception and control toolset: `picocu_health`, `picocu_windows`, `picocu_tree`, `picocu_events`, `picocu_screenshot` (native MCP image blocks + Skydive diff/zoom), `picocu_zoom_region`, `picocu_run_steps`, `picocu_click`, `picocu_type`, `picocu_push_text`, `picocu_gesture`, `picocu_scroll`, `picocu_global`, `picocu_wait`, `pico_wait_stable`, `pico_clipboard`, `picocu_launch`, `picocu_package`, and opt-in `picocu_install`.
  - `bin/pico-type` pushes UTF-8/CJK text, long URLs, stdin, or host clipboard straight into the headset's focused input field.

- **Zero-ADB Wireless Bridge, Skydive Engine & Spatial Console v0.5**
  - Direct local ADB (`127.0.0.1:18765`) + opt-in RFC 1918 LAN bridge (`0.0.0.0:18768`, disabled by default) with V2 challenge-response HMAC-SHA256 UDP discovery (`18769`) and streaming SHA-256 verified APK installation.
  - `POST /v1/wait_stable` (`pico-cu wait-stable` / `pico_wait_stable`) for deterministic UI tree stabilization without hardcoded sleeps.
  - Controlled bidirectional wireless clipboard sync (`GET`/`POST /v1/clipboard`, `GET /v1/clipboard/outbox`, `POST /v1/clipboard/ack`, `pico-cu clipboard get|set|watch`) with regex credential redaction, `EXTRA_IS_SENSITIVE` support, and ANSI/BiDi/NUL sanitization.
  - Skydive on-device acceleration: `POST /v1/run_steps` atomic batch execution with per-step guardrails & `axVerified` observation, `GET /v1/tree?sinceSnapshot=<id>` incremental tree diffs, and `GET /v1/screenshot?diff=true&zoom=x,y,w,h` 64×64 tile visual diff + lossless region zoom.
  - Spatial glassmorphic dual-column console (`MainActivity`), PICO OS 6.x side-by-side spatial companion window (`CopilotCompanionActivity`), multi-turn Live Screen Copilot with user-supplied OpenAI / Anthropic / Webhook / local-rules bridge (`bin/pico-copilot-bridge`), and DebugBridge v1 cross-app read-only diagnostics.

- **Security Hardening & Open-Source Hygiene**
  - Mandatory constant-time Bearer Token auth on both loopback and LAN listeners; `Origin` / `Referer` / `Host` / `Content-Type` anti-CSRF & DNS-rebinding guards; per-IP auth failure rate limiting and connection caps.
  - `SensitiveScreenGuard` auto-blocks lockscreen, password inputs, OTP fields, payment/banking windows, system installers/settings, and user blocklists (`403 SENSITIVE_SCREEN_BLOCKED`), with NFKC/zero-width/homoglyph normalization.
  - Hardware & overlay Emergency Stop (`423 CONTROL_STOPPED`), strictly resumable only from on-headset UI or loopback `127.0.0.1` (`403 LOOPBACK_ONLY` over LAN).
  - Generalized `bin/pico-cu` CLI using `PICOCU_CONFIG_DIR` / `XDG_CONFIG_HOME` / `~/.config/picocu` and direct local ADB/LAN by default, with optional SSH relay via `PICOCU_RELAY_HOST`.
  - Added MIT `LICENSE`, `THIRD_PARTY_NOTICES.md`, `CONTRIBUTING.md`, `CODE_OF_CONDUCT.md`, `SECURITY.md`, bilingual READMEs, `scripts/check_privacy.py`, and GitHub Actions CI.
