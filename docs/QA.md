# PicoCU v0.6.5 Spatial QA Suite (`pico-qa`)

面向 PICO OS / Android XR 的零依赖空间 UI 自动巡检、语义录制回放与离线视觉报告套件。

- **纯 Python 标准库**（兼容 Python 3.7+ / 3.9+，无需 `pip install`，Pillow 可选增强像素级 Diff）
- **完全离线自包含单文件 HTML 报告**（零外网 CDN、内置严格 CSP、PNG/JPEG/WebP 魔数与 Base64 校验、防 LFI 路径限制，内联 CSS/JS/Base64 截图与 P1/P2 缺陷坐标叠层框）
- **语义优先 + 跨尺寸自适应回放**（录制优先级 `id` > `desc` > `text` > `contains` > `ref` > 窗口相对比例坐标 `rel_x`/`rel_y`；同一选择器内多字段按 **AND** 逻辑匹配）
- **安全鉴权与默认脱敏**（直连禁用系统代理并拒绝 3xx 重定向、公网明文 HTTP 拒发 Token、默认脱敏输入原文与主机 IP、密码强制脱敏）

---

## 1. 模块架构

| 文件 | 职责 |
|---|---|
| `qa/client.py` | 封装 PicoCU `/v1/*` HTTP 接口（含 `POST /v1/launch`）、禁代理/禁 3xx 重定向、Bearer Token 安全加载与 URL 脱敏 |
| `qa/auditor.py` | 空间布局静态审计器（`LayoutAuditor`），检出 5 类 P1/P2 空间 UI 缺陷，区分滚动边缘裁切项与真实小热区，支持遮罩豁免与容器重叠合并去重 |
| `qa/recorder.py` | 语义录制器（`FlowRecorder`），消费 `/v1/events` + `/v1/tree` 生成 v1 剧本 JSON，适配端侧 `EventDto.direction` 且默认脱敏输入与主机 IP |
| `qa/replayer.py` | 语义回放引擎（`FlowReplayer`），校验 `schema_version`/`version` 与非空 `steps`，执行动作/先等后动作/断言/巡检快照并产出 `run_report.json` |
| `qa/reporter.py` | 基线对比引擎（纯 stdlib SHA-256/尺寸对比 + 可选 Pillow 像素 Diff，0% 视为无变化）与单文件交互式 HTML 生成器（按缩略图比例换算标注框） |
| `bin/pico-qa` | 统一 CLI 入口（`audit` / `record` / `replay` / `report`，支持 `--fail-on-p1` 与 `--fail-on-diff`） |

---

## 2. 空间布局静态审计规则（5 大核心缺陷）

在 PICO OS 等空间计算设备中，应用窗口可自由缩放，且交互以手柄射线/手势为主，极易暴露传统手机测试难以发现的布局与热区问题。`LayoutAuditor` 对单次抓取的 `/v1/windows` + `/v1/tree` 自动执行 5 类静态检查（且校验 `density > 0`，0 窗口/0 节点直接判 `FAIL`，`truncated=true` 至少判 `WARN`）：

| 规则标识 (`rule`) | 严重级 | 检出条件 | 修复方向 |
|---|---|---|---|
| `zero_size_interactive` | **P1** | 可见且 `clickable=true` 或 `editable=true`，但 `width <= 0` 或 `height <= 0` | 检查约束折叠，补充 `minWidth`/`minHeight` 或不可用时设为 `GONE` |
| `window_clipping` | **P1 / P2** | 可见节点边界超出所属窗口边界超过容差（默认 `4px`）或完全位于窗口外（100% 裁切）；交互节点、完全越界或裁切 >= 20% / 溢出 >= 16px 为 P1，其余为 P2 | 使用响应式布局约束，覆盖多尺寸窗口缩放回归 |
| `small_touch_target` | **P1 / P2** | 可点击节点宽或高小于 `min_touch_dp * density`（默认 `44dp * 2.0 = 88px`）；极小热区（< 32dp）为 P1，其余为 P2；自动区分滚动容器/窗口边缘裁切的列表项与真正过小按钮热区 | 增大 `padding` / `minWidth` / `minHeight` 或通过 `TouchDelegate` 扩大射线热区 |
| `clickable_overlap` | **P1** | 同窗口内非父子/非祖孙关系的两个可点击节点交叠面积占较小节点面积 > 60%；自动豁免全窗遮罩/scrim 并对同一容器造成的多目标重叠合并去重（支持类/ID 豁免） | 调整兄弟控件间距或在浮层激活时屏蔽底层可点击状态 |
| `missing_a11y_label` | **P2** | 可点击且自身无 `text` / `contentDescription` / `hint`，且所有可见子节点均无文本/描述的纯图标控件 | 补充 `android:contentDescription` 或 Compose `semantics { contentDescription = ... }` |

