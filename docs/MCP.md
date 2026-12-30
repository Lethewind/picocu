# PicoCU v0.6.5 MCP Server & `pico-type` Guide / 使用指南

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

picocu_screenshot (pico-xr) ──► bin/pico-cu ──► local ADB + authenticated action
picocu_health (local + serial) ► bin/pico-cu ──► local ADB + authenticated health
```

- **Zero third-party dependencies**: the host suite runs on Python 3.13. CLI and MCP sources also compile with Python 3.7.
- **Clean stdio discipline**: MCP responses go strictly to `stdout` (`ensure_ascii=True`, bounded frame/response size; invalid or oversized `Content-Length` fails fast and terminates); diagnostics/logs go exclusively to `stderr` without raw tracebacks or secrets.
- **Dual framing**: auto-detects standard newline-delimited JSON (`NDJSON`) and LSP-style `Content-Length` framing.
- **Device actions**: all action tools call `POST /v1/action` directly (no legacy `/v1/action/<kind>` 404 fallback), track `snapshotId` for `@ref` safety, and mark on-screen UI content as untrusted data.

---

## 2. Environment Variables & Auth / 环境变量与鉴权

Token resolution follows strict unified precedence:
**Explicit argument (`--token-file` / `token=`) > Environment variable (`PICOCU_TOKEN`) > File env var (`PICOCU_TOKEN_FILE`)**.

| Variable | Default | Description |
|---|---|---|
| `PICOCU_URL` | `http://127.0.0.1:18765` | Target PicoCU HTTP base URL (e.g. `http://127.0.0.1:18767`). |
| `PICOCU_TOKEN` | *(unset)* | Bearer token sent via `Authorization: Bearer <token>`. Used when no explicit CLI `--token-file` is passed. |
| `PICOCU_TOKEN_FILE` | *(unset)* | Path to a file containing the Bearer token (first non-empty, non-`#` line). Used when neither explicit arg nor `PICOCU_TOKEN` is set. |
| `PICOCU_BRIDGE_CMD` | *(unset)* | Optional pluggable bridge command (overrides direct HTTP; communicates via JSON envelope over stdin/stdout). |
| `PICOCU_TIMEOUT` | `15` | Default HTTP request timeout in seconds (must be positive). |
| `PICOCU_SSH_TIMEOUT` | `30` | SSH handshake limit in seconds (5 to 120) for `PICOCU_BRIDGE_CMD`, overridden by `--ssh-timeout`. Added to the request timeout. |
| `PICOCU_RETRIES` | `2` | Retry count for idempotent `GET` requests on transient network/502-504 failures. |
| `PICOCU_MAX_SCREENSHOT_BYTES` | `10485760` | Maximum screenshot response payload size in bytes (10 MiB default). |
| `PICOCU_MCP_ALLOW_INSTALL` | `0` *(disabled)* | Set to `1` (or pass `--allow-install`) to expose and enable `picocu_install`. Disabled by default. |
| `PICOCU_MCP_APK_DIR` | *(unset)* | Optional directory restriction: when set, `picocu_install` only accepts `.apk` files whose real path lies inside this directory. |
| `PICOCU_INSTALL_ALLOWED_PKGS` | *(unset)* | Optional comma-separated package allowlist (supports `*` suffix, e.g. `com.example.*,dev.myapp`) for `picocu_install` with `autoConfirm=true`. |

> **Transport & Secret Security / 传输与密钥安全**:
> - Android accepts non-empty buffered bodies with `application/json`. A listener returns `429 AUTH_RATE_LIMITED` for 60 seconds after 10 authentication failures from one address within a minute.
> - Tokens containing whitespace or control characters (`\r`, `\n`, `\x00`, etc.) are rejected.
> - Sending a Bearer token over plaintext `http://` to public / non-RFC1918 hosts is refused (use `https://` outside loopback/LAN).
> - Health diagnostics and errors redact configured tokens and Bearer credentials. Treat successful UI responses, clipboard data and screenshots as private.

---

## 3. MCP Client Configuration / 客户端配置示例

