# PicoCU v1.0 架构设计（路线图）

当前调试版为 v0.6.5。可用功能与接口见 [CLI](CLI.md)、[MCP](MCP.md) 及[当前安全行为](SECURITY.md)。下文保留早期设计基线和目标接口。

| 项 | 内容 |
|---|---|
| 状态 | 设计稿，基线为 v0.2.0 源码 |
| 读者 | 端侧、CLI、MCP、QA 的实现者与评审者 |
| 关联文档 | [COPILOT_DESIGN.md](COPILOT_DESIGN.md)（v0.3 端侧细节）、[SECURITY.md](SECURITY.md)（威胁与护栏）、[OPEN_SOURCE_CHECKLIST.md](OPEN_SOURCE_CHECKLIST.md)（发布） |

文中标记含义：**[现状]** 已在 v0.2.0 源码中；**[目标]** 待实现；**[真机确认]** 依赖 PICO OS 实际行为，落地前必须先做实验。本文的 Android API 行为依据 AOSP 公开语义，未在头显上逐条验证。

## 1. 目标与边界

PicoCU 让外部程序或佩戴者本人，通过一套受控接口观察和操作头显里的 2D 空间窗口。

做：

- 列窗口、读控件树、截窗口、注入点击/手势/文本、装包、拉起应用。
- 不依赖 USB 或 ADB 的局域网工作方式。
- 两个上层出口：AI QA 自动化、头显随行助手。

不做：

- 不取 root，不使用隐藏 API，不绕过 `FLAG_SECURE`。
- 不支持公网直连，不自带中继服务。
- 不把服务声明为 `isAccessibilityTool` 来换取敏感数据访问权。
- 不承诺控制自行渲染的沉浸式 XR 场景。这类画面没有控件树，窗口截图也未必可用。

## 2. 分层架构

```mermaid
flowchart TB
    subgraph L4["上层出口"]
        QA["AI QA 自动化<br/>pico-qa：审计 / 回放 / 报告"]
        COP["头显随行助手<br/>悬浮球 / CopilotBackend"]
    end
    subgraph L3["协议层"]
        MCP["MCP Server（主机侧）"]
        CLI["pico-cu / pico-type（主机侧）"]
        HTTP["HTTP /v1/*（端侧）"]
    end
    subgraph L2["传输桥接层"]
        ADB["ADB forward → 端侧本地通道"]
        LAN["LAN 通道 + 发现"]
    end
    subgraph L1["端侧 PicoCU Core"]
        GATE["ActionGate<br/>串行 / 急停 / 幂等"]
        GUARD["SensitiveWindowGuard"]
        IND["ControlIndicator"]
        EXEC["ActionExecutor / ScreenshotCapture<br/>UiTreeExtractor / ApkInstaller"]
        DBG["DebugBridgeClient"]
    end
    APP["自家 App debug 变体<br/>DebugBridge v1 Provider"]
    OS["Android / PICO OS"]

    QA --> MCP
    QA --> CLI
    MCP --> CLI
    CLI --> ADB
    CLI --> LAN
    ADB --> HTTP
    LAN --> HTTP
    HTTP --> GATE
    COP --> GATE
    GATE --> GUARD
    GATE --> IND
    GATE --> EXEC
    HTTP --> DBG
    DBG --> APP
    EXEC --> OS
```

### 2.1 各层职责

| 层 | 负责 | 不负责 |
|---|---|---|
| 端侧 Core | 执行、授权裁决、急停、脱敏 | 理解任务意图 |
| 传输桥接 | 连通、对端认证、断线切换 | 业务重试决策 |
| 协议层 | 编解码、错误码、版本协商 | 二次实现护栏逻辑 |
| 上层出口 | 任务编排、模型调用、报告 | 直接调用 `AccessibilityService` |

### 2.2 不可破坏的约束

