# PicoCU MCP Server & `pico-type` Guide / 使用指南

`PicoCU` 提供零第三方依赖（纯 Python 标准库）的 **标准 MCP Server（JSON-RPC 2.0 over stdio，协议版本 `2024-11-05`）** 与 **跨机文字直输工具 `bin/pico-type`**，用于让任意多模态 AI Agent 或开发者电脑直接感知、操控 PICO OS / Android XR 头显。

`PicoCU` provides a zero-dependency (Python standard library only) **standard MCP Server (`2024-11-05`, JSON-RPC 2.0 over stdio)** and a **cross-machine text injection CLI (`bin/pico-type`)** to connect any AI coding/multimodal agent or workstation directly to a PICO OS / Android XR headset over LAN HTTP or a pluggable bridge command.

---

## 1. Architecture / 架构概览

```text
AI Agent (Claude Code / Codex / Antigravity / Custom MCP Client)
    │  stdio (JSON-RPC 2.0: NDJSON or Content-Length)
    ▼
mcp/picocu_mcp.py  ──►  mcp/client.py (Direct HTTP + Bearer Token | Subprocess Bridge)
                                              ▲
bin/pico-type (arg / stdin / clipboard) ──────┘
                                              │  HTTP /v1/* (LAN or local forward)
                                              ▼
                                 Headset PicoCU Service
```

- **Zero third-party dependencies**: works out of the box with Python 3.9+ (and compatible with Python 3.7+).
- **Clean stdio discipline**: MCP responses go strictly to `stdout` (`ensure_ascii=True`, bounded frame/response size; invalid or oversized `Content-Length` fails fast and terminates); diagnostics/logs go exclusively to `stderr` without raw tracebacks or secrets.
- **Dual framing**: auto-detects standard newline-delimited JSON (`NDJSON`) and LSP-style `Content-Length` framing.
- **Direct device API alignment (v0.3.0)**: all action tools call `POST /v1/action` directly (no legacy `/v1/action/<kind>` 404 fallback), track `snapshotId` for `@ref` safety, and mark on-screen UI content as untrusted data.

---

## 2. Environment Variables & Auth / 环境变量与鉴权

Token resolution follows strict unified precedence:
**Explicit argument (`--token-file` / `token=`) > Environment variable (`PICOCU_TOKEN`) > File env var (`PICOCU_TOKEN_FILE`)**.

| Variable | Default | Description |
|---|---|---|
| `PICOCU_URL` | `http://127.0.0.1:18765` | Target PicoCU HTTP base URL (e.g. `http://192.0.2.10:18768`). |
| `PICOCU_TOKEN` | *(unset)* | Bearer token sent via `Authorization: Bearer <token>`. Used when no explicit CLI `--token-file` is passed. |
| `PICOCU_TOKEN_FILE` | *(unset)* | Path to a file containing the Bearer token (first non-empty, non-`#` line). Used when neither explicit arg nor `PICOCU_TOKEN` is set. |
| `PICOCU_BRIDGE_CMD` | *(unset)* | Optional pluggable bridge command (overrides direct HTTP; communicates via JSON envelope over stdin/stdout). |
| `PICOCU_TIMEOUT` | `15` | Default HTTP request timeout in seconds (must be positive). |
| `PICOCU_RETRIES` | `2` | Retry count for idempotent `GET` requests on transient network/502-504 failures. |
| `PICOCU_MAX_SCREENSHOT_BYTES` | `10485760` | Maximum screenshot response payload size in bytes (10 MiB default). |
| `PICOCU_MCP_ALLOW_INSTALL` | `0` *(disabled)* | Set to `1` (or pass `--allow-install`) to expose and enable `picocu_install`. Disabled by default. |
| `PICOCU_MCP_APK_DIR` | *(unset)* | Optional directory restriction: when set, `picocu_install` only accepts `.apk` files whose real path lies inside this directory. |
| `PICOCU_INSTALL_ALLOWED_PKGS` | *(unset)* | Optional comma-separated package allowlist (supports `*` suffix, e.g. `com.example.*,dev.myapp`) for `picocu_install` with `autoConfirm=true`. |

> **Transport & Secret Security / 传输与密钥安全**:
> - Tokens containing whitespace or control characters (`\r`, `\n`, `\x00`, etc.) are rejected.
> - Sending a Bearer token over plaintext `http://` to public / non-RFC1918 hosts is refused (use `https://` outside loopback/LAN).
> - Plaintext tokens are never echoed in logs, stderr, exception messages, or MCP tool outputs (`[REDACTED]` is substituted automatically).

---

## 3. MCP Client Configuration / 客户端配置示例

Replace `/path/to/PicoCU`, `192.0.2.10`, and `/path/to/picocu.token` with your own values.

