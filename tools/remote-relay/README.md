# WMobileAgent 远程中继服务器 + 手机 Web 页面

本目录提供一个**零第三方依赖**的远程控制中继方案：

- `relay_server.py`：Python 3 标准库实现的 HTTP 长轮询中继（仅转发 JSON，不保存任何 Agent 状态）。
- `mobile.html`：移动端优先的单页 Web 应用（原生 HTML/CSS/JS，无 CDN、无外部字体/脚本），供手机浏览器查看会话、发消息、停止运行、新建会话。
- `test_remote_relay.py`：标准库 `unittest` 自动化测试。

所有 Agent 逻辑（模型、工具、文件、工作区、会话历史）都在**桌面端 WMobileAgent** 上执行，中继只负责在「手机端」和「桌面端」之间转发 JSON 消息。

> 除了本目录提供的手机浏览器 Web 控制端，WMobileAgent Android 应用也保留了全部本地功能，并在会话列表右上角新增“远程电脑”原生页面，可扫描电脑端配对二维码一键填入中继地址、访问令牌与端到端密钥后操作电脑端会话。
>
> **端到端加密（强制）**：手机与电脑之间的所有业务消息均封装为 AES-256-GCM 加密信封（HKDF-SHA256 派生上下行独立密钥、AAD 绑定设备/方向/发送方/序号、防重放、>32 KiB 自动分片）。中继服务器只原样转发加密信封，无法读取或伪造会话内容；`kid` 指纹用于核对两端密钥一致。Web 端使用浏览器 WebCrypto，需要 HTTPS 或 localhost 安全上下文。

---

## 1. 本地运行

要求：Python 3.8+（在 Python 3.9.6 上测试通过），无需 `pip install`。

```bash
cd /path/to/WMobileAgent

# 方式 A：环境变量提供访问令牌（推荐，避免令牌出现在进程列表里）
export WMOBILE_RELAY_TOKEN='请替换为足够长的随机令牌'   # 例如 openssl rand -hex 32
python3 tools/remote-relay/relay_server.py --port 8787 --bind 127.0.0.1

# 方式 B：命令行直接传令牌
python3 tools/remote-relay/relay_server.py --port 8787 --bind 0.0.0.0 --token '你的访问令牌'
```

参数说明：

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `--port` | `8787` | 监听端口；传 `0` 时由系统分配空闲端口（实际端口会打印在启动日志中，测试使用） |
| `--bind` | `0.0.0.0` | 监听地址；放在 HTTPS 反向代理后面时建议改为 `127.0.0.1` |
| `--token` | 无（必填） | 访问令牌；未传时读取环境变量 `WMOBILE_RELAY_TOKEN`，两者都没有则启动失败 |
| `--html` | 同目录 `mobile.html` | 手机页面文件路径 |

启动成功后会看到类似日志（日志输出到 stderr，不包含令牌）：

```
[2026-12-24 20:00:00] [relay] listening on http://127.0.0.1:8787 (service=wmobile-relay v1, html=/.../tools/remote-relay/mobile.html)
```

健康检查（无需令牌）：

```bash
curl http://127.0.0.1:8787/health
# {"ok":true,"service":"wmobile-relay","version":1}
```

手机与电脑在同一局域网调试时，可用 `--bind 0.0.0.0 --port 8787`，手机浏览器访问
`http://<电脑局域网 IP>:8787/`；桌面端远程控制设置里把中继地址填成同一地址（设备 ID 默认 `pc`，令牌保持一致）。
仅建议在可信局域网下这样使用，公网部署请务必走 HTTPS（见下一节）。

---

## 2. 云服务器部署（HTTPS 反向代理 + systemd）

中继本身只监听 HTTP，**不内置 TLS**。公网部署时请让 Caddy 或 Nginx 提供 HTTPS，并把中继绑定到
`127.0.0.1`，只通过防火墙开放 80/443。访问令牌通过 `Authorization` 请求头和 HTTPS 传输。

### 2.1 准备文件与令牌