1. **单一咽喉**：所有观察和操作都经过 `ActionGate`。HTTP、悬浮球、QA 回放没有旁路。
2. **裁决在端侧**：主机侧可以更严，但不能放宽端侧结论。
3. **先亮灯，再动手**：指示条没有成功显示，操作不执行。
4. **屏幕内容不可信**：控件文字、网页、诊断日志都是数据，不能成为指令或授权依据。
5. **本地才能放权**：解除急停、改黑名单、信任签名、进入配对，只能由佩戴者在头显内完成。

### 2.3 现状与目标的差距

| 主题 | [现状] | [目标] |
|---|---|---|
| 并发 | 每个连接一个协程，直接调用 `ActionExecutor`，动作可能交错 | `ActionGate` 串行化 |
| 停止 | 无取消入口 | 代际号 + 协程取消 + 手势取消 |
| 敏感窗口 | 节点有 `password` 标记，但仍返回原文 | 端侧裁决与脱敏 |
| 本机通道 | 回环 TCP，无鉴权 | 抽象域套接字，校验对端 UID |
| LAN 通道 | 明文 HTTP + 单一全权 Token | TLS 固定 + 每客户端独立凭证与权限域 |
| 切换 | `auto` 每次先试 ADB，失败后重放到 LAN | 有状态选路，写操作带幂等键 |

## 3. 组件依赖图

```mermaid
flowchart LR
    SVC["PicoAccessibilityService<br/>（只管生命周期）"] --> ROUTER["V1Router"]
    SVC --> SESSION["ControlSessionManager"]
    SERVER["LocalHttpServer"] --> AUTH["AuthInterceptor"]
    AUTH --> ROUTER
    ROUTER --> GATE["ActionGate"]
    COPILOT["CopilotOrchestrator"] --> GATE
    COPILOT --> BACKEND["CopilotBackend"]
    GATE --> SESSION
    GATE --> GUARD["SensitiveWindowGuard"]
    SESSION --> IND["ControlIndicatorOverlay"]
    GATE --> ACT["ActionExecutor"]
    GATE --> SHOT["ScreenshotCapture"]
    GATE --> TREE["UiTreeExtractor"]
    GATE --> INST["ApkInstaller"]
    INST --> SIGN["TrustedSignerStore"]
    ROUTER --> DBG["DebugBridgeClient"]
    DBG --> SIGN
    AUTH --> CLIENTS["ClientRegistry"]
```

依赖规则：

- `SensitiveWindowGuard` 的规则求值是纯 Kotlin，不依赖 `AccessibilityNodeInfo`，可在 JVM 上测试。
- `CopilotBackend` 的实现不能引用 `AccessibilityService`、`ActionExecutor` 或 `ClientRegistry`。
- `PicoAccessibilityService.route()` 当前承担全部路由，v0.3 拆到 `V1Router`；服务类只保留生命周期和系统回调。

建议包结构（根包 `dev.lethewind.picocu`）：

```text
core/       ActionGate  ControlSessionManager  ActionExecutor  UiTreeExtractor  ScreenshotCapture
guard/      SensitiveWindowGuard  GuardRules  WindowFactsCollector  TreeSanitizer
overlay/    ControlIndicatorOverlay  CopilotBallOverlay
copilot/    CopilotOrchestrator  CopilotBackend  backends/
transport/  LocalHttpServer  LocalSocketServer  LanDiscoveryServer  AuthInterceptor  ClientRegistry
install/    ApkInstaller  InstallGuard  TrustedSignerStore
debug/      DebugBridgeClient
```

## 4. 协议层

### 4.1 传输端点

| 通道 | [现状] | [目标 v1.0] |
|---|---|---|
| 本机 | 回环 TCP `18765` | `localabstract:dev.lethewind.picocu.v1`，仅接受 shell/root UID |
| LAN HTTP | TCP `18768` 明文 | 移除 |
| LAN TLS | 无 | TCP `18770`，证书固定 |
| 发现 | UDP `18769` + NSD | 保留，增加 `tlsPort` 和协议版本 |

`adb forward tcp:<主机端口> localabstract:dev.lethewind.picocu.v1` 对主机仍表现为本地 TCP，CLI 只需改 forward 目标。

### 4.2 接口清单

