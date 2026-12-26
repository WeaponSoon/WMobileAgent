# Cefrium 集成与 H5 游戏调试方案

> 状态：阶段 2（Cefrium OSR 接入）与阶段 3（Surface H5 调试浏览器）已实施；待真机 3D 性能、WebGPU 与锁屏/Doze 长时稳定性验收
> 日期：2026-12-21  
> 约束：仅 arm64-v8a、个人使用、体积不敏感、允许升级构建链、不加额外安全沙盒...

---

## 1. 背景与目标

当前 `web_fetch` 的本地渲染/截图依赖 `HeadlessWebViewEngine`：

- 在 `MainActivity` 的 `android.R.id.content` 下插入一个屏幕外 `WebView`
- 需要应用处于前台、已有 Activity、主线程 UI 操作
- 应用退到后台或 Activity 销毁后无法继续渲染
- 受设备系统 WebView 版本影响

已确认采用 **Cefrium**（CEF for Android，Chromium Embedded Framework）替代：
1. `web_fetch` 本地渲染/截图与 AI 自动调试：使用 **OSR 无头模式**
2. 手动开发/调试 3D H5 小游戏：使用 **Surface 模式 + 内置本地静态服务 + 远程 DevTools**

### 已确认决策

- 使用 Cefrium **0.23.0**（Chromium `158.0.8127.18`）
- **不**作为独立子进程启动
- **不**接入 `CommandTaskManager` / `native_launcher` 命令执行接口
- Cefrium 引擎运行在 App 主进程，由 Chromium 自动管理 sandboxed renderer/GPU/utility 服务进程
- 接受 APK 体积显著增加（个人使用，体积不敏感）
- 接受首次使用后引擎常驻主进程带来的常态内存增加
- 升级构建链：JDK 25、Gradle 9.7.1+、AGP 9.4+、compileSdk 37
- minSdk 提升至 **29**（Android 10+，Cefrium 硬性要求；当前不保留 Android 8/9 WebView 回退）
- 同时支持 WebGL / WebGPU 硬件加速 3D H5 内容
- 支持打开本地 HTML：`file://` 以及推荐的内置本地 HTTP 静态服务
- 支持远程调试（Debug 构建）

---

## 2. 最小可行性验证结果（PoC）

PoC 在独立临时最小项目中完成，**未修改主仓库代码**。

### 验证环境

- Cefrium SDK 0.23.0 / Chromium 158.0.8127.18
- 依赖：`cefrium-sdk-core` + `cefrium-native-libre-arm64-v8a`（native 使用 libre 模块，不引入 GMS Cast 依赖；Cefrium 0.23.0 的 Chromium Java 层 MediaRouter/CAF 在加载时会引用 `play-services-cast-framework`，H5 调试页已规避该路径，见 10. 实施记录）
- 构建链：JDK 25、Gradle 9.7.1、AGP 9.4.1、compileSdk 37、minSdk 29、arm64-v8a
- 设备：`pixel_6_api35` 模拟器（Android 15 / arm64-v8a）

### PoC 验证项目与结果

| 验证项 | 结果 |
|---|---|
| 最小项目构建 | 成功，Cefrium 插件、R 生成、Manifest 合并正常 |
| Debug APK 体积（仅 arm64 PoC） | 193 MB |
| Release APK 体积（未签名 PoC） | 169 MB |
| 首帧耗时 | 模拟器本地页冷启动约 522 ms |
| OSR JS 执行 | 成功读取 JS 修改后的 DOM 文本、HTML 长度和标题 |
| OnPaint 截图 | 成功生成 `1078x1920` PNG，颜色正确（RGBA） |
| `captureBitmap` | 成功，尺寸、大小与 OnPaint 截图一致 |
| fullPage 截图 | JS 获取 `scrollHeight` 后 `setSize` 扩大画布，成功生成 `1078x3999` PNG |
| 后台 OSR（按 HOME，Activity 停止） | 成功加载、执行 JS、截图并关闭，约 1.6s |
| 请求拦截 | 非本机 HTTP 子资源被拦截，服务器未收到请求 |
| 临时 Profile | 渲染完成后删除成功 |
| 渲染进程回收 | `renderers=1` → 关闭后 `renderers=0, zeroFrame=0, liveBrowsers=0` |
| 自定义 Application | `CefriumAppComponentFactory` 阻止自定义 Application 在 zygote/sandboxed 子进程执行 |
| Manifest 合并 | 自动注入 `CefriumAppComponentFactory`、`ZygotePreload`、40 个 sandboxed renderer 服务和相关权限 |

