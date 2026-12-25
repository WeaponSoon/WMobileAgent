# WMobileAgent 模型中转（端到端加密）

`tools/model-relay/` 让 Android 端的 WMobileAgent 通过公网中继访问运行在 Mac 上的本地 OpenAI 兼容模型（例如 oMLX），同时保证中继服务器只能看到密文和少量元数据，无法看到 Prompt、模型回复、工具调用内容或本地模型 API Key。

## 架构

```text
Android WMobileAgent（模型供应商启用“端到端加密中转”）
  │  HTTPS + 中继客户端令牌
  │  内层 AES-256-GCM 密文帧（包含标准 OpenAI 请求）
  ▼
Caddy HTTPS（公网端口，例如 18789）
  ▼
model_relay_server.py（仅本机回环端口，例如 18088）
  - 校验角色令牌（client / host 分离）
  - 只做不透明密文长轮询转发，不解密、不落盘、不记录消息体
  ▼
Mac model_host.js（主动外连中继，不需要 Mac 公网端口）
  - 解密请求 → 标准 OpenAI 请求（注入本地模型 API Key）
  - 读取本地模型 SSE 流 → 分块加密回传
  ▼
本地模型（如 http://127.0.0.1:8000/v1）
```

## 组件

| 文件 | 说明 |
| --- | --- |
| `model_relay_server.py` | Python 标准库中继服务器，支持 client/host 双令牌和密文长轮询队列 |
| `model_host.js` | Node.js Mac 宿主守护进程（仅使用内置模块，无 npm 依赖） |
| `run-model-host.sh` | macOS LaunchAgent 包装脚本：启动并看护 oMLX，再运行模型宿主 |
| `local_openai_proxy.py` | 单文件 Python 本地 OpenAI 兼容代理，供任意 harness 通过标准 OpenAI 协议接入端到端模型中转 |
| `test_model_relay.py` | 中继服务器标准库单元测试 |
| `test_model_host.js` | 加密、宿主、流式 SSE、取消、错误密钥的端到端测试 |
| `test_local_openai_proxy.py` | 本地代理单测与接入真实中继/宿主/模拟模型的端到端测试 |

## 端到端加密协议（`wmobile-model-e2e-v1`）

- 根密钥：32 字节随机密钥，Base64URL 编码（可带 `wmobile-model-e2e-v1:` 前缀），只在 Mac 宿主和手机端配置中出现
- HKDF-SHA256（salt 与 info 均带 `wmobile-model-e2e-v1` 域分离）派生：
  - `K_c2h`：手机 → Mac 请求方向
  - `K_h2c`：Mac → 手机响应方向
  - `kid`：8 字节 key-id 的 16 位十六进制指纹
- 每帧使用 AES-256-GCM（128-bit tag），12 字节随机 nonce，AAD 绑定版本、算法、`kid`、设备 ID、方向、请求 ID、序号与 nonce
- 外层密文帧：
  ```json
  {"v":1,"kid":"<16位hex>","rid":"<请求ID>","seq":1,"nonce":"<base64url>","data":"<base64url(ciphertext||tag)>"}
  ```
- 明文帧首字节区分类型：`1` 控制 JSON、`2` 请求体分片、`3` 响应体分片
- 请求流程：控制 `request`（method/path）→ 请求体分片（每片最大 24 KiB）→ 控制 `end`；取消发送控制 `cancel`
- 响应流程：控制 `response`（status/content-type）→ 响应体分片（按约 16 KiB 或 40 ms 批量）→ 控制 `end` 或 `error`
- 中继可见的元数据仅包括：令牌、设备 ID、外层序号、请求 ID、密文长度与时序、是否在线；中继不持有根密钥
- 密钥不匹配时宿主只返回最小化无密文控制帧 `{"v":1,"control":"key_mismatch","kid":"<宿主指纹>","rid":"..."}`，用于客户端提示重新配对
- 加密模式不支持明文降级；tamper、重放、乱序或错误方向均会认证失败并报错

## 中继服务器部署

### 1. 环境变量

创建 `/etc/wmobile-model-relay.env`（权限 600，仅 root）：

```bash
WMODEL_CLIENT_TOKEN=<手机端使用的中继客户端令牌>
WMODEL_HOST_TOKEN=<Mac 宿主使用的中继宿主令牌>
```

两个令牌必须不同，建议各使用 32 字节随机值（`openssl rand -hex 32`）。

### 2. systemd 服务（示例）

`/etc/systemd/system/wmobile-model-relay.service`：