| 方法与路径 | 权限域 | 经 Gate | 状态 |
|---|---|---|---|
| `GET /v1/ping` | 无 | 否 | 现状 |
| `GET /v1/health` | `observe` | 否 | 现状，增加 `bootId`、`controlState`、`features` |
| `GET /v1/windows` `/v1/tree` `/v1/events` | `observe` | 是 | 现状，增加脱敏 |
| `GET /v1/screenshot` | `observe` | 是 | 现状，增加裁决 |
| `POST /v1/wait` | `observe` | 是 | 现状，可被急停取消 |
| `POST /v1/action` `/v1/launch` | `control` | 是 | 现状 |
| `GET /v1/package` | `observe` | 否 | 现状 |
| `POST /v1/install` | `install` | 是 | 现状，增加签名校验 |
| `GET /v1/lan/config` `POST /v1/lan/rotate` | 仅本机 | 否 | 现状；`rotate` 目前 LAN 也可调用，需收紧 |
| `POST /v1/control/stop` | `control` | 否 | v0.3 |
| `GET /v1/clipboard/outbox` `POST /v1/clipboard/ack` | `clipboard` | 否 | v0.3 |
| `GET /v1/debug/*` | `debug` | 否 | v0.4 |
| `POST /v1/pair/*` | 配对窗口期 | 否 | v0.5 |

没有 `/v1/control/resume`。远端可以请求停止，但不能解除停止。

### 4.3 请求与错误约定

新增请求头：

| 头 | 用途 |
|---|---|
| `X-Request-Id` | UUID。所有写操作必带，用于去重和审计 |
| `X-Session-Id` | 可选，把一组动作归到同一次任务，指示条据此显示来源 |

错误体沿用现有 `ErrorResponse`，向后兼容地增加字段：

```json
{
  "ok": false,
  "code": 403,
  "errorCode": "SENSITIVE_WINDOW",
  "error": "Blocked by on-device guard",
  "ruleId": "auth.password_field",
  "retryable": false
}
```

| HTTP | `errorCode` | 客户端应做 |
|---|---|---|
| 401 | `UNAUTHORIZED` | 停止，提示重新配对，不自动重试 |
| 403 | `SENSITIVE_WINDOW` / `SCOPE_DENIED` / `LOOPBACK_ONLY` | 停止该步骤，交给用户 |
| 409 | `STALE_REF` | 重新拉树再决策 |
| 409 | `REQUEST_ID_CONFLICT` | 客户端错误，换新 ID |
| 423 | `CONTROL_STOPPED` | 结束整个任务，等用户在头显恢复 |
| 429 | `RATE_LIMITED` | 按 `Retry-After` 退避 |
| 503 | `INDICATOR_UNAVAILABLE` | 提示检查悬浮窗显示 |

实现时需同步扩展 `HttpResponse.reasonPhrase()`，当前没有 409、423、429。

兼容规则：`/v1` 内只加可选字段，不改变已有字段含义；客户端必须忽略未知字段，并依据 `features` 判断能力，不解析版本字符串。

### 4.4 `@ref` 一致性

`UiTreeExtractor.dumpTree()` 每次都清空并重建全局 `refMap`。两个客户端交替拉树时，同一个 `@12` 可能指向不同控件。目标行为：

- `TreeSnapshotResponse.snapshotId` 保留，`NodeQuery` 增加可选字段 `snapshotId`。
- 端侧保留最近 4 份快照，每份最长 60 秒。
- 指定了 `snapshotId` 但快照过期，或节点 `refresh()` 返回 `false`，返回 `409 STALE_REF`。
- `/v1/wait` 与装包轮询使用内部查询，不改写对外快照。

### 4.5 MCP 映射

MCP Server 是主机侧适配器，不持有额外权限。工具名和参数以 `docs/MCP.md` 为准，这里只约束行为：

- 工具只调用公开的 CLI 或 HTTP 契约，不自行拼接 `adb shell` 来绕过端侧护栏。
- `SENSITIVE_WINDOW` 和 `CONTROL_STOPPED` 作为工具错误原样返回，不能转成“成功但为空”。
- 控件文字和诊断内容放在结构化数据字段中，并标记 `untrusted: true`。
- 装包与读取诊断默认关闭，由主机配置显式启用。