### Claude Code

CLI registration:

```bash
claude mcp add picocu \
  -e PICOCU_URL="http://192.0.2.10:18768" \
  -e PICOCU_TOKEN_FILE="/path/to/picocu.token" \
  -- python3 /path/to/PicoCU/mcp/picocu_mcp.py
```

Or in project `.mcp.json`:

```json
{
  "mcpServers": {
    "picocu": {
      "command": "python3",
      "args": ["/path/to/PicoCU/mcp/picocu_mcp.py"],
      "env": {
        "PICOCU_URL": "http://192.0.2.10:18768",
        "PICOCU_TOKEN_FILE": "/path/to/picocu.token"
      }
    }
  }
}
```

### Codex CLI (`~/.codex/config.toml`)

```toml
[mcp_servers.picocu]
command = "python3"
args = ["/path/to/PicoCU/mcp/picocu_mcp.py"]

[mcp_servers.picocu.env]
PICOCU_URL = "http://192.0.2.10:18768"
PICOCU_TOKEN_FILE = "/path/to/picocu.token"
```

### Antigravity (`mcp_config.json`)

```json
{
  "mcpServers": {
    "picocu": {
      "command": "python3",
      "args": ["/path/to/PicoCU/mcp/picocu_mcp.py"],
      "env": {
        "PICOCU_URL": "http://192.0.2.10:18768",
        "PICOCU_TOKEN_FILE": "/path/to/picocu.token"
      }
    }
  }
}
```

### Generic MCP Client (Direct Executable or Bridge Mode)

```json
{
  "command": "/path/to/PicoCU/mcp/picocu_mcp.py",
  "args": ["--url", "http://192.0.2.10:18768", "--token-file", "/path/to/picocu.token"]
}
```

Using a custom pluggable bridge command (e.g. tunnel wrapper):

```json
{
  "command": "python3",
  "args": ["/path/to/PicoCU/mcp/picocu_mcp.py"],
  "env": {
    "PICOCU_BRIDGE_CMD": "python3 /path/to/custom_bridge.py",
    "PICOCU_TOKEN_FILE": "/path/to/picocu.token"
  }
}
```

---

## 4. Exposed MCP Tools / 工具清单

All tool calls are strictly validated against each tool's `inputSchema` (unknown properties and loose string-to-boolean/integer coercions such as `"false"` are rejected). Screen perception outputs (`picocu_windows`, `picocu_tree`, `picocu_events`, `picocu_screenshot`) include explicit untrusted-content notices to guard against prompt injection from headset apps.

