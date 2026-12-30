# PicoCU v0.6.5 命令行参考

在检出目录中把 `bin/` 加入 PATH，或将下文的 `pico-cu` 写为 `./bin/pico-cu`。保留同级 `mcp/` 目录。

## 连接与配置

- 默认 `--target local`。本机 `auto` 和 `adb` 使用 ADB 转发到设备回环端口 18765，主机端口 18767。多台设备使用 `--serial`。本地 LAN 要显式选择 `--transport lan`。
- 可选的 Windows SSH 中继通过 `PICOCU_SSH_HOST` 启用，值为操作者的 SSH 主机或别名。可指定 `PICOCU_SSH_CONFIG`、`PICOCU_WIN_ADB`，默认使用配置目录已有的 ssh_config 或系统 SSH 配置，以及中继 PATH 的 adb.exe。主机需有 SSH 和 SCP，中继需有 PowerShell、curl 和 ADB。
- 慢速跳板可用 `--ssh-timeout 秒数`（写在子命令之前）或 `PICOCU_SSH_TIMEOUT` 调整 SSH 握手时限，取整数 5 到 120，默认 30，参数优先。远端命令的执行时间另计。
- 中继目标 `--target pico` 默认优先 ADB，ADB 不可用时可回退 LAN。传输结果不确定的写操作禁止自动重放。`--target pico-lan` 直接使用中继 LAN，`--target emulator` 通过中继选择唯一模拟器。可用 `--serial` 指定设备，未指定时需要 ADB 能唯一解析目标。
- `PICOCU_CONFIG_DIR` 可指定配置目录。默认使用 `$XDG_CONFIG_HOME/picocu` 或 `~/.config/picocu`，macOS 无 XDG 时用 `~/Library/Application Support/PicoCU`，Windows 用 `%APPDATA%/PicoCU`。升级复用旧目录时将变量指向原目录，按需显式指定中继地址、路径和模拟器序列号。
- CLI 按 `PICOCU_TOKEN`、`--token-file`、`PICOCU_TOKEN_FILE`、目标专属文件顺序读取。默认本地文件为 `picocu-local.token`，中继头显目标共享 `picocu.token`，模拟器独立。Unix 凭证文件权限为 0600。可通过 `PICOCU_LAN_ENDPOINT_FILE` 和 `PICOCU_SNAPSHOT_FILE` 覆盖端点与快照路径。
- `lan-bootstrap` 通过 ADB 同步调试包凭据、授予安装未知应用权限并开启明文 LAN。仅在可信隔离网络按需使用。默认不启用。认证发现验证响应签名，`--show-ip` 会显示明文地址。仅缓存唯一的已认证设备。旧版无认证标记的缓存会重新发现，多台设备用 `--lan-host` 明确选择。`tokenPreview` 显示 SHA-256 摘要前 8 位。

### 中继分层诊断

中继连接失败时退出 2，标准错误输出的 JSON 含 `errorCode`、`stage` 和 `hint`，SSH 失败时还有 `reason`。输出不含主机地址、用户名和 SSH 原文。`doctor` 将同一诊断放在 `adb.diagnosis`。

| `stage` | 含义 | 处理 |
|---|---|---|
| `jump_host_timeout` | SSH 握手未在时限内完成，**设备状态未知** | 增大 `--ssh-timeout` 后重试 |
| `relay_host_unreachable` | 跳板或中继拒绝连接，或认证、主机指纹、域名解析失败，见 `reason` | 核对中继主机和 SSH 配置 |
| `forward_bind_failed` | 端口转发失败 | 在中继主机检查 `adb forward --list` 和端口占用 |
| `adb_target_offline` | 中继正常，ADB 没有唯一可用的设备 | 重新连接无线 ADB，或用 `--serial` 指定 |
| `adb_unauthorized` | 设备尚未授权 ADB 调试 | 在头显中允许调试 |

超时发生时无法区分慢的是跳板还是中继，两者都归入 `jump_host_timeout`。SSH 登录失败后不再尝试 LAN，因为中继目标的 LAN 请求也经过同一条 SSH 连接。

### 多窗口与坐标

`windows` 和 `tree` 为每个窗口标注 `windowId`、`type`、`layer`、`bounds`、`focused`、`active`、包名、`role` 和 `coordinateSpace`。用 `tree --window ID` 或 `tree --role subwindow` 筛选。

- `role`：`main`、`subwindow`、`popup`、`input_method`、`system`、`overlay` 或 `unknown`。
- `coordinateSpace`：`screen` 可用于坐标点击。`window_local` 表示子窗局部坐标，`unknown` 表示无法确认，两者都要用 `click --window ID --text ...` 等选择器操作。