```bash
# 示例目录：/opt/wmobile-relay
sudo mkdir -p /opt/wmobile-relay
sudo cp tools/remote-relay/relay_server.py tools/remote-relay/mobile.html /opt/wmobile-relay/

# 生成随机令牌并写入仅 root 可读的环境文件
openssl rand -hex 32
sudo tee /etc/wmobile-relay.env >/dev/null <<'EOF'
WMOBILE_RELAY_TOKEN=把上面生成的随机令牌粘贴到这里
EOF
sudo chmod 600 /etc/wmobile-relay.env
```

### 2.2 systemd 单元示例

`/etc/systemd/system/wmobile-relay.service`：

```ini
[Unit]
Description=WMobileAgent Remote Relay
After=network.target

[Service]
Type=simple
User=wmobile-relay
Group=wmobile-relay
WorkingDirectory=/opt/wmobile-relay
EnvironmentFile=/etc/wmobile-relay.env
ExecStart=/usr/bin/python3 /opt/wmobile-relay/relay_server.py --bind 127.0.0.1 --port 8787 --html /opt/wmobile-relay/mobile.html
Restart=on-failure
RestartSec=2
NoNewPrivileges=true
PrivateTmp=true
ProtectSystem=strict
ProtectHome=true
ReadOnlyPaths=/opt/wmobile-relay

[Install]
WantedBy=multi-user.target
```

```bash
sudo useradd --system --no-create-home --shell /usr/sbin/nologin wmobile-relay
sudo systemctl daemon-reload
sudo systemctl enable --now wmobile-relay
sudo systemctl status wmobile-relay
sudo journalctl -u wmobile-relay -f
```

服务在收到 `SIGTERM` 时会唤醒并结束长轮询线程后正常退出（退出码 0）。

### 2.3 Caddy 反向代理示例（自动 HTTPS）

`/etc/caddy/Caddyfile`：

```caddyfile
relay.example.com {
    encode zstd gzip
    reverse_proxy 127.0.0.1:8787 {
        # 长轮询单次最长约 30 秒，保持默认较长的读超时即可
        transport http {
            read_timeout 60s
            write_timeout 60s
        }
    }
}
```

```bash
sudo caddy validate --config /etc/caddy/Caddyfile
sudo systemctl reload caddy
```

### 2.4 Nginx 反向代理示例（HTTPS）

```nginx
server {
    listen 80;
    server_name relay.example.com;
    return 301 https://$host$request_uri;
}

server {
    listen 443 ssl http2;
    server_name relay.example.com;

    ssl_certificate     /etc/letsencrypt/live/relay.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/relay.example.com/privkey.pem;

    client_max_body_size 80k;   # 中继限制 JSON 请求体最大 64 KiB

    location / {
        proxy_pass http://127.0.0.1:8787;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;

        # 长轮询：关闭响应缓冲，读超时需大于 wait 上限 30 秒
        proxy_buffering off;
        proxy_request_buffering off;
        proxy_read_timeout 45s;
        proxy_send_timeout 45s;
    }
}
```

```bash
sudo nginx -t && sudo systemctl reload nginx
```

> 说明：Caddy/Nginx 的 `proxy_buffering off`（或等效流式设置）可确保长轮询响应一生成就立即送到手机；
> 即使代理做了缓冲，只要读超时大于 `wait=30` 也不会被错误断开，只是延迟会变大。

---

## 3. 手机使用方法

1. 在桌面端 WMobileAgent 中开启远程控制，填写：
   - 中继服务器地址：例如 `https://relay.example.com`（或局域网 `http://192.168.x.x:8787`）
   - 访问令牌：与中继 `--token` / `WMOBILE_RELAY_TOKEN` 相同
   - 设备 ID：默认 `pc`（需与手机端填写的一致）
   - 端到端密钥：点击“生成密钥”，再点击“显示配对二维码”展示包含中继地址/令牌/端到端密钥的配对二维码
