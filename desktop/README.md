# WMobileAgent for macOS（桌面版）

从 Android `WMobileAgent` 移植的 macOS 桌面应用：本地编程与网页自动化助手。使用 Kotlin/JVM + Compose Multiplatform 构建，保留原工程的多会话流式对话、模型供应商管理、文件工具、网页工具、后台任务、加密存储与备份设计，并针对桌面端做了增强。

## 快速开始

环境要求：

- macOS（Apple Silicon arm64 或 Intel x86_64），JDK 25（仅构建/打包需要，发布包内含裁剪运行时）
- 首次使用无头浏览器前需要安装 Chromium：可在应用内“设置 → 网页与浏览器”点击“安装 Chromium（约 150 MB）”，或执行 `./gradlew -p desktop installChromium`

```bash
# 使用仓库根目录的 Gradle Wrapper（Gradle 9.7.1）
export JAVA_HOME=/path/to/jdk-25

# 运行（开发模式）
./gradlew -p desktop run

# 运行全部测试（单元 + 集成 + Compose UI 冒烟；含 Playwright 无头浏览器测试）
./gradlew -p desktop test

# 预先安装 Playwright Chromium（可选，应用内也可安装）
./gradlew -p desktop installChromium

# 打包 macOS 应用与 DMG
./gradlew -p desktop packageDmg
# 产物：
#   desktop/build/compose/binaries/main/app/WMobileAgent.app
#   desktop/build/compose/binaries/main/dmg/WMobileAgent-1.0.0.dmg
```

其它任务：

```bash
# 仅生成 .app（不生成 DMG）
./gradlew -p desktop createDistributable
```

### 数据目录与启动参数

默认数据目录：`~/Library/Application Support/WMobileAgent`

可通过命令行参数或环境变量覆盖（适合测试/便携使用）：

```bash
./gradlew -p desktop run --args="--data-dir /path/to/data"
# 或
WMOBILE_AGENT_DATA_DIR=/path/to/data ./WMobileAgent.app/Contents/MacOS/WMobileAgent
```

### 无头浏览器自检与故障排查

```bash
# 不打开界面，直接输出版本状态并执行一次无头渲染自检
/Applications/WMobileAgent.app/Contents/MacOS/WMobileAgent --browser-self-test
```

正常输出示例：

```text
browser.status available=true version=Chromium（Playwright 已安装） path=.../chromium-1260/chrome-mac-arm64/... message=null
browser.render ok: selftest-ok-42
```

如果提示“无法启动 Playwright 驱动”，请确认使用的是包含 `jdk.zipfs` 模块的打包版本（Playwright Java 需要 zipfs 从 jar 解压 driver/package），并确认已安装 Chromium（`./gradlew -p desktop installChromium` 或应用内“安装 Chromium”）。

数据目录结构：

```text
state.json                 工作区、会话配置、供应商（加密 API Key）、模型
messages/<sessionId>.json  每个会话的消息记录
settings.json              主题、字体、工具步数上限、自定义指令、无头浏览器默认视口等
web_fetch_config.json      DeepSeek 网页获取配置（API Key 加密）
web_search_config.json     DeepSeek 网页搜索配置（API Key 加密）
remote_config.json         远程控制中继地址、设备 ID、访问令牌与端到端密钥（均加密）
remote_e2e_state.json      端到端加密防重放序号（非敏感状态）
attachments/<sessionId>/   会话图片附件副本
cache/                     页面截图等临时缓存
backups/                   导出的备份与恢复前自动生成的安全备份
master.key                 仅当 macOS 钥匙串不可用时出现的回退主密钥（权限 600）
browser-debug-profile/     H5 调试 Chromium 持久 Profile
```

## 远程控制（手机操作本机 Agent）

所有会话、模型、工具与文件逻辑都运行在本机桌面端，手机只作为轻量交互界面：