系统不直接提供坐标系，`role` 和 `coordinateSpace` 由父窗口、标题、包名、显示屏和边界推断。同一应用的多个独立窗口中，面积较小的会标为 `subwindow`。

`tap`、`double-tap`、`long-press`、`swipe` 和 `pinch` 可加 `--window ID` 与 `--display ID`。指定窗口后，窗口不存在、坐标系未确认、显示屏不符或坐标越界都会拒绝执行。未指定 `--window` 时按屏幕坐标直接发送。绑定窗口和按角色筛选要求设备端为 0.6.5。

## 能力一览

| 命令 | 说明 |
|---|---|
| `pico-cu doctor` | 按所选传输诊断权限与健康状态，中继目标 pico 的 auto 同查 ADB 和 LAN |
| `pico-cu lan-bootstrap` | 经 ADB 回环同步 Bearer Token（0600 文件）并授予 `REQUEST_INSTALL_PACKAGES` appops |
| `pico-cu lan-discover [--timeout 3] [--show-ip]` | 本地或通过已配置中继向局域网广播 UDP `18769` 发现头显，唯一认证结果可缓存（0600） |
| `pico-cu package <pkg>` | 查询指定包是否安装、`versionName`、`versionCode` 与更新时间 |
| `pico-cu diagnostics [--pkg dev.lethewind.bilispace] [--kind summary\|events\|last_crash] [--reset]` | 免 ADB 读取白名单调试应用脱敏诊断数据（DebugBridge v1） |
| `pico-cu safety [status\|stop\|resume\|ball-on\|ball-off]` | 查询端侧安全状态、触发急停、本地回环恢复或切换随行悬浮球 |
| `pico-cu install <apk> [--expected-pkg PKG] [--auto-confirm] [--timeout 60]` | 计算 SHA-256 并流式上传 APK 至头显安装（`--auto-confirm` 仅允许 `dev.lethewind.*`） |
| `pico-cu launch PKG_OR_COMPONENT [--clear-task]` | 拉起应用（LAN 模式下自动走 `POST /v1/launch`，中继 `pico` 的 `auto` 在 ADB 离线时切 LAN） |
| `pico-cu status` 或 `pico-cu health` | 查看设备版本、服务状态、LAN 状态、装包权限、焦点窗口与截屏能力。用 `pico-cu --version` 查看本地 CLI 版本 |
| `pico-cu windows` | 列出当前空间中的所有窗口（ID、包名、标题、坐标、active/focused） |
| `pico-cu tree [--window ID \| --pkg PKG] [--role ROLE] [--all] [--include-invisible] [--interactive] [--since SNAP_ID] [--json]` | 生成控件树和 `@ref`，支持增量差分。默认穿过不可见的空间容器查找可见子控件。`--all` 展开所有窗口，`--include-invisible` 保留不可见节点 |
| `pico-cu shot -o out.png [--mode auto\|pico-xr\|window\|display] [--diff] [--session ID] [--zoom X,Y,W,H]` | 原生 XR 截屏沿用头显的窗口或视野模式。HTTP 窗口/显示屏截图支持 Skydive 视觉差分与无损局部放大 |
| `pico-cu run-steps --file examples/steps.json [--continue-on-error] [--no-observe] [--since SNAP_ID]` | 端侧单轮批执行安全交互步骤并可选返回语义验证与增量树差分（`POST /v1/run_steps`） |
| `pico-cu clipboard watch [--after SEQ] [--wait-ms 25000] [--client-id ID] [--stdout-only]` | 长轮询头显随行助手外发队列，净化 ANSI/BiDi/NUL 后写入主机剪贴板并回执 `ack` |
| `pico-cu click (--ref @12 \| --text "搜索" \| --contains "..." \| --desc "..." \| --id "...")` | 语义点击节点（失败时自动回退到中心坐标轻触） |
| `pico-cu type "中文内容" [--ref @12] [--submit]` | 直接输入任意 UTF-8/中文文本 |
| `pico-cu tap X Y` / `double-tap` / `long-press` / `swipe` / `pinch` | 原生手势注入（支持双指缩放捏合） |
| `pico-cu scroll (--ref @12 \| --text "...") [--dir forward\|backward]` | 滚动可滚动容器 |
| `pico-cu wait (--text "..." \| --contains "...") [--gone] [--timeout 5000]` | 等待目标控件出现或消失 |
| `pico-cu global (back\|home\|recents\|notifications\|quick_settings)` | 全局系统动作 |
| `pico-cu key KEYCODE` | LAN 通过无障碍执行全局动作，ADB 支持原始按键 |
| `pico-cu open-settings` | 通过 ADB 打开无障碍设置页 |

