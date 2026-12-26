# PicoCU (`v0.5.0`)

[English](README.md) | **简体中文**

面向 PICO OS / Android XR 头显（及 Android 12+ 模拟器）的 **空间 App 自动化 QA 测试框架 · 零依赖 AI Agent MCP Server · 免 ADB 无线控制端与空间控制台**。

> **独立社区项目声明**  
> PicoCU（`Lethewind/picocu`）为独立开源社区项目，**与 PICO、Google 或任何硬件厂商均无隶属、赞助或背书关系**。
>
> **无障碍权限与安全边界提示（启用前必读）**  
> PicoCU 端侧基于 Android `AccessibilityService`（`dev.lethewind.picocu`），在您显式启用后可读取 2D 应用窗口控件树、截取窗口画面、注入点击/手势/文本并安装 APK。项目内置纵深安全边界：
> - **LAN 无线桥接默认关闭**：全新安装后无线监听处于关闭状态，须由佩戴者通过鉴权 ADB（`pico-cu lan-bootstrap`）或头显控制台显式开启并配置 Bearer Token。
> - **敏感屏自动拦截（`SensitiveScreenGuard`）**：遇到密码框、验证码、锁屏、支付/银行窗口、系统安装器/设置页与自定义黑名单时自动拒绝截屏与遥控操作（`403 SENSITIVE_SCREEN_BLOCKED`），并对控件树与事件脱敏。
> - **一键急停**：佩戴者可随时在头显浮层、随行窗口或实体按键触发急停（`423 CONTROL_STOPPED`），解除急停严格限定仅头显本机界面或回环 `127.0.0.1`（LAN 调用一律返回 `403 LOOPBACK_ONLY`）。

---

## 1. 一句话介绍

PicoCU 是一套跨全系统 2D 空间窗口的 **Computer Use**、**空间 UI 自动化 QA** 与 **端侧随行助手** 开源基础设施：

- **头显端侧 App（`app/`，`dev.lethewind.picocu`）**：纯原生 Kotlin Android `AccessibilityService`，提供强制鉴权的回环端口（`127.0.0.1:18765`）与可选 RFC 1918 局域网桥接（`0.0.0.0:18768`），集成空间玻璃态控制台、空间随行副窗、Skydive 端侧提速引擎与 DebugBridge v1 免 ADB 跨应用诊断桥。
- **零依赖 Python 主机套件（`bin/`、`mcp/`、`qa/`）**：纯 Python 3 标准库实现（`pico-qa`、`picocu_mcp.py`、`pico-cu`、`pico-type`、`pico-copilot-bridge`），开箱即用无需 `pip install`。

---

## 2. 核心亮点与演示

### 三大开源核心亮点

1. **空间 App 自动化 QA 测试框架（`pico-qa`）**
   - 录制真实操作并自动生成语义剧本 JSON v1（优先级 `id` > `desc` > `text` > `contains` > `ref` > 窗口相对比例坐标 `rel_x`/`rel_y`），天然适配空间窗口缩放后的跨尺寸回放。
   - 内置面向手柄射线/手势交互的 5 大空间布局静态审计规则（`zero_size_interactive`、`window_clipping`、`small_touch_target`、`clickable_overlap`、`missing_a11y_label`）。
   - 输出 **完全离线自包含单文件 HTML 视觉报告**，支持 P1/P2 缺陷坐标叠层框、基线视觉 Diff（纯 stdlib SHA-256/尺寸对比 + 可选 Pillow 像素 Diff）与 CI 门禁（`--fail-on-p1`、`--fail-on-diff`）。
2. **零依赖 AI Agent MCP Server（`picocu-mcp`）**
   - 标准 **MCP `2024-11-05`** JSON-RPC 2.0 over `stdio`（自动兼容 NDJSON 与 `Content-Length` 帧），让 **Claude Code**、**Codex CLI**、**Gemini / Antigravity** 及自定义 Agent 直接感知并操控头显。
   - 原生 MCP `image` 截图返回并支持 Skydive 视觉差分与无损局部放大（`picocu_zoom_region`）、原子批执行（`picocu_run_steps`）、UI 稳定等待（`pico_wait_stable`）、受控剪贴板（`pico_clipboard`）以及 `bin/pico-type` 跨机文本直输。
