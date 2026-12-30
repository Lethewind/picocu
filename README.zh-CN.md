# PicoCU v0.6.5

[English](README.md)

## 一句话介绍

PicoCU 让 Python 自动化工具与读屏助手操控 PICO 头显上的 Android 应用。**开启无障碍服务后，PicoCU 可以读取和操作其他应用窗口。** 请使用测试账号，必要时在设备上急停。

## 演示

下方架构图展示本机测试链路。头显实录待设备验证和素材授权后提供。

## 状态

调试预览版，versionCode 13。面向 PICO OS 6.4 和 Android API 32+ 设备及模拟器。本版覆盖主机和 JVM 回归，头显、模拟器及其他 XR 设备待验证。

## 快速开始

准备已授权的 USB 测试设备，把 `USB_SERIAL` 设为 ADB 标识，构建前按下方说明准备工具链。

```bash
./gradlew --offline assembleDebug
adb -s "$USB_SERIAL" install -r app/build/outputs/apk/debug/app-debug.apk
./bin/pico-cu --target local --serial "$USB_SERIAL" open-settings
```

在系统无障碍设置中启用 PicoCU，打开应用后检查鉴权连接。调试包支持 CLI 经 ADB 获取设备凭据并保存在本机，Unix 文件权限为 0600。

```bash
./bin/pico-cu --target local --serial "$USB_SERIAL" status
```

## 能力与限制

支持窗口和控件树、快照引用操作、批执行、帧差分、剪贴板同步及装包测试。窗口截屏需要 API 34+。沉浸式内容可能返回空帧或透明帧。实验性 `pico-xr` 使用系统当前的截屏模式，按宽高比估算窗口或视野。配对码和 LAN 加密仍在规划中。

## 架构

```mermaid
flowchart LR
    CLI --> ADB
    MCP --> ADB
    QA --> ADB
    ADB --> PicoCU
    PicoCU --> AccessibilityService
    PicoCU -->|Copilot| Backend
```

本机 ADB 将主机 18767 端口转发至设备回环 18765。使用可选 Windows SSH 中继时，配置 `PICOCU_SSH_HOST` 并显式选择 `--target pico`、`pico-lan` 或 `emulator`。[架构路线图](docs/ARCHITECTURE.md) · [CLI 参考](docs/CLI.md)

## CLI、MCP 与 QA

运行 `status` 后设置环境变量 `PICOCU_TOKEN_FILE`，指向配置目录生成的 `picocu-local.token`。在 MCP 客户端配置 stdio 启动命令，交互运行时用 EOF 结束。

```bash
./bin/pico-cu --serial "$USB_SERIAL" tree --interactive
export PICOCU_URL=http://127.0.0.1:18767
python3 mcp/picocu_mcp.py
```

```bash
./bin/pico-qa audit --url "$PICOCU_URL" --out qa-output/audit.html
```

请求与离线报告示例见 [MCP](docs/MCP.md) 和 [QA](docs/QA.md)。

## 安全与隐私

LAN 默认关闭。`lan-bootstrap` 会打开 18768 明文 HTTP 端口、同步凭据并授予安装权限，仅适合隔离的可信网络。敏感屏检测可拦截操控和截屏。在设备点「停止」急停，通过本机界面或已鉴权的回环通道恢复。发送给所选后端前预览 Copilot 上下文。原生截图可能保留在系统相册。[安全策略](SECURITY.md) · [随行助手](docs/COPILOT_DESIGN.md)

## 对接应用

DebugBridge 从 BiliSpace 等兼容调试应用读取脱敏诊断。需安装相应的 Provider 并授权访问。升级要求签名证书一致，首次安装和自动确认限定 `dev.lethewind.*`。

## 构建与测试

准备 JDK 21、SDK 37、Build Tools 37.0.0、Gradle Wrapper 和测试用 Python 3.13。离线构建依赖缓存的发行包和依赖。设备命令需要 ADB。请保留 `bin/` 和 `mcp/` 的相对位置。

```bash
python3 -B -m unittest discover -s tests
python3 -B tools/oss_preflight.py
./gradlew --offline test lintDebug assembleDebug
```

## 故障排查

本机原生截屏返回 `BRIDGE_UNREACHABLE` 表示转发端口拒绝连接，`BRIDGE_CONNECTION_CLOSED` 表示收到完整响应前连接中断。查看 `bridge.phase` 和 `bridge.forwardMapping`。若转发匹配，请检查头显上的 PicoCU 和无障碍服务，再用同一序列号执行 `health`。在 `action` 阶段断连时，重试前先检查相册。[CLI 诊断](docs/CLI.md)

先检查 ADB 授权和无障碍开关。出现 `ACCESSIBILITY_WINDOWS_EMPTY` 时，唤醒、解锁设备，打开应用再重试。必要时重新开启服务，用 `health` 查看 `serviceLifecycle`。LAN 连接检查开关、网络与凭据，安装失败检查授权、包名和签名。升级时将 `PICOCU_CONFIG_DIR` 指向旧目录，使用中继时显式指定目标。卸载前关闭 LAN 和无障碍服务，轮换凭据、撤销 ADB 授权，删除主机凭据、截图及报告，再卸载应用。

## 贡献与许可证

本社区项目独立于 PICO 和 Google，商标归各自持有人所有。[贡献指南](CONTRIBUTING.md) · [行为准则](CODE_OF_CONDUCT.md) · [MIT](LICENSE) · [第三方声明](THIRD_PARTY_NOTICES.md) · [变更记录](CHANGELOG.md) · [发布清单](docs/OPEN_SOURCE_CHECKLIST.md)
