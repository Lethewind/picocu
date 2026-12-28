# PicoCU v0.6.4 安全设计与验收

## 当前实现与风险

- `LocalHttpServer` 在回环和 LAN 对除 `GET /v1/ping` 以外的请求检查 Bearer 凭据，检查 Host、Origin、Referer，非流式非空正文要求 `application/json`。每个监听器最多 16 个并发连接，单地址最多 8 个，读头时限 5 秒，总长上限 32 KiB。单地址在一分钟窗口内累计 10 次鉴权失败，接下来 60 秒受保护请求返回 `429 AUTH_RATE_LIMITED`。管理和远程恢复接口限已鉴权回环，头显本机界面也能恢复急停。
- `LanAuthManager` 默认禁用 LAN。启用后使用明文 HTTP 和共享凭据。发现应答使用 HMAC，CLI 只缓存唯一已认证的发现结果。缓存用于后续连接，显式主机地址由操作者确认，仍需隔离可信网络。每客户端配对、TLS 和独立撤销属于后续目标。当前用轮换设备凭据和清理主机配置撤销访问。
- `InstallGuard` 首装和自动确认限制 `dev.lethewind.*`，升级要求安装包与已装应用签名集合一致。首装允许列表按包名前缀判断。发布前需另行核验来源和证书。安装回调校验随机动作和安装会话编号，API 32 使用签名权限，API 33+ 使用非导出接收器。
- 控制台、配置响应和 CLI 的凭据预览统一使用 SHA-256 摘要前 8 位。复制时标记敏感剪贴板。控制台防录屏可手动开启。
- `SensitiveScreenGuard`、急停和预览确认覆盖无障碍控制与助手。系统原生 XR 截屏使用系统工具栏与相册，用户应检查取景范围及残留文件。主机传输与错误字段见 [MCP.md](MCP.md)。安全问题请按[报告流程](../SECURITY.md)私下联系。
- 以下章节记录历史评审、目标架构与验收矩阵。原计划中的版本里程碑保留作追踪依据。第 2 节风险评级对应当时的源码，当前行为以上述实现及回归测试为准。

本文给出 v0.2.0 的源码评审结论、威胁模型、纵深防御，以及到 v1.0 的实现规范和验收用例。整体架构见 [ARCHITECTURE.md](ARCHITECTURE.md)，端侧护栏细节见 [COPILOT_DESIGN.md](COPILOT_DESIGN.md)。

评审方式为静态阅读 `app/`、`bin/pico-cu` 和 `README.md`，没有在头显上做攻击复现。行号对应提交 `856b7fa`。

## 1. 安全目标

| 目标 | 含义 |
|---|---|
| 授权 | 只有佩戴者批准的客户端能操作头显 |
| 保密 | 凭证、密码、支付和锁屏内容不离开端侧 |
| 完整性 | 只有受信签名的安装包可以自动确认 |
| 可见可控 | AI 操作可见，佩戴者可立即停止 |
| 可追溯 | 能回答谁在何时做了哪类操作，但不记录内容 |

信任假设：系统、AOSP 安装器、佩戴者和已配对主机可信。局域网、头显内其他应用、屏幕内容、模型输出和诊断数据不可信。

不防御：已取得 root 的设备、被完全控制的已配对主机、恶意系统固件、直接使用 ADB 的攻击者。已配对主机失陷时，权限域、敏感窗口屏蔽和急停仍用于限制损失。

## 2. v0.2.0 源码评审结论

已有的有效措施：LAN 请求在读取正文前鉴权；Token 由 `SecureRandom` 生成 32 字节并使用常量时间比较；上传有大小限制且边写边算摘要；自动确认限制包名前缀；发现载荷不含 Token；CLI 输出默认隐藏地址，凭证文件权限为 `0600`。

需要修复的问题：