### 连接健康与失绑诊断

PicoCU `0.6.5`（`versionCode=13`）的 `pico-cu status` 和 `pico-cu health` 都读取鉴权接口 `GET /v1/health`。HTTP 200 表示收到诊断结果。自动化调用可检查 `ok` 和命令退出码。主机也会检查旧版响应中的 `serviceConnected`、`windowCount` 或 `windows`。

| `healthStatus` | 诊断与恢复 | CLI 退出码 |
|---|---|---|
| `healthy` | 服务已绑定且有可见窗口 | 0 |
| `degraded` | 已连接但读到零个窗口（`ACCESSIBILITY_WINDOWS_EMPTY`），或读窗失败（`WINDOW_QUERY_FAILED`）。唤醒并解锁设备，打开应用后重试。若仍异常，关闭再开启 PicoCU 无障碍服务 | 1 |
| `unhealthy` | 绑定已失效（`ACCESSIBILITY_SERVICE_UNBOUND`）。在系统设置中重新开启 PicoCU 无障碍服务，再运行 `pico-cu status` | 1 |

异常时返回 `ok=false`、`errorCode` 和 `hint`。查看 `serviceLifecycle` 中的 `bindingAbnormal`、`bindCount`、`lastWindowCount` 和 `lastAnomalyReason` 可追溯最近异常。四个回调时间 `lastServiceConnectedAtMs`、`lastInterruptAtMs`、`lastUnbindAtMs`、`lastDestroyAtMs` 使用 Unix 毫秒，尚未发生时为 `null`。记录保存在进程内，同一进程重绑后可查，进程重启后清零。恢复后的当前状态以 `healthStatus` 为准。

本机 ADB 的 `health` 和 `status` 遇到连接被拒、关闭或重置时，会重新建立指定设备的转发并重试一次健康查询。断连持续时退出 2，标准错误输出 `stage="health"` 和下文的 `bridge` 诊断。恢复后的健康响应保留 `bridge`，退出码仍按服务状态判定。

### 无线按键与截图

`--target pico-lan` 或 `--transport lan` 下，`key` 走 `POST /v1/action` 的 `global` 动作，沿用急停和敏感屏检查。名称忽略大小写，可带 `KEYCODE_` 前缀，例如 `pico-cu --target local --transport lan key KEYCODE_BACK`。

| 动作 | 常用别名 | Android 键码 |
|---|---|---|
| `back` | `KEYCODE_BACK` | 4 |
| `home` | `KEYCODE_HOME` | 3 |
| `recents` | `app_switch`、`recent_apps` | 187、312 |
| `notifications` | `notification` | 83 |
| `quick_settings` | `qs`、`KEYCODE_QUICK_SETTINGS` | 使用名称 |

快捷设置面板使用 PicoCU 别名。Android 的 `KEYCODE_SETTINGS`（176）打开系统设置页，和音量、手柄等原始按键一样需走 ADB。

`pico-cu --target local --transport lan shot --mode window -o panel.png` 只抓取目标窗口（Android 14+）。可通过 `pico-cu --target local --transport lan windows` 核对 `--window` 和 `--display`。端侧收到限频码 3 会等待 450 毫秒，复查敏感屏后重试一次。错误 JSON 保留 `code`、`errorCode` 和 `retryable`。本地异常使用负值，受保护窗口返回 HTTP 403、`ruleId=window.flag_secure`，系统回调码在 `screenshotCode`。

若空间窗口返回系统码 1，且允许抓取整屏，可用 `--mode auto` 在整屏检查通过后回退，或用 `--mode display --display ID` 指定显示屏。输出的 `mode` 和 `fallback` 记录实际模式及回退原因。系统拒绝权限或窗口受保护时停止截图。

若 `display` 或 `auto` 返回 `SCREENSHOT_TRANSPARENT_FRAME`（`-10`），说明原帧的所有像素都完全透明。PICO OS 6.4 上可用 `pico-cu --target local --serial "$USB_SERIAL" shot --mode pico-xr --cleanup -o shot.jpg` 调用系统截屏。要指定窗口或视野，请先在头显的截屏工具栏选择模式。

### macOS / Linux 本机原生截屏

在头显上启用 PicoCU 无障碍服务并授权 ADB。USB 连接使用设备序列号，无线连接使用已启用的无线调试地址和端口。将示例中的变量替换为实际值。

```bash
pico-cu --target local --serial "$USB_SERIAL" shot --mode pico-xr --max-width 0 -o original.jpg
pico-cu --target local --serial "$HEADSET_IP:5555" shot --mode pico-xr --cleanup -o shot.jpg
```

