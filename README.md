# stunroute — STUN 端点自动路由（v1.0.0 · honk 方案）

把 DNS TXT 里发布的 STUN 映射端点（公网 ip:port）自动落到本机，
让任何 TCP/UDP 服务都能像固定地址一样访问，不再依赖 307 跳转。

## 它解决什么

lucky 之类的 STUN 打洞给出的公网端口是随机且会变的：

- HTTP 业务可以让服务端 307 到新端口，客户端无感；
- SSH / SMB / RDP / 游戏 / 数据库这类没有跳转机制，端口一变就得手改。

stunroute 的做法：

```
lucky 打洞成功
   └─(DDNS/API)→ _stun.example.com  TXT  "v=1 ssh=1.2.3.4:2222"
                        │
        stunroute 每 60s 查一次 TXT
                        │
        ① honk DNS 模块（dns.use_host）: ssh.example.com → 127.0.0.10
        ② iptables nat: 127.0.0.10:22 → 1.2.3.4:2222  (DNAT + MASQUERADE)
                        │
应用访问 ssh.example.com:22 → 直连最新公网端点（不经过任何中继，速度=直连）
```

- 客户端地址**完全不变**（域名 + 原端口），换端口时新连接立刻走新端点；
- 没有常驻转发进程，规则变化只是替换一条 iptables 规则，几乎零开销；
- 走的是本机 socket 直连，不经过中转服务器，也不占它的带宽。

## v1.0.0 大版本变化（NetProxy → honk）

旧版（0.2.x）通过 NetProxy / sing-box 的 `netproxyctl config apply singbox/dns`
注入 A 记录。NetProxy 已停用、内核换成 honk（honk4magisk）后该命令不存在，
DNS 别名静默失效。v1.0.0 整体切换到 honk：

- DNS 别名改为写入 honk 的 hosts 规则文件（默认 `/data/adb/stunroute/honk-hosts.txt`），
  并在 `/data/adb/honk/config.dae` 的 `dns { }` 块里自动挂上
  `use_host: '/data/adb/stunroute/honk-hosts.txt'`，随后向 honk-core 发 `SIGHUP`
  热重载（不断网、不重启代理）。
- 完全移除 `netproxyctl` 依赖与 `lan_dns` 内网 DNS 组功能；
  `services.conf` 新增 `#honk_config=`、`#honk_hosts=` 两个键，
  旧的 `#netproxyctl=` / `#lan_dns*=` 读到会忽略。
- iptables DNAT / MASQUERADE、TXT 轮询、看门狗、Web 管理界面逻辑保留。
- Web 界面服务卡片上的「NetProxy」按钮改为「honk」，显示该映射在 honk 侧
  实际生效的 hosts 规则、`use_host` 挂载状态与 honk-core 运行状态。

所需条件：本机运行 **honk4magisk**（`honk-core`，配置 `/data/adb/honk/config.dae`），
且 honk 接管了手机 DNS（`HONK_MANAGE_PRIVATE_DNS=1` 时默认如此）；
honk 配置里需有 `dns { ... }` 块（stunroute 会自动在其中插入 `use_host`）。
若 honk 没运行，stunroute 仍会先把 hosts 规则与 `use_host` 写好，honk 启动后自然生效。

## 安装

```
ksud module install stunroute-v1.0.0.zip
```

首次安装需要重启一次（KernelSU 的 modules_update 机制），
或手动同步：

```sh
cp -rf /data/adb/modules_update/stunroute/. /data/adb/modules/stunroute/
sh /data/adb/modules/stunroute/ctl.sh restart
```

## 配置

`/data/adb/stunroute/services.conf`（升级不覆盖）：

```
#dns_server=223.5.5.5
#interval=60
#dns_alias=1
#honk_config=/data/adb/honk/config.dae
#honk_hosts=/data/adb/stunroute/honk-hosts.txt

# 名称|域名|回环地址|端口|协议|TXT记录名|键
nas-ssh|ssh.example.com|127.0.0.10|22|tcp|_stun.example.com|ssh
nas-smb|smb.example.com|127.0.0.11|445|tcp|_stun.example.com|smb
nas-rdp|rdp.example.com|127.0.0.12|3389|tcp|_stun.example.com|rdp
```