| 编号 | 级别 | 问题 | 证据 | 处理版本 |
|---|---|---|---|---|
| S-01 | **P0** | 回环端口无鉴权。头显内任何有联网权限的应用都能读树、截图、操作，并从 `/v1/lan/config` 取得 LAN Token | `LocalHttpServer.kt:208`、`PicoAccessibilityService.kt:225` | v0.2.1 |
| S-02 | **P0** | 不检查 `Origin`、`Host` 和 `Content-Type`。头显浏览器中的网页可能向回环端口发送操作请求；若配合 DNS 重绑定，还可能读取响应 | `LocalHttpServer.kt:277`、`PicoAccessibilityService.kt:350` | v0.2.1 |
| S-03 | **P0** | 包名白名单可绕过：用 `autoConfirm=false` 上传任意包，再通过 `/v1/action` 点击“安装” | `ApkInstaller.kt:195`、`ActionExecutor.kt:115` | v0.2.1 |
| S-04 | **P0** | 发现响应没有身份证明，CLI 选用排序后的第一台设备，并向它发送明文 Token。局域网攻击者伪造响应即可取得 Token | `bin/pico-cu:448`、`bin/pico-cu:680` | 发现签名已落地，配对待实现 |
| S-05 | P1 | 自动确认未绑定安装会话。包名含 `packageinstaller` 的窗口都算安装器，且“允许”“继续”“确定”都可被点击，可能误点其他安装或授权请求 | `ApkInstaller.kt:86`、`ApkInstaller.kt:353` | v0.2.1 |
| S-06 | P1 | LAN 可以调用 `/v1/lan/rotate` 并在响应中取得新 Token。持有泄露 Token 的人能把合法用户踢出 | `PicoAccessibilityService.kt:253` | v0.2.1 |
| S-07 | P1 | API 32 上动态广播接收器默认导出，动作名可预测。其他应用可伪造安装状态，并让 PicoCU 启动其提供的 Intent | `ApkInstaller.kt:255` | v0.2.1 |
| S-08 | P1 | 密码节点仅标记 `password=true`，文字仍原样返回；事件文字也未脱敏；窗口截图被系统拒绝后会退到整屏 | `UiTreeExtractor.kt:371`、`PicoAccessibilityService.kt:79`、`ScreenshotCapture.kt:81` | v0.3 |
| S-09 | P1 | LAN 使用明文 HTTP，同网段监听者可取得 Token、截图和输入文本 | `PicoAccessibilityService.kt:171` | v0.5 |
| S-10 | P1 | 未限制连接数和鉴权失败次数。读超时按单次读取计算，慢速连接可长期占用线程 | `LocalHttpServer.kt:137`、`LocalHttpServer.kt:178` | v0.2.1 |
| S-11 | P1 | ADB 失败后向 LAN 重放写请求，可能重复点击或安装 | `bin/pico-cu:704` | v0.4 |
| S-12 | P2 | 装包超时没有放弃会话，返回超时后仍可能安装成功 | `ApkInstaller.kt:293` | v0.4 |
| S-13 | P2 | Token 预览展示 12 个真实字符；复制时没有标记为敏感剪贴内容 | `LanAuthManager.kt:179`、`MainActivity.kt:223` | v0.2.1 |

`X-Sha256` 由上传方提供，且可以省略。它只能发现传输损坏，不能证明安装包来源可信。

在 S-01 至 S-04 修复前，不应发布公开安装包，也不应在不受信的网络中开启 LAN。

## 3. 威胁模型

### 3.1 信任边界

```mermaid
flowchart LR
    subgraph NET["不可信局域网"]
        EVIL["恶意设备"]
    end
    subgraph HOST["已配对主机"]
        CLI["CLI / MCP / QA"]
        CRED["凭证与证书指纹"]
    end
    subgraph HMD["头显"]
        OTHER["其他应用 / 网页"]
        CU["PicoCU"]
        SENS["密码 / 支付 / 锁屏"]
        INST["系统安装器"]
        APP["debug App"]
    end
    LLM["外部模型后端"]
    CLI -- "TLS + 客户端凭证" --> CU
    EVIL -. "扫描 / 伪造 / 监听" .-> CU
    OTHER -. "本机请求" .-> CU
    CU -- "Guard" --> SENS
    CU -- "会话绑定" --> INST
    CU -- "双向签名校验" --> APP
    CU -- "确认后发送" --> LLM
    LLM -. "不可信动作提案" .-> CU
```

### 3.2 威胁清单

