# WMobileAgent

WMobileAgent 是一款面向 Android 的本地 AI Agent 应用：在手机上管理 AI 会话、工作区与文件，让模型通过工具执行真实操作（文件读写、Python 脚本、Git、网页搜索/抓取、图片读取与后台任务），并提供文本阅读/编辑/预览与语音朗读能力。

> 仅支持 `arm64-v8a`（Android 10 / API 29 及以上）。

## 主要功能

### AI 对话与 Agent

- 多会话流式对话，支持思考过程折叠、工具调用/结果卡片、Token 用量、缓存命中与上下文占比展示
- 模型供应商管理：支持 OpenAI 兼容与 Anthropic 协议，内置 DeepSeek、OpenCode Go、OpenCode Zen 模板，可自定义 Base URL、请求头、User-Agent 与模型参数，并查询供应商额度
- 会话管理：自动生成标题、上下文压缩、按完整一轮对话分支、修改用户消息、多会话并行运行
- 支持全局/工作区 `AGENTS.md` 规则、工具步骤上限、后台任务完成后自动续跑会话
- Subagent：AI 可通过 `subagent` 工具启动独立子代理（独立上下文与基础工具）执行子任务；支持自定义预设（名称、描述、模型、思考档位、系统提示词，模型/思考档位留空继承父会话），内置不可删除的 `Default` 预设（配置可编辑）；支持等待超时后取消或转入后台继续运行，并可查看状态、等待完成或取消后台子代理
- 可接收系统分享面板发来的文件，保存到工作区或添加到会话输入区
- 远程控制：电脑端主动外连中继服务器，手机端 WMobileAgent 保留全部本地功能，并在会话页新增“远程电脑”入口，可扫描电脑端配对二维码（支持相机取景与相册图片）一键完成端到端加密配对，查看电脑会话、新建会话、发送消息与停止运行；同时提供浏览器 Web 控制端。上下行业务消息均使用 AES-256-GCM 端到端加密，中继只转发密文，全部模型与工具逻辑仍执行在电脑本地

### 内置工具

| 工具 | 说明 |
| --- | --- |
| `read_text` / `write_text` / `append_text` / `replace_text` / `delete_file` / `list_files` | 工作区内的 UTF-8 文本读写、替换、删除与目录浏览 |
| `python_exec` | 在独立原生 Python 3.14 子进程中执行脚本，支持超时、输出上限、并发池和后台任务；内置网络/SSH（requests、httpx、websockets、paramiko、asyncssh、cryptography 等）、文档（python-docx、openpyxl、python-pptx、pypdf 等）、图像/视频（Pillow、NumPy、ImageIO、FFmpeg）常用库 |
| `git` | 使用内置原生 Git 在工作区执行常见操作；HTTPS 凭据由 Android Keystore 加密保存，AI 使用前需授权 |
| `web_search` / `web_fetch` / `web_provider_status` | 接入 DeepSeek 网页搜索/获取 API；本地网页获取支持静态抓取、Chromium 渲染、截图及工作区内 `file://` HTML |
| `read_image` | 读取工作区图片并作为附件交给模型查看 |
| `background_task_wait` / `background_task_output` / `background_task_kill` | 等待、查看实时输出或终止后台任务及其子进程 |
| `subagent` | 按 Subagent 预设名称启动独立子代理并等待结果（不传预设使用 `Default`）；支持 `timeoutMs` 与 `onTimeout=cancel/background`，超时取消或转后台继续运行 |
| `subagent_status` / `subagent_wait` / `subagent_cancel` | 查看后台子代理状态与结果、等待后台子代理完成（等待超时不取消）或取消后台子代理 |

### 工作区与文件

- 支持应用私有外部存储工作区与公共工作区（通过 SAF 或“所有文件访问权限”授权）
- 文件浏览器：新建文件/目录、复制/粘贴、重命名、删除、图片预览
- 文本阅读器/编辑器提供三种模式，互不干扰：
  - **阅读模式**：沉浸全屏、单击显示操作栏、按文件保存并恢复阅读进度，支持全文/选区/指定位置朗读
  - **编辑模式**：等宽文本编辑、保存与未保存关闭确认
  - **预览模式**：Markdown 富文本渲染（标题、列表、表格、代码块、链接），常见代码语法高亮与行号，纯文本预览；超大文件安全截断并提示
- 手动本地 Git 操作页面：初始化、状态、添加、日志、差异、分支、提交
- 内置 Git 凭据管理页面，支持查看、删除、清空凭据及按站点控制是否允许 AI 自动使用
- H5 调试浏览器：目录作为网站打开时启动常驻前台服务，可按 Home 后台并用其他浏览器访问，退出 H5 调试页面后自动关闭后台服务；本地静态服务默认仅监听 `127.0.0.1`，可在设置中开启监听局域网地址；支持打开本地 HTML 文件/目录、OSR 渲染预览与调试构建的远程 DevTools

### 语音朗读（TTS）

- 本地语音引擎：`sherpa-onnx` + `vits-melo-tts-zh_en` 中文/英文模型；模型不随 APK 内置，在“设置 → 语音朗读”中按需下载、断点续传、删除与试听
- 本地模型未下载或加载失败时自动回退系统 TTS
- 助手回答支持手动朗读与自动朗读（默认关闭）
- 文本文件支持全文、选区、指定位置及编辑模式从光标处朗读；按句子高亮并自动滚动跟随，长文本分块合成与流式播放
- 全局播放条可随时暂停、继续或停止朗读

### 其他