---

## 3. CLI 快速上手

### 3.1 一键抓当前窗口做布局审计 + 带标注框截图报告

```bash
./bin/pico-qa audit \
  --url http://127.0.0.1:18765 \
  --pkg com.example.spatialapp \
  --density 2.0 \
  --min-touch-dp 44 \
  --out ./audit_report.html \
  --json-out ./audit_report.json
```

支持直接附带基线目录进行前后视觉回归对比（示例使用本机转发端口 18767，LAN 需替换为实际私网地址与端口 18768）：

```bash
./bin/pico-qa audit \
  --url http://127.0.0.1:18767 \
  --token-file ~/.config/picocu/token \
  --baseline ./baselines/v1 \
  --out ./audit_diff.html \
  --fail-on-p1 \
  --fail-on-diff
```

### 3.2 录制用户操作生成语义剧本 JSON

```bash
./bin/pico-qa record \
  --url http://127.0.0.1:18765 \
  --pkg com.example.spatialapp \
  --duration 30 \
  --out ./flows/smoke.json
```

录制器自动合并连续输入和滚动事件（将端侧 `EventDto.direction` 的 `up`/`left` 映射为 `backward`，`down`/`right` 映射为 `forward`），窗口等待默认仅按包名 `pkg` 匹配（如需附带窗口标题可传 `--include-window-title`），默认脱敏输入原文与主机 IP（密码字段强制脱敏；非密码原文需显式传 `--include-text`）。优先提取 `id`（resourceId）> `desc`（contentDescription）> `text` 语义选择器；仅当控件完全无语义属性时，降级记录窗口相对比例坐标 `rel_x` / `rel_y`（0.0 ~ 1.0），避免硬编码像素坐标。

### 3.3 回放语义剧本 + 多场景巡检报告

```bash
./bin/pico-qa replay ./flows/smoke.json \
  --url http://127.0.0.1:18765 \
  --baseline ./baselines/v1 \
  --report-json ./out/run_report.json \
  --out ./out/report.html \
  --fail-on-diff
```

### 3.4 从 `run_report.json` 离线重新生成 HTML 报告

```bash
./bin/pico-qa report ./out/run_report.json \
  --baseline ./baselines/v1 \
  --out ./out/report.html \
  --fail-on-diff
```

### 3.5 鉴权与传输安全规范

支持以下方式传入 Bearer Token（统一优先级：显式参数 > 环境变量 > 文件）：

1. 显式 CLI 参数 `--token-file /path/to/token`（读取首个非空、非 `#` 注释行）
2. 环境变量 `export PICOCU_TOKEN="..."`
3. 环境变量 `export PICOCU_TOKEN_FILE="/path/to/token"`

安全保障：
- 严格校验 Token 拒绝空白与控制字符（如 `\r`/`\n`/`\x00`）。
- 强制禁用系统 `HTTP_PROXY`/`HTTPS_PROXY` 代理并拒绝所有 `3xx` 重定向，防止 Token 泄露给代理或跨主机目标。
- 拒绝通过公网明文 `http://` 发送 Bearer Token（仅允许 loopback/RFC1918 私网使用 `http://`，公网必须使用 `https://`）。
- 日志、异常消息、`run_report.json` 与 `report.html` 均严格脱敏，绝不输出明文 Token 或堆栈；报告与录制默认脱敏输入原文与主机 IP（密码强制脱敏）。