| Tool | Endpoint | Description |
|---|---|---|
| `picocu_health` | `GET /v1/health` (or `/v1/ping` when `pingOnly=true`) | Check bridge health, capabilities, and active window. |
| `picocu_windows` | `GET /v1/windows` | List spatial/interactive windows (`id`, `packageName`, `title`, `bounds`, `active`). |
| `picocu_tree` | `GET /v1/tree` | Dump UI tree with `@ref` handles and `snapshotId` (`windowId`, `pkg`, `interactiveOnly`, `allWindows`, `sinceSnapshot`, `format`). |
| `picocu_events` | `GET /v1/events` | Fetch recent accessibility events (`sinceMs`, `limit`). |
| `picocu_screenshot` | `GET /v1/screenshot` | Capture window/display screenshot (default `maxWidth=1280` with size cap; optional Skydive `diff`, `session`, `zoom` — auto-generates a stable `session` when `diff=true` omits it). Returns **native MCP `image` content block (`base64` + `mimeType`)** plus JSON metadata text (or metadata-only when `diff=true` returns HTTP `200` JSON `unchanged=true` or `304 Not Modified`). |
| `picocu_zoom_region` | `GET /v1/screenshot?zoom=x,y,w,h` | Capture a lossless local crop region (`x`, `y`, `w`, `h`) without downscaling (Skydive v0.4.0+). Returns native MCP `image` + metadata; returns `UNSUPPORTED_ENDPOINT` with fallback guidance on older v0.3.x headsets. |
| `picocu_run_steps` | `POST /v1/run_steps` | Execute a batch of safe action steps (`steps`, `stopOnError`, `observe`, `sinceSnapshot`) on Skydive v0.4.0+ headsets (`action` in `click`/`set_text`/`scroll`/`swipe`/`wait`/`global`). Reports `isError=true` on HTTP `200 ok=false`, `403`, or `423`; returns `UNSUPPORTED_ENDPOINT` advising single-step fallback on v0.3.x headsets. |
| `picocu_click` | `POST /v1/action` | Click or long-click a node by `@ref`/selector (`click_node`/`long_click_node`) or tap coordinates `(x, y)` (`tap`/`long_press`). Coordinates are preserved even with `windowId`/`pkg`/`index` and rejected if combined with node selectors. |
| `picocu_type` | `POST /v1/wait` + `POST /v1/action` | Enter UTF-8 text into a targeted node (`ref`+`snapshotId` or selector — waits and resolves exact `ref`+`snapshotId`, fails without falling back to focused field if unmatched) or into the focused field when no selector is given (`set_text`). |
| `picocu_push_text` | `POST /v1/action` | Inject host text/URL/clipboard string directly into the currently focused input box (`set_text`, `clear`, `submit`). |
| `picocu_gesture` | `POST /v1/action` | Dispatch native gestures: `tap`, `double_tap`, `long_press`, `swipe`, `pinch`. |
| `picocu_scroll` | `POST /v1/action` | Scroll a container by node selector (`scroll_forward` / `scroll_backward`); when no node selector is provided, automatically degrades to a safe directional `swipe` gesture across the active/target window bounds (aligned with device `ActionExecutor` requiring `query` for node scroll). |
| `picocu_global` | `POST /v1/action` | Trigger global action (`global`: `back`, `home`, `recents`, `notifications`, `quick_settings`, `take_screenshot`, `dismiss_notification_shade`). |
| `picocu_wait` | `POST /v1/wait` | Wait for a target node to appear or disappear (`gone`, `timeoutMs`, `pollMs`). |
| `pico_wait_stable` | `POST /v1/wait_stable` | Wait until the UI tree SHA-256 fingerprint stays unchanged for `stableMs` (default 400ms, capped at 10s), returning `elapsedMs`, `polls`, `treeHash`, and stabilized compact/json tree (v0.5.0+). |
| `pico_clipboard` | `GET` / `POST /v1/clipboard` | Controlled wireless clipboard sync protected by Bearer auth (`action="get"` with length cap & sensitive redaction; `action="set"` with optional `sensitive=true` attaching Android `EXTRA_IS_SENSITIVE`, v0.5.0+). |
| `picocu_launch` | `POST /v1/launch` | Launch an app by `package` (optional `activity`, `clearTask`). |
| `picocu_package` | `GET /v1/package?name=<pkg>` | Inspect installed package version/state on the headset. |
| `picocu_install` *(opt-in)* | `POST /v1/install` | Disabled by default (`PICOCU_MCP_ALLOW_INSTALL=1` or `--allow-install`). Stream-uploads a validated `.apk` (`PK\x03\x04` ZIP magic, optional `PICOCU_MCP_APK_DIR` jail) with automatic `X-Sha256` verification. |

### `picocu_install` Safety Guardrails / 装包安全策略

- **Disabled by default**: omitted from `tools/list` and rejected with `INSTALL_DISABLED` unless `PICOCU_MCP_ALLOW_INSTALL=1` or `--allow-install` is explicitly set.
- **File & path checks**: strictly requires `.apk` extension, verifies ZIP local header magic `PK\x03\x04`, and enforces real-path containment when `PICOCU_MCP_APK_DIR` (or `--apk-dir`) is configured.
- **Streaming upload & early-error handling**: streams in 64 KiB chunks while computing `X-Sha256`, and reads back early `401`/`413` HTTP rejections if the server closes the connection mid-upload.
- **`autoConfirm` policy**: defaults to `false`; enabling `autoConfirm=true` requires an explicit, valid `expectedPkg` and rejects protected system package prefixes (`android`, `com.android.*`, `com.picoxr.*`, etc.) unless permitted in `PICOCU_INSTALL_ALLOWED_PKGS`.

---

## 5. `bin/pico-type` Cross-Machine Text Injection / 跨机文字直输

Push text, long OAuth URLs, Chinese/Unicode strings, or your host clipboard directly into the headset's currently focused input field:

```bash
# 1. Direct argument (with env PICOCU_URL / PICOCU_TOKEN_FILE)
export PICOCU_URL="http://192.0.2.10:18768"
export PICOCU_TOKEN_FILE="/path/to/picocu.token"
./bin/pico-type "Hello PICO XR!"

# 2. Pipe a long URL from stdin and submit immediately
echo "https://example.com/device/activate?code=ABCD-1234" | ./bin/pico-type --clear --submit

# 3. Push host clipboard (auto-detects pbpaste / wl-paste / xclip / xsel / powershell)
./bin/pico-type --clipboard --submit

# 4. Explicit URL and token file flags with JSON output
./bin/pico-type \
  --url "http://192.0.2.10:18768" \
  --token-file "/path/to/picocu.token" \
  --clear --submit --json \
  "中文搜索测试"
```

---

## 6. Pluggable Bridge Protocol (`PICOCU_BRIDGE_CMD`) / 自定义桥接协议

