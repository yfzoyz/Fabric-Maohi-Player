## Maohi Mod（通用版）

通过 JNA 加载 `.so` 动态库运行打洞服务（不使用二进制文件），带虚拟玩家（假人）、节点 TG 推送与上传汇聚。

配置在构建时由手动触发弹窗输入 / `CONFIG` Secret 生成 `maohi.properties` **打进 jar**，运行时从 jar 内读取。优先级：手动输入 > `CONFIG` Secret > 默认值。因此构建出的 `Maohi.jar` 含你的密钥，**不要公开分享**；本仓库构建只出 Artifact（保留 1 天）、不发 Release。

### 要求

- Minecraft：Fabric 1.21.x（以 1.21.1 构建，1.21.11 实测可运行）
- Java：**Java 21**
- Fabric Loader：0.16.2 及以上
- Fabric API：0.104.0 及以上（Artifact 里附带 `fabric-api.jar`）
- 服务器能出站下载 `.so` 并能执行 `.so`（目录不是 noexec）

### 功能

#### 打洞服务

- **Argo**：内网穿透（固定隧道 / 临时隧道，协议可选 http2 / quic）
- **CF Worker 桥**：入站不通且 Argo 出站（7844）被挡时，经 Cloudflare Worker + Durable Object 反向穿透（见文末）
- **直连 vless-ws**：只有一个 TCP 分配端口时占用该端口直连
- **Hysteria2**：UDP 加速
- **TUIC**：UDP 加速
- **Socks5**：通用代理
- **哪吒探针**：服务器监控（支持 v0 / v1）

只下载真正用到的 `.so`（没配哪吒不下 agent，没配 Argo 不下 cloudflared），多个文件并行下载，失败自动重试，并校验 ELF 完整性。

#### 虚拟玩家

服务器启动后在出生点附近逐个生成 5 个虚拟玩家（约每 2 秒一个），死亡后自动复活，随机命名与随机动作；跑离出生点太远会自动拉回，避免加载新区块拖慢服务器。

#### 内存运行与文件清理

服务启动后只保留内存运行，磁盘上不留生成文件：

1. `.so` 文件加载进内存后立即删除
2. 生成的配置文件、证书、`boot.log` 等在服务确认读完后删除（约启动后 5 秒）
3. 节点列表 `list.txt` 生成后立即删除，内容通过 TG / 上传接口发出
4. 上次崩溃残留的生成文件，下次启动时先清掉
5. 服务器启动成功 30 秒后，删除 `logs/` 下所有日志文件（只保留空的 logs 目录）

`Maohi.jar` 本体保留，服务器重启后会自动重新下载 `.so`、启动服务、清理文件。

启动成功后控制台会出现：

```text
[Maohi] 生成文件已清理，只保留内存运行
[Maohi] 所有日志已删除
```

### 构建与安装

1. **Fork 本仓库**
2. 打开 **Actions**，手动触发「构建 jar」工作流，在弹窗里填配置（全部配置键都有输入项，参数说明见下表）
3. 也可以先在自己仓库的 **Settings → Secrets and variables → Actions** 里添加名为 `CONFIG` 的 Secret（JSON 格式见下），弹窗留空的项会用 Secret 的值；优先级：手动输入 > `CONFIG` Secret > 默认值
4. 构建完成后在 run 页面下载 Artifact，里面有 `Maohi.jar` 和 `fabric-api.jar`
5. **下载后尽快删除该 artifact / run**：公开仓的 Artifact 在保留窗口期内（本工作流设为 1 天），登录 GitHub 的用户都可以下载，等于公开你的配置
6. 把 `Maohi.jar` 和 `fabric-api.jar` 一起上传到服务器 `mods/` 文件夹，启动即可

> ⚠️ **公开仓弹窗输入对所有人可见**：在公开仓库的 Actions 弹窗里填的任何值（包括哪吒密钥、Argo token、TG Bot Token），任何人打开这次 run 都能看到，日志打码也防不住。敏感项建议走 `CONFIG` Secret、弹窗留空；或者在自己的私有 Fork 里构建。

`CONFIG` Secret 的 JSON 格式（弹窗输入的键与此相同）：

```json
{"UUID":"","NZ_SERVER":"","NZ_KEY":"","NZ_PORT":"","ARGO_DOMAIN":"","ARGO_AUTH":"","ARGO_PORT":"9010","ARGO_PROTOCOL":"http2","BRIDGE_URL":"","BRIDGE_KEY":"","HY2_PORT":"","TUIC_PORT":"","S5_PORT":"","VLESS_PORT":"","SERVER_IP":"","CFIP":"","CFPORT":"443","NAME":"","CHAT_ID":"","BOT_TOKEN":"","UPLOAD_URL":""}
```