1. 在云服务器或本机部署 `tools/remote-relay/relay_server.py`（仅依赖 Python 3 标准库，部署与 HTTPS 反代说明见该目录 README），启动时指定访问令牌与端口。
2. 桌面端打开“设置 → 工具与通用 → 远程控制”，填写中继地址（如 `https://relay.example.com`）、设备 ID（默认 `pc`）与访问令牌，点击“生成密钥”生成 256 位端到端密钥并启用。桌面端会主动外连中继，无需公网 IP 或端口映射；访问令牌与端到端密钥使用 AES-256-GCM 加密保存。
3. 手机端可使用 WMobileAgent Android 应用：原有本地会话/工作区/设置等全部功能保持不变，在会话列表右上角点击“远程电脑”，点击“扫描二维码”扫描电脑端“显示配对二维码”即可自动填入中继地址、令牌与端到端密钥（也可手动输入）后连接使用。也可以使用手机浏览器打开中继地址（需 HTTPS 或 localhost，以满足 WebCrypto 安全上下文），输入相同的访问令牌、设备 ID 与端到端密钥（显示相同的密钥指纹）使用 Web 控制端。

也可以无界面运行本机远程宿主（与桌面端共用数据目录）：

```bash
./gradlew -p desktop run --args="--remote-host --relay-url https://relay.example.com --remote-token <token> --remote-e2e-key <E2E_KEY> --device-id pc"
# 或设置环境变量 WMOBILE_RELAY_URL / WMOBILE_RELAY_TOKEN / WMOBILE_REMOTE_E2E_KEY / WMOBILE_DEVICE_ID
```

所有逻辑仍在本机执行；上下行业务消息均使用 AES-256-GCM 端到端加密（HKDF-SHA256 派生双向密钥、防重放、分片），中继只转发加密信封，不保存或读取会话内容、API Key 或本机文件。

## 相对 Android 版的主要变化

### 1. 直接命令执行工具，不再包装 Python / Git 工具

- 唯一命令执行工具：`execute_command`
  - 使用 `/bin/zsh -lc` 执行任意 shell 命令；`python3`、`git`、`brew`、`node`、`npm`、`xcodebuild` 等全部直接通过它调用。
  - 支持 `cwd`（相对工作区或任意本机绝对路径）、`stdin`、`timeoutSeconds`（1～1800，默认 120）、`onTimeout=terminate|background`、`background=true`。
  - 前台返回退出码、耗时、stdout/stderr（超长截断）；非零退出码标记为工具错误。
  - 超时/取消/后台终止时清理整个进程树；输出超过 4 MB 上限自动终止。
  - 后台任务支持 `background_task_wait` / `background_task_output` / `background_task_kill`，完成后自动向会话插入用户消息通知并重新触发 AI 回合，同时可发 macOS 系统通知；会话标题栏可展开“本会话后台任务”面板（仅显示当前会话任务，支持实时输出、确认后结束任务），侧边栏“后台任务”页可查看全局任务。
- 不再存在 `python_exec` 与 `git` 工具；旧版 Git 凭据管理页面也不再需要——Git 鉴权交给系统 Git 自身（HTTPS 使用 credential helper / macOS 钥匙串，SSH 使用系统密钥与 ssh-agent）。命令以非交互方式运行（`GIT_TERMINAL_PROMPT=0`）。

### 2. 工作区无私有/公共限制

- 工作区模型删除了 `isPublic`、`treeUri`、SAF 授权、`MANAGE_EXTERNAL_STORAGE` 权限申请等概念：**任意本机目录都可以直接作为工作区**。
- 新建工作区时可以输入任意路径（支持 `~`），或使用原生文件夹选择器；路径不存在时自动创建。目录不会因为放在应用数据目录外而受限。
- 工作区删除只删除应用内登记并将关联会话归档，不会删除磁盘文件。
- 工作区指令：数据目录根部的 `AGENTS.md`（全局规则）与工作区根目录的 `AGENTS.md` 都会在首次读取/变更/删除时作为系统提醒注入会话；系统设置里还可填写全局自定义指令。
- 工作区文件工具（`read_text`、`read_image`、`write_text`、`append_text`、`replace_text`、`delete_file`、`list_files`）仍严格限制在当前工作区内（规范路径校验，阻止 `..`、绝对路径越界与符号链接逃逸）；需要访问工作区外路径时使用 `execute_command`。
- 文件管理页支持：进入/返回目录、原生 Finder 显示、新建文件/目录、导入外部文件、复制/粘贴（自动生成唯一名称）、重命名、递归删除、文本编辑（⌘S 保存、未保存关闭确认）、图片预览、HTML 直接启动本地服务进入 H5 调试。