When `PICOCU_BRIDGE_CMD` is set, `PicoCuClient` sends one JSON request object to the bridge command's `stdin` and reads one JSON response object from its `stdout`:

- **Request (`stdin`)**:
  ```json
  {
    "method": "GET",
    "path": "/v1/health",
    "query": {},
    "headers": {"Authorization": "Bearer ..."},
    "bodyBase64": null,
    "bodyFile": null,
    "timeout": 15.0
  }
  ```
- **Response (`stdout`)**:
  ```json
  {
    "status": 200,
    "headers": {"content-type": "application/json"},
    "bodyBase64": "eyJvayI6dHJ1ZX0="
  }
  ```

---

## 7. Host Bridge, Clipboard Sync & Skydive/CUA Primitives (v0.4–v0.5) / 主机桥接、受控剪贴板与高频无线原语

### `bin/pico-copilot-bridge` (Signed LAN Webhook Bridge)

Zero-dependency local daemon receiving signed `POST /ask`, `POST /session/reset`, `GET /health`, and `GET /capabilities` requests from the headset `WebhookBackend`:

- Binds strictly to `127.0.0.1` (default) or an explicit RFC1918 LAN IP via `--bind` (never `0.0.0.0` or public IPs).
- Enforces `X-PicoCU-Timestamp` (±300s skew window + exact-replay cache) and `X-PicoCU-Signature: sha256=<HMAC-SHA256>` (constant-time compare).
- Zero hardcoded upstream URLs, API keys, or default secrets; supports `--config` / `PICOCU_COPILOT_CONFIG`, explicit timeouts, and bounded 429/5xx backoff.
- Maintains bounded per-session sanitized multi-turn memory (default 6 turns, isolated by `sessionId` / target package) with `POST /session/reset` and `GET /capabilities`.
- Seamlessly falls back to the built-in zero-dependency local rule engine (`mode="local_rules"`) when no external upstream is configured.

```bash
# Mode 1: Forward to any OpenAI-compatible multimodal endpoint
# (bind 127.0.0.1 for local loopback, or your host's RFC1918 LAN IP)
export PICOCU_COPILOT_SECRET_FILE="/path/to/copilot-webhook.secret"
export OPENAI_API_KEY="sk-..."
./bin/pico-copilot-bridge \
  --bind 127.0.0.1 --port 18780 \
  --upstream-openai-url "https://api.example.com/v1" \
  --upstream-model "gpt-4o-mini"

# Mode 2: Forward to an Anthropic Messages multimodal endpoint
export ANTHROPIC_API_KEY="sk-ant-..."
./bin/pico-copilot-bridge \
  --bind 127.0.0.1 --port 18780 \
  --secret-file "/path/to/copilot-webhook.secret" \
  --upstream-anthropic-url "https://api.anthropic.com/v1" \
  --upstream-model "claude-sonnet-4-20250514"

# Mode 3: Delegate to a local custom subprocess (JSON stdin -> JSON stdout)
./bin/pico-copilot-bridge \
  --bind 127.0.0.1 --port 18780 \
  --secret-file "/path/to/copilot-webhook.secret" \
  --handler-cmd "python3 /path/to/my_local_handler.py"

# Mode 4: Built-in zero-dependency offline local rule engine (no upstream flags)
./bin/pico-copilot-bridge --bind 127.0.0.1 --port 18780 --secret-file "/path/to/copilot-webhook.secret"
```

### `bin/pico-cu` Wireless Automation & Controlled Clipboard Commands

```bash
# Wait for UI tree stabilization (replaces hardcoded sleeps in automation & QA flows)
./bin/pico-cu --target pico-lan wait-stable --stable-ms 400 --timeout 5000 --poll 100

# Controlled bidirectional clipboard sync (Bearer-protected, redacted reads, EXTRA_IS_SENSITIVE writes)
./bin/pico-cu --target pico-lan clipboard get --max-length 4096
./bin/pico-cu --target pico-lan clipboard set "one-time-code" --sensitive --label "OTP"

# Long-poll /v1/clipboard/outbox, strip NUL / ANSI / Unicode BiDi controls, write clipboard, then ack
./bin/pico-cu --target pico-lan clipboard watch --client-id my-laptop

# Skydive v0.4.0+ batch actions, incremental tree, and visual diff / lossless zoom
./bin/pico-cu --target pico-lan run-steps --file ./steps.json
./bin/pico-cu --target pico-lan tree --since 42
./bin/pico-cu --target pico-lan shot -o /tmp/diff.png --diff --session s1
./bin/pico-cu --target pico-lan shot -o /tmp/zoom.png --zoom 100,200,400,300
```

---

## 8. Running Tests / 运行测试

```bash
python3 -B -m unittest discover -s tests -p "test_*.py" -v
```