3. **免 ADB 无线控制端与空间控制台 v0.5（`pico-cu`）**
   - 默认直连本机 ADB（`127.0.0.1:18765`），支持一键切换或无缝回退免 ADB 局域网直连（`0.0.0.0:18768` + V2 挑战-应答 HMAC-SHA256 UDP `18769` 自动发现）与流式 SHA-256 校验无线装包。
   - 空间玻璃态双栏控制台（`MainActivity`）、PICO OS 6.x 并排空间随行副窗（`CopilotCompanionActivity`）、支持用户自带 OpenAI / Anthropic / Webhook / 本地规则后端的多轮实时读屏助手（`bin/pico-copilot-bridge`）及受控外发剪贴板同步（`pico-cu clipboard watch`）。

### 演示流程（60–90 秒端到端闭环）

> 说明：演示录屏将在干净真机环境录制脱敏后随 GitHub Release 附带发布（参见 [docs/OPEN_SOURCE_CHECKLIST.md §6](docs/OPEN_SOURCE_CHECKLIST.md)）。当前可直接按以下流程在本地复现完整闭环：

```text
1. 拔掉 USB    -> pico-cu --target pico-lan doctor      （ADB 离线，LAN 鉴权正常）
2. 无线装包    -> pico-cu --target pico-lan install app-debug.apk --expected-pkg dev.lethewind.bilispace
3. 空间 QA 回放 -> pico-qa replay examples/qa-flow.json --url http://192.0.2.10:18768 --out qa-output/report.html
4. 敏感屏拦截  -> 打开密码页 -> 截屏与动作自动返回 403 SENSITIVE_SCREEN_BLOCKED
5. 一键急停    -> 头显端点击停止 -> 远程请求立即返回 423 CONTROL_STOPPED
```

---

## 3. 状态与兼容性

- **当前版本**：`v0.5.0`（Public Beta / 首个公开发布版本）。
- **`v0.5.0` 已实现能力**：
  - 强制鉴权回环端口与默认关闭的 RFC 1918 LAN HTTP 桥接、V2 HMAC UDP 发现、流式 SHA-256 校验无线装包。
  - `SensitiveScreenGuard` 敏感屏守卫、`EmergencyStopManager` 急停机制、空间玻璃态控制台与 PICO OS 6.x 空间随行副窗。
  - Skydive 端侧引擎：`POST /v1/run_steps`、`GET /v1/tree?sinceSnapshot=<id>`、`GET /v1/screenshot?diff=true&zoom=...`、`POST /v1/wait_stable`、`GET`/`POST /v1/clipboard`、剪贴板外发队列与 `pico-cu clipboard watch`。
  - DebugBridge v1 免 ADB 跨应用诊断桥（`GET /v1/debug/diagnostics`、`POST /v1/debug/diagnostics/reset`）。
  - 零依赖 `pico-qa` 套件、`mcp/picocu_mcp.py`、`bin/pico-type`、`bin/pico-copilot-bridge`。
- **`v1.0.0` 计划中能力**（设计详见 [docs/SECURITY.md](docs/SECURITY.md) 与 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)）：
  - LAN 通道双向 TLS 证书固定、6 位 SAS 短认证码配对、按客户端分权撤销凭证，以及彻底移除明文 LAN HTTP。
- **设备验证矩阵**：
  - **PICO OS 6.x 真机头显（API 34–36）**：已完成真机验证（空间随行副窗、免 ADB 无线桥接、QA 回放、DebugBridge）。
  - **Android 12–15 模拟器（API 32–35）**：已通过单测与 ADB 回环验证（`TYPE_ACCESSIBILITY_OVERLAY` 浮层模式）。
  - **其他 Android XR 设备**：尚未实测；端侧仅使用标准 Android 12+（`minSdk 32`）公开无障碍 API，无 root 或隐藏 API 依赖。

---

## 4. 快速开始

### 1. 构建并安装头显端 App

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 2. 在头显中开启无障碍服务

在头显打开系统无障碍设置（或运行 `./bin/pico-cu open-settings`）并启用 **PicoCU**。