---

## 4. 剧本 JSON v1 契约规范

### 顶层结构

回放器会严格校验顶层版本号（`schema_version` 或 `version` 必须为 `1` / `"1.0"`）与非空 `steps` 列表：

```json
{
  "schema_version": 1,
  "name": "spatial-app-smoke",
  "description": "核心页面启动、搜索与空间布局巡检",
  "package": "com.example.spatialapp",
  "defaults": {
    "timeout_ms": 5000,
    "density": 2.0,
    "min_touch_dp": 44,
    "display_id": 0
  },
  "steps": [
    {
      "id": "launch-app",
      "action": "launch",
      "package": "com.example.spatialapp",
      "activity": ".MainActivity",
      "clear_task": false
    },
    {
      "id": "wait-home",
      "action": "wait",
      "selector": { "desc": "首页", "pkg": "com.example.spatialapp" },
      "gone": false,
      "timeout_ms": 5000
    },
    {
      "id": "dismiss-banner",
      "action": "click",
      "selector": { "text": "稍后再说" },
      "timeout_ms": 1500,
      "optional": true
    },
    {
      "id": "snap-home",
      "action": "snapshot",
      "name": "home_default",
      "audit": true,
      "mode": "window"
    },
    {
      "id": "open-search",
      "action": "click",
      "selector": { "id": "com.example.spatialapp:id/btn_search" }
    },
    {
      "id": "input-query",
      "action": "type",
      "selector": { "id": "com.example.spatialapp:id/et_query" },
      "text": "空间计算",
      "clear": true,
      "submit": true
    },
    {
      "id": "assert-results",
      "action": "assert_exists",
      "selector": { "contains": "空间计算" },
      "timeout_ms": 4000
    },
    {
      "id": "scroll-feed",
      "action": "scroll",
      "selector": { "id": "com.example.spatialapp:id/rv_list" },
      "direction": "forward"
    },
    {
      "id": "tap-unlabeled-icon",
      "action": "click",
      "selector": { "pkg": "com.example.spatialapp", "rel_x": 0.92, "rel_y": 0.08 }
    },
    {
      "id": "back-home",
      "action": "global",
      "name": "back"
    },
    {
      "id": "cool-down",
      "action": "sleep",
      "ms": 300
    }
  ]
}
```

### `selector` 字段与匹配语义（AND 匹配）

- **匹配规则（逻辑 AND）**：当同一个 `selector` 对象内同时填写多个字段（例如 `{ "pkg": "com.example.app", "desc": "搜索", "className": "ImageButton" }`）时，端侧会对所有已填写字段执行 **逻辑 AND** 匹配，节点必须同时满足全部条件才会命中。
- **录制生成优先级**：`id` > `desc` > `text` > `contains` > `ref` > 相对坐标 `rel_x` / `rel_y`（仅指 `record` 自动生成选择器时的首选顺序）。

字段说明：
- `id`: Android `viewIdResourceName`（支持完整 ID 或后缀匹配）
- `desc`: `contentDescription` 精确匹配
- `text`: 节点 `text` 精确匹配
- `contains`: 节点 `text` 不区分大小写子串匹配
- `ref`: 快照节点句柄（如 `@12`，端侧 v0.3.0 要求搭配 `snapshotId` 防止误操作过期节点）
- `pkg` / `windowId`: 限定目标应用包名或窗口 ID；相对坐标模式下若指定的 `pkg`/`windowId` 未找到目标窗口，直接失败而绝不回退到其他活动窗口。窗口的 `coordinateSpace` 不是 `screen` 时，相对坐标步骤同样失败，请改用带 `windowId` 的选择器
- `rel_x`, `rel_y`: `0.0 ~ 1.0` 相对所属窗口宽高的归一化比例坐标。回放时实时拉取 `/v1/windows` 动态换算为当前分辨率像素坐标，天然适配跨尺寸窗口回放

### 支持的 `action` 列表