## 5. 传输：ADB ↔ LAN 自愈切换

### 5.1 当前实现的问题

`Transport.http()` 在 `auto` 模式下捕获 `AdbUnavailableError` 后，把同一请求发往 LAN；`_http_lan()` 在缓存端点失败时也会重发。`curl` 超时同样被归为“不可用”，但请求可能已在端侧执行。结果是一次点击可能执行两次。

### 5.2 状态机

```mermaid
stateDiagram-v2
    [*] --> Probing
    Probing --> AdbActive: 本机通道 health 成功
    Probing --> LanActive: ADB 不可用且 LAN 认证成功
    Probing --> Offline: 两条通道都失败
    AdbActive --> Probing: 连接失败
    LanActive --> Rediscover: 连接失败
    Rediscover --> LanActive: 发现同一设备且身份校验通过
    Rediscover --> Probing: 3 秒内未发现
    LanActive --> AuthFailed: 401 或证书不匹配
    Rediscover --> AuthFailed: 设备身份不匹配
    LanActive --> AdbActive: 空闲时复查 ADB 成功
    Offline --> Probing: 退避到期或用户重试
    AuthFailed --> [*]: 需要重新配对
```

- 选路结果缓存 30 秒，避免每条命令都先等 ADB 超时。
- `LanActive → AdbActive` 只发生在没有进行中请求时。
- `Offline` 退避为 1、2、4、8 秒，上限 30 秒，加 20% 抖动。
- `AuthFailed` 不自动恢复，也不换一台设备继续尝试。

### 5.3 重放规则

| 失败时机 | 只读请求 | 写请求 |
|---|---|---|
| 确认未发出（拒绝连接、无设备） | 换通道重试 | 换通道重试 |
| 已发出，结果未知 | 可重试 | 仅当 `features` 含 `request-id` 且 `bootId` 未变，用同一 `X-Request-Id` 重试 |
| 已收到 HTTP 响应 | 不切换 | 不切换 |

端侧 `RequestDeduplicator`：

- 键为 `clientId + X-Request-Id`，值为请求摘要和最终响应；最多 256 条，保留 5 分钟。
- 同键同摘要：等待或返回第一次的结果。同键不同摘要：`409 REQUEST_ID_CONFLICT`。
- 同一客户端经 ADB 和 LAN 进入时必须映射到同一个 `clientId`，否则跨通道去重失效。
- 服务重启后记录丢失，因此 `bootId` 变化时客户端报告 `UNKNOWN_OUTCOME`，不重放。

## 6. 无线装包确认

### 6.1 状态机

```mermaid
stateDiagram-v2
    [*] --> Receiving
    Receiving --> Rejected: 超限 / 摘要不符
    Receiving --> Verifying: 落盘完成
    Verifying --> Rejected: 包名 / 签名 / 版本不符
    Verifying --> Committing: 校验通过
    Committing --> Installed: 系统允许免确认更新
    Committing --> AwaitingUser: PENDING_USER_ACTION
    AwaitingUser --> AutoConfirming: 已信任签名且请求自动确认
    AwaitingUser --> Installed: 用户手动确认
    AutoConfirming --> PostCheck: STATUS_SUCCESS
    AutoConfirming --> AwaitingUser: 授权失效或界面不匹配
    AwaitingUser --> Cancelled: 用户取消 / 急停 / 超时
    AutoConfirming --> Cancelled: 急停
    Installed --> PostCheck
    PostCheck --> Succeeded: 包名、版本、签名一致
    PostCheck --> Failed: 不一致
    Rejected --> [*]
    Cancelled --> [*]
    Succeeded --> [*]
    Failed --> [*]
```

### 6.2 实现要点