### 3. 首次初始化 Token 与可选 LAN 无线模式（经 USB/ADB 执行一次）

```bash
# 通过受保护的 `adb shell run-as` 同步 64 位 hex Bearer Token 至 ~/.config/picocu/picocu.token（0600），
# 显式开启 LAN 无线桥接，并授予 REQUEST_INSTALL_PACKAGES appops
./bin/pico-cu --target pico lan-bootstrap

# 局域网自动发现头显（默认脱敏不显示明文 IP，传 --show-ip 显式查看）
./bin/pico-cu --target pico-lan lan-discover

# 诊断 ADB 与 LAN 双通道状态
./bin/pico-cu --target pico doctor
```

### 4. 执行首批命令

```bash
./bin/pico-cu status
./bin/pico-cu windows
./bin/pico-cu tree --interactive
./bin/pico-cu shot -o qa-output/screen.png --mode window
```

配置目录默认按 `$PICOCU_CONFIG_DIR` > `$XDG_CONFIG_HOME/picocu` > `~/.config/picocu` 依次解析。远程 SSH 中继**默认关闭**；若头显连在另一台主机上，可通过 `PICOCU_RELAY_HOST=relay-host`（或 `--relay-host relay-host`）按需启用。

---

## 5. 能力与限制

| 维度 | `v0.5.0` 已支持 | 已知限制 |
|---|---|---|
| **2D 空间应用窗口** | 窗口枚举、`@ref` 控件树提取与增量差分、语义点击、UTF-8/中文直输、原生手势（`tap`/`double-tap`/`long-press`/`swipe`/`pinch`）、`wait-stable` 稳定等待。 | 未暴露标准无障碍语义的自绘 Canvas 界面需降级使用坐标或窗口相对比例坐标。 |
| **沉浸式 3D / OpenXR 场景** | 支持经 ADB 触发 PICO 原生 XR 视场截屏（`--mode pico-xr`）及系统全局按键。 | 纯 OpenXR / Unity / Unreal 3D 渲染画面没有 Android 控件树，窗口截图未必覆盖 3D 图层。 |
| **Android API 差异** | `minSdk 32`（Android 12L）、`targetSdk 35`、`compileSdk 37`。 | 单窗口截屏 `takeScreenshotOfWindow` 需 Android 14+（API 34）；低版本在通过 `SensitiveScreenGuard` 校验后回退整屏截取。 |
| **无线传输通道** | 强制鉴权的 RFC 1918 LAN HTTP（`18768`）+ V2 HMAC UDP 发现（`18769`）。 | `v0.5.0` LAN 仍为明文 HTTP，请仅在可信私有局域网或 ADB 回环中使用，TLS 证书固定计划在 `v1.0.0` 落地。 |
| **免 Root / 零隐藏 API** | 仅调用公开 Android Accessibility 与 PackageInstaller API。 | 不绕过 `FLAG_SECURE`、系统锁屏或 OEM 安全弹窗。 |

---

## 6. 架构概览

```mermaid
flowchart TB
    subgraph HOST["主机侧工具链（纯 Python 3 标准库）"]
        QA["pico-qa\n空间审计 / 语义录制回放 / 离线 HTML 报告"]
        MCP["mcp/picocu_mcp.py\nMCP 2024-11-05（Claude / Codex / Gemini）"]
        CLI["bin/pico-cu & bin/pico-type\n默认直连本机 ADB / LAN + 可选中继"]
        BR["bin/pico-copilot-bridge\n签名 LAN Webhook（OpenAI / Anthropic / 本地规则）"]
    end

    subgraph DEVICE["头显端 App（dev.lethewind.picocu）"]
        HTTP["LocalHttpServer\n127.0.0.1:18765 与可选 LAN :18768"]
        GUARD["SensitiveScreenGuard & EmergencyStopManager"]
        CORE["ActionExecutor / StepBatchExecutor\nUiTreeExtractor / TreeDiffEngine\nScreenshotCapture / ScreenDiffTracker\nApkInstaller / ClipboardOutbox"]
        UI["空间玻璃态控制台与随行 HUD"]
        DBG["DebugBridgeClient (v1)"]
    end

    APP["目标空间应用\n（如 BiliSpace Debug）"]

    QA --> HTTP
    MCP --> HTTP
    CLI --> HTTP
    HTTP --> GUARD --> CORE
    UI --> GUARD
    UI -. "HMAC 签名 POST /ask" .-> BR
    HTTP --> DBG --> APP
```