| `action` | 参数 | 说明 |
|---|---|---|
| `launch` | `{package, activity?, clear_task?}` | 调用 `POST /v1/launch` 启动指定应用/Activity |
| `click` | `{selector, timeout_ms?, optional?, display_id?}` | 未指定 `timeout_ms` 时继承 `defaults.timeout_ms` 先等后点击；带相对坐标且目标窗口存在时可降级换算点击 |
| `type` | `{selector?, text, clear?, submit?, timeout_ms?}` | 带选择器时继承 `defaults.timeout_ms` 先 `wait` 命中并解析 `ref` + `snapshotId` 后调用 `set_text`，未命中直接失败绝不回退焦点框 |
| `scroll` | `{selector?, direction: "forward"\|"backward", timeout_ms?, display_id?}` | 带选择器时先等后滚动；无 selector 时按目标窗口相对比例滑动 |
| `gesture` | `{kind: "tap"\|"double_tap"\|"long_press"\|"swipe"\|"pinch", x?, y?, rel_x?, rel_y?, x2?, y2?, rel_x2?, rel_y2?, duration_ms?, display_id?}` | 发送手势，支持绝对坐标或窗口相对比例坐标，透传 `displayId` |
| `global` | `{name: "back"\|"home"\|"recents"\|"notifications"\|"quick_settings"}` | 触发系统全局动作 |
| `wait` | `{selector, gone?: false, timeout_ms?}` | 等待目标节点出现或消失 |
| `sleep` | `{ms}` | 固定延时（毫秒） |
| `assert_exists` | `{selector, timeout_ms?}` | 断言节点存在 |
| `assert_gone` | `{selector, timeout_ms?}` | 断言节点已消失 |
| `snapshot` | `{name, audit?: true, mode?: "auto"\|"window"\|"display", pkg?, display_id?}` | 截屏（透传 `displayId` 并核对截屏归属包名）+ 拉树 + 运行 `LayoutAuditor` 记录场景；纯中文场景名保留安全字符并附短稳定哈希且同次运行重名自动去重 |

> **可选步骤**：任何步骤均可设置 `"optional": true`，失败时记录为 `skipped` 并附带警告信息，不计入失败数、不中断后续步骤（即便启用 `--fail-fast`）。

---

## 5. 离线 HTML 报告与基线对比

生成的 HTML 文件为 **完全自包含单文件**，内置严格 `Content-Security-Policy`、图片 MIME 白名单（仅允许 `image/png`、`image/jpeg`、`image/webp`）、Base64 严格校验与 `screenshotFile` 报告目录边界校验，可直接离线在浏览器打开或作为 CI 构建产物归档：

- **缺陷定位叠层框（Overlay）**：自动按窗口/显示原始坐标系与缩略图（如 `maxWidth`）比例换算坐标，直接在截图上绘制 P1（红色实线）与 P2（琥珀虚线）标注框，点击列表项与标注框双向联动高亮，支持全屏 Lightbox 放大查看。
- **多维交互筛选**：按场景、严重级（P1/P2）、5 类缺陷规则、关键词（`@ref`/包名/`viewId`/文本）实时过滤，并可一键导出完整 JSON。
- **基线视觉回归（`--baseline <dir>` + `--fail-on-diff`）**：
  - 自动按场景 slug / 场景名（支持中文+哈希 slug）或 `<dir>/run_report.json` 匹配基线截图；
  - **无 Pillow 环境**：使用纯 Python 解析 PNG/JPEG/WebP 宽高与 SHA-256 哈希，标记 `UNCHANGED` / `CHANGED` / `SIZE_CHANGED` / `NEW`，并提供并排对比与滑块对比（Before/After）；
  - **已安装 Pillow 时**：自动额外计算像素差异百分比（`diffPercent`），差异为 `0%` 时视为 `UNCHANGED`，否则生成红色高亮像素 Diff 视图；传 `--fail-on-diff` 时存在视觉变化返回退出码 `1`。

---

## 6. 运行离线测试

```bash
python3 -m unittest discover -s tests -p 'test_qa.py' -v
```