### 内存实测（模拟器 Debug PoC，仅看趋势）

| 阶段 | 主进程 PSS | 子进程 | 总 PSS 约 |
|---|---:|---:|---:|
| 启动后、未使用 Cefrium | 122 MiB | 无 | 122 MiB |
| 页面打开中 | 246 MiB | renderer 101 MiB + zygote 45 MiB | 392 MiB |
| 页面关闭后 | 232 MiB | zygote 45 MiB | 277 MiB |
| 后台测试完成后 | 240 MiB | zygote 约 45 MiB | 约 285 MiB |

结论：

- 未调用 `render`/`screenshot` 时不启动渲染器，不出现页面打开期峰值
- 首次使用后，页面 renderer 可随 Browser 关闭回收
- 主进程中的 Cefrium 引擎会常驻，页面关闭后主进程 PSS 比使用前高约 110 MiB（模拟器 debug 数据）
- `Cefrium.shutdown()` 仅用于 App 结束时，不能每次渲染后卸载重启
- 必须保持懒加载，**不要**在 `Application.onCreate` 调用 `Cefrium.initialize()` 或 `Cefrium.getRendererServices()` 预热

### PoC 重要发现与修正项

1. **请求拦截使用新版 `ResourceRequest` 回调**
   - 旧版 `shouldBlockRequest(url, method, isMainFrame)` 能拦截，但子资源 `isMainFrame` 标志不可靠
   - 正式实现使用 `shouldBlockRequest(ResourceRequest)` 精确判断主文档/资源类型
2. **SSL 错误、权限、弹窗、下载等完整安全回归尚未做**
3. **PoC 未实际验证 WebGL / WebGPU、`file://`、本地静态服务、远程 DevTools、锁屏 Doze**
   - Cefrium 官方能力列表标明 WebGL + WebGPU 硬件加速 Done
   - 正式实现前必须补做这些验证项
4. **完整主项目构建链兼容性未验证**
   - PoC 为纯 Java 最小项目
   - 主项目 Kotlin 2.0.21、Compose、Room、Kapt 需兼容升级并回归
5. **视口尺寸**
   - 构造 `1080x1920`，OnPaint 实际为 `1078x1920`
   - 正式实现需以实际宽高为准，不能硬编码

---

## 3. 总体架构

### 3.1 双模式

| 模式 | 入口 | 渲染方式 | 用途 |
|---|---|---|---|
| OSR 无头模式 | `web_fetch` 本地 `render`/`screenshot`，AI 自动调试 | `CefriumBrowser(width, height, scale, profile)` + `OnPaint` | AI 自动驾驶、自动截图查 Bug、无头渲染、后台运行 |
| Surface 模式 | 内置 H5 调试浏览器页面 | `CefriumBrowser.createWithSurface(activity)` | 手动调试 3D H5 小游戏：真实触摸、缩放、音频、全屏、性能观察 |

两种模式共用同一个 Cefrium 引擎实现，但使用不同 Browser 创建方式和不同安全策略入口。

### 3.2 `web_fetch` 本地渲染

新增统一接口并替换现有 WebView 实现：

```kotlin
interface WebRenderEngine {
    suspend fun render(request: WebRenderRequest): WebRenderResult
}
```

实现：

```kotlin
class CefriumWebRenderEngine(
    private val context: Context,
) : WebRenderEngine
```

- `WebFetchTool` 继续负责参数解析、总超时、结果交付、工作区文件保存
- `CefriumWebRenderEngine` 负责：
  - 主线程创建 `CefriumBrowser`
  - 每次渲染使用独立临时 Profile（`CefriumProfile.ephemeral(...)`），结束后 `browser.close()`、`CefriumProfile.delete(...)`、`CefriumBrowser.reapUnusedRenderers()`
  - 加载 URL，等待加载完成 + `waitMillis`
  - `render`：`evaluateJavaScript` 提取 `document.body.innerText` / `document.documentElement.outerHTML`
  - `screenshot`：OnPaint 像素缓冲转 PNG；支持 `captureBitmap`
  - `fullPage`：JS 计算 `scrollHeight` 后 `setSize`，等待新帧截图；沿用 16384 px 高度和 3200 万像素限制
  - 内容上限 5 MB、超时取消、异常清理
  - 同一时间仅一个 OSR 渲染任务（Mutex 串行），限制内存峰值
  - 不依赖 Activity/Surface，应用退到后台后在前台服务存活条件下可继续运行