详细文档：
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — 分层架构与核心契约
- [docs/SECURITY.md](docs/SECURITY.md) — 威胁模型、纵深防线与 `v1.0` TLS/SAS 路线图
- [docs/COPILOT_DESIGN.md](docs/COPILOT_DESIGN.md) — 接管指示条、急停与随行助手设计
- [docs/MCP.md](docs/MCP.md) — MCP 工具全表、`pico-type` 与 `pico-copilot-bridge` 指南
- [docs/QA.md](docs/QA.md) — `pico-qa` 审计规则、剧本 JSON v1 契约与 HTML 报告说明

---

## 7. CLI、MCP 与空间 QA 示例

### CLI（`bin/pico-cu` 与 `bin/pico-type`）

```bash
# UI 稳定等待、Skydive 批执行、无损局部放大与受控外发剪贴板同步
./bin/pico-cu --target pico-lan wait-stable --stable-ms 400 --timeout 5000
./bin/pico-cu --target pico-lan run-steps --file examples/steps.json
./bin/pico-cu --target pico-lan shot -o qa-output/zoom.png --zoom 100,200,400,300
./bin/pico-cu --target pico-lan clipboard watch --client-id workstation

# 将文本、长链接或主机剪贴板直接输入到头显当前焦点输入框
PICOCU_URL="http://192.0.2.10:18768" PICOCU_TOKEN_FILE="$HOME/.config/picocu/picocu.token" \
  ./bin/pico-type --clipboard --submit
```

### MCP Server（`mcp/picocu_mcp.py`）

一键接入 Claude Code、Codex CLI 或 Antigravity（完整配置见 [docs/MCP.md](docs/MCP.md) 与 [examples/mcp.json](examples/mcp.json)）：

```bash
claude mcp add picocu \
  -e PICOCU_URL="http://192.0.2.10:18768" \
  -e PICOCU_TOKEN_FILE="$HOME/.config/picocu/picocu.token" \
  -- python3 /path/to/picocu/mcp/picocu_mcp.py
```

### 空间 App 自动化 QA（`bin/pico-qa`）

```bash
# 1. 一键抓当前窗口做空间布局审计并生成带标注框离线 HTML 报告
./bin/pico-qa audit \
  --url http://192.0.2.10:18768 \
  --token-file ~/.config/picocu/picocu.token \
  --pkg com.example.spatialapp \
  --out qa-output/audit.html \
  --fail-on-p1

# 2. 录制语义剧本 -> 附带视觉基线回放回归
./bin/pico-qa record --url http://127.0.0.1:18765 --pkg com.example.spatialapp --duration 30 --out recordings/smoke.json
./bin/pico-qa replay examples/qa-flow.json \
  --url http://127.0.0.1:18765 \
  --baseline ./baselines/v1 \
  --report-json qa-output/run_report.json \
  --out qa-output/report.html \
  --fail-on-diff
```

---

## 8. 安全与隐私

- **默认关闭 LAN 与 RFC 1918 边界**：LAN HTTP（`18768`）与 UDP 发现（`18769`）默认关闭，开启后也仅接受回环与 RFC 1918 私网来源，非私网一律返回 `403`。
- **常量时间鉴权与反 CSRF**：回环与 LAN 端口均强制校验 `Authorization: Bearer <64-hex-token>`（`MessageDigest.isEqual` 常量时间比对），并拦截携带浏览器 `Origin`、跨站 `Referer` 或非 IP/非 localhost `Host` 的请求（`403`）。
- **敏感屏硬屏蔽**：自动拦截锁屏、密码/验证码框、支付/银行窗口、系统安装器/设置页与用户自定义黑名单，并对控件树与事件中的敏感字段脱敏。
- **一键急停**：可通过头显浮层、随行副窗、实体按键或 `pico-cu safety stop` 触发；状态持久化防重启绕过，且仅允许在头显本机界面或回环 `127.0.0.1` 恢复。
- **零遥测与全链路脱敏**：无内置统计或崩溃上报；`allowBackup=false`；模型后端密钥采用 Android Keystore AES-256-GCM 加密；CLI/QA/MCP 自动对日志与报告中的 Token、Cookie 和私网 IP 脱敏。

