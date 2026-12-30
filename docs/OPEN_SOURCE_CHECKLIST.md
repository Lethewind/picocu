# PicoCU 开源发布核查清单

目标仓库：`Lethewind/picocu`。本文用于从私有开发仓库整理出可公开的首个版本。技术门禁引用 [ARCHITECTURE.md](ARCHITECTURE.md)、[COPILOT_DESIGN.md](COPILOT_DESIGN.md) 和 [SECURITY.md](SECURITY.md)。

## 1. v0.6.5 离线预检范围

当前交付为本地调试预览。表中列出原始问题和本版检查入口。下方复选框供每次正式发布时逐项签核，历史规划按实际实现复核。

| 编号 | 核对事项 | v0.6.5 证据与后续条件 |
|---|---|---|
| OS-01 | 许可证 | [MIT](../LICENSE)，权属与素材授权由发布者确认 |
| OS-02 | 私人路径 | [CLI](CLI.md) 按系统目录或环境覆盖解析配置 |
| OS-03 | 传输通用化 | 本地 ADB 默认，LAN 和 Windows 中继显式选择，模拟器由 ADB 选择 |
| OS-04 | 作者与历史 | 发布范围检查作者、提交者、说明、标签与文件。旧私有历史须按第 3.5 节隔离 |
| OS-05 | 地址与设备代号 | 通用示例采用文档网段。网络边界测试逐路径登记，设备按指定序列号、厂商和能力探测 |
| OS-06 | 历史安全问题 | [安全评审与当前限制](SECURITY.md)。检查回环鉴权、来源检查、安装策略和发现签名。设备及传输安全门禁另验 |
| OS-07 | 依赖声明 | [第三方声明](../THIRD_PARTY_NOTICES.md) 和 APK 内 licenses 目录，Gradle 合并同名声明 |
| OS-08 | 忽略规则 | [.gitignore](../.gitignore) 与开源回归测试覆盖凭据、签名和采集产物 |

公开包名 `dev.lethewind.*` 和仓库名 `Lethewind/*` 属于预期标识，不算泄露。

## 2. 许可证与来源

- [ ] 根目录加入 SPDX 标识为 `MIT` 的完整 `LICENSE`，版权名称使用公开身份。
- [ ] 确认全部代码、图标、文档和测试数据可以由发布者按 MIT 授权；涉及工作时间、公司设备或公司代码的内容先完成所需审批。
- [ ] 列出依赖名称、版本、许可证和源码地址，保留 Apache-2.0 等许可证要求的声明。
- [ ] 不打包 PICO SDK、系统 APK、字体、商标图片或无再分发权的素材。
- [ ] README 写明项目为社区项目，与 PICO、Google 等公司没有隶属关系。
- [ ] 演示视频、截图、图标和音频逐项记录来源与授权。
- [ ] 贡献规则采用 MIT 入站授权；首版不要求 CLA。

## 3. 私人信息扫描

### 3.1 扫描范围

每次发布前扫描以下全部对象，只扫工作区不够：

1. 已跟踪文件和待提交内容。
2. 所有准备推送的提交、作者信息、提交说明、标签。
3. APK、AAR、源码包、校验文件和构建日志。
4. 截图、视频、PDF、图片元数据；图片还需人工查看通知、账号、房间和桌面内容。
5. CI 日志、Release 文案、Issue 模板和 Wiki。

### 3.2 正则规则

以下为 PCRE2 规则，可用于 `rg -P`。命中后人工确认；阻断级规则只能通过精确白名单放行。