Replace path placeholders. These examples use a local forward created by `./bin/pico-cu status`. For trusted LAN use the actual private address on port 18768.

### Claude Code

CLI registration:

```bash
claude mcp add picocu \
  -e PICOCU_URL="http://127.0.0.1:18767" \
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
        "PICOCU_URL": "http://127.0.0.1:18767",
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
PICOCU_URL = "http://127.0.0.1:18767"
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
        "PICOCU_URL": "http://127.0.0.1:18767",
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
  "args": ["--url", "http://127.0.0.1:18767", "--token-file", "/path/to/picocu.token"]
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

Duplicate JSON fields are rejected before dispatch. All tool calls are strictly validated against each tool's `inputSchema` (unknown properties and loose string-to-boolean/integer coercions such as `"false"` are rejected). Screen perception outputs (`picocu_windows`, `picocu_tree`, `picocu_events`, `picocu_screenshot`) include explicit untrusted-content notices to guard against prompt injection from headset apps.

| Tool | Endpoint | Description |
|---|---|---|
| `picocu_health` | `GET /v1/health` (or `/v1/ping` when `pingOnly=true`) | PicoCU 0.6.5 reports `healthStatus` and `serviceLifecycle`. An empty window list while connected returns `ok=false`, `degraded` and a recovery `hint`. Use `target=local` with `serial` for local ADB forward recovery. |
| `picocu_windows` | `GET /v1/windows` | List spatial/interactive windows (`windowId`, `packageName`, `title`, `type`, `layer`, `bounds`, `focused`, `active`, `role`, `coordinateSpace`). Use bounds for gestures only when `coordinateSpace` is `screen`. |
| `picocu_tree` | `GET /v1/tree` | Dump UI tree with `@ref` handles and `snapshotId` (`windowId`, `role`, `pkg`, `interactiveOnly`, `allWindows`, `sinceSnapshot`, `format`). |
| `picocu_events` | `GET /v1/events` | Fetch recent accessibility events (`sinceMs`, `limit`). |
| `picocu_screenshot` | `GET /v1/screenshot` or local `bin/pico-cu` for `pico-xr` | Capture window/display screenshot (default `maxWidth=1280` with size cap; optional Skydive `diff`, `session`, `zoom` — auto-generates a stable `session` when `diff=true` omits it). Returns **native MCP `image` content block (`base64` + `mimeType`)** plus JSON metadata text (or metadata-only when `diff=true` returns HTTP `200` JSON `unchanged=true` or `304 Not Modified`). |
| `picocu_zoom_region` | `GET /v1/screenshot?zoom=x,y,w,h` | Capture a lossless local crop region (`x`, `y`, `w`, `h`) without downscaling (Skydive v0.4.0+). Returns native MCP `image` + metadata; returns `UNSUPPORTED_ENDPOINT` with fallback guidance on older v0.3.x headsets. |
| `picocu_run_steps` | `POST /v1/run_steps` | Execute a batch of safe action steps (`steps`, `stopOnError`, `observe`, `sinceSnapshot`) on Skydive v0.4.0+ headsets (`action` in `click`/`set_text`/`scroll`/`swipe`/`wait`/`global`). Reports `isError=true` on HTTP `200 ok=false`, `403`, or `423`; returns `UNSUPPORTED_ENDPOINT` advising single-step fallback on v0.3.x headsets. |
| `picocu_click` | `POST /v1/action` | Click or long-click a node by `@ref`/selector (`click_node`/`long_click_node`) or tap coordinates `(x, y)` (`tap`/`long_press`). With coordinates, `windowId` refuses the tap unless it is inside that window's screen bounds (device 0.6.5). Coordinates are rejected if combined with node selectors. |
| `picocu_type` | `POST /v1/wait` + `POST /v1/action` | Enter UTF-8 text into a targeted node (`ref`+`snapshotId` or selector — waits and resolves exact `ref`+`snapshotId`, fails without falling back to focused field if unmatched) or into the focused field when no selector is given (`set_text`). |
| `picocu_push_text` | `POST /v1/action` | Inject host text/URL/clipboard string directly into the currently focused input box (`set_text`, `clear`, `submit`). |
| `picocu_gesture` | `POST /v1/action` | Dispatch native gestures: `tap`, `double_tap`, `long_press`, `swipe`, `pinch`. Optional `windowId` applies the same window check. |
| `picocu_scroll` | `POST /v1/action` | Scroll a container by node selector (`scroll_forward` / `scroll_backward`); when no node selector is provided, automatically degrades to a safe directional `swipe` gesture across the active/target window bounds (aligned with device `ActionExecutor` requiring `query` for node scroll). |
| `picocu_global` | `POST /v1/action` | Trigger global action (`global`: `back`, `home`, `recents`, `notifications`, `quick_settings`, `take_screenshot`, `dismiss_notification_shade`). |
| `picocu_wait` | `POST /v1/wait` | Wait for a target node to appear or disappear (`gone`, `timeoutMs`, `pollMs`). |
| `pico_wait_stable` | `POST /v1/wait_stable` | Wait until the UI tree SHA-256 fingerprint stays unchanged for `stableMs` (default 400ms, capped at 10s), returning `elapsedMs`, `polls`, `treeHash`, and stabilized compact/json tree (v0.5.0+). |
| `pico_clipboard` | `GET` / `POST /v1/clipboard` | Controlled wireless clipboard sync protected by Bearer auth (`action="get"` with length cap & sensitive redaction; `action="set"` with optional `sensitive=true` attaching Android `EXTRA_IS_SENSITIVE`, v0.5.0+). |
| `picocu_launch` | `POST /v1/launch` | Launch an app by `package` (optional `activity`, `clearTask`). |
| `picocu_package` | `GET /v1/package?name=<pkg>` | Inspect installed package version/state on the headset. |
| `picocu_install` *(opt-in)* | `POST /v1/install` | Disabled by default (`PICOCU_MCP_ALLOW_INSTALL=1` or `--allow-install`). Stream-uploads a validated `.apk` (`PK\x03\x04` ZIP magic, optional `PICOCU_MCP_APK_DIR` jail) with automatic `X-Sha256` verification. |

### Health and recovery / 假连接空窗与失绑

`picocu_health` 默认请求已鉴权的 `GET /v1/health`。读取第一个 `text` 块中的 JSON，HTTP 200 也可能带有 `ok=false` 和 MCP `isError=true`。`pingOnly=true` 只检查可达性，旧设备的 `/v1/ping` 返回 404 时回退到完整健康检查。

| `healthStatus` | 信号 | 恢复操作 |
|---|---|---|
| `healthy` | 当前已绑定且窗口数为正 | 继续操作，历史异常仅供参考 |
| `degraded` | 已连接但 `windowCount=0` 或 `windows=[]`，错误码 `ACCESSIBILITY_WINDOWS_EMPTY`。读窗异常为 `WINDOW_QUERY_FAILED` | 唤醒并解锁设备，打开应用后重试。持续异常时重新开启无障碍服务 |
| `unhealthy` | `serviceConnected=false` 或顶层、生命周期的 `bindingAbnormal=true`，通常为 `ACCESSIBILITY_SERVICE_UNBOUND` | 重新启用 PicoCU 无障碍服务，再查健康状态 |

端侧 `errorCode` 和 `hint` 优先。CLI 与 MCP 共用旧版诊断逻辑，旧设备省略窗口字段时保留原响应。`serviceLifecycle` 随设备响应透传，包括 `bindingAbnormal`、`bindCount`、`lastWindowCount`、`lastAnomalyReason` 和四个毫秒时间戳 `lastServiceConnectedAtMs`、`lastInterruptAtMs`、`lastUnbindAtMs`、`lastDestroyAtMs`。尚未发生的时间为 `null`，进程重启后记录清零。

```json
{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"picocu_health","arguments":{}}}
```

检查本机截屏所用的同一台设备时，同时传入 `target="local"` 和有效的 `serial`。此时 MCP 通过本地 CLI 查询完整健康状态，`pingOnly` 可省略或为 `false`。连接被拒或中断时，CLI 重新转发后重试一次。持续失败返回 `stage="health"`，`bridge.phase` 为 `forward` 或 `health`。恢复后仍会检查空窗和失绑。

```json
{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"picocu_health","arguments":{"target":"local","serial":"USB01"}}}
```

省略这两个参数时，沿用配置的 HTTP 或自定义桥接与原有 GET 重试设置。直连本机回环 18767 端口的健康请求若持续断连，会返回 `bridge.forwardStatus="unknown"` 和排查提示。只有显式指定本地设备时，MCP 才会调用 ADB 重建转发。

### Local native XR capture / 本地原生截屏

```json
{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"picocu_screenshot","arguments":{"mode":"pico-xr","target":"local","serial":"USB01","maxWidth":1280,"cleanup":true}}}
```

将 `USB01` 替换为已授权的 USB 设备 ID 或无线 ADB 地址（如文档地址 `192.0.2.10:5555`）。`target` 必须为 `local`，`serial` 必填。此模式调用同一检出目录下的 `bin/pico-cu --target local --serial … --transport adb shot --mode pico-xr`，直接使用本机 ADB 和端侧鉴权，独立于 `PICOCU_URL` 及 `PICOCU_BRIDGE_CMD`。无线设备离线时会尝试一次 `adb connect`。需要启用无障碍服务，头显工具栏决定窗口或视野模式。Windows SSH 中继仍由 CLI 的显式 `--target pico` 提供。

- `maxWidth` 为 0 至 65535 的整数，默认 1280，0 表示原图。无可用 FFmpeg 时保留原图。`cleanup` 为布尔值，默认 `false`，开启后在本机临时文件校验并写入成功后尝试删除设备新图，核对 `cleanedUp`。MCP 在返回或报错时移除本机临时目录。
- 成功返回原生 `image` 块和 JSON `text` 块。`mimeType` 根据 PNG/JPEG 数据确定。`bytes`、`width`、`height` 表示返回图像，`origBytes`、`origWidth`、`origHeight` 表示原图。`capture_kind` 按原图比例推断，2622×1664 附近为 `window_hint`，16:9 附近为 `fov_hint`，相对容差 2%，其余为 `unknown`。另有 `mode`、`maxWidth`、`cleanedUp` 和不可信内容提示。
- `windowId`、`pkg`、`displayId`、`format`、`quality`、`diff`、`session` 和 `zoom` 仅用于 HTTP 模式 `auto`、`window`、`display`，HTTP 的 `maxWidth` 至少为 1。交叉使用参数、错误类型、额外键或无效序列号返回 `INVALID_ARGUMENT`，在调用设备前拒绝。
- 失败仅返回 JSON `text` 和 `isError=true`。设备失败包含 `mode`、`code`、`errorCode`、`stage`、`error`、`hint`。本地路径、设备文件名、序列号和子进程原始输出不进入响应。超过 `PICOCU_MAX_SCREENSHOT_BYTES` 触发 `RESPONSE_TOO_LARGE`。

CLI 在点击前用不带凭据的 `GET /v1/ping` 探测设备桥接，兼容旧设备的 404。只读探测或控件等待断连、点击连接被拒时，整个截屏流程共用一次重挂机会。CLI 等待 200 毫秒，再为指定设备执行 `adb forward tcp:18767 tcp:18765` 并重试当前请求。若点击发出后连接中断，请先检查头显相册。MCP 对每次截屏只启动一次 CLI。

桥接失败或恢复后返回 `bridge`。以下片段表示转发命令成功、列表匹配，两次探测均被对端关闭，尚未点击。

```json
{"stage":"trigger","errorCode":"BRIDGE_CONNECTION_CLOSED","bridge":{"phase":"probe","hostPort":18767,"devicePort":18765,"forwardStatus":"established","forwardMapping":"matched","retryCount":1,"firstErrorCode":"BRIDGE_CONNECTION_CLOSED"}}
```

`phase` 区分转发 `forward`、探测 `probe`、点击 `action` 和控件等待 `wait`。`forwardStatus` 为转发命令结果 `established` 或 `failed`。最终桥接失败时，`forwardMapping` 仅报告所选设备及端口与转发列表的比对结果，取值为 `matched`、`missing`、`mismatch` 或 `unknown`。`retryCount` 取 0 或 1，重试后附 `firstErrorCode`。成功恢复时 `phase` 指发生重试的步骤，失败时指最后出错的步骤。

| `stage` | `errorCode` | 排查 |
|---|---|---|
| `trigger` | `ADB_FORWARD_FAILED` | 转发命令失败，核对 ADB 授权、所选设备和主机端口 |
| `trigger` | `BRIDGE_UNREACHABLE` | 本机连接被拒，用 `adb forward --list` 核对转发 |
| `trigger` | `BRIDGE_CONNECTION_CLOSED` | 对端关闭或重置。若映射匹配，请核对设备端 PicoCU 版本，重新开启无障碍服务，再用相同参数调用 `picocu_health` |
| `trigger` | `BRIDGE_PROBE_FAILED` | 只读探测超时或响应无效，检查设备 HTTP 服务 |
| `trigger` | `PICO_XR_ENTRY_MISSING` / `PICO_XR_ENTRY_NOT_VISIBLE` | 添加快捷项、展开控制中心、移除遮挡 |
| `trigger` | `PICO_XR_DCIM_UNAVAILABLE` / `PICO_XR_REQUEST_FAILED` | 检查 ADB、存储、授权、急停和敏感屏 |
| `wait_file` | `PICO_XR_FILE_TIMEOUT` | 等待文件稳定或主机调用超时，检查相册和空间 |
| `pull` | `PICO_XR_PULL_FAILED` | 检查拉取、图片完整性和本地存储 |
| `pull` | `RESPONSE_TOO_LARGE` | 减小 `maxWidth`，检查 FFmpeg 或配置截图字节上限 |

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
export PICOCU_URL="http://127.0.0.1:18767"
export PICOCU_TOKEN_FILE="/path/to/picocu.token"
./bin/pico-type "Hello PICO XR!"

# 2. Pipe a long URL from stdin and submit immediately
echo "https://example.com/device/activate?code=ABCD-1234" | ./bin/pico-type --clear --submit

# 3. Push host clipboard (auto-detects pbpaste / wl-paste / xclip / xsel / powershell)
./bin/pico-type --clipboard --submit

# 4. Explicit URL and token file flags with JSON output
./bin/pico-type \
  --url "http://127.0.0.1:18767" \
  --token-file "/path/to/picocu.token" \
  --clear --submit --json \
  "中文搜索测试"
```