### 3. 更完善的无头浏览器（Playwright Chromium）

使用 Playwright for Java 1.66.1（Chromium 161，新无头模式 / `chromium` channel），懒启动、空闲自动回收；同一引擎同时服务 `web_fetch` 与 `browser` 工具。

- `web_fetch`（`provider=local`）：
  - `mode=static`：OkHttp + jsoup 静态获取（text/html）。
  - `mode=render`：无头 Chromium 执行 JS 后提取文本或 HTML；支持 `selector`、`waitForSelector`、`waitMillis`、`viewportWidth`、`viewportHeight`、`deviceScaleFactor`、`userAgent`。
  - `mode=screenshot`：视口截图、整页截图（`fullPage=true`）或元素截图（`selector`）。整页截图采用 CDP 分块（每块最多 4096×4096 设备像素）拼接，稳定支持到 **32768 px 高度 / 6400 万像素**，超出时截取顶部并在元数据中标明 `fullPageTruncated`；显式限制 PNG 64 MB、内容 5 MB。
  - 支持工作区内 `file://` 页面（主文档与子资源都限制在工作区根内）；`provider=deepseek` 仅支持 `mode=static, content=text` 返回 Markdown。
- 新增状态化 `browser` 工具（按会话保持页面）：
  - `open`（支持 `waitUntil`、`waitForSelector`、视口/设备像素比/UA；可打开 HTTP(S) 或工作区内 `file://`）
  - `snapshot`（标题/URL/页面文本/可交互元素及推荐 CSS 选择器/可选 ARIA 快照）
  - `screenshot`（整页/元素/保存到工作区或作为图片附件返回）
  - `pdf`（保存到工作区，支持纸张格式/横向/背景开关）
  - `eval`、`click`、`fill`、`type`、`press`、`select`、`hover`、`scroll`、`wait`
  - `back` / `forward` / `reload`
  - `cookies`、`storage`（localStorage/sessionStorage）、`console`（含页面异常）、`network`（方法/状态/类型/耗时/失败原因，均可 `clear=true`）
  - `setViewport`、`upload`（仅工作区内文件）、`close`；空闲 15 分钟自动回收上下文。
- 安全策略（无头浏览器与 H5 预览共用）：
  - 仅允许 `https://` 与 `localhost / 127.0.0.0/8 / ::1` 的 `http://`；拒绝包含用户名密码的 URL。
  - `file://` 仅允许当前工作区根目录内真实存在的普通文件（解析 `..`、符号链接、百分号编码后的规范路径）。
  - 子资源额外允许 `data:`、`blob:`、`about:`，阻止 `javascript:`、`content:` 等；WebSocket 仅允许 `wss://` 或本机 `ws://`。
  - 使用 **CDP Fetch 拦截（Request 阶段）** 而不是 Playwright route：重定向的每一跳、iframe、子资源、file:// 请求都会在发出前再次过策略，防止 302/307 绕过白名单（Playwright route 只拦截重定向链的第一个请求）。
  - 拒绝 SSL 错误（`ignoreHTTPSErrors=false`）；自动拒绝/关闭 JS 对话框、下载、弹窗（并禁用 `window.open`）；禁用 Service Worker；禁用绕过 CSP。
- 无头能力实测（本机 macOS arm64）：`WebGL 2.0 (OpenGL ES 3.0 Chromium)` 与 `navigator.gpu` 可用，`requestAdapter()` 返回有效 adapter（`adapter-ok`）。
- 手动 H5 调试（“H5 调试”页面）：
  - 内置 `LocalWebServer` 仅监听 `127.0.0.1` 随机端口；支持目录或单个 HTML 文件（单文件模式同时开放同目录及子目录的相对资源）；支持 GET/HEAD、Range（206/416）、目录 index.html/列表、MIME（ES Module、WASM、glTF/GLB、音频/视频、字体等）、nosniff/no-store；阻止路径穿越与符号链接逃逸。
  - “打开调试 Chromium”：Playwright 有界面模式 + 持久 Profile + `--auto-open-devtools-for-tabs`，使用真实 Chromium 窗口，支持 WebGL/WebGPU、音频、HTML5 全屏、真实触摸板/鼠标缩放与开发者工具（⌘⌥I / ⌘R 等）；可同时用“系统默认浏览器”打开。
  - 应用内无头预览：输入 URL（默认填入本地服务地址），自定义视口、等待时间、fullPage，一次渲染返回截图、页面文本、控制台输出与网络日志（可保存截图为 PNG）。