| 编号 | 对象 | 正则 | 级别 |
|---|---|---|---|
| PII-01 | Linux/macOS 个人目录 | `/(?:home\|Users)/(?!<user>\|user/\|runner/)[A-Za-z0-9._-]+` | 阻断 |
| PII-02 | Windows 个人目录 | `(?i)[A-Z]:\\+Users\\+(?!<user>\|Public)[^\\\s"']+` | 阻断 |
| PII-03 | IPv4 | `(?<![\d.])(?:(?:25[0-5]\|2[0-4]\d\|1?\d?\d)\.){3}(?:25[0-5]\|2[0-4]\d\|1?\d?\d)(?![\d.])` | 按 §3.3 |
| PII-04 | 邮箱 | `(?i)\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b` | 阻断，公开邮箱除外 |
| PII-05 | 内部风格域名 | `(?i)\b(?:[a-z0-9-]+\.)+(?:internal\|intranet\|corp\|lan\|local)\b` | 阻断 |
| PII-06 | 中国大陆手机号 | `(?<!\d)1[3-9]\d{9}(?!\d)` | 阻断 |
| PII-07 | MAC 地址 | `(?i)\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\b` | 阻断 |
| PII-08 | ADB 序列号赋值 | `(?i)\b(?:serial\|device_id\|android_id)\b\s*[:=]\s*["'][A-Z0-9:_-]{8,}["']` | 复核 |
| SEC-01 | 私钥 | `-----BEGIN (?:RSA \|EC \|OPENSSH \|ENCRYPTED )?PRIVATE KEY-----` | 阻断 |
| SEC-02 | Bearer 凭证 | `(?i)\bBearer\s+[A-Za-z0-9._~+/-]{20,}=*` | 阻断 |
| SEC-03 | 常见平台密钥 | `\b(?:gh[pousr]_[A-Za-z0-9]{30,}\|github_pat_[A-Za-z0-9_]{40,}\|sk-[A-Za-z0-9_-]{20,}\|AKIA[0-9A-Z]{16})\b` | 阻断 |
| SEC-04 | 密钥赋值 | `(?i)\b(?:api[_-]?key\|secret\|token\|password)\b\s*[:=]\s*["'][^"'\s]{12,}["']` | 复核 |
| SEC-05 | 64 位 hex | `\b[0-9a-f]{64}\b` | 复核，可能是摘要或 Token |

表格中的 `\|` 是 Markdown 转义，写入规则文件时应改为 `|`。

个人姓名、用户名、公司域名、SSH 别名、设备序列号等**具体词**保存在仓库外的拒绝词文件，由发布者本机扫描使用。不要把它们写进公开 CI 配置，否则规则文件本身就会泄露信息。

### 3.3 白名单

- IPv4 只放行回环、任意地址、广播地址、RFC1918 网段边界和 RFC 5737 文档网段，且要求匹配文件与完整文本。校验私网边界的单元测试逐项登记。
- 邮箱只放行公开维护邮箱、GitHub noreply 和文档示例域名。
- 64 位 hex 放行必须注明用途，例如 Gradle 校验和、公开签名证书指纹、测试向量。
- 每条白名单包含规则编号、路径、精确文本、原因和审核人。禁止按整个目录放行。

### 3.4 执行方式

在仓库根目录运行标准库脚本。默认扫描已跟踪、未忽略的新增文件和暂存内容，检查许可证、版本、忽略规则、双语 README、文档链接及 Wrapper 摘要。传入拟发布的 Git 范围可加查作者、提交者、提交说明、变动文件和本地标签。本版要求 Git 作者与提交者使用 GitHub noreply 身份。扫描还覆盖无引号的环境变量赋值、ADB 命令参数与含凭据的文件名。检查干净导出仓库的完整历史时使用 `--history HEAD`。`--artifact` 可以重复指定，ZIP、JAR、AAR、APK 会展开检查，DEX 读取字符串表，`SHA256SUMS.txt` 必须与同目录文件实算结果相符。

```bash
python3 -B tools/oss_preflight.py
python3 -B tools/oss_preflight.py --history main..HEAD --artifact app/build/outputs/apk/debug/app-debug.apk
python3 -B tools/oss_preflight.py --gradle-cache "$HOME/.gradle/caches/modules-2/files-2.1"
```