- **优先减少点击**：对已由 PicoCU 安装过的包，使用 `SessionParams.setRequireUserAction(USER_ACTION_NOT_REQUIRED)` 并声明 `UPDATE_PACKAGES_WITHOUT_USER_ACTION`。系统会按安装来源、目标 SDK 等条件决定是否放行；不满足时仍回到确认界面。**[真机确认]**
- **一次性授权**：自动确认只能由 `ApkInstaller` 内部持有的 `InstallConfirmGrant` 触发。授权绑定 `sessionId`、系统安装器包名、应用名，20 秒过期，最多成功点击 2 次。
- **外部动作不得点安装器**：`/v1/action` 命中安装器窗口一律拒绝。否则调用方可以用 `autoConfirm=false` 上传任意包，再自行点击“安装”，绕过包名白名单。
- **超时要收尾**：当前超时返回 `408` 后没有 `abandonSession()`，安装可能稍后仍然完成。目标是急停或超时后放弃会话；若系统已进入提交阶段，返回 `UNKNOWN_OUTCOME` 并提示用 `GET /v1/package` 核实。
- **长任务可查询**：v0.4 增加 `GET /v1/install/status?requestId=`，客户端断线后可以恢复查询。

签名校验见 [SECURITY.md §5](SECURITY.md#5-apk-签名绑定)。

## 7. DebugBridge v1

### 7.1 要解决的问题

自家 App 在头显上崩溃或播放失败时，不接 ADB 就看不到 `logcat`。普通应用也不能读取其他应用的日志。DebugBridge 由目标 App 的 **debug 变体主动提供** 有限、结构化、已脱敏的诊断数据，PicoCU 负责拉取和转发。

不提供：任意日志流、文件读取、SQL、Shell、堆转储、修改 App 状态。

### 7.2 通道选择

| 方案 | 结论 | 原因 |
|---|---|---|
| `ContentProvider.call()` | **采用** | 可按需拉起进程；系统提供调用方 UID；不需要常驻服务 |
| App 自建 HTTP 端口 | 否 | 增加监听面，需要另做一套鉴权 |
| 广播 | 否 | 可靠识别发送方困难，没有请求响应语义 |
| 共享存储文件 | 否 | 其他应用可能读到，清理困难 |
| 自定义 `signature` 权限 | 否 | 要求两个 App 使用同一证书，对外部贡献者不成立 |

### 7.3 整体流程

```mermaid
sequenceDiagram
    participant H as 主机（CLI / MCP）
    participant P as PicoCU
    participant D as 诊断进程 :picocu_diag
    participant F as App 私有目录
    participant M as App 主进程
    M->>F: 崩溃 / 播放异常 / 帧摘要（脱敏后写入）
    H->>P: GET /v1/debug/crashes?pkg=...
    P->>P: 校验 debug 权限域、目标包签名
    P->>D: ContentProvider.call("crashes")
    D->>D: 校验调用方 UID、包名、签名
    D->>F: 读取有界记录
    D-->>P: JSON（不超过 256 KiB）
    P-->>H: 附加来源标记后返回
```

诊断 Provider 运行在独立进程，读取主进程写下的文件。主进程崩溃后仍可查询。

### 7.4 App 侧接入

交付物是一个只被 `debugImplementation` 引用的 AAR：`debugbridge-android`。播放器适配单独放在 `debugbridge-media3`，未使用 Media3 的 App 可自行实现观察者。

```kotlin
// App 的 build.gradle.kts
dependencies {
    debugImplementation("dev.lethewind.picocu:debugbridge-android:1.0.0")
}
```

App 的 `src/debug/AndroidManifest.xml`：

```xml
<provider
    android:name="dev.lethewind.picocu.debugbridge.DebugBridgeProvider"
    android:authorities="${applicationId}.picocu.debugbridge"
    android:exported="true"
    android:process=":picocu_diag">
    <meta-data
        android:name="dev.lethewind.picocu.debugbridge.VERSION"
        android:value="1" />
    <meta-data
        android:name="dev.lethewind.picocu.debugbridge.TRUSTED_CALLER_SHA256"
        android:value="@string/picocu_trusted_caller_sha256" />
</provider>
```

`picocu_trusted_caller_sha256` 是 PicoCU 签名证书的 SHA-256，由本地构建配置注入，不提交到仓库。为空时 Provider 拒绝全部调用。

**零 release 侵入** 的可检查定义：

- release APK 不含 `dev.lethewind.picocu.debugbridge` 类、Provider、权限、字符串和初始化器。
- `src/main` 不引用 DebugBridge。播放器若没有可挂接位置，在 App 自己的代码中定义中性接口 `PlayerObserver`，由 `src/debug` 提供实现。这个接缝属于 App 设计，不引入 DebugBridge 类型。
- CI 对 release APK 执行 `apkanalyzer dex packages` 和 `apkanalyzer manifest print`，匹配到上述包名即失败。

### 7.5 Provider 契约

```kotlin
class DebugBridgeProvider : ContentProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val caller = callerVerifier.verify(Binder.getCallingUid(), callingPackage)
        if (!caller.allowed) throw SecurityException("DebugBridge caller rejected")
        return dispatcher.dispatch(method, DebugQuery.from(extras))
    }
    // query / insert / update / delete / openFile 全部拒绝
}
```

调用方校验必须全部通过：

1. `callingPackage` 等于 `dev.lethewind.picocu`，且属于 `Binder.getCallingUid()`。
2. `PackageManager.hasSigningCertificate(uid, digest, CERT_INPUT_SHA256)` 对固定摘要返回 `true`。
3. 当前 App 带 `ApplicationInfo.FLAG_DEBUGGABLE`。这是防止误打包的第二道保险。

| `method` | 输入 | 返回 |
|---|---|---|
| `handshake` | 无 | 协议版本、App 版本、支持能力、进程启动标识 |
| `crashes` | `sinceMs`、`limit`（1–20，默认 5） | 崩溃与系统退出摘要 |
| `player` | `sinceMs`、`limit`（1–50，默认 20） | 播放器异常与当前状态 |
| `frames` | `windowMs`（1000–60000，默认 10000） | 帧耗时摘要 |

`Bundle` 返回固定三个键：`status`（Int）、`schema`（Int，值为 1）、`json`（String）。JSON 超过 256 KiB 时丢弃最旧记录并设置 `truncated=true`，远离 Binder 事务上限。

### 7.6 数据格式

通用外层：

```json
{
  "schema": 1,
  "package": "dev.lethewind.bilispace",
  "versionName": "1.4.0-debug",
  "versionCode": 140,
  "generatedAtMs": 1760000000000,
  "truncated": false,
  "data": {}
}
```

`crashes.data`：

```json
{
  "records": [{
    "id": "c_01",
    "source": "uncaught",
    "timestampMs": 1760000000000,
    "process": "main",
    "thread": "main",
    "exception": "java.lang.IllegalStateException",
    "message": "Player released",
    "frames": ["dev.lethewind.bilispace.player.Session.play(Session.kt:42)"],
    "causes": [],
    "foreground": true,
    "fingerprint": "sha256:..."
  }]
}
```

`source` 取值：

- `uncaught`：由 `UncaughtExceptionHandler` 记录。
- `anr`、`native`、`low_memory`、`other_exit`：来自 App 查询自身的 `ActivityManager.getHistoricalProcessExitReasons()`。只返回原因、时间和截断后的摘要，不返回完整 trace。

`player.data`：

```json
{
  "current": {"state": "buffering", "positionMs": 12000, "bufferedMs": 800, "videoSize": "1920x1080", "codec": "hevc"},
  "errors": [{"timestampMs": 1760000000000, "code": "IO_NETWORK_TIMEOUT", "httpStatus": null, "retryCount": 2, "mediaIdHash": "h_7c1f"}],
  "counters": {"rebufferCount": 3, "rebufferMs": 4200, "droppedFrames": 18}
}
```

`frames.data`：

```json
{
  "windowMs": 10000,
  "refreshRateHz": 72.0,
  "frameCount": 702,
  "missedFrames": 9,
  "frozenFrames": 0,
  "totalMs": {"p50": 7.1, "p90": 11.8, "p99": 24.6, "max": 41.0},
  "source": "FrameMetrics",
  "scope": "app-window"
}
```

`frames` 只反映 App 窗口的 UI 渲染，不代表 XR 合成器帧率、重投影或视频解码帧率，报告中不得混用。

### 7.7 采集约束

| 采集器 | 做法 |
|---|---|
| `CrashRecorder` | 保存原 handler；同步写入临时文件并原子改名；`finally` 中始终调用原 handler。不启协程、不发网络、不弹窗 |
| `PlayerRecorder` | 只监听回调；保留 50 条 |
| `FrameRecorder` | `Window.OnFrameMetricsAvailableListener`，后台 Handler 聚合直方图；每 5 秒最多落盘一次 |
| `ExitInfoReader` | 在诊断进程中按需读取，不轮询 |

- 存储位置为 App 私有目录 `noBackupFilesDir/picocu_diag/`，总量上限 2 MiB，保留 7 天。
- 脱敏在**写入前**完成：去除 URL 的 query 和 fragment；移除 `Authorization`、`Cookie`、`token`、`sign` 等键值；邮箱、手机号、超过 12 位的连续数字替换为占位符；媒体 ID 使用每次安装随机盐做 HMAC。
- 异常消息截断到 512 字符，每个异常保留 40 帧，原因链保留 5 层。

已知限制：若 App 在 `Application.onCreate()` 就崩溃，诊断进程也会执行同一个 `Application`，可能一起失败。接入方可在 debug 变体使用独立的 `Application` 子类，检测到 `:picocu_diag` 时跳过业务初始化。这一步可选，未接入时 `handshake` 返回 `APP_UNAVAILABLE`。

### 7.8 PicoCU 侧接口

| 接口 | 说明 |
|---|---|
| `GET /v1/debug/apps` | 列出声明 v1 元数据且签名已被信任的应用 |
| `GET /v1/debug/handshake?pkg=` | 能力协商 |
| `GET /v1/debug/crashes?pkg=&sinceMs=&limit=` | 崩溃 |
| `GET /v1/debug/player?pkg=&sinceMs=&limit=` | 播放器 |
| `GET /v1/debug/frames?pkg=&windowMs=` | 帧摘要 |

```kotlin
interface DebugBridgeClient {
    suspend fun listApps(): List<DebugAppInfo>
    suspend fun call(pkg: String, method: DebugMethod, query: DebugQuery): DebugResult
}
```

实现要求：

- 用 `acquireUnstableContentProviderClient()`，避免对端进程死亡连带终止 PicoCU。
- 只接受固定的四个 `DebugMethod`，不透传任意方法名。
- 调用放在 IO 调度器，3 秒超时。Binder 调用不能可靠中断，因此每个包最多一个在途调用；连续 3 次超时后熔断 60 秒。
- 目标包签名必须在 `TrustedSignerStore` 中，防止仿冒包返回伪造诊断内容。
- 返回体再次做大小校验和脱敏，并附加 `untrusted: true`。

错误码：`APP_NOT_FOUND`、`BRIDGE_NOT_DECLARED`、`SIGNER_NOT_TRUSTED`、`CALLER_REJECTED`、`APP_UNAVAILABLE`、`UNSUPPORTED_METHOD`、`TIMEOUT`。

### 7.9 验收

| 编号 | 用例 | 预期 |
|---|---|---|
| DB-01 | debug App 主动抛出未捕获异常，拔掉 USB 后查询 | 10 秒内拿到对应记录，系统原崩溃流程照常 |
| DB-02 | 第三方 App 直接调用 Provider | `SecurityException`，无数据 |
| DB-03 | 同包名、不同签名的 PicoCU 调用 | 拒绝 |
| DB-04 | 可信摘要为空 | 拒绝全部 |
| DB-05 | 异常消息含 URL 参数、Cookie、邮箱 | 落盘文件与响应中都没有原文 |
| DB-06 | 构建 release APK | 找不到 DebugBridge 类、组件和字符串 |
| DB-07 | Provider 阻塞 10 秒 | PicoCU 约 3 秒返回 `TIMEOUT`，其他接口不受影响 |
| DB-08 | 诊断进程在调用中被杀 | PicoCU 进程存活，返回 `APP_UNAVAILABLE` |
| DB-09 | 写入 1000 条错误 | 存储不超过 2 MiB，响应不超过 256 KiB |

## 8. 上层双出口

### 8.1 AI QA 自动化

`pico-qa` 使用公开接口完成布局审计、语义录制回放和离线报告。对 Core 的要求：

- 回放优先使用 `viewId`、文字和描述，坐标只作为最后手段，并记录是否使用了 `usedFallbackTap`。
- 每一步记录 `requestId`、窗口、耗时、裁决结果和 `errorCode`。
- 报告只保存脱敏后的树。被拒绝的截图显示为“端侧已屏蔽”，不能当作空白页缺陷。
- 遇到 `CONTROL_STOPPED` 立即结束整套用例，状态记为 `aborted`，不记失败。

### 8.2 头显随行助手

悬浮球在端侧直接进入 `ActionGate`，不绕道 HTTP。模型后端只能返回文本和动作提案，由端侧校验和执行。详见 [COPILOT_DESIGN.md](COPILOT_DESIGN.md)。

## 9. 可观测性与性能预算

端侧审计日志是 500 条的内存环形缓冲，字段为时间、`clientId`、`requestId`、动作类型、目标包、裁决、`ruleId`、耗时。不记录输入文本、控件文字、截图、Token。

| 指标 | 预算 |
|---|---|
| Guard 单次裁决（800 节点） | p95 ≤ 30 ms |
| 急停到不再派发新动作 | p95 ≤ 100 ms |
| LAN 单次点击端侧开销（不含系统动画） | p95 ≤ 150 ms |
| 待机时轮询 | 无；仅事件驱动 |
| 截图编码并发 | 1 |

以上是验收目标，尚无实测基线，v0.3 开工时先补测。

## 10. 版本演进路线

| 版本 | 内容 | 退出条件 |
|---|---|---|
| v0.2.1 | 修复 [SECURITY.md §2](SECURITY.md#2-v020-源码评审结论) 的 P0：本机通道鉴权、浏览器来源拒绝、安装器点击拦截、发现身份校验 | P0 用例全绿 |
| v0.3 | `ActionGate`、指示条与急停、敏感窗口引擎、悬浮球、剪贴板外发 | 急停与屏蔽真机矩阵通过 |
| v0.4 | DebugBridge v1、签名绑定、幂等键、装包状态查询 | DB 与 SIG 用例全绿；BiliSpace debug 接入 |
| v0.5 | 配对码、TLS 固定、多客户端权限域；与旧 Token 并存 | 配对与中间人用例全绿 |
| v1.0 | 移除 LAN 明文与旧 Token，冻结 `/v1` 和 DebugBridge v1 契约 | 发布门禁全过，两周无 P0/P1 |

依赖顺序：v0.2.1 不能后移，v0.3 会增加悬浮窗入口和外部模型，必须建立在本机通道已封闭的前提上。

## 11. 待真机确认

| 编号 | 问题 | 不成立时的方案 |
|---|---|---|
| Q-01 | `TYPE_ACCESSIBILITY_OVERLAY` 在 PICO OS 空间窗口中的位置和可见性 | 评估 `attachAccessibilityOverlayToWindow()`（API 34+）；仍不可见则禁用自动操作 |
| Q-02 | 音量键和手柄返回键是否到达 `onKeyEvent()` | 只保留确认可用的硬件键，并在界面写明 |
| Q-03 | 新手势能否立即取消进行中的手势 | 将长手势拆段，单段不超过 200 ms |
| Q-04 | 免确认更新是否生效 | 保留签名绑定后的自动确认 |
| Q-05 | 安装器包名、按钮和应用名展示 | 按系统版本维护匹配表，未知界面交给用户 |
| Q-06 | 本地抽象套接字能否经 ADB 转发访问 | 保留回环 TCP，但强制独立的本机 Token |