本机按 `PICOCU_ADB`、`PATH`、`~/.local/bin/adb`、`$ANDROID_HOME/platform-tools/adb` 的顺序查找可执行文件。无线地址尚未在线时，CLI 会执行一次 `adb connect` 并复查指定设备。USB 和无线都通过 ADB 转发访问已鉴权的 PicoCU 接口，使用 `--transport auto` 或 `adb`。

截屏前先记录已有文件，再通过本机转发发送不带凭据的 `GET /v1/ping`。旧桥接返回 404 时继续走已鉴权的点击接口。转发命令成功后，设备端服务仍可能尚未监听。只读探测或控件等待断连、点击连接被拒时，CLI 等待 200 毫秒，重新执行 `adb -s "$SERIAL" forward tcp:18767 tcp:18765` 并重试当前请求。一次截屏最多重试一次。点击发出后若连接关闭或重置，结果未知，CLI 停止操作，请先核对相册。明确的 HTTP 拒绝、急停或敏感屏拦截也会停止操作。

本机 `pico-xr` 省略 `-o` 时在当前目录生成唯一文件名，完整路径见 `output`。默认宽度上限为 1280 像素，有可用的 `ffmpeg` 时等比缩小宽图。`--max-width 0` 或无法缩放时保存原图。`--cleanup` 在校验并保存本机文件后删除对应的头显截图，随后通知媒体库。`cleanedUp` 表示设备端删除是否成功。

### 原生截屏结果与故障排查

`pico-xr` 成功响应中，`origWidth`、`origHeight` 为原图像素尺寸，`width`、`height` 为实际保存的尺寸。`capture_kind` 按原图比例估计，接近 2622×1664 时为 `window_hint`，接近 16:9 时为 `fov_hint`，容差 2%，其他比例为 `unknown`。相同比例的窗口和视野仍需核对画面。

确认点击后，主机轮询 `DCIM/Screenshots` 约 25 秒，排除触发前已有文件。新图连续三次间隔 400 毫秒读到相同的正字节数，且检测到图片结束标记后才拉取。失败时标准错误输出 JSON，退出码为 2。

本机截屏遇到桥接异常时保留 `stage="trigger"`。`bridge.phase` 细分为 `forward`（转发）、`probe`（探测）、`action`（点击）或 `wait`（等待控件）。`forwardStatus` 是 ADB 命令结果，取值 `established` 或 `failed`。最终失败时还会查询 `adb forward --list`，只报告 `forwardMapping` 的状态。检查所选序列号、主机端口 `hostPort=18767` 和设备端口 `devicePort=18765`，匹配为 `matched`，端口缺失为 `missing`，指向其他设备或端口为 `mismatch`，查询失败为 `unknown`。重试次数 `retryCount` 为 0 或 1。重试后即使成功也会附带 `bridge` 和首次错误 `firstErrorCode`。

| `stage` | `errorCode` | 操作 |
|---|---|---|
| `trigger` | `ADB_FORWARD_FAILED` | 核对指定设备的 ADB 授权、连接状态和本机端口占用 |
| `trigger` | `BRIDGE_UNREACHABLE` | 本机端口拒绝连接。核对 `adb forward --list`，必要时重建指定设备的转发 |
| `trigger` | `BRIDGE_CONNECTION_CLOSED` | 对端关闭或重置连接。若转发匹配，请核对头显 PicoCU 版本，重新开启无障碍服务，再执行 `pico-cu --target local --serial "$SERIAL" health` |
| `trigger` | `BRIDGE_PROBE_FAILED` | 探测超时或未返回有效响应。确认端口指向 PicoCU 的 HTTP 桥接并检查健康状态 |
| `trigger` | `PICO_XR_ENTRY_MISSING` | 在控制中心添加“截屏”快捷项或打开系统截屏工具栏 |
| `trigger` | `PICO_XR_ENTRY_NOT_VISIBLE` | 关闭遮挡弹窗，展开控制中心，确认截屏按钮可点击 |
| `trigger` | `PICO_XR_DCIM_UNAVAILABLE` | 触发前读取目录失败，请检查 ADB 连接及存储访问权限 |
| `trigger` | `PICO_XR_REQUEST_FAILED` | 触发未获确认，请用 `pico-cu status` 检查授权、急停和敏感屏状态 |
| `wait_file` | `PICO_XR_FILE_TIMEOUT` | 已触发，等待新图稳定落盘超时，请检查相册和剩余存储空间 |
| `pull` | `PICO_XR_PULL_FAILED` | 拉取、完整性校验或保存失败，请检查 ADB 连接和本机剩余空间 |