退出码 0 表示通过，1 表示发现待处理项，2 表示检查未完成。日志输出规则号、文件相对路径 SHA-256 的前十位及行号。使用 `--denylist` 或 `PRIVATE_DENYLIST` 加载仓库外每行一个的私有词表。复核 [精确白名单](../tools/oss_allowlist.tsv) 中每条记录的规则、文件、逐字值、理由和初筛人。白名单文件自身只接受已登记的同一字面量。独立人工复核仍是发布条件。下列命令是发布前补充检查。

```bash
# 工作区：输出为空才算通过；PRIVATE_DENYLIST 指向仓库外文件
rg -n --hidden -P -f "$RULE_FILE" -g '!.git' .
rg -n --hidden -i -F -f "$PRIVATE_DENYLIST" -g '!.git' .

# 所有待公开提交的作者信息
git log --all --format='%an <%ae> | %cn <%ce>' | sort -u

# 历史密钥扫描
gitleaks git --redact --verbose .

# 图片元数据
exiftool -r -gps:all -author -creator docs assets
```

`rg` 无命中时退出码为 1，有命中为 0，执行错误为 2。CI 脚本必须区分这三种结果，不能用 `|| true` 掩盖错误。

`.gitignore` 至少补充：

```gitignore
*.jks
*.keystore
*.p12
*.pem
*.token
.env*
!.env.example
keystore.properties
qa-output/
recordings/
diagnostics/
```

### 3.5 历史处理

首版采用**新仓库、干净首个提交**，不推送私有仓库历史：

1. 在私有仓库完成脱敏并冻结待发布提交。
2. 用 `git archive` 导出已跟踪文件到空目录。
3. 设置公开作者身份，建立新仓库和首个提交。
4. 对新仓库重新执行全部扫描。
5. 由另一人检查文件清单、提交身份和截图。
6. 先推送到私有的 `Lethewind/picocu`，CI 全绿后再转为公开。

不要只改最新文件后公开原仓库；旧提交中的路径和邮箱仍可读取。发现真实凭证时，先撤销凭证，再清理内容。

## 4. 公开仓库目标结构

```text
app/                       端侧应用
debugbridge/               独立诊断库规划，当前客户端在 app/ 内
bin/                       CLI
mcp/                       MCP Server
qa/                        QA 套件
docs/                      设计、协议和使用文档
examples/                  不含真实服务地址的配置样例
.github/workflows/         CI 与发布
LICENSE
README.md                  English
README.zh-CN.md            简体中文
SECURITY.md                漏洞报告入口
CONTRIBUTING.md
CODE_OF_CONDUCT.md
CHANGELOG.md
THIRD_PARTY_NOTICES.md
```

通用化要求：

- [ ] CLI 首次使用不需要 SSH、特定系统或固定磁盘路径。
- [ ] 远程中继作为 `RelayTransport` 插件，默认关闭；示例使用占位名称。
- [ ] 设备识别使用用户指定序列号或能力探测，不依赖单一型号代号。
- [ ] 配置路径遵循各操作系统约定，可由环境变量覆盖。
- [ ] 签名指纹、模型后端和 Webhook 均为空值或示例值。
- [ ] 所有示例命令能在全新检出目录执行。

## 5. 中英双语 README

`README.md` 使用英文，`README.zh-CN.md` 使用中文，顶部互相链接。两份保持相同章节和同等信息：

| 顺序 | 章节 | 必须回答的问题 |
|---|---|---|
| 1 | 一句话介绍 / What it is | 能做什么，运行在哪里 |
| 2 | 演示 / Demo | 60–90 秒视频和一张静态图 |
| 3 | 状态 / Status | Alpha、Beta 或稳定版；已验证的系统与设备 |
| 4 | 快速开始 / Quick start | 安装、开启无障碍、配对、首个命令 |
| 5 | 能力与限制 / Features & limits | 2D 窗口、沉浸式内容、API 差异 |
| 6 | 架构 / Architecture | 简图，链接详细文档 |
| 7 | CLI / MCP / QA | 每项一个可运行示例 |
| 8 | 安全与隐私 / Security & privacy | 数据去向、敏感窗口、急停、LAN 风险 |
| 9 | 对接应用 / App integration | DebugBridge 与 BiliSpace |
| 10 | 构建与测试 / Build & test | 版本要求和命令 |
| 11 | 故障排查 / Troubleshooting | 权限、发现、配对、安装 |
| 12 | 贡献与许可证 / Contributing & license | 入口和商标说明 |