### 3.3 3D H5 游戏调试浏览器

新增内置 H5 调试浏览器界面（Surface 模式），入口可从：

- 文件管理中点击 HTML 文件（可选“用调试浏览器打开”）
- 工作区目录“作为 Web 根目录调试”
- 直接输入本地/开发地址

功能：

- Cefrium Surface 模式：硬件加速合成、真实触摸、双指缩放、音频、HTML5 全屏
- 顶部工具栏：返回 / 前进 / 刷新 / 地址栏 / 选择本地 HTML 或目录 / 调试开关（仅 Debug 构建）
- 使用 `android:configChanges="orientation|screenSize|smallestScreenSize|screenLayout|keyboardHidden"` 防止旋转销毁页面
- 退出页面时 `browser.close()`，释放 renderer 资源

#### 本地 HTML 打开方式

1. **直接 `file://`**
   - 适用于简单单文件 HTML
   - `CefriumBrowser.loadUrl` 支持 `file://`
2. **推荐：内置本地静态 HTTP 服务**
   - App 内启动默认监听 `127.0.0.1:<随机端口>` 的静态服务器；可在设置中开启局域网监听（`0.0.0.0:<随机端口>`）
   - 以所选目录/工作区为 web root，通过 `WorkspaceFs`/`FileBrowserRepository` 读取内容，兼容私有外部存储与 SAF 工作区
   - 打开 `http://127.0.0.1:<port>/index.html`
   - 目录作为网站打开时启动常驻前台服务，按 Home 后台后仍可用其他浏览器访问，退出 H5 调试页面自动关闭服务
   - 解决 `file://` 下 ES Module、`fetch()`、WebGL 纹理、Web Worker、localStorage 等 origin/CORS 限制
   - 支持 MIME 类型、Range 请求、路径穿越防护、退出停止服务
3. **电脑端开发服务器**
   - 电脑跑 Vite/Webpack 等 dev server，通过 `adb reverse tcp:5173 tcp:5173`
   - 手机浏览器打开 `http://127.0.0.1:5173/`
   - 无需放开非本机 HTTP 明文策略，可继续使用热更新

### 3.4 GPU / 3D 配置

- Cefrium 支持 WebGL / WebGPU 硬件加速
- 默认 GPU 运行在 App 主进程（`--in-process-gpu`），仍是硬件加速
- 可选在 `Application.onCreate`、首次 Browser 创建前调用：
  ```java
  Cefrium.setGpuProcessEnabled(true);
  ```
  将 GPU 放到 `:privileged_process0`：
  - 优点：GPU 驱动崩溃隔离更好
  - 代价：官方测试总 PSS 约增加 21%，多一个进程
  - 必须在引擎启动前设置，否则抛 `IllegalStateException`
- 模拟器使用 `swiftshader_indirect` 不能代表真机性能，真机需实测 WebGL/WebGPU 帧率和兼容性
- OSR 模式：
  - 支持 WebGL/WebGPU/Canvas/OffscreenCanvas 渲染到 OnPaint
  - 可 `sendTap`/`sendTouchEvent`/`sendSwipe` 模拟输入
  - 可用 `evaluateJavaScript`、`executeDevToolsMethod` 读取状态和自动化控制
  - 适合 AI 自动驾驶和自动截图查 Bug
- Surface 模式用于人工交互调试和真实性能评估
- 音频自动播放默认遵循 Chrome 自动播放策略；游戏调试可在需要时使用 `setMediaPlaybackRequiresUserGesture(false)`

### 3.5 远程调试

- Debug 构建中开启：
  ```java
  Cefrium.setRemoteDebuggingEnabled(true);
  ```
