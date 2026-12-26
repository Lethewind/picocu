# Security Policy

## Upfront Accessibility & Wireless Risk Notice

PicoCU runs an Android `AccessibilityService` (`dev.lethewind.picocu`) that can inspect 2D application window trees, capture screenshots, inject gestures/text, and install APKs when explicitly enabled by the headset wearer. Please understand the built-in boundaries before enabling it:

1. **LAN wireless bridge is OFF by default**: Remote LAN access (`0.0.0.0:18768` / UDP `18769`) stays disabled on fresh installs until you explicitly enable it via authenticated ADB (`pico-cu lan-bootstrap`) or the on-headset console.
2. **Automatic sensitive screen blocking (`SensitiveScreenGuard`)**: Password fields, OTP prompts, lock screens, payment/banking apps, system installers/settings, and user-configured blocklists are automatically blocked (`403 SENSITIVE_SCREEN_BLOCKED`) from screenshots and remote control, and redacted from UI trees and events. Custom-drawn views without standard Android hints remain a residual risk—use the user blocklist and on-screen indicator to supplement protection.
3. **Instant Emergency Stop**: Wearers can halt all remote and AI actions immediately from the on-headset indicator, companion window, or hardware keys. Once stopped, resuming is strictly restricted to on-headset UI or loopback `127.0.0.1` (LAN calls to `/v1/safety/resume` always receive `403 LOOPBACK_ONLY`).
4. **Current v0.5.0 LAN transport scope**: In `v0.5.0`, the LAN HTTP bridge enforces RFC 1918 private-IP peer checks, constant-time 256-bit Bearer token auth, `Host`/`Origin`/`Referer` checks, and V2 challenge-response HMAC-SHA256 UDP discovery, **over plaintext HTTP on your local network**. Only enable LAN on a trusted private network (or use ADB loopback `127.0.0.1:18765`). Mutual TLS certificate pinning and 6-digit SAS pairing are tracked for `v1.0.0` (see [docs/SECURITY.md](docs/SECURITY.md)).

## Supported Versions

| Version | Supported |
|---|---|
| `0.5.x` | Yes |
| `< 0.5.0` | No (pre-open-source development snapshots) |

## Reporting a Vulnerability

**Please do not report security vulnerabilities through public GitHub issues, discussions, or pull requests.**

1. Use **GitHub Private Vulnerability Reporting** ("Security" → "Report a vulnerability") on `https://github.com/Lethewind/picocu`.
2. Include the affected component (`app/`, `bin/`, `mcp/`, `qa/`), PicoCU version/commit, reproduction steps or proof-of-concept, and impact assessment.
3. **Never** attach real user screenshots, live Bearer tokens, API keys, or personal account data.

### Response Targets

- **Acknowledgment**: within 3 business days.
- **Critical / P0 mitigation or fix plan**: within 7 calendar days.
- **Credential or signing-key exposure**: affected credentials/releases will be revoked and disclosed with upgrade/migration instructions.

## Threat Model & Full Security Specification

For the full threat model, defense-in-depth matrix, APK signer binding design, TLS/SAS pairing protocol, and acceptance test matrix, see [docs/SECURITY.md](docs/SECURITY.md).