| 编号 | 攻击者与路径 | 影响 | 主要控制 |
|---|---|---|---|
| T-01 | 恶意局域网设备扫描端口、暴力尝试凭证 | 远程操控 | 私网校验、独立凭证、限速 |
| T-02 | 伪造发现响应或做中间人 | 取得凭证、画面 | 配对码、证书固定 |
| T-03 | 上传恶意包、同名异签包或降级包 | 执行恶意代码 | 包名 + 签名双校验、版本检查、会话绑定 |
| T-04 | 用操作接口点击安装、授权、设置界面 | 绕过专用护栏 | 系统界面禁止操作 |
| T-05 | 头显内应用或网页访问本机端口 | 借用无障碍能力 | 对端 UID、来源检查 |
| T-06 | Token 从日志、剪贴板、备份或进程参数泄露 | 长期控制 | 每客户端凭证、撤销、不落日志 |
| T-07 | 截图、树、事件暴露密码、验证码、支付信息 | 隐私和财产损失 | `SensitiveWindowGuard` |
| T-08 | 屏幕中的文字诱导模型执行操作 | 越权点击 | 动作白名单、应用绑定、用户确认 |
| T-09 | 已授权客户端在佩戴者不知情时操作 | 失去控制 | 指示条、急停、停止锁定 |
| T-10 | 恶意应用读取诊断接口或返回伪造数据 | 泄露、误导 | 双向签名校验、脱敏、标记不可信 |
| T-11 | 慢连接、大文件、大量请求 | 服务不可用 | 连接、时长、大小、并发上限 |
| T-12 | 构建链或依赖被替换 | 发布包被植入 | 受保护构建、依赖校验、公开指纹 |

## 4. 纵深防御矩阵

`●` 主要控制，`○` 辅助控制。

| 控制层 | 局域网攻击 | APK 替换 | 无障碍滥用 | Token 泄露 | 屏幕偷拍 |
|---|:---:|:---:|:---:|:---:|:---:|
| 默认关闭 LAN、私网地址校验 | ● | ○ | ○ | ○ | ○ |
| TLS 证书固定 | ● | ○ |  | ● | ● |
| 6 位码配对 | ● |  | ○ | ○ |  |
| 每客户端凭证、权限域、撤销 | ● | ○ | ● | ● | ○ |
| 本机通道 UID 与来源校验 | | ○ | ● | ● | ○ |
| 包名 + 签名双校验 | | ● | | | |
| 安装会话绑定 | | ● | ○ | | |
| `SensitiveWindowGuard` | | ○ | ● | ○ | ● |
| 指示条与急停 | ○ | ○ | ● | ○ | ○ |
| 限速与资源上限 | ● | ○ | ○ | ○ | |
| 脱敏审计 | ○ | ○ | ○ | ○ | ○ |

私网地址校验只减少暴露面，不代表对端可信。它不能替代认证与加密。

### 4.1 历史修复目标与设计方案

1. **本机通道（S-01）**：改用抽象域套接字，通过 `LocalSocket.getPeerCredentials()` 只接受 UID `0` 和 `2000`。ADB 调用使用 `localabstract` 转发。若真机不支持，则保留回环 TCP，并强制独立的本机 Token；该 Token 由 ADB 引导取得，不能从未鉴权接口读取。
2. **来源检查（S-02）**：出现 `Origin` 或 `Sec-Fetch-Site` 请求头即返回 `403`；`Host` 只接受 `localhost` 或 IP 字面量，拒绝域名；带 JSON 正文的请求必须是 `application/json`。不返回任何 CORS 允许头。
3. **安装器窗口（S-03、S-05）**：`/v1/action` 禁止命中安装器、权限授权界面和 PicoCU 自身。自动确认使用一次性内部授权，安装器须为系统应用，且等于 `confirmIntent` 实际解析到的包。
4. **发现身份校验（S-04）**：发送 Token 前先做挑战应答：

   ```text
   GET /v1/ping?nonce=<32 字节随机数 hex>
   proof = HMAC-SHA256(token, "picocu-ping-v1" || nonce || serverIp || serverPort)
   ```

   端侧用该连接的本地地址与端口计算，CLI 用自己连接的目标地址校验。证明不正确则不发送 Token。出现多台设备时要求用户指定，不能自动取第一台。此措施阻止简单冒充，但明文 HTTP 仍可被监听或转发，完整解决依赖配对和 TLS。