写作要求：

- 区分“已实现”“实验性”“计划中”，不能把 v0.3 以后的设计写成现有功能。
- 真机、模拟器和未测试的设备分别标注。
- CI 检查两份 README 的二级标题数量、版本号、命令和内部链接是否一致。
- 首屏说明无障碍服务能够读取和操作窗口，不把风险放到文末。

## 6. 与 BiliSpace 联动的 Demo

### 6.1 准备

- PicoCU 与 `Lethewind/bilispace` 使用带标签的公开提交，记录两者的 SHA。
- BiliSpace 使用 debug 变体、测试签名和可公开播放的自有或授权视频。
- 使用新建的演示账号或未登录状态；关闭通知；清空剪贴板和浏览历史。
- 准备一个可控的播放错误入口，只存在于 BiliSpace debug 变体。
- 全程不显示 IP、Token、设备序列号、账号和其他应用。

### 6.2 剧本

| 时间 | 操作 | 画面与断言 |
|---|---|---|
| 0:00–0:08 | 拔掉 USB，执行 `pico-cu doctor` | ADB 离线，LAN 已认证 |
| 0:08–0:20 | 无线安装 BiliSpace debug 包 | 包名、签名匹配；安装后版本一致 |
| 0:20–0:30 | 启动应用并读取控件树 | 找到搜索控件，指示条可见 |
| 0:30–0:42 | 搜索授权测试视频并播放 | 点击、输入均成功，画面开始播放 |
| 0:42–0:52 | 触发可控播放错误 | DebugBridge 返回对应错误，无需 `logcat` |
| 0:52–1:02 | 生成 QA 报告 | 报告含步骤、截图、播放器摘要和帧摘要 |
| 1:02–1:12 | 打开密码测试页并请求截图 | 端侧拒绝，页面不外发 |
| 1:12–1:22 | 自动滚动时按「停止」 | 动作中止，后续请求返回 `CONTROL_STOPPED` |
| 1:22–1:30 | 展示仓库与许可证 | 显示版本和文档入口 |

悬浮球问答作为单独的 30 秒片段：预览当前窗口，确认发送到本地模拟后端，显示答案，再把链接推到电脑。演示不使用私人助手服务。

### 6.3 真实性要求

- [ ] 同一套脚本连续完整运行 3 次，全部通过。
- [ ] 视频可以剪去等待，但必须标注加速；不能用模拟画面冒充真机。
- [ ] 保存命令输出、测试报告、APK 摘要和录制时间，经脱敏后作为发布证据。
- [ ] 仅演示已进入该版本的功能。首个 Alpha 不展示尚未实现的 DebugBridge、配对或悬浮球。

各版本可用的片段：

| 版本 | 可展示 |
|---|---|
| v0.2.1 | LAN 控制、装包、控件树、QA 报告 |
| v0.3 | 增加指示条、急停、敏感屏蔽、悬浮球 |
| v0.4 | 增加签名绑定和 DebugBridge |
| 后续版本 | 配对码和 TLS 实现并验证后再展示 |

## 7. CI 与供应链