- 浏览器安装：应用内一键从依赖 jar 提取 Playwright 驱动与内置 Node，在独立进程运行 `cli.js install chromium`；不依赖系统 JDK 或打包后的 Java 启动器。若系统已安装 Chrome/Chromium/Edge/Brave，也可在未安装 Playwright Chromium 时自动回退使用。

### 4. 桌面端增强功能

- **界面**：侧边栏会话列表 + 搜索筛选；会话总览卡片；聊天页（Markdown 标题/列表/表格/代码块/链接、思考过程折叠、工具调用卡片、工具结果折叠与复制、token/缓存命中统计、上下文用量进度条、本会话后台任务折叠面板与角标）；工作区/文件浏览器；H5 调试；全局后台任务双栏实时输出（0.5s 刷新）；设置分页（模型与供应商 / 网页与浏览器 / 工具与通用 / 数据与备份 / 关于）。
- **系统集成**：macOS 菜单栏（文件 / 视图 / 帮助，⌘N 新建会话、⌘, 设置、⌘Q 退出）；关闭窗口默认隐藏到菜单栏托盘并继续运行 AI 会话/后台任务（可切换为退出）；点击程序坞图标、托盘菜单“显示主窗口”、托盘图标或重新打开应用都会恢复主窗口；后台任务完成 macOS 通知；原生文件/目录选择器与保存对话框。
- **编辑器与附件**：图片附件缩略图与全屏查看；文本附件内联导入（≤5 MB）；其他文件记录路径；系统剪贴板图片一键粘贴；聊天输入框 ⌘↵ 发送；文本编辑器等宽显示、⌘S 保存与未保存关闭确认。
- **模型供应商**：OpenAI 兼容 / Anthropic 协议；内置 DeepSeek、OpenCode Go、OpenCode Zen 模板；自定义 Base URL/Models URL/API Key/Headers/User-Agent；允许局域网 HTTP 明文开关（带端点校验）；获取模型列表并批量保存；手动添加/编辑模型（上下文窗口、输出上限、思考档位、图片/音频/视频能力）；默认模型；DeepSeek/OpenCode 额度查询；模型列表与供应商解密错误提示。
- **加密存储**：API Key 使用 AES-256-GCM 加密；主密钥优先存 macOS 钥匙串（`security` 命令行），不可用时回退数据目录权限 600 的 `master.key`；JSON 状态原子写入，损坏的 `state.json` 自动保留备份。
- **备份**：ZIP 备份/恢复（包含 state/settings/加密配置/messages/attachments；排除 cache、browser-debug-profile、tasks、backups、master.key）；恢复前自动生成 `pre-import-*.zip`；防 ZIP Slip；恢复后自动重载内存状态，无需手动重启（跨设备时 API Key 需重新填写）。App 内即可一键导出、导出到…、从 ZIP 恢复、查看历史备份。
- **其他**：主题（跟随系统/浅色/深色）、字体缩放、工具步骤上限、全局自定义指令、无头浏览器默认视口、H5 服务一键启动当前工作区。

## 工具清单（15 个）