5. **Token 轮换（S-06）**：`/v1/lan/rotate` 仅限本机通道，LAN 返回 `403 LOOPBACK_ONLY`。
6. **广播接收器（S-07）**：API 32 上改用清单中 `exported=false` 的接收器；校验 `EXTRA_SESSION_ID` 与随机 nonce。
7. **资源限制（S-10）**：全局最多 32 个连接，单 IP 最多 8 个；请求头总时限 5 秒、总长 32 KiB；每 IP 每分钟最多 10 次鉴权失败，之后返回 `429` 60 秒；同时只允许一个上传。
8. **凭证展示（S-13）**：界面只显示凭证哈希的前 8 位；复制时设置 `ClipDescription.EXTRA_IS_SENSITIVE`；凭证页面使用 `FLAG_SECURE`。
9. **默认值**：公开构建首次启动时 LAN 关闭。v0.6.4 已设置 `DEFAULT_LAN_ENABLED = false`。

## 5. APK 签名绑定

### 5.1 数据模型

```kotlin
@Serializable
data class TrustedSigner(
    val packageName: String,             // 精确包名，不接受前缀
    val certSha256: Set<String>,         // 64 位小写 hex
    val allowDebuggable: Boolean,
    val addedAtMs: Long,
    val source: SignerSource,            // BUILD_CONFIG / LOCAL_USER
)

interface TrustedSignerStore {
    fun find(packageName: String): TrustedSigner?
    fun trustLocally(signer: TrustedSigner, consent: LocalConsent)
    fun revoke(packageName: String, consent: LocalConsent)
}
```

`LocalConsent` 只能由头显内的确认页面创建。HTTP、MCP、Copilot 没有写入入口。

不能默认信任设备上已经安装的同名包的签名，也不能首次安装时自动信任。首次遇到新签名时，头显显示包名和完整指纹，由用户与构建方公布的指纹比对。

### 5.2 校验流程

1. 上传到应用私有缓存，计算 SHA-256。
2. 使用 `getPackageArchiveInfo(..., GET_SIGNING_CERTIFICATES)` 解析包名、版本、`debuggable` 和签名者。
3. `signingInfo` 为空、存在多个签名者或解析失败时，不允许自动确认。
4. 对当前签名证书 DER 编码计算 SHA-256，与信任库精确匹配。历史签名只用于提示，不自动放行。
5. 已安装同名包时，再用 `hasSigningCertificate()` 核对；版本低于已安装版本则拒绝，除非用户在头显确认。
6. 把**同一份私有文件**写入安装会话，设置 `setAppPackageName()`。
7. 安装成功后读取实际包名、版本和签名，再返回成功。

预检决定是否允许自动确认，系统安装器负责验证 APK 签名本身的有效性。两者缺一不可。

| 包名在信任库 | 签名匹配 | `autoConfirm=true` | `autoConfirm=false` |
|:---:|:---:|---|---|
| 是 | 是 | 允许 | 用户手动确认 |
| 是 | 否 | `403 SIGNER_MISMATCH` | 同样拒绝 |
| 否 | — | `403 SIGNER_NOT_TRUSTED` | 用户手动确认，界面标记未知来源 |

错误响应可以返回实际证书指纹，但不返回信任库的完整内容。

### 5.3 从前缀白名单迁移

- v0.4 同时要求 `dev.lethewind.` 前缀和签名匹配。
- 分支项目可在构建配置中设置自己的精确包名与指纹。
- v1.0 移除前缀判断，只使用“精确包名 + 签名”。
- 密钥轮换时先在头显加入新指纹，验证完成后移除旧指纹。

## 6. 配对与 TLS

### 6.1 设计选择

6 位码只有一百万种可能。如果直接发送“用配对码计算的 HMAC”，中间人取得后可以立即离线试出配对码。因此这里不把配对码当作密钥，而是用它比对双方看到的连接信息。

方案采用承诺—揭示的短认证字符串。只依赖 TLS、SHA-256 和 HMAC，Python 标准库与 Android 平台均可实现。发布前仍需独立评审协议，不自行扩展加密算法。

### 6.2 服务端证书