`ARGO_PORT` / `CFPORT` 留空时默认 `9010` / `443`；`ARGO_PORT` 填 `0` 表示不用 Argo。

### 配置参数（弹窗输入 / `CONFIG` 的键）

| 参数 | 说明 |
| --- | --- |
| `UUID` | 节点 UUID，留空自动生成（重启会变，想固定节点请填写） |
| `NZ_SERVER` | 哪吒面板地址，如 `nezha.example.com:443`（v1 需写端口，v0 不写端口） |
| `NZ_KEY` | 哪吒 agent 密钥，从面板后台安装命令里获取 |
| `NZ_PORT` | 哪吒 v0 agent 端口（v1 留空即可，填了则按 v0 处理） |
| `ARGO_DOMAIN` | Argo 固定隧道域名（与 `ARGO_AUTH` 都留空走临时隧道） |
| `ARGO_AUTH` | Argo 固定隧道 token |
| `ARGO_PORT` | Argo 本地监听端口，默认 `9010`；填 `0` 表示不用 Argo |
| `ARGO_PROTOCOL` | Argo 隧道协议 `http2`/`quic`/`auto`，默认 http2；http2 走 TCP 7844、quic 走 UDP 7844，出站只挡 TCP 时填 quic |
| `BRIDGE_URL` | CF Worker 桥地址 `wss://<worker域名>/agent`；入站不通且 Argo 出站被挡时用，配了就不用 cloudflared，`ARGO_PORT` 为本地 sing-box 入站端口。建议绑自有域名，`workers.dev` 在部分网络不可达 |
| `BRIDGE_KEY` | Worker 桥密钥，与 Worker 的 `BRIDGE_KEY` Secret 一致 |
| `HY2_PORT` | Hysteria2 端口，不用留空 |
| `TUIC_PORT` | TUIC 端口，不用留空 |
| `S5_PORT` | Socks5 端口，不用留空 |
| `VLESS_PORT` | 直连 vless-ws 端口（无 TLS；只有一个 TCP 分配端口且 Argo 隧道出站被挡时用，MC 需在 server.properties 挪到内部端口） |
| `SERVER_IP` | 节点链接里的服务器 IP，留空自动探测；探测出口 IP 与入站 IP 不一致时填入站 IP |
| `CFIP` | 优选 IP 或域名，留空用默认 |
| `CFPORT` | 优选端口，默认 `443` |
| `NAME` | 节点名称（留空则节点名只有国家和 ISP） |
| `CHAT_ID` | Telegram Chat ID，不用留空 |
| `BOT_TOKEN` | Telegram Bot Token，不用留空 |
| `UPLOAD_URL` | 节点上传汇聚接口，不用留空 |