```ini
[Unit]
Description=WMobileAgent Model Relay
After=network.target

[Service]
Type=simple
User=wmobile-model-relay
Group=wmobile-model-relay
WorkingDirectory=/opt/wmobile-model-relay
EnvironmentFile=/etc/wmobile-model-relay.env
ExecStart=/usr/bin/python3 /opt/wmobile-model-relay/model_relay_server.py --bind 127.0.0.1 --port 18088
Restart=on-failure
RestartSec=2
NoNewPrivileges=true
PrivateTmp=true
ProtectSystem=strict
ProtectHome=true
ReadOnlyPaths=/opt/wmobile-model-relay

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now wmobile-model-relay
curl http://127.0.0.1:18088/health
# {"ok":true,"service":"wmobile-model-relay","version":1}
```

### 3. Caddy HTTPS 反向代理

Caddyfile 示例（与其他站点共用 80 端口做 ACME HTTP-01；TLS 端口按实际放行端口修改）：

```text
https://relay.example.com:18789 {
    reverse_proxy 127.0.0.1:18088 {
        flush_interval -1
        transport http {
            read_timeout 60s
            write_timeout 60s
        }
    }
}
```

> 长轮询默认 `wait=20s`，反向代理读取超时需大于 20 秒。

### API 摘要

除 `/health` 外均需 `Authorization: Bearer <token>`：

- client 角色（`client_token`）
  - `POST /api/client/send?device=pc`：提交一个密文 JSON 对象（≤64 KiB）
  - `GET /api/client/recv?device=pc&after=<seq|latest>&wait=<0..25>`：取回宿主回传帧，响应含 `hostOnline`
- host 角色（`host_token`）
  - `GET /api/host/recv?device=pc&after=<seq|latest>&wait=<0..25>`：取回手机请求帧
  - `POST /api/host/send?device=pc`：回传密文响应帧
- 队列仅保存在内存：每方向最多 512 条，消息 TTL 300 秒；队列溢出/过期时返回 `gap:true`，客户端应使当前请求失败并重置游标

## Mac 宿主配置

配置文件默认路径 `~/.config/wmobile-model-host/config.json`（权限 600）：

```json
{
  "relay_url": "https://relay.example.com:18789",
  "device_id": "pc",
  "host_token": "<中继宿主令牌>",
  "client_token": "<中继客户端令牌（仅用于 --print-pairing 生成配对信息）>",
  "e2e_key": "<32 字节根密钥 Base64URL>",
  "upstream_base_url": "http://127.0.0.1:8000/v1",
  "upstream_api_key": "<本地模型 API Key>",
  "max_request_bytes": 8388608,
  "upstream_idle_timeout_ms": 600000
}
```

- 本地模型 API Key 只保留在 Mac，宿主调用本地模型时注入，不会发送给中继或手机
- 宿主启动：
  ```bash
  node tools/model-relay/model_host.js --config ~/.config/wmobile-model-host/config.json
  ```
- 查看配对信息（`wmobile-model://connect?...` 格式）：
  ```bash
  node tools/model-relay/model_host.js --config ~/.config/wmobile-model-host/config.json --print-pairing
  ```
  配对 URI 含中继地址、设备 ID、客户端令牌和端到端根密钥，请像密码一样保管
- 宿主只允许解密后的请求访问 `GET /models` 和 `POST /chat/completions`，并强制使用本机配置的模型 API Key

### 开机自启（macOS LaunchAgent）

使用 `tools/model-relay/run-model-host.sh` 作为包装脚本的 LaunchAgent 示例（`~/Library/LaunchAgents/com.wmobile.model-host.plist`，将路径替换为实际用户目录）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>Label</key>
    <string>com.wmobile.model-host</string>
    <key>ProgramArguments</key>
    <array>
        <string>/bin/sh</string>
        <string>/Users/yourname/WMobileAgent/tools/model-relay/run-model-host.sh</string>
    </array>
    <key>EnvironmentVariables</key>
    <dict>
        <key>HOME</key>
        <string>/Users/yourname</string>
        <key>PATH</key>
        <string>/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin</string>
    </dict>
    <key>RunAtLoad</key>
    <true/>
    <key>KeepAlive</key>
    <true/>
    <key>StandardOutPath</key>
    <string>/Users/yourname/Library/Logs/wmobile-model-host.log</string>
    <key>StandardErrorPath</key>
    <string>/Users/yourname/Library/Logs/wmobile-model-host.log</string>