2. 手机端任选一种方式：
   - **WMobileAgent Android 应用**：会话列表右上角点击“远程电脑”→“扫描二维码”扫描电脑端配对二维码（或手动填写根密钥/中继信息），确认加密指纹一致后连接；原有本地会话、工作区、设置等功能保持不变。
   - **手机浏览器**：打开中继地址（例如 `https://relay.example.com/`，必须 HTTPS 或 localhost），出现连接页：
   - 输入**访问令牌**、**设备 ID** 与**端到端密钥**（可显示/隐藏，页面会显示密钥指纹 `kid`），点击「连接」；
   - 401 会提示“令牌无效，请检查访问令牌”；密钥不匹配会提示电脑端指纹；
   - 中继地址、设备 ID 与令牌保存在 `localStorage`（`wmobile_relay_token`、`wmobile_relay_device`），端到端密钥只保存在本次浏览器会话 `sessionStorage`，刷新页面后需重新输入密钥。
3. 可“添加到主屏幕”作为全屏 Web App 使用（已提供 `viewport-fit=cover`、iOS safe-area 与主题色）。
4. **会话列表**
   - 顶部显示连接状态：“已连接 / 电脑离线 / 重连中”；
   - 卡片显示标题、更新时间、工作区/模型名称（电脑端可用时）以及“运行中”标记；
   - 「＋ 新建会话」会向桌面端请求 `meta.get` 获取工作区与模型，选择后发送 `session.create`，创建成功自动进入新会话；没有工作区/模型时会提示先在电脑端配置；
   - 右上角「↻」刷新、「退出」清除本机令牌与设备配置并回到连接页。
5. **聊天页**
   - 点击会话进入后自动发送 `session.subscribe` 并拉取 `session.messages` 快照；
   - 显示角色标签（用户/助手/工具/系统/摘要/提醒）、安全 Markdown 渲染（代码块、行内代码、标题、粗体、列表、引用、换行）；
   - `reasoning` 折叠在「思考过程」`<details>` 中，`toolName` / `toolCalls` 以紧凑标签显示，错误消息标红，`STREAMING` 状态显示光标/“正在思考”；
   - 底部输入区固定并适配 iOS 安全区，输入框随内容自动增高；发送成功后清空输入并滚动到底部，失败或电脑离线时保留输入并提示；
   - 当消息更新时：若你接近底部或刚发送过消息，会自动跟随滚动；若你正在向上翻阅历史，则保持当前滚动位置，并出现「↓ 回到底部」按钮；
   - 会话运行中时顶部显示“运行中”，输入框旁出现「■ 停止」按钮（发送 `chat.stop`）；
   - 电脑端离线时顶部显示横幅“电脑端离线，请确认电脑端 WMobileAgent 已开启远程控制并连接中继”，发送按钮禁用；桌面端重新上线或中继恢复后自动重连并重新同步会话列表、元数据与当前会话消息。
6. 退出/切换设备：点击顶栏「退出」，确认后清除 `localStorage` 中的令牌与设备配置。

---

## 4. 协议说明

### 4.1 通用约定

- Base URL：`http://host:port`（生产环境为 `https://...`）。
- 除 `GET /health` 与 `GET /`（含 `/mobile.html`）外，所有 `/api/*` 请求必须携带：
  ```
  Authorization: Bearer <token>
  ```
  缺失或错误统一返回 `401` JSON `{"ok":false,"error":"unauthorized"}`。
- 设备参数 `device`：query 参数，默认 `pc`，必须匹配 `[A-Za-z0-9._-]{1,64}`；否则返回 `400` JSON。
- 所有 JSON 响应都带 `Content-Type: application/json; charset=utf-8`、`Content-Length` 与 `Cache-Control: no-store`。
- 队列、序号、在线状态均在内存中，按 `device` 隔离；**重启中继会丢失队列并重置序号**（客户端会通过 `gap` / `head < lastSeq` 感知并重新同步）。