- 通过 USB + 桌面 Chrome `chrome://inspect` 或 adb 转发 CDP 进行调试
- 可查看 Console / Network / DOM / 性能面板 / 执行 JS
- Release 构建必须关闭远程调试
- 正式实现前验证远程调试在真机上的连接方式和 socket 转发细节

---

## 4. 安全策略

### 4.1 `web_fetch` 本地渲染/截图（保持严格）

- 仅允许 `http://` / `https://` 主文档
- 非 localhost HTTP 明文请求拒绝
- 禁止非 http/https 主文档导航（file/content/javascript 等）
- SSL 证书错误必须拒绝，不得 `proceed()`
- 禁止跨协议/跨资源绕过重定向
- 禁止下载、文件选择、弹窗、定位、摄像头、麦克风等
- 使用 `shouldBlockRequest(ResourceRequest)` 做完整资源拦截
- 使用临时 Profile，渲染后清理缓存/cookie/profile

### 4.2 H5 调试浏览器（用户主动开启的本地调试环境）

- 允许用户主动打开 `file://`、本地 `http://127.0.0.1` 地址
- 本地静态服务器必须：
  - 默认仅绑定 `127.0.0.1`；仅当用户在设置中显式开启“H5 目录网站服务 → 监听局域网地址”时才绑定 `0.0.0.0`
  - 限制在选定工作区/web root 内
  - 阻止路径穿越
- 远程调试仅 Debug 构建启用
- 默认不允许本地服务器监听局域网/公网；局域网监听需用户显式开启，并在设置界面提示仅建议在可信网络使用

---

## 5. 实施方案

### 阶段 0：构建链升级（先不引入 Cefrium）

- JDK 25
- Gradle 9.7.1+
- AGP 9.4+
- compileSdk 37
- minSdk 29
- 适配 AGP 9 内置 Kotlin（不再应用 `org.jetbrains.kotlin.android`），升级 Compose Compiler、Room、Kapt/注解处理相关版本
- 验收：
  - 现有 36 个单元测试通过
  - Debug/Release/临时 appId/Release 包构建通过
  - 模拟器回归现有功能：Python、Git 与 Git 鉴权、文件管理、会话/工具/后台任务、web_fetch 静态/DeepSeek、设置、加密存储、备份规则

### 阶段 1：补充 PoC 验证

正式替换前验证：

- OSR 模式下 WebGL2 / WebGPU 渲染与截图
- 真机 GPU 性能与模拟器差异
- `file://` 打开本地 HTML
- 本地静态 HTTP 服务加载 ES Module / 纹理 / 模型 / 音频
- 远程调试 `chrome://inspect` / CDP 连接
- 锁屏 / Doze / 长时间后台 OSR 渲染与前台服务保持
- renderer 被系统回收时 `onRenderProcessTerminated` 重试

### 阶段 2：Cefrium 接入 OSR（替换 `web_fetch` WebView）

- 引入 Cefrium 0.23.0：
  - `com.cefrium:cefrium-sdk-core:0.23.0`
  - `com.cefrium:cefrium-native-libre-arm64-v8a:0.23.0`
  - `com.cefrium` Gradle 插件
  - 评估是否使用 `cefrium-sdk-libre` 或不引入 GMS 的精简组合
- 新增 `WebRenderEngine` 抽象与 `CefriumWebRenderEngine`
- 迁移 `WebFetchTool` 到 `WebRenderEngine`
- 移除 `HeadlessWebViewEngine` 以及 `MainActivity` 的 `attach/detach/setAppInForeground` 调用
- 保持懒加载，不主动初始化/预热
- 完成安全拦截规则和超时取消、错误映射、输出限制
- 验证 `web_fetch` 的 `render` / `screenshot` / `fullPage`，以及后台运行

### 阶段 3：H5 调试浏览器（Surface）

- 新增内置浏览器页面/Activity 或 Compose 页面，使用 Surface 模式
- 接入文件管理 HTML 打开入口与工作区目录调试入口
- 实现 `127.0.0.1` 本地静态 HTTP 服务（支持私有外部存储和 SAF）
- 支持 `file://` 和本地服务打开
- 工具栏、刷新、地址栏、返回、前进
- Debug 构建开启远程调试
- 支持触摸、缩放、全屏、音频、横竖屏配置保持
- 关闭页面释放 Browser，但保持引擎懒加载行为可预期