每个 PR 必须执行：

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
python3 -m unittest discover -s tests -v
```

同时执行 MCP 与 QA 各自的测试、私人信息扫描、密钥扫描、依赖漏洞检查、文档链接检查和 README 双语检查。

- [ ] GitHub Actions 固定到完整提交 SHA，默认 `contents: read`。
- [ ] 来自 fork 的 PR 不接触签名密钥，也不使用 `pull_request_target` 执行外部代码。
- [ ] 校验 Gradle Wrapper，并启用依赖校验元数据。
- [ ] 锁定 Python、Node 等构建工具和依赖版本。
- [ ] Release 签名密钥存放在受保护环境，需要人工批准；至少保留一份离线加密备份。
- [ ] Debug 与 Release 使用不同证书，公开 Release 证书 SHA-256。
- [ ] 发布 APK 不可调试，不含测试入口、源码路径和 DebugBridge 实现。
- [ ] 生成 SBOM、SHA-256 校验文件和构建来源证明。

v0.6.5 的摘要基线见 [dependencies.sha256](../gradle/dependencies.sha256)。构建后通过 `--gradle-cache` 逐项校验实际缓存 JAR，包括插件、运行时与测试依赖。原生 Gradle 全量元数据校验、独立来源验证、Release 密钥和构建证明仍须在发布环境复核。

## 8. 发版门禁

### 8.1 各阶段

| 阶段 | 可见性 | 必须满足 |
|---|---|---|
| 内部预览 | 私有 | 单元测试通过；已知风险有记录 |
| Public Alpha `v0.2.1-alpha.1` | 公开 | OS-01 至 OS-08 完成；S-01 至 S-07、S-10、S-13 修复；LAN 默认关闭 |
| Public Alpha `v0.3.0-alpha.1` | 公开 | Guard 与急停真机矩阵通过；S-08 修复 |
| Public Beta `v0.5.0-beta.1` | 公开 | 签名绑定、配对和 TLS 通过独立评审 |
| Stable `v1.0.0` | 公开 | 移除明文 LAN；契约冻结；连续两周无 P0/P1 |

v0.2.1 的 Release 页面必须明确：密码和支付画面尚未自动屏蔽，LAN 流量尚未加密，只适合可信网络中的测试设备。

### 8.2 发布核对

- [ ] 发布提交已合并，工作区干净，版本号、标签和变更日志一致。
- [ ] 私人信息和密钥扫描结果为 0 个未处理命中，白名单已由另一人复核。
- [ ] 对应版本的 `NET`、`TLS`、`AUTH`、`SIG`、`GRD`、`CTL`、`COP`、`DB` 用例全绿。
- [ ] 至少一台目标头显和一台 API 34+ 模拟器通过；结果包含提交与系统版本。
- [ ] 从 Release 页面下载 APK，重新核对摘要和签名后在干净设备安装。
- [ ] 按 README 从零完成一次安装与首个命令，不依赖开发机已有配置。
- [ ] 升级测试确认旧配置可以迁移；无法迁移时有明确说明。
- [ ] 卸载说明包含撤销配对、删除主机凭证和关闭无障碍服务。
- [ ] P0/P1 数量为 0；P2 已在已知问题中列出。
- [ ] 发布者和复核者分别签字，不能由同一人完成。

任一阻断项失败则停止发布。测试未执行记为“未验证”，不能写成“通过”。

### 8.3 回滚

1. 将有问题的 Release 标为撤回，移除推荐下载，但保留说明和摘要。
2. 严重漏洞时发布关闭 LAN 或相关功能的修复版本。
3. 签名密钥泄露时停止使用原证书，公告新指纹；Android 无法直接覆盖安装时提供卸载和迁移步骤。
4. 隐私内容泄露时撤下仓库和附件，处理缓存与分支副本，并轮换受影响凭证。

## 9. 发布步骤

1. 修复 v0.2.1 的安全问题，完成 CLI 通用化。
2. 加入许可证、第三方声明、贡献指南和双语 README。
3. 执行工作区与历史扫描，按 §3.5 建立干净仓库。
4. 在私有的 `Lethewind/picocu` 跑通 CI 和全新环境安装。
5. 录制与当前版本能力一致的 Demo，完成双人复核。
6. 创建签名标签和草稿 Release，上传 APK、CLI、SBOM、摘要。
7. 从草稿下载并复测，通过后公开仓库，再发布 Release。
8. 72 小时内每日检查漏洞报告、Issue 和安装失败反馈。

发布动作需要仓库所有者明确批准。本文不授权自动创建仓库、推送代码或公开内容。