</dict>
</plist>
```

`run-model-host.sh` 会先执行 `~/.omlx/start-server.sh` 拉起 oMLX（若已在运行则直接复用），每 30 秒检查一次 `omlx-server` 进程，丢失时自动重启；同时保持 `model_host.js` 运行。

## 本机任意 harness 接入（`local_openai_proxy.py`）

除了 Android WMobileAgent 外，任意支持标准 OpenAI 协议的 harness（OpenAI SDK、Cline、Roo、OpenCode 等）都可通过一个独立 Python 脚本接入同一链路。该脚本在运行 harness 的机器上启动本地回环 HTTP 服务，把 harness 发来的标准 OpenAI 请求加密后经中继转发给 Mac 模型宿主，再把解密后的 JSON / SSE 流式返回给 harness。

### 首次启动（引导式）

```bash
python3 tools/model-relay/local_openai_proxy.py
```

首次启动或配置文件不存在/不完整时会依次提示输入：

1. 中继服务器地址（例如 `https://43.139.27.70:18789`）
2. 中继客户端令牌（输入不回显）
3. 端到端密钥（32 字节 Base64URL，输入不回显）

随后脚本自动生成并保存本地 harness API Key，写入 `~/.config/wmobile-model-local-proxy/config.json`（目录 700、文件 600），启动本地服务并输出：

```text
模型提供商地址 (Base URL): http://127.0.0.1:18090/v1
模型列表地址 (Models URL): http://127.0.0.1:18090/v1/models
API Key: sk-wmobile-local-xxxxxxxx...
```

把这三项填入 harness 即可。后续再次启动直接复用已保存配置，不再询问；需要重新引导可删除配置文件或使用：

```bash
python3 tools/model-relay/local_openai_proxy.py --reset
```

常用参数：

| 参数 | 说明 |
| --- | --- |
| `--config <path>` | 指定配置文件路径（默认 `~/.config/wmobile-model-local-proxy/config.json`） |
| `--port <port>` | 覆盖本地监听端口（默认 `18090`） |
| `--host <host>` | 覆盖本地监听地址（默认 `127.0.0.1`，建议保持回环） |
| `--device-id <id>` | 覆盖中继设备 ID（默认 `pc`） |
| `--reset` | 忽略并删除已保存配置，重新进行引导输入 |

### 支持接口与行为

- `GET /v1/models`：经端到端加密向 Mac 宿主获取真实模型列表
- `POST /v1/chat/completions`：兼容流式 SSE 与非流式；`messages`、`tools`、`reasoning` 等请求体原样透传
- 本地 API Key 只用于校验 harness 请求，不会发给中继或 Mac；中继客户端令牌和端到端密钥只保存在本地代理配置文件中
- harness 断开/取消时，本地代理会发送加密 `cancel` 控制帧通知 Mac 中止生成
- 默认只监听 `127.0.0.1`；请求/响应内容与密钥均不写入日志
- 单文件 Python 3 脚本，默认只依赖标准库（内置纯 Python AES-256-GCM）；若本机已安装 `cryptography` 会自动用其加速

## Android 端配置

在 WMobileAgent 的“模型供应商”编辑页：

1. 协议选择 OpenAI 兼容
2. 打开“端到端加密中转”
3. 中继地址（Base URL）填写 `https://<中继域名或IP>:<端口>`（如 `https://43.139.27.70:18789`）
4. API Key 填写中继客户端令牌（不是本地模型 API Key）
5. 填写/扫描配对信息中的端到端密钥与设备 ID（默认 `pc`），核对两端密钥指纹
6. 确保 Mac 端 LaunchAgent/模型宿主在线后保存并拉取模型列表

本地模型的真实 API Key 只需配置在 Mac 宿主的 `config.json` 中。

## 测试

所有测试均设置了硬超时并清理临时进程：

```bash
python3 -m unittest -v tools/model-relay/test_model_relay.py
python3 -m unittest -v tools/model-relay/test_local_openai_proxy.py
/opt/homebrew/bin/node --test tools/model-relay/test_model_host.js
```

## 安全说明

- 公网入口必须使用 HTTPS（外层 TLS），中继令牌通过请求头传递
- 内层端到端加密独立于 HTTPS：即使中继服务器被攻破，也看不到业务内容
- 中继令牌和端到端密钥是独立凭据，可分别轮换；泄露任一端到端密钥后应立即重新生成并更新两端
- 中继不记录业务消息体，但会看到设备 ID、请求 ID、密文大小/时序等元数据
- 中继仅监听回环地址，由 Caddy 终止 TLS；不额外开放管理端口