### 阶段 4：完整验收与合规

- 回归所有现有功能与 Cefrium 新功能
- 内存与后台渲染验证
- 补充 LGPLv3 许可与 NOTICE 文件
- 保持 `libcef.so` 独立可替换、不禁止逆向调试；如不满足 LGPL 条件则评估商业授权

---

## 6. 验收清单

### 功能

- [ ] `web_fetch` local `render`（text/html）与 WebView 结果一致
- [ ] `web_fetch` local `screenshot` 视口截图正确
- [ ] `web_fetch` fullPage 截图正确并遵守高度/像素限制
- [ ] OSR 可渲染 WebGL / WebGPU 页面并正确截图
- [ ] OSR 在应用后台/Activity 停止时能继续渲染（前台服务存活）
- [ ] 后台 renderer 被杀后可恢复或返回明确错误
- [ ] 调试浏览器 Surface 模式可打开本地 HTML
- [ ] 通过本地 HTTP 服务加载 ES Module / 纹理 / 模型 / 音频
- [ ] 调试浏览器支持触摸、缩放、刷新、全屏
- [ ] Debug 构建远程 DevTools 可连接
- [ ] `file://` 简单页面可打开

### 安全

- [ ] `web_fetch` 非 http/https 主文档被拦截
- [ ] `web_fetch` 非本机 HTTP 资源被拦截
- [ ] SSL 错误拒绝
- [ ] 重定向不绕过策略
- [ ] 弹窗、下载、权限请求被阻止
- [ ] 临时 Profile 清理
- [ ] 本地静态服务仅监听 127.0.0.1 并阻止路径穿越

### 构建与回归

- [ ] JDK 25 / Gradle 9.7.1+ / AGP 9.4+ / compileSdk 37 / minSdk 29 构建成功
- [ ] 现有 36+ 单元测试通过
- [ ] Debug / Release / 临时 appId 包构建成功
- [ ] existing Python / Git / Git 鉴权 / 文件管理 / 会话 / 设置功能回归通过

---

## 7. 风险与注意点

| 风险 | 说明 | 缓解 |
|---|---|---|
| APK 体积大 | PoC arm64-only release 约 169 MB；主项目预计 170 MB+ | 个人使用可接受；arm64-only；可选 `cefrium-native-libre-arm64-v8a` + core 避免 GMS/其他 ABI |
| 引擎常驻内存 | 首次使用后主进程引擎不卸载 | 保持懒加载；Auto 不预热；页面/Profile 及时关闭并回收 renderer |
| 构建链升级风险 | JDK25/AGP9.4/Kotlin/Compose/Room/Kapt 兼容性 | 阶段 0 单独升级并完整回归，再引入 Cefrium |
| 完整项目未验证 | PoC 为 Java 最小项目 | 阶段 0/1 单独验证主项目构建和功能 |
| WebGL/WebGPU OSR 未实测 | PoC 未跑 3D 页面 | 阶段 1 补测真机/模拟器 |
| 后台被系统限制 | 锁屏 Doze、厂商后台清理、renderer 被回收 | 依赖现有前台服务 + WakeLock/WifiLock；处理 renderer 终止并重试；真机验证 |
| OSR 不是真实交互 | OSR 无真实触摸/全屏方向锁定/PiP 等 | AI 自动调试用 OSR；人工调游戏用 Surface |
| ResourceRequest 拦截旧回调标志不可靠 | PoC 旧回调 `isMainFrame` 异常 | 正式实现使用 `shouldBlockRequest(ResourceRequest)` |
| 远程调试安全 | DevTools 可读取页面和执行 JS | 仅 Debug 构建开启，Release 关闭 |
| LGPLv3 合规 | Cefrium SDK 为 LGPL-3.0-or-later | 保留 NOTICE、提供源码说明、保持 libcef.so 可替换、不禁止逆向；必要时商业授权 |
| 本地服务 CORS/origin | `file://` 下模块/纹理受限 | 默认推荐 127.0.0.1 本地 HTTP 服务，兼容 SAF/私有存储 |
| 模拟器 GPU 不代表真机 | 模拟器使用 swiftshader | 真机验证 WebGL/WebGPU 性能与兼容性 |

---

## 8. 关键文件规划