- 浅色/深色主题、字体缩放、工具步骤上限、Subagent 预设管理（设置 → Subagent 预设）
- 不依赖 Google 移动服务（GMS）/ Google Play 服务，带或不带 Google 框架的设备均可安装使用；二维码识别采用 ZXing 纯 Java 解码，不引入 MLKit / GMS 依赖
- 发送给模型的图片会在本地自动缩放并压缩（最长边 1568 px、单张编码与单次请求图片总量均有上限），超出预算的历史图片退化为路径文本，避免长会话多图构建请求时 OOM
- API Key 与 Git 凭据使用 Android Keystore 加密存储，界面不直接展示明文
- 支持为供应商配置自定义端点，并对明文 HTTP 端点进行安全校验

## 技术简介

- **客户端**：Kotlin + Jetpack Compose（Material 3），单 Activity + ViewModel + StateFlow 架构；Room 存储会话与消息，Kotlin Coroutines 处理并发与流式状态；OkHttp + SSE + kotlinx.serialization 实现模型流式请求与工具调用；安全存储基于 Android Keystore / security-crypto。
- **原生运行时**：Python 3.14、Git 2.56、FFmpeg/FFprobe 9.1 基于 Termux arm64 包构建，以 `lib*.so` 形式放入 `jniLibs`，运行时释放到只读 `nativeLibraryDir`；配套原生 C 启动器管理进程组与超时清理。应用升级导致安装目录哈希变化时，会自动重建 `files/native-runtime` 下的原生扩展符号链接。
- **浏览器与网页**：Cefrium（内置 Chromium）同时用于 `web_fetch` 的无头 OSR 渲染/截图和 H5 调试的 Surface 浏览器；本地静态服务默认只绑定回环地址，可在设置中显式开启局域网监听。
- **Markdown / 代码预览**：Markdown 基于 `compose-richtext commonmark` 与自研表格组件；代码高亮为纯 Kotlin 实现的轻量词法扫描器，不引入额外第三方高亮库。
- **Subagent**：主会话通过 `subagent` 工具在独立协程中启动子代理，子代理使用独立对话上下文与基础工具集（不可再派生子代理），按预设选择模型与思考档位（留空继承父会话），复用模型网关流式工具调用；支持等待超时后取消或转后台，后台运行计入前台常驻服务任务数；预设持久化于 Room（数据库版本 13）。
- **语音**：集成 `sherpa-onnx` AAR，本地 VITS 模型分句/分块合成，单线程有界预取并通过 `AudioTrack` 流式播放，句子级高亮区间回传至文本视图。
- **远程控制与端到端加密**：`tools/remote-relay/` 使用 Python 标准库提供 HTTP 长轮询转发；桌面端与 Android/Web 客户端采用 HKDF-SHA256 派生上下行独立密钥 + AES-256-GCM 加密信封、AAD 绑定设备/方向/序号、防重放与自动分片，中继只转发密文；Android 端支持扫描电脑端配对二维码，二维码解码基于 `com.google.zxing:core`（纯 Java，不依赖 GMS）。
- **本地模型中转（端到端加密）**：Android 端模型供应商可开启“端到端加密中转”，通过 `tools/model-relay/` 将加密的 OpenAI 请求经公网中继转发给 Mac 上的模型宿主（如 oMLX），由 Mac 本地解密、注入本地模型 API Key 并流式转发 SSE；中继仅转发密文，无法看到提示词、回复或本地 API Key；Mac 宿主只允许访问白名单模型接口。
- **本地 OpenAI 代理脚本**：`tools/model-relay/local_openai_proxy.py` 可在运行任意 OpenAI 兼容 harness 的机器上启动本地回环代理，首次启动引导输入中继地址、客户端令牌与端到端密钥，输出本地模型提供商地址、模型列表地址和 API Key；harness 的标准 OpenAI 请求/SSE 流式响应透明经端到端加密中继转发到 Mac 模型宿主。
- **构建工具链**：Kotlin 2.5.0、AGP 9.4.1、Gradle 9.7.1、compileSdk 37、minSdk 29，JDK 25 + Android SDK 37；APK 仅打包 `arm64-v8a`。

## 构建与测试

```bash
export JAVA_HOME=/path/to/jdk-25
export ANDROID_HOME=/path/to/android-sdk

# 运行单元测试并构建 Debug APK
./gradlew :app:testDebugUnitTest :app:assembleDebug

# 构建 Release APK
./gradlew :app:assembleRelease
```

产物：

- Debug：`app/build/outputs/apk/debug/app-debug.apk`
- Release：`app/build/outputs/apk/release/app-release.apk`

## 目录结构

```text
app/                  Android 应用
desktop/              macOS 桌面移植版（详见 desktop/README.md）
tools/native-runtime/ 内置原生运行时构建说明与启动器/鉴权辅助 C 源码
tools/remote-relay/   远程控制中继服务器与手机 Web 控制端（Python 标准库实现）
tools/model-relay/    本地模型中转服务器、Mac 模型宿主、任意 harness 用本地 OpenAI 代理与端到端加密测试（Python/Node.js 标准库实现）
docs/                 Cefrium 集成方案及第三方许可证文本
THIRD_PARTY_NOTICES.txt 第三方组件与许可声明
```

## 许可

本项目采用 [MIT License](LICENSE) 开源。

项目使用 Cefrium/Chromium（LGPL-3.0-or-later）、sherpa-onnx（Apache-2.0）、MeloTTS 模型（MIT）、Termux Python/Git/FFmpeg 及若干 Python 包与 Jetpack/Compose 等第三方组件，这些组件仍遵循其各自许可。详细许可与来源见 [`THIRD_PARTY_NOTICES.txt`](THIRD_PARTY_NOTICES.txt) 及 `app/src/main/assets/licenses/`。
