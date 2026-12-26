# Contributing to PicoCU

Thank you for your interest in contributing to **PicoCU** (`Lethewind/picocu`)!

## Code of Conduct

All participants are expected to follow our [Code of Conduct](CODE_OF_CONDUCT.md).

## Inbound License

By submitting a pull request or patch, you agree that your contributions will be licensed under the project's [MIT License](LICENSE). No separate CLA is required for v0.5.x.

## Development Environment

- **Host CLI / MCP / QA**: Python 3.8+ (zero third-party dependencies required).
- **Android Headset App**: JDK 17–21 and Android SDK (compileSdk 37 / build-tools 37.0.0 / targetSdk 35 / minSdk 32).

## Local Verification Before Opening a PR

Run the full host test suite, Android unit tests, and privacy/documentation checks before submitting:

```bash
# 1. Host Python unit tests (CLI, MCP, QA, Copilot Bridge, v0.4/v0.5 contracts)
python3 -m unittest discover -s tests -v

# 2. Android unit tests & debug APK build
./gradlew :app:testDebugUnitTest :app:assembleDebug

# 3. Privacy, secret-leak, and bilingual README consistency check
python3 scripts/check_privacy.py
```

## Documentation & Privacy Rules

1. **Bilingual README sync**: `README.md` (English) and `README.zh-CN.md` (Simplified Chinese) must keep identical H2 (`##`) section counts, structure, commands, and release versions. CI enforces this via `scripts/check_privacy.py`.
2. **Documentation IPs & placeholders**: Never commit real LAN IP addresses, personal home paths, device serial numbers, or real credentials. Use `127.0.0.1` or RFC 5737 documentation ranges (`192.0.2.0/24`, `198.51.100.0/24`, `203.0.113.0/24`) and RFC 2606 domains (`example.com`, `*.example`).
3. **Security guardrails**: Changes touching `SensitiveScreenGuard`, `EmergencyStopManager`, `LanAuthManager`, `LocalHttpServer`, `ApkInstaller`, or `DebugBridgeClient` must include unit tests covering negative/adversarial cases.

## Reporting Security Issues

Please **do not** report security vulnerabilities in public GitHub issues. Follow [SECURITY.md](SECURITY.md) to report privately.