### 计划新增/修改（正式实施时）

- `app/build.gradle.kts` / `build.gradle.kts` / `settings.gradle.kts`：构建链升级、Cefrium 仓库与依赖
- `app/src/main/java/com/wmobile/agent/network/WebRenderEngine.kt`：统一渲染接口
- `app/src/main/java/com/wmobile/agent/network/CefriumWebRenderEngine.kt`：OSR 实现
- `app/src/main/java/com/wmobile/agent/tools/WebFetchTool.kt`：改用 `WebRenderEngine`
- `app/src/main/java/com/wmobile/agent/ui/`：新增 H5 调试浏览器页面/Activity
- 本地静态 HTTP 服务（`127.0.0.1`）：读取 `WorkspaceFs`/`FileBrowserRepository`
- `FileBrowserRepository.kt` / 文件管理 UI：增加 HTML 在调试浏览器打开入口
- `AgentViewModel.kt` / `AppContainer.kt`：注入渲染引擎与调试服务
- 删除或停用 `HeadlessWebViewEngine.kt` 及 `MainActivity` WebView 挂载逻辑
- Manifest / 资源：Cefrium 合并配置、`configChanges`、远程调试开关、许可证 NOTICE
- 测试：WebRenderEngine 相关单元测试、安全拦截测试、模拟器/真机验收脚本

---

## 9. 最终确认事项

- Cefrium 不作为子进程、不接入 `CommandTaskManager`
- 使用 Cefrium 0.23.0 / Chromium 158
- minSdk 提升至 29
- 升级构建链并回归现有功能
- `web_fetch` 用 OSR 无头模式，3D H5 调试用 Surface 模式
- OSR 支持后台运行（依赖现有前台服务）
- 支持 WebGL/WebGPU、`file://`、本地静态 HTTP 服务、远程 DevTools
- 接受 APK 体积与首次使用后引擎常驻内存

---

## 10. 实施记录（2026-12-21）

### 已完成代码

- 构建与依赖：
  - 接入 `com.cefrium` Gradle 插件与 `https://maven.cefrium.com` 仓库
  - 引入 `com.cefrium:cefrium-sdk-core:0.23.0` + `com.cefrium:cefrium-native-libre-arm64-v8a:0.23.0`
  - 仅保留 `arm64-v8a`
- OSR 接入：
  - 新增 `WebRenderEngine` / `CefriumWebRenderEngine`
  - 移除 `HeadlessWebViewEngine` 以及 `MainActivity` 中的 WebView attach/detach/前台钩子
  - 每次渲染使用临时 Profile，完成/超时/取消后关闭 Browser、清理 Profile 并 `reapUnusedRenderers()`
  - 支持 `render`（text/html）、`screenshot`（视口 / fullPage）、内容 5 MB 限制、fullPage 16384 高度与 3200 万像素限制
  - 保持懒加载：启动时不初始化引擎，首次 `web_fetch render/screenshot` 或打开调试浏览器时才启动
  - 安全：默认仅允许 http/https 主文档与本机 HTTP；`provider=local` 的 `render/screenshot` 允许当前普通本地工作区内的 `file://` 文件（主文档与子资源均严格限制在工作区根目录内，SAF 工作区暂不支持，静态获取与 deepseek 不支持 `file://`）；拦截非本机 HTTP 子资源、工作区外 file、content/javascript 等；SSL 错误取消、重定向不绕过策略、弹窗/下载/权限/文件选择拒绝
  - 新增 `WebFetchRenderPolicy` 与本地服务解析单元测试