---

## 6. Pluggable Bridge Protocol (`PICOCU_BRIDGE_CMD`) / 自定义桥接协议

The response requires an integer HTTP status between 100 and 599 and optional string-valued headers. Provide one body representation, `bodyBase64` or `body` (text, object or array). Duplicate keys and conflicting body representations fail with `BRIDGE_INVALID_RESPONSE`. Raw process output stays private.

For HTTP-backed calls with `PICOCU_BRIDGE_CMD` set, `PicoCuClient` sends one JSON request object to the bridge command's `stdin` and reads one JSON response object from its `stdout`:

- **Request (`stdin`)**:
  ```json
  {
    "method": "GET",
    "path": "/v1/health",
    "query": {},
    "headers": {"Authorization": "Bearer ..."},
    "bodyBase64": null,
    "bodyFile": null,
    "timeout": 15.0,
    "sshTimeout": 30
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

- **Failure (`stderr`, optional)**: exit non-zero with `{"errorCode": "...", "stage": "jump_host_timeout", "reason": "handshake_timeout"}`. The client accepts the stages listed in the [CLI reference](CLI.md) and rebuilds the message from fixed text. `PICOCU_SSH_TIMEOUT` is also set in the bridge's environment.

---

## 7. Host Bridge, Clipboard Sync & Skydive/CUA Primitives (v0.4–v0.5) / 主机桥接、受控剪贴板与高频无线原语

### `bin/pico-copilot-bridge` (Signed LAN Webhook Bridge)

Android `WebhookBackend` uses this HTTP daemon. The device's `MCP_HTTP` backend uses a separate Streamable HTTP MCP service. The stdio server above serves control tools.

Sign both `POST /ask` and `POST /session/reset` with Unix seconds in `X-PicoCU-Timestamp` and `X-PicoCU-Signature` equal to `sha256=` followed by the HMAC-SHA256 hex digest of `timestamp + "." + rawBody`. The default clock window is 300 seconds. Signatures on `GET /health` and `GET /capabilities` are optional and verified when supplied.

`/ask` takes a JSON object with nonempty string `prompt` and optional integer `schema` (1), `requestId`, `sessionId`, `screen`, `history` and `allowedActions`. History accepts user/assistant string content. Images use base64 PNG or JPEG with matching `imageMime` (default JPEG). A reset requires a nonempty session ID or explicit `{"all":true}`. For compatibility with older Android clients, a signed boolean `all=true` takes precedence over a valid current session ID. String booleans, duplicate keys and empty resets are rejected. The legacy `session_id` alias works alone. Failed requests release their in-flight reservation. Successful signed requests are replay-protected.

The bridge validates at most five proposals against the caller's allowlist. `click_node` and `set_text` require `ref`, and `set_text` also requires string `text`. A supplied `snapshotId` must be a nonnegative integer. Only the device can execute a proposal after its own checks.

- Binds strictly to `127.0.0.1` (default) or an explicit RFC1918 LAN IP via `--bind` (never `0.0.0.0` or public IPs).
- Enforces `X-PicoCU-Timestamp` (±300s skew window + exact-replay cache) and `X-PicoCU-Signature: sha256=<HMAC-SHA256>` (constant-time compare).
- Zero hardcoded upstream URLs, API keys, or default secrets; supports `--config` / `PICOCU_COPILOT_CONFIG`, explicit timeouts, and bounded 429/5xx backoff.
- Maintains bounded per-session sanitized multi-turn memory (default 6 turns, isolated by `sessionId` / target package) with `POST /session/reset` and `GET /capabilities`.
- Seamlessly falls back to the built-in zero-dependency local rule engine (`mode="local_rules"`) when no external upstream is configured.

```bash
# Mode 1: Forward to any OpenAI-compatible multimodal endpoint
export PICOCU_COPILOT_SECRET_FILE="/path/to/copilot-webhook.secret"
# Supply OPENAI_API_KEY via the environment or a private file
./bin/pico-copilot-bridge \
  --bind 127.0.0.1 --port 18780 \
  --upstream-openai-url "https://api.example.com/v1" \
  --upstream-model "gpt-4o-mini"