- 首次开启 LAN 时，在 Android Keystore 生成 EC P-256 密钥和自签证书，私钥不可导出。
- 证书有效期 10 年，主题固定为 `CN=PicoCU`，不包含设备名或序列号。
- 使用 `SSLServerSocket`，只启用 TLS 1.2 和 1.3；TLS 1.2 仅启用 ECDHE + AEAD 套件。
- 密钥授权需覆盖 TLS 实现实际使用的摘要方式，在 API 32 至当前目标版本上分别测试。
- 重置设备身份会删除密钥、证书和所有客户端记录，须在头显确认。

### 6.3 配对流程

```mermaid
sequenceDiagram
    participant U as 佩戴者
    participant H as 头显
    participant C as CLI
    U->>H: 打开“配对新电脑”
    Note over H: 窗口期 120 秒，仅一次会话
    C->>H: 建立 TLS，记录证书指纹 fp
    C->>H: begin(clientName, commitC)
    H-->>C: pairId, Ns
    C->>H: reveal(pairId, Nc)
    H->>H: 校验 commitC，计算 SAS
    H->>U: 显示 6 位码与电脑名
    U->>C: 输入头显上的 6 位码
    C->>C: 与本地 SAS 比较
    C-->>U: 一致，请在头显点“允许”
    U->>H: 点“允许”并选择权限
    C->>H: result(pairId, proof)
    H-->>C: clientId, clientToken, scopes, spkiSha256
```

计算规则：

```text
Nc, Ns   = 各 32 字节安全随机数
fp       = SHA-256(服务端证书 DER)
commitC  = SHA-256("picocu-pair-v1-commit" || Nc)
ctx      = LP(fp) || LP(commitC) || LP(pairId) || LP(clientName)
mac      = HMAC-SHA256(Nc || Ns, "picocu-pair-v1-sas" || ctx)
SAS      = 前 8 字节按大端解释为无符号整数 mod 1000000，左侧补零到 6 位
proof    = HMAC-SHA256(Nc || Ns, "picocu-pair-v1-result" || pairId)
LP(x)    = 4 字节大端长度 || x
```

规则：

- `pairId` 为 16 字节随机数。`clientName` 最长 32 个字符，移除控制字符。
- 每次打开配对窗口最多接受一次 `begin`。失败、取消、超时都关闭窗口，用户需重新打开。这样攻击者不能在线反复尝试直到显示码相同。
- 头显按钮文案为“电脑已显示一致，允许”。CLI 比对失败时必须明确提示用户取消。
- 头显显示的码使用后立即失效，不写日志、不进入控件树，配对页使用 `FLAG_SECURE`。
- CLI 在配对的第一次连接中不验证证书，但要记录 `fp`；后续步骤必须使用同一 `fp`。
- 主动中间人单次匹配概率约为百万分之一。用户若跳过比对直接点击允许，协议不能提供保护，因此 CLI 不提供自动确认参数。

### 6.4 正常连接

- CLI 建立 TLS 后，先比较服务端证书指纹，再发送任何 HTTP 头。指纹不符时立即断开，显示 `SERVER_IDENTITY_CHANGED`，不自动重新配对。
- Python 实现关闭默认 CA 校验和主机名校验，改为强制比较 `getpeercert(binary_form=True)` 的 SHA-256；两者必须在同一个连接类中完成，不能提供“只关闭校验”的选项。
- 使用 `curl` 中继时传入 `--pinnedpubkey`，指纹使用配对时返回的 SPKI 摘要，并在启动时检查该版本的 TLS 后端支持情况；不支持则失败。
- 发现响应只提供地址，不能更新证书指纹。

### 6.5 客户端凭证和权限域

```kotlin
@Serializable
data class ClientRecord(
    val clientId: String,
    val displayName: String,
    val tokenSha256: String,       // 不保存原文
    val scopes: Set<Scope>,        // OBSERVE CONTROL INSTALL DEBUG CLIPBOARD
    val createdAtMs: Long,
    val lastUsedAtMs: Long,
    val expiresAtMs: Long?,
)
```