- H5 调试浏览器：
  - 新增 `H5BrowserActivity` + Compose 工具栏 + `CefriumBrowser.createWithSurface(...)`
  - 工具栏：后退/前进/刷新/地址栏/转到/本地 HTML 或目录选择/更多菜单/远程调试开关（仅 Debug 可见）
  - 从文件管理点击 HTML 文件直接打开调试浏览器；文件菜单保留“文本编辑”和“用调试浏览器打开”
  - 支持工作区卡片“作为 Web 根目录调试”、文件浏览器“在调试浏览器打开当前目录”
  - 新增 `LocalWebServer`：默认仅监听 `127.0.0.1` 随机端口，设置中可开启局域网监听，兼容私有目录、普通工作区、SAF 工作区与单选文件；支持目录 `index.html`/目录列表、MIME、Range、HEAD、路径穿越防护；私有根目录隐藏 `global`
  - 目录作为网站打开时通过 `WebsiteServerService` 启动前台常驻服务并显示访问地址通知（本机/局域网），按 Home 后台后静态服务继续可用；退出 H5 调试页面时关闭静态服务并停止前台服务；单 HTML 文件不启动常驻服务
  - 支持 ES Module、纹理、模型、音频、WebGL2、触摸、音频播放、HTML5 全屏
  - Debug 构建开启 `Cefrium.setRemoteDebuggingEnabled(true)`，Release 不开启；可在调试浏览器菜单中切换 Debug 远程调试
  - 远程调试 socket：`<package>_devtools_remote`（示例：`adb forward tcp:9222 localabstract:com.wmobile.agent_devtools_remote`）
  - Manifest 配置 `H5BrowserActivity` 的 `configChanges`，旋转不重建页面；退出页面清理 Browser、renderer 与本地服务
- 合规与备份：
  - `THIRD_PARTY_NOTICES.txt`、`docs/LGPL-3.0-or-later.txt`、`app/src/main/assets/licenses/`
  - 备份规则排除 `app_cefrium`

### 模拟器验证结果（Android 15 / arm64-v8a / Debug 为主，Release 已单独验证关键项）

- 启动懒加载：使用前主进程未加载 `libcef.so`，无 renderer 进程
- `web_fetch local render`：
  - JavaScript 更新后的正文、渲染后 DOM 均正确（`JS_RENDERED_OK_CEFRIUM_158`、`data-img="BLOCKED"`）
  - 非本机 HTTP 子资源被拦截，测试服务器未收到 `/blocked.png` 请求
- `web_fetch local screenshot`：
  - 视口截图 `1079x2400`，颜色正确（PNG 像素校验）
  - fullPage `1079x8138`，顶部/中部/底部红/绿/蓝区块均完整截取
- OSR 本地工作区 `file://`：
  - `render` 返回 `FILE_LOCAL_OK|protocol=file:|img=LOADED`，同目录相对图片作为工作区子资源正常加载
  - `screenshot` 成功保存并有真实渐变渲染像素
  - 工作区外 `file:///etc/hosts` 被拒绝（解析后位于 `/system/etc/hosts`）；`mode=static` 使用 file:// 被拒绝
  - 第二个工作区本地文件可正常打开
- OSR WebGL：`WEBGL_OK|WebGL 2.0 (OpenGL ES 3.0 Chromium)`，截图包含红色三角形与蓝色背景
- OSR WebGPU：`navigator.gpu` 存在，但当前模拟器 in-process GPU（SwiftShader）无 adapter；需真机验证 WebGPU 适配器/渲染
- 后台 OSR：发送任务后按 HOME，Activity 停止，前台服务存活期间成功渲染并返回结果
- 超时与取消：`waitMillis` 超过 `timeoutSeconds` 时返回超时，临时 Profile/renderer 正常清理，后续渲染正常
- renderer 被 `kill -9`：返回明确错误“网页渲染进程已终止（OOM，错误码 0）”，进程不崩溃，后续新 renderer 渲染成功
- SSL：自签名 HTTPS 被拒绝并返回“网页 SSL 证书错误（错误码 -202…）”，HTTPS 服务器未收到设备请求
- 重定向：本机页面 302 跳转到非本机 HTTP 时被拦截并返回错误，未加载目标页面；应用不崩溃
- H5 调试浏览器（Surface）：
  - 从文件管理 / 工作区根目录 / 本地目录选择器 / 单文件选择器打开本地内容均成功
  - 本地 HTTP 服务加载 ES Module、纹理 PNG、WAV 音频、WebGL2 成功；Surface 截图显示真实渲染像素（非黑屏）
  - 真实触摸事件触发 `touchstart`/`click`；音频 `play()` 进入 `AUDIO_PLAYING`
  - HTML5 全屏进入/退出正常，系统栏与工具栏正确隐藏/恢复；返回键先退全屏再后退/关闭
  - `file://` 地址可直接打开
  - 远程 DevTools：`/json/version`、`/json/list` 与 WebSocket `Runtime.evaluate` 均可用；菜单可切换开启/关闭
  - 本地服务仅绑定 `127.0.0.1`：隐藏的 `global` 返回 404、原始与编码 `../` 返回 403、Range 返回 206、POST 返回 405
  - 屏幕旋转不重建 Activity（configChanges 生效）
  - Release 包：启动与 Surface 调试浏览器正常；远程调试 socket 不监听
