# Changelog

## 0.6.5

- Android version code 13. The SSH handshake limit for relay targets is
  configurable with `--ssh-timeout` or `PICOCU_SSH_TIMEOUT` (5 to 120 seconds,
  default 30, previously fixed at 10). It is added to the time allowed for the
  remote command. MCP passes it to `PICOCU_BRIDGE_CMD`.
- Relay failures report a stage: `jump_host_timeout`, `relay_host_unreachable`,
  `forward_bind_failed`, `adb_target_offline` or `adb_unauthorized`. Output
  omits addresses, users and raw SSH messages. A failed SSH login no longer
  triggers a LAN attempt through the same relay.
- Windows report `windowId`, `parentWindowId`, `role` and `coordinateSpace`.
  Trees accept a `role` filter and window screenshots describe their window.
- Gestures, coordinate clicks and batch steps accept `windowId`. They are
  refused when the window is gone, uses local or unknown coordinates, is on
  another display or does not contain the point. Fallback taps and selectorless
  scrolls use the same check.
- `picocu_click` and batch steps no longer ignore `windowId` when given
  coordinates. These calls and `role` filters are refused on older devices.
- An explicit `windowId` takes precedence over `all` in `/v1/tree`.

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