.so 下载源已写死在代码里：[oyz8/nz 的 so-files-latest Release](https://github.com/oyz8/nz/releases/tag/so-files-latest)，按架构下载对应资产，文件名映射：

| 文件名 | 用途 | 何时下载 |
| --- | --- | --- |
| `sbx-{arch}.so` | sing-box | 配了任意节点端口（Argo/HY2/TUIC/Socks5） |
| `bot-{arch}.so` | cloudflared | 配了 Argo |
| `v1-{arch}.so` | 哪吒 v1 agent | 配了哪吒且 `NZ_PORT` 为空 |
| `agent-{arch}.so` | 哪吒 v0 agent | 配了哪吒且 `NZ_PORT` 非空 |

### Pterodactyl 面板：Forge 蛋换 Fabric 核心

如果服务器是 Pterodactyl 的 Forge 蛋、不能直接选 Fabric，可以利用其启动命令的兜底逻辑（找不到 `unix_args.txt` 时执行 `-jar server.jar`）把核心换成 Fabric：

1. **停服**
2. Startup 页 **Docker Image（Docker 镜像）选 Java 21**
3. 删除根目录的 `unix_args.txt`，以及 `libraries/net/minecraftforge/`、`libraries/net/neoforged/` 下的 `unix_args.txt`（不删会优先启动 Forge，轮不到 `server.jar`）
4. 上传 Fabric 服务端启动 jar，改名为 **`server.jar`** 覆盖原来的
5. `mods/` 放 `Maohi.jar` + `fabric-api.jar`
6. `eula.txt` 改为 `eula=true`
7. 启动即可（配置已在 jar 里，不用在服务器上再填）

⚠️ **不要点 Reinstall（重新安装）**，那会按 Forge 蛋重装，把核心换回去。

### 安全提醒

- 含配置的 `Maohi.jar` 不要公开分享、不要发到公开 Release；节点链接通过 TG / 上传接口发出，同样注意保密
- 公开仓构建的 Artifact 在保留窗口期内登录用户可下载，下载后尽快删除 artifact / run；更稳妥的做法是在自己的私有 Fork 里构建
- 公开仓弹窗输入对所有人可见，敏感项建议走 `CONFIG` Secret、弹窗留空；配置不要写进代码或 README

### 常见问题

- **日志里出现 `bad path: /`**：有人或探测通过 Argo 域名访问了根路径，被 vless 入站拒绝，节点不受影响
- **启动时出现一次 `Can't keep up!`**：几个 native 服务同时启动抢 CPU，一次性的，不用管
- **假人 IP 显示空白**：服务器 `server.properties` 里 `log-ips=false` 的效果，不是假人问题
- **`logs/latest.log` 过段时间又出现了**：MC 日志按日期/大小滚动时会重新建文件，属正常现象
- **Argo 隧道连不上（`StartCloudflared exited with code: -4`）**：出站 7844 被挡。先试 `ARGO_PROTOCOL=quic`（UDP 7844）；TCP/UDP 都挡就改用文末的 CF Worker 桥
- **桥节点延迟 -1**：多半是 `workers.dev` 域名在客户端网络不可达，给 Worker 绑自有域名，`BRIDGE_URL` 和节点 SNI/Host 都用自有域名

### 鸣谢

- [eooce](https://github.com/eooce)
- [decadefaiz](https://github.com/decadefaiz)

## CF Worker 桥（入站不通 + Argo 出站被挡时）

有些免费游戏机入站端口不转发、出站又挡 7844（TCP+UDP），Argo 隧道和直连都用不了，但 443 出站是通的。Worker 桥就是走 443 反向穿透：

```text
客户端 vless-ws+TLS ──▶ CF Worker 域名 ──▶ Durable Object ──▶ Maohi 出站 WSS 长连 ──▶ 本地 sing-box 入站 (ARGO_PORT)
```

`bridge/worker.js` 是 Worker + Durable Object 的 WebSocket 桥：Maohi 启动后出站 WSS 长连到 Worker 的 `/agent`（带 `BRIDGE_KEY` 鉴权，断线自动重连），客户端连 Worker 域名的 `/vless-argo`，流量经桥多路复用转发到本地 sing-box。帧合并发送，实测 YouTube 4K 约 23 Mbps。

### 部署 Worker

1. Cloudflare 后台新建 Worker，把 `bridge/worker.js` 内容粘进去部署（或用 API / wrangler）
2. 给 Worker 绑定 Durable Object：变量名 `BRIDGE`，类名 `Bridge`，存储类型选 SQLite
3. 给 Worker 设置 Secret：`BRIDGE_KEY` = 一串随机密钥（自己生成，如 `openssl rand -hex 24`）
4. **给 Worker 绑自有域名**（Workers → 你的 Worker → Settings → Domains & Routes → Add Custom Domain）：`workers.dev` 在部分网络不可达，节点会延迟 -1；绑好后可关掉 workers.dev 子域名

### Maohi 变量（桥模式示例）

| 变量 | 填什么 |
| --- | --- |
| `UUID` | 节点 UUID |
| `NZ_SERVER` / `NZ_KEY` | 哪吒面板地址 / 密钥（不用哪吒留空） |
| `ARGO_PORT` | `9527`（本地 sing-box 入站端口，桥转发到这里） |
| `BRIDGE_URL` | `wss://<worker自有域名>/agent` |
| `BRIDGE_KEY` | 与 Worker 的 `BRIDGE_KEY` Secret 一致 |
| `CFIP` / `CFPORT` | 优选 IP/域名和端口，留空默认 `ip.sb` / `443` |
| `NAME` | 节点名称 |
| `CHAT_ID` / `BOT_TOKEN` | TG 推送（不用留空） |
| 其余 | `ARGO_DOMAIN`、`ARGO_AUTH`、`HY2_PORT`、`TUIC_PORT`、`S5_PORT`、`VLESS_PORT`、`SERVER_IP`、`NZ_PORT`、`UPLOAD_URL` 全部留空 |

配了 `BRIDGE_URL` 就不会下载/启动 cloudflared。节点链接走 TG 推送，形如 `vless://<UUID>@<CFIP>:443?...&sni=<worker域名>&type=ws&host=<worker域名>&path=%2Fvless-argo%3Fed%3D2560#...`。