- 现有工具回归冒烟：AI `python_exec`（Python 3.14.11）与 `git init/add/commit/log` 通过
- 单元测试：45 个全部通过（新增 `WebFetchRenderPolicyTest`、`LocalWebServerParsingTest`）
- 构建：Debug / Release 构建成功

### 实施中发现的 Cefrium 0.23.0 行为与规避

1. `ResourceRequest.isMainFrame` 对图片/favicon 等子资源也会返回 `true`，不能用于判断主文档；必须以 `resourceType == TYPE_MAIN_FRAME / TYPE_NAVIGATION_PRELOAD_MAIN_FRAME`（或 `type == MAIN_FRAME`）为准。
2. `CefriumBrowser.goBack()` 在 Surface 页面中实测无效果（`canGoBack()` 为 true 时 URL 不变）；改用 `goBackOrForward(-1)` / `goBackOrForward(1)` 后前进/后退正常。
3. 在 Cefrium 原生回调栈内直接恢复协程并执行 `browser.close()` 会重入 CEF 导致 `SIGTRAP` 原生崩溃（实测于 `onBeforeNavigate` 拦截重定向）；`CefriumWebRenderEngine.complete()` 改为 `Handler.post` 延后交付结果，保证 cleanup/close 在回调返回后执行。
4. `Cefrium.setRemoteDebuggingEnabled()` 内部会触发引擎初始化；为保持懒加载，不在 `Application.onCreate` 调用，只在打开 H5 调试浏览器且为 Debug 构建时调用。实测在引擎已初始化后再次开启/关闭远程调试仍生效。
5. 临时 Profile 名称必须为 1–64 位字母/数字/`-`/`_`，使用 `wmrend-<timestamp>-<8位UUID>`。
6. `H5BrowserActivity.onResume → CefriumBrowser.onResume → resumeMedia → MediaSession.fromWebContents` 会触发 Chromium MediaRouter/CAF 类加载，`CafBaseMediaRouteProvider` 实现 `com.google.android.gms.cast.framework.SessionManagerListener`。扫码配对最初引入 `com.google.mlkit:barcode-scanning` 后，其传递依赖 `play-services-base` 使 `ChromiumPlayServicesAvailability.isGmsLinked()` 变为 `true`；当设备 Google Play 服务可用且版本满足要求时，打开内置 H5 浏览器（尤其页面启动 WebAudio 播放时，原生层也会初始化 MediaSession/MediaRouter）会调用 `BrowserMediaRouter$1.addProviders` 并尝试加载 `CafMediaRouteProvider`，因缺少 GMS Cast 类抛出 `NoClassDefFoundError` 导致进程崩溃（Android 17 + GMS 模拟器可稳定复现；只在 `H5BrowserActivity` 绕过 `CefriumBrowser.onResume()/onPause()` 不足以规避音频触发路径）。修复：移除 MLKit 依赖，改用 `com.google.zxing:core` 纯 Java 识别二维码，APK 不再包含 `play-services`/GMS 类，`isGmsLinked()` 保持 `false`，MediaRouter 初始化提前返回；同时保留 `H5BrowserActivity` 直接调用 `setPageVisible()`/`setAudioMuted()` 的规避逻辑（不触发 `MediaSession.fromWebContents`）。

### 待真机验证与后续

- 真机 GPU（非 SwiftShader）WebGL/WebGPU 帧率、兼容性与 WebGPU adapter
- 锁屏 / Doze / 长时间后台 OSR 渲染稳定性（前台服务 + WakeLock/WifiLock 已接入）
- 真机 chrome://inspect 完整人工调试体验、双指缩放手势与扬声器实际音频输出
- 与现有 Python/Git/Git 鉴权/文件管理/会话/设置完整回归（本轮已覆盖启动、会话、web_fetch 与调试浏览器，未重新跑全部历史回归脚本）