- 每个服务给一个不同的 `127.0.0.x`，端口就能保持原样、互不冲突；
- **拦截地址留空（或写 `auto`）= 跟随 TXT 里的 IP**：公网 IP 变化时，
  iptables 的匹配目标会自动换成新 IP。这类服务同样会生成一条
  `full:` / `domain:` 规则指向该 IP（与公网 DNS 等价，保持地址稳定）；
- `域名` 留空则只做 IP 映射，客户端直接用 `回环地址:端口`；
- 域名以 `*.` 开头（如 `*.example.com`）会转换成 honk 的
  `domain:example.com <IP>` 后缀规则；其它位置的通配符不支持，会跳过并在日志提示；
- `dns_alias=1` 时守护进程维护 hosts 规则与 `use_host` 挂载；设为 0 时清空规则
  （仍保留 `use_host` 指向空文件，避免 honk 重载时报缺文件）。

### honk 侧实际改动

1. hosts 规则文件（默认 `/data/adb/stunroute/honk-hosts.txt`）：

   ```
   # stunroute honk DNS hosts（自动生成，勿手动修改）
   full:vpn4.example.com 127.0.0.10
   domain:nas.example.com 203.0.113.10
   ```
2. `/data/adb/honk/config.dae`：

   ```
   dns {
       use_host: '/data/adb/stunroute/honk-hosts.txt'
       upstream { ... }
       ...
   }
   ```
   首次改动前会把原配置备份到 `/data/adb/stunroute/runtime/honk-config.dae.bak`。
3. 规则或配置有变化（以及守护进程每次启动的首轮）时，读取
   `/data/adb/honk/run/honk.pid` 并 `kill -HUP <pid>` 让 honk 热重载。
   是否生效可看 `/data/adb/honk/run/honk.log` 里的
   `SIGHUP reload request ... applied`。

### TXT 内容支持的格式

```
v=1 ip=1.2.3.4 port=2222          # 单服务
v=1 ssh=1.2.3.4:2222 smb=1.2.3.4:445   # 多服务表，按键取
{"ssh":"1.2.3.4:2222"}            # JSON
```

IPv6 端点写 `[240e::1]:2222`。

## Web 管理界面

守护进程自带一个轻量 HTTP 服务，**只监听 127.0.0.1**：

```
http://127.0.0.1:8767/
```

两种打开方式：

1. **KernelSU 管理器**：模块卡片底部的「文档」图标（`webroot/index.html` 存在即出现），
   在管理器内置 WebView 里直接使用，无需浏览器；
2. 浏览器：`am start -a android.intent.action.VIEW -d http://127.0.0.1:8767/`

> WebUI 里页面来源是本地 file，直接 fetch 127.0.0.1 会被跨源拦截，
> 所以页面会通过 `ksu.exec` + busybox wget 调同一套接口（`window.ksu.exec` 返回的是字符串）。

界面功能：

- **全局设置**：DNS 服务器、轮询间隔、DNS 别名开关、管理端口；
- **服务映射**：卡片式增删改，实时显示「回环地址:端口 → 当前端点」和就绪状态；
  每条还有「honk」按钮：显示这条映射对应的 honk hosts 规则、iptables DNAT /
  MASQUERADE 规则、等价说明，以及 hosts 是否已写入、`use_host` 是否已挂载、
  honk-core 是否在运行；
- **导出 / 导入配置**：一份 JSON（`app` / `version` / `globals` / `services`），
  可复制或另存；导入会覆盖当前服务列表并立即重建全部映射；
- **全局改动**：honk 的 `config.dae` 路径、`use_host` 挂载状态、honk-core 运行状态、
  hosts 规则文件内容、两条 iptables 链与挂载状态、服务数与看门狗状态；