### 4.2 端点

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/health` | 无需令牌。返回 `{"ok":true,"service":"wmobile-relay","version":1}` |
| GET | `/` 或 `/mobile.html` | 无需令牌。返回 `mobile.html`（`text/html; charset=utf-8`，`Cache-Control: no-store`） |
| GET | `/api/phone/recv?device=&after=&wait=` | 手机拉取 `to_phone`（桌面端发往手机）的消息，附 `hostOnline` |
| POST | `/api/phone/send?device=` | 手机发送 JSON 对象到 `to_host`（手机发往桌面端） |
| GET | `/api/host/recv?device=&after=&wait=` | 桌面端拉取 `to_host` 消息，并刷新 host 活跃时间 |
| POST | `/api/host/send?device=` | 桌面端发送 JSON 对象到 `to_phone`，并刷新 host 活跃时间 |

### 4.3 队列、序号与 `after` / `wait`

- 每个设备两个方向各有一个 `deque(maxlen=300)`：`to_host`（POST phone/send → host/recv）与 `to_phone`（POST host/send → phone/recv）。
- 每个方向独立维护单调递增序号 `seq`（从 1 开始），`head` 是该方向已分配的最大序号；队列最多保留最近 300 条。
- `after`：
  - 默认 `0`；也可以是任意非负整数，或字符串 `latest`；
  - `after=latest`：立即返回 `messages: []`、当前 `head`，不等待（忽略 `wait`）；
  - 普通 `after`：返回所有 `seq > after` 的保留消息；若已有消息则立即返回；否则等待直到有新消息或超时；
  - `gap`：`after > head`（如中继重启后序号重置）或 `after < head` 但旧消息已被 300 条上限淘汰导致无法从 `after + 1` 连续取到时为 `true`，否则为 `false`。`after > head` 时会立即返回 `gap=true` 以便客户端尽快重新对齐。
- `wait`：默认 `20` 秒，范围 `0..30`；负数按 0 处理，大于 30 截断为 30；非数字/`nan`/`inf` 等返回 `400`。`wait=0` 表示不等待、立即返回。
- `POST` 请求体必须是 UTF-8 JSON **对象**（顶层不能是数组、字符串、数字、`null`、`NaN`/`Infinity`），最大 `64 KiB`（65536 字节）；非法 JSON 返回 `400`，超过上限返回 `413`，缺少 `Content-Length` 返回 `411`、错误方法返回 `405`。成功后返回 `{"ok":true,"seq":N}`。

### 4.4 `recv` 响应格式

`GET /api/host/recv`：

```json
{"ok":true,"messages":[{"seq":1,"payload":{"type":"ping","id":"..."}}],"head":1,"gap":false}
```

`GET /api/phone/recv`（多一个 `hostOnline` 布尔字段）：

```json
{"ok":true,"messages":[],"head":1,"gap":false,"hostOnline":true}
```

`hostOnline` 判定：记录每个设备最后一次 host 请求的时间（`host/recv` 请求开始与结束、`host/send` 均会刷新），45 秒内有 host 请求即为 `true`。桌面端以 `wait=20` 长轮询，因此手机以 `wait=15` 轮询时能稳定看到在线状态。

### 4.5 上层 JSON 信封（中继原样转发）

中继不解析 `payload`，手机页面与当前桌面端实现约定的命令/事件/响应信封如下：

- 手机 → 桌面命令，统一带唯一 `id`：
  - `{"type":"sessions.list"}` → 响应 `{sessions, activeSessionIds}`
  - `{"type":"meta.get"}` → 响应 `{workspaces, models, defaultModelId}`
  - `{"type":"session.subscribe","sessionId":"..."}` / `{"type":"session.unsubscribe","sessionId":"..."}`
  - `{"type":"session.messages","sessionId":"..."}` → 响应 `{sessionId, messages, active}`
  - `{"type":"session.create","workspaceId":"...","modelId":"...","title":"..."}` → 响应 `{session}`
  - `{"type":"chat.send","sessionId":"...","text":"..."}`
  - `{"type":"chat.stop","sessionId":"..."}`
- 桌面端响应：`{"type":"response","id":"...","ok":true,"data":{...}}` 或 `{"type":"response","id":"...","ok":false,"error":"..."}`
- 桌面端事件（经 `host/send` 推送到手机）：
  - `{"type":"event","event":"sessions","data":{"sessions":[...],"activeSessionIds":[...]}}`
  - `{"type":"event","event":"session.messages","sessionId":"...","data":{"sessionId":"...","messages":[...],"active":true}}`
  - `{"type":"event","event":"host","data":{"deviceName":"...","version":"..."}}`

手机页面的长轮询循环：首次 `GET /api/phone/recv?device=...&after=latest&wait=0` 取 `head`，之后持续以 `after=<已处理到的 head>&wait=15` 轮询；单次请求超时 25~27 秒；失败后按 1~3 秒退避重连。遇到 `gap=true`、`head < 上一次处理的 seq`、`hostOnline` 由离线变在线或收到 `host` 事件时，会重新请求 `sessions.list`、`meta.get`（以及当前会话的 `session.subscribe` + `session.messages`）。`request(payload, timeoutMs=15000)` 为每个请求生成唯一 `id`，通过 POST `/api/phone/send` 入队并等待 `pending` Map 中对应的 `response`；超时或连接断开时 reject，输入内容保留。

### 4.6 端到端加密信封（强制）

中继转发 `/api/*/send` 的 payload 必须是加密信封（中继不解析内容）：

```json
{"e2e":1,"alg":"A256GCM","kid":"16位hex","device":"pc","dir":"up|down","from":"host|phone:<32位hex>","seq":1,"msgId":"32位hex","part":0,"parts":1,"nonce":"base64url(12字节)","ct":"base64url(密文+16字节GCM Tag)"}
```

- 根密钥：32 字节随机数，Base64URL（无 padding，43 字符），由电脑端生成，Android 端可通过扫描电脑端“配对二维码”自动填入。
- KDF：HKDF-SHA256，`salt="wmobile-e2e-v1"`，`ikm=根密钥`；`K_up=HKDF(info="wmobile-e2e-v1 up", 32)`（手机→电脑）、`K_down=HKDF(info="wmobile-e2e-v1 down", 32)`（电脑→手机）、`kid=hex(HKDF(info="wmobile-e2e-v1 key-id", 8))`。
- AAD 为 UTF-8 文本，按顺序以 `\n` 连接：`wmobile-e2e-v1`、`alg=A256GCM`、`kid=...`、`device=...`、`dir=...`、`from=...`、`seq=...`、`msgId=...`、`part=...`、`parts=...`、`nonce=...`，末尾无换行。
- AES-256-GCM，随机 12 字节 nonce，128-bit tag；明文是原业务 JSON 载荷的 UTF-8 字节；超过 32768 字节按字节分片，同一消息共享 `msgId`，每片独立 nonce/seq/加密，接收端重组上限 512 KiB、超时 30 秒。
- 防重放：发送端单调递增持久化 `seq`；接收端仅接受 `seq > lastSeq` 的消息，且在 AEAD 认证通过后才更新（电脑端在执行手机命令前先持久化接收序号）。
- 错误控制帧（不加密，仅含错误类型与电脑端指纹，不含业务内容）：`{"e2e":1,"error":"kid_mismatch","kid":"..."}`、`{"e2e":1,"error":"e2e_required","kid":"..."}`；客户端收到后提示端到端密钥不匹配或要求升级加密客户端。
- 配对二维码内容：`wmobile-pair://connect?url=<urlencoded>&device=<deviceId>&token=<urlencoded>&key=<Base64URL密钥>`，包含中继地址、设备 ID、访问令牌与端到端密钥；也可直接扫描仅包含根密钥的二维码/文本。
- 中继只可以看到设备 ID、方向、`kid`、序号、分片与密文长度等元数据，看不到会话标题、消息内容、工具结果或请求类型（请求类型也在密文内）。

---

## 5. 安全注意事项

- **必须使用 HTTPS**：中继 Token 通过 `Authorization: Bearer` 请求头发送，明文 HTTP 会被中间人窃取；业务消息虽有端到端加密，但 HTTPS 仍用于保护令牌与元数据。生产环境请用 Caddy/Nginx 终止 TLS，并让中继只监听 `127.0.0.1`。Web 控制端使用 WebCrypto 进行端到端加密，强制要求 HTTPS 或 localhost 安全上下文。
- **令牌强度与保管**：使用足够长的随机令牌（如 `openssl rand -hex 32`）；不要把令牌写进 URL、截图或提交到仓库；优先通过 `EnvironmentFile`（权限 600）传递，而不是 `--token`（命令行参数可能出现在 `ps` 输出中）。泄露后立即更换令牌并重启中继与桌面端配置。端到端密钥同样应使用随机 256 位密钥，丢失或怀疑泄露时在电脑端“重新生成密钥”并重新配对全部手机。
- **中继仅转发密文**：中继不接触本机文件、模型 API Key 或工具执行，也无法解密或伪造业务消息（AEAD 认证失败/重放/密钥不匹配会被客户端拒绝）。但拿到中继 Token 的攻击者仍可拒绝服务、丢弃/延迟消息或创建大量连接，请保护令牌并在反向代理层限流。
- **页面 XSS 防护**：`mobile.html` 不使用任何 CDN/外部脚本，所有消息文本先做 HTML 转义再做白名单 Markdown 替换；不使用未转义 `innerHTML`；页面响应带 CSP（仅允许内联样式/脚本与同源 `connect-src`）。端到端密钥只保存在 `sessionStorage`，中继令牌保存在 `localStorage`，**在公共/他人手机上使用后请点击“退出”清除配置**。
- **内存队列与单实例**：队列只保存在进程内存（每设备每方向最近 300 条），重启即丢失；当前实现是单进程内存状态，不要直接横向扩容多实例（否则同一设备的请求会落到不同实例）。中继重启后手机与桌面端会检测到序号重置并重新同步。
- **资源与滥用**：拥有令牌的客户端可以创建大量 device 或消息；请勿公开令牌。服务器已限制请求体 64 KiB、`wait` 最大 30 秒，并为连接设置 40 秒 socket 读取超时；仍建议在反向代理层加访问频率限制与请求大小限制。
- **防火墙**：只开放 80/443（以及必要的 SSH），不要将 `8787` 明文端口暴露到公网；局域网调试结束后关闭 `0.0.0.0` 绑定或收紧防火墙。
- **日志**：中继日志只记录客户端地址、请求行/状态与错误，不打印令牌与消息内容；反向代理日志请避免记录敏感请求头。

---

## 6. 自动化测试

测试使用标准库 `unittest`，每个测试在临时空闲端口（`--port 0`）启动独立 `relay_server.py` 子进程，所有网络/进程/线程等待均带硬超时（≤10 秒），结束时向子进程发送 `SIGTERM` 并等待退出（超时则 `kill`），不会遗留后台进程。

```bash
python3 -m unittest -v tools/remote-relay/test_remote_relay.py
```

覆盖范围：

- `/health`、`/` 与 `/mobile.html` 返回 UI 且无需令牌；缺失/错误/畸形 `Authorization` 在全部 `/api/*` 上返回 401；
- host/phone 长轮询互相即时唤醒、`after=latest` 取 head、`after` 游标不重复、`wait=0` 快速返回、`wait` 超时与截断；
- 每方向独立递增 `seq`、上限 300 条与 `gap` 语义（溢出丢旧消息、`after > head` 重置场景）；
- `device` 隔离、`hostOnline` 在 host recv/send 后为 true（新设备为 false）；
- 非法 `device`、非法 query（`after`/`wait`）、非法 JSON 对象、非法 Content-Length 等返回 400/411/413 且不破坏队列；
- 手机客户端长轮询中断开连接不会导致服务器异常；`WMOBILE_RELAY_TOKEN` 环境变量、`--html` 自定义页面、缺少令牌启动失败以及 `SIGTERM` 正常退出（退出码 0）。