- 请求头为 `Authorization: Bearer <clientId>.<token>`。先查 `clientId`，再常量时间比较 Token 哈希；未知 ID 也执行一次虚拟比较。
- 默认授予 `OBSERVE` 和 `CONTROL`。`INSTALL`、`DEBUG`、`CLIPBOARD` 需要单独勾选。
- 默认 90 天未使用则失效。用户可在头显查看最近使用时间并逐个撤销，撤销后已有连接的下一次操作立即失败。
- 轮换由已认证客户端发起 `POST /v1/clients/self/rotate`。新凭证返回后，旧凭证最多保留 60 秒；首次使用新凭证时立即停用旧凭证。轮换不能增加权限。
- 主机端凭证文件权限 `0600`，写临时文件后原子替换。优先使用系统凭证库。凭证不能出现在命令行参数中。

### 6.6 分阶段迁移

| 阶段 | 明文 LAN | TLS LAN | 旧 Token |
|---|---|---|---|
| v0.2.1 | 默认关闭，手动开启时显示风险提示 | 无 | 使用 |
| v0.5 | 默认关闭，可临时开启 24 小时 | 默认 | 不能用于 TLS |
| v1.0 | 移除 | 唯一方式 | 启动时删除 |

客户端已经保存 TLS 指纹后，禁止降级到明文，即使 TLS 端口不可用。

## 7. 敏感窗口与 AI 操作