漏洞披露流程请查阅 [SECURITY.md](SECURITY.md)，完整威胁模型见 [docs/SECURITY.md](docs/SECURITY.md)。

---

## 9. 应用对接与生态项目

### DebugBridge v1（免 ADB 跨应用诊断桥）

白名单内的空间应用 Debug 变体可暴露只读 `ContentProvider`（`content://<pkg>.diagnostics`），通过 `GET /v1/debug/diagnostics` 返回脱敏后的 `summary`、`events` 与 `last_crash` JSON，在无线 QA 回归中替代 `adb logcat`：

```bash
./bin/pico-cu --target pico-lan diagnostics --pkg dev.lethewind.bilispace --kind summary
```

### 相关开源项目

- **[BiliSpace](https://github.com/Lethewind/bilispace)** — 面向 PICO OS / Android XR 的空间哔哩哔哩客户端，已完整集成 DebugBridge v1，作为 PicoCU 空间 QA 自动化与免 ADB 无线调试的参考落地应用。
- **[pico-type](https://github.com/Lethewind/pico-type)** — 面向 PICO 头显的轻量级跨机文本与剪贴板直输工具。

---

## 10. 构建与测试

### 环境要求

- **Python**：3.8 – 3.12（零第三方依赖；可选安装 `Pillow` 启用像素级 QA 视觉 Diff）。
- **Android**：JDK 21（兼容 JDK 17+）及 Android SDK（`compileSdk 37`、`build-tools 37.0.0`）。

### 全量验证命令

```bash
# 1. 主机侧 Python 单元测试（CLI、MCP、QA、Copilot Bridge、v0.4/v0.5 契约）
python3 -m unittest discover -s tests -v

# 2. Android 端侧单元测试与 Debug APK 构建
./gradlew :app:testDebugUnitTest :app:assembleDebug

# 3. 隐私扫描、密钥防泄露与双语 README 一致性校验
python3 scripts/check_privacy.py
```

---

## 11. 故障排查

- **无障碍服务显示未连接**：重新打开系统无障碍设置（`./bin/pico-cu open-settings`），关闭再开启 **PicoCU**，随后运行 `./bin/pico-cu doctor` 检查状态。
- **LAN 自动发现返回 0 台设备**：确认头显与主机位于同一 RFC 1918 Wi-Fi 子网且未开启 AP 隔离；确认头显端已开启 LAN（或已执行 `pico-cu lan-bootstrap`）；确认 `~/.config/picocu/picocu.token` 与头显端一致。
- **远程调用返回 `423 CONTROL_STOPPED`**：头显端已触发急停。请在头显界面点击**恢复**，或经 USB/ADB 回环执行 `./bin/pico-cu --transport adb safety resume`（LAN 恢复按安全边界固定返回 `403 LOOPBACK_ONLY`）。
- **返回 `403 SENSITIVE_SCREEN_BLOCKED`**：当前前景存在受保护窗口（密码、支付、锁屏、系统安装器/设置页或用户黑名单应用），请在头显端退出该窗口后再重试。
- **无线装包失败**：先运行 `pico-cu doctor` 确认 `canRequestPackageInstalls` 为 `true`（可通过 `pico-cu lan-bootstrap` 或系统设置授权）。`--auto-confirm` 仅允许白名单包名。

---

## 12. 贡献与许可证

- 欢迎提交 Issue 与 Pull Request！贡献前请阅读 [CONTRIBUTING.md](CONTRIBUTING.md) 与 [行为准则](CODE_OF_CONDUCT.md)。
- 本项目采用 **MIT 许可证**开源 —— 详见 [LICENSE](LICENSE) 与 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
- **商标声明**：文档中提及的 PICO、Android、Google、Claude 等名称均为其各自所有者的注册商标。PicoCU 为独立社区项目，与上述各方无官方关联。