- **TXT 记录**：一键查询各记录的真实内容；
- **运行日志**：最近 120 行，可自动刷新。

页面每 15 秒自动刷新一次状态；**正在编辑或改过还没保存的输入框不会被刷新覆盖**
（后台标签页不刷新）。保存即生效（守护进程立刻重跑一轮），改端口会就地重启 Web 服务。

接口（可脚本化）：

```
GET  /api/state                 运行状态、全局设置、服务列表与当前端点
POST /api/config                保存整体配置（JSON）
GET  /api/txt?name=_x&key=k     查询 TXT 并解析
GET  /api/logs?lines=120        日志尾部
GET  /api/global                全局改动（honk + iptables 状态）
GET  /api/honk?name=<服务名>    单条映射的 honk/iptables 详情
POST /api/action                {"action":"refresh"|"clean"|"dnsresync"}
GET  /api/export  POST /api/import  POST /api/export-file
```

`action=dnsresync` 会清空同步缓存，下一轮重新核对 hosts 文件、`use_host` 并重载 honk。

## 自愈与守护

| 守护对象 | 机制 | 实际恢复时间 |
|---|---|---|
| stunroute 进程 | `watchdog.sh` 每 30s 检查，挂了用 `setsid` 拉起 | ≤30s |
| Web 管理界面 | 端口被旧进程占用导致 bind 失败时，每 20s 重试 | ≤20s |
| iptables 映射 | 每轮检查 `ETA_STUN` 链是否还在，缺失即重建 | ≤60s |
| honk hosts 规则 | 每轮比对 hosts 文件内容，不一致就重写并重载 | ≤60s |
| honk `dns.use_host` | 每分钟检查 `config.dae`，被 doona 重存配置冲掉就补回并重载 | ≤60s |

开机时 `service.sh` 会先拉起 daemon，再启动 watchdog（单例检查，不会重复启动）。

## 命令

```
/data/adb/modules/stunroute/ctl.sh status    # 状态、规则、日志
/data/adb/modules/stunroute/ctl.sh log 100   # 看日志
/data/adb/modules/stunroute/ctl.sh restart
/data/adb/modules/stunroute/ctl.sh clean     # 清掉 iptables 规则（不动 honk hosts）
/data/adb/modules/stunroute/ctl.sh add 名称 域名 回环地址 端口 协议 TXT记录 [键]
```

## 发布 TXT（关键前提）

模块只负责“读”，TXT 得有人写。lucky 的 DDNS / Webhook 或任意脚本都可以，
例如 Cloudflare：

```sh
curl -s -X PATCH "https://api.cloudflare.com/client/v4/zones/$ZONE/dns_records/$REC_ID" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  --data "{\"type\":\"TXT\",\"name\":\"_stun.example.com\",\"content\":\"v=1 ip=$IP port=$PORT\",\"ttl\":60}"
```

要点：

- TTL 用 30–60s，避免公共 DNS 缓存导致延迟；
- 每次 STUN 端口变化都要重写；
- 多服务可以合并到一条 TXT，减少请求。

## 已知限制

- TXT 有传播延迟，端口切换后最多约 `interval + TTL` 秒内新连接才走新端点；
- 端点变化时**已建立**的连接不会迁移（conntrack 保持旧映射），会自行超时；
- honk 的 hosts 应答 TTL 固定 60s（由 honk 决定），客户端/DNS 缓存可能继续用旧记录≤60s；
- 依赖 Root（iptables + 修改 honk 配置）与运行中的 honk4magisk；
- 若在 doona 里重新保存配置把 `use_host` 覆盖掉，守护进程会在下一轮自动补回并重载（≤60s）；
  honk-core 停止时 honk 自己的 DNS 也不在，别名暂时不可用，恢复后自动继续；
- 通配符仅支持前缀形式 `*.domain`（映射成 `domain:domain` 后缀规则）；
- honk 配置里没有 `dns { }` 块时无法自动挂载 `use_host`，日志会报错提示。