规则、脱敏和操作矩阵以 [COPILOT_DESIGN.md §4](COPILOT_DESIGN.md#4-sensitivewindowguard) 为唯一定义。安全侧要求：

1. 所有接口使用同一个 Guard，不能按客户端类型关闭。
2. 密码、支付、系统认证、锁屏规则不可关闭。
3. 裁决异常、窗口信息不足和指示条不可见时拒绝操作。
4. 被拒绝后不能自动改用坐标、整屏截图、系统截屏按钮或 ADB。
5. 急停状态只能在头显内解除，重启服务后仍然有效。
6. 向模型发送的图片和文字必须先通过 Guard，并由用户确认后端和内容。

残余风险：自绘界面可能没有密码标记，内置支付列表也不完整；应用未声明敏感属性且没有可识别文字时，Guard 可能漏判。用户黑名单和显眼的指示条用于补充，不能承诺识别所有敏感画面。

## 8. 日志、存储与隐私

| 数据 | 端侧存储 | 日志 | 对外发送 |
|---|---|---|---|
| 客户端 Token | 仅 SHA-256 | 禁止 | 仅配对和轮换时返回一次 |
| 后端密钥 | Keystore 加密 | 禁止 | 仅目标后端 |
| 截图 | 仅内存 | 仅尺寸、耗时 | 客户端请求或用户确认 |
| 控件和输入文字 | 仅内存 | 禁止 | 脱敏后 |
| 诊断记录 | App 私有目录，2 MiB、7 天 | 仅数量 | `DEBUG` 权限客户端 |
| 审计 | 内存 500 条 | 仅元数据 | 头显内查看 |

- 保持 `allowBackup=false`，并增加明确的数据提取排除规则。
- 不内置遥测、崩溃上报和自动更新。
- `lastScreenshotInfo`、异常文本等返回前经过相同的脱敏函数，不能把原始异常直接放进 HTTP 响应。

## 9. 验收测试

### 9.1 网络与本机通道

| 编号 | 步骤 | 预期 |
|---|---|---|
| NET-01 | 从非私网源地址访问 LAN 端口 | `403` 或在接入层丢弃，处理器未执行 |
| NET-02 | 不带、带错、带已撤销凭证 | 统一 `401`，正文未被读取 |
| NET-03 | 头显内普通测试应用访问本机通道 | 连接被拒，无法取得 Token |
| NET-04 | ADB 转发访问本机通道 | 成功 |
| NET-05 | 网页使用简单 POST 调用动作接口 | `403`，动作未执行 |
| NET-06 | `Host` 使用解析到回环地址的域名 | `403` |
| NET-07 | 伪造发现响应并接收后续连接 | 客户端不发送 Token |
| NET-08 | 建立 200 个慢连接 | 已授权请求仍在 2 秒内完成，超时连接被回收 |
| NET-09 | 连续提交错误凭证 | 第 11 次起 `429` |
| NET-10 | LAN 调用配置读取与旧轮换接口 | `403 LOOPBACK_ONLY` |

### 9.2 配对与 TLS

| 编号 | 步骤 | 预期 |
|---|---|---|
| TLS-01 | 正常配对 | 双方显示码一致，取得独立凭证 |
| TLS-02 | 使用中间人代理配对 | 显示码不一致，CLI 中止 |
| TLS-03 | 篡改 `Nc`、`commitC` 或 `pairId` | 配对关闭，不显示可用码 |
| TLS-04 | 同一窗口第二次 `begin` | 拒绝 |
| TLS-05 | 120 秒后使用原配对会话 | 拒绝 |
| TLS-06 | CLI 比对成功，但头显未点允许 | 不签发凭证 |
| TLS-07 | 正常使用时替换服务端证书 | 发送凭证前断开 |
| TLS-08 | 阻断 TLS 端口并保留明文端口 | 不降级 |
| TLS-09 | 重启服务和更换 IP | 指纹不变，重新发现后可连接 |
| TLS-10 | Python 与 Kotlin 使用同一组测试向量 | `SAS`、`proof` 完全一致 |

### 9.3 凭证

| 编号 | 步骤 | 预期 |
|---|---|---|
| AUTH-01 | 仅有 `OBSERVE` 的客户端执行点击 | `403 SCOPE_DENIED` |
| AUTH-02 | 撤销一个客户端 | 该客户端失效，其他客户端正常 |
| AUTH-03 | 轮换后使用新、旧凭证 | 新凭证生效；首次使用后旧凭证失效 |
| AUTH-04 | 轮换响应丢失 | 60 秒内旧凭证仍可重新发起轮换 |
| AUTH-05 | 检查日志、进程参数、错误响应和备份 | 没有凭证原文 |
| AUTH-06 | 检查主机凭证文件 | 权限为 `0600`，无残留临时文件 |

### 9.4 安装包

| 编号 | 步骤 | 预期 |
|---|---|---|
| SIG-01 | 包名和签名均匹配 | 可自动确认，安装后复核通过 |
| SIG-02 | 同包名、不同签名 | `SIGNER_MISMATCH` |
| SIG-03 | 仅包名前缀相同 | `SIGNER_NOT_TRUSTED` |
| SIG-04 | 修改已签名 APK 内容 | 解析或系统安装失败 |
| SIG-05 | 多签名者、签名信息为空 | 不允许自动确认 |
| SIG-06 | 安装低版本 | 默认拒绝 |
| SIG-07 | 手动模式上传后用 `/v1/action` 点击安装 | `403 SENSITIVE_WINDOW` |
| SIG-08 | 自动确认期间出现另一个应用的安装窗口 | 不点击 |
| SIG-09 | 普通应用包名含 `packageinstaller` 并显示“安装” | 不点击 |
| SIG-10 | API 32 上由其他应用发送伪造安装广播 | 忽略，不启动携带的 Intent |
| SIG-11 | 安装超时 | 会话放弃，或明确返回 `UNKNOWN_OUTCOME` |

### 9.5 护栏与端到端

敏感窗口执行 `GRD-01` 至 `GRD-12`，急停执行 `CTL-01` 至 `CTL-10`，助手执行 `COP-01` 至 `COP-10`，诊断执行 `DB-01` 至 `DB-09`。

| 护栏 | JVM | 模拟器 | 真机 | 发布阻断 |
|---|:---:|:---:|:---:|:---:|
| 私网与来源校验 | ● | ● | ● | 是 |
| 配对、TLS、凭证 | ● | ● | ● | 是 |
| 包名与签名 | ● | ● | ● | 是 |
| 密码、支付、锁屏屏蔽 | ● | ● | ● | 是 |
| 指示条与实体按键急停 | ● | ● | ● | 是 |
| 资源耗尽 | ● | ● | ○ | 是 |
| 诊断隔离与脱敏 | ● | ● | ● | v0.4 起 |

真机结果必须记录系统版本、PicoCU 提交、测试时间和结论。模拟器不能替代实体按键、空间悬浮窗和系统安装器测试。

## 10. 漏洞处理

- 公开仓库启用私密漏洞报告，并在根目录提供简短的 `SECURITY.md` 指向本文。
- 目标响应时间：3 个工作日内确认，P0 在 7 天内给出修复或停用方案。
- 凭证或签名密钥泄露时，先撤销并停止分发，再发布修复版本和影响说明。
- 不要求报告者提供真实用户截图、Token 或账号数据。