# Mode 2: Forward to an Anthropic Messages multimodal endpoint
# Supply ANTHROPIC_API_KEY via the environment or a private file
./bin/pico-copilot-bridge \
  --bind 127.0.0.1 --port 18780 \
  --secret-file "/path/to/copilot-webhook.secret" \
  --upstream-anthropic-url "https://api.example.org/v1" \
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
./bin/pico-cu --target local --transport lan wait-stable --stable-ms 400 --timeout 5000 --poll 100

# Controlled bidirectional clipboard sync (Bearer-protected, redacted reads, EXTRA_IS_SENSITIVE writes)
./bin/pico-cu --target local --transport lan clipboard get --max-length 4096
./bin/pico-cu --target local --transport lan clipboard set "one-time-code" --sensitive --label "OTP"

# Long-poll /v1/clipboard/outbox, strip NUL / ANSI / Unicode BiDi controls, write clipboard, then ack
./bin/pico-cu --target local --transport lan clipboard watch --client-id my-laptop

# Skydive v0.4.0+ batch actions, incremental tree, and visual diff / lossless zoom
./bin/pico-cu --target local --transport lan run-steps --file ./examples/steps.json
./bin/pico-cu --target local --transport lan tree --since 42
./bin/pico-cu --target local --transport lan shot -o /tmp/diff.png --diff --session s1
./bin/pico-cu --target local --transport lan shot -o /tmp/zoom.png --zoom 100,200,400,300
```

---

## 8. Running Tests / 运行测试

```bash
python3 -B -m unittest discover -s tests -p "test_*.py" -v
```
