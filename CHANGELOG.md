# Changelog

## 0.6.4

- Android version code 12. Shared CLI and MCP health diagnostics cover empty
  windows, binding loss and recovery guidance on older devices.
- MCP supports explicit local ADB native XR screenshots, original and returned
  dimensions, capture hints, bounded output and structured failure stages.
- Local XR capture probes the bridge before clicking. CLI and MCP report refused
  or closed connections, forward mappings and one safe retry. MCP health accepts
  the same local target and serial. An uncertain click is never replayed.
- The signed Copilot webhook validates request types, session resets and
  action proposals. Errors omit process output.
- The CLI defaults to local ADB. Set `PICOCU_SSH_HOST` and choose an explicit
  relay target to keep using a Windows relay. Set `PICOCU_CONFIG_DIR` to your
  existing directory to reuse its files. Keep the CLI and `mcp/` together.
- Credential previews use a short SHA-256 fingerprint. Discovery caches only
  a unique authenticated device. Existing endpoint caches refresh on first use.
- The Android listener enforces JSON for buffered bodies and limits connections
  and failed authentication. Install callbacks check the action and session.
- Added offline privacy checks, binary checksums and third-party notices.