| 工具 | 说明 |
|---|---|
| `read_text` / `write_text` / `append_text` / `replace_text` / `delete_file` / `list_files` | 工作区内文件操作（UTF-8，5 MB 单文件限制，规范路径边界） |
| `read_image` | 读取工作区内图片（PNG/JPEG/GIF/BMP/WebP，≤20 MB），返回宽高/MIME 并作为图片附件 |
| `execute_command` | 直接用 `/bin/zsh` 执行命令（Python/Git/brew/node/构建等）；支持 cwd/stdin/超时/后台/超时转后台 |
| `background_task_wait` / `background_task_output` / `background_task_kill` | 后台任务等待、输出查看（最多 200k 字符）、终止 |
| `web_provider_status` | 查询 DeepSeek 网页搜索/获取配置状态（不联网、不泄露 Key） |
| `web_search` | DeepSeek 网页搜索（需配置启用） |
| `web_fetch` | 本地静态/无头渲染/截图（含工作区 file://）或 DeepSeek Fetch Markdown |
| `browser` | 状态化无头浏览器自动化（open/snapshot/screenshot/pdf/eval/click/fill/type/press/select/hover/scroll/wait/back/forward/reload/cookies/storage/console/network/setViewport/upload/close） |

## 快捷键

- `⌘N` 新建会话；`⌘,` 设置；`⌘Q` 退出
- 输入框内 `⌘↵` 发送；`Enter` 换行
- 文本编辑器 `⌘S` 保存
- H5 调试窗口：`⌘⌥I` 开发者工具、`⌘⌥J` 控制台、`⌘R` 刷新（Chromium 默认）

## 测试与验证

```bash
./gradlew -p desktop test
```

当前测试覆盖（全部带 JUnit 超时上限，Playwright/HTTP 服务在 finally 中关闭）：

- 领域/网络安全策略（EndpointSecurityPolicy、EndpointGuards、WebFetchRenderPolicy）
- 本地静态服务（路径解析、Range、MIME、目录列表转义、路径穿越与符号链接逃逸、单文件模式）
- 无头浏览器（HTTP 渲染/截图、元素截图、整页分块截图拼接像素校验、超限截断、工作区 file:// 与子资源拦截、重定向拦截、对话框自动关闭、WebGL2/WebGPU、状态化自动化动作、PDF/上传/Cookie/存储/控制台/网络日志）
- 工具（`execute_command` 的 python3/git/cwd/stdin/超时/后台/转后台/终止、文件工具边界与 Unicode、`web_fetch` 的各种模式与策略、`browser` 全部动作解析与截图/PDF 输出）
- 存储与备份（JSON 仓库、AES-GCM 加密与解密失败、配置存储、备份导出/恢复/安全备份/ZIP Slip）
- 会话集成（Mock OpenAI SSE 服务器：真实多轮流式对话、工具调用、自定义/AGENTS.md 指令、自动标题、上下文压缩、后台任务完成自动通知触发新回合）
- 应用状态（工作区/文件/会话/附件/设置/供应商/备份/网页配置/H5 服务与预览）
- Compose UI 冒烟（空状态导航、新建会话/工作区对话框、种子数据的会话页面 Markdown/表格/工具卡片、工作区文件列表、供应商设置卡片与编辑对话框）

测试需要本机已安装 Playwright Chromium（`./gradlew -p desktop installChromium`）。

## 已知边界

- 无头整页截图上限 32768 px 高、6400 万像素、64 MB PNG；超出截取顶部并标注截断。
- `web_fetch` / `browser` 的目标策略：HTTPS 任意主机；本机 HTTP 仅 localhost/回环；`file://` 仅当前工作区；不支持 basic-auth URL。
- `browser`/`web_fetch` 自动关闭弹窗、下载与 JS 对话框；需要真实窗口交互、开发者工具或音频输出的场景请使用“H5 调试”的调试 Chromium 窗口。
- `execute_command` 以当前用户权限运行，拥有工作区外文件与网络访问能力（与终端一致），请只处理可信任务；Git 凭据请预先通过系统 Git/SSH/钥匙串配置。
- macOS 无头 Chromium 下载到 `~/Library/Caches/ms-playwright`，不会打进 DMG；DMG 内含应用 JVM 运行时、Playwright Java 驱动与 Node，但首次使用无头/调试浏览器需安装 Chromium。
- 安全策略不能替代操作系统级沙盒/防火墙；处理不可信网页时仍依赖 Chromium 自身沙盒与系统权限边界。

## 第三方组件与许可

见 `desktop/THIRD_PARTY_NOTICES.md`。
