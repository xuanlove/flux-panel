# flux-panel（哆啦A梦转发面板）代码遍历报告

> 遍历方式：只读、逐模块通读全部源码与脚本，未修改任何代码。
> 遍历基线：`main` 分支 commit `9b5ccdb`（工作区干净），与仓库当前文件一致。
> 遍历范围：根目录脚本/文档、`springboot-backend`、`vite-frontend`、`go-gost`（含定制过的 `x/` 包）、`android-app`、`ios-app`、`.github` 工作流、`gost.sql`、Docker 配置。
> 版本标识：仓库版本 `1.4.3`（脚本/镜像/工作流）、前端展示版本 `1.0.3`、Go 节点上报版本 `1.2.4`、`gost -V` 输出 `3.1.0`。

---

## 一、项目概览

### 1.1 项目定位

flux-panel 是一个基于 [go-gost/gost](https://github.com/go-gost/gost) 与 `go-gost/x` 二次开发的**流量转发面板**，提供：

- 端口转发（入口节点直接转发到目标）与隧道转发（入口节点 → 出口节点 → 目标，支持 tls/tcp/wss/mtls/mwss/mtcp 协议）；
- TCP/UDP 转发；
- 按用户、按“用户-隧道”两级配额（流量 GB、转发数量、到期时间、流量重置日）；
- 单/双向流量计费与流量倍率；
- 按“用户+隧道”绑定限速规则；
- 节点在线监控（CPU/内存/流量/速率/开机时长）、转发与隧道 TCP Ping 诊断；
- 节点端协议阻断（屏蔽 HTTP/TLS/SOCKS 特征流量）；
- PC 管理后台 + H5 移动端布局 + Android/iOS WebView 壳应用。

### 1.2 技术栈

| 层 | 技术 | 说明 |
|---|---|---|
| 后端 | Java 21 + Spring Boot 2.7.18 + MyBatis-Plus 3.4.1 + MySQL 5.7/8 + Spring WebSocket | 单模块 Maven 工程，端口 `6365` |
| 前端 | React 18 + TypeScript 5.6 + Vite 5.4 + HeroUI 2.x + Tailwind CSS 4 + react-router 6 + recharts + @dnd-kit + tianai-captcha(TAC) | SPA，Nginx 托管 |
| 节点端 | Go 1.23 + gost v3（本地 `replace github.com/go-gost/x => ./x`）+ gorilla/websocket + gopsutil | 单二进制，systemd 服务 |
| 移动端 | Android（Kotlin WebView 壳）、iOS（SwiftUI WKWebView 壳） | 内嵌前端构建产物 |
| 部署 | Docker Compose（v4/v6 两套）、Shell 安装脚本、GitHub Actions | 多架构镜像 + UPX 压缩二进制 |

### 1.3 仓库结构与代码规模

```
/workspace
├── springboot-backend/     后端（99 个 Java 文件，10,839 行；另有 mapper XML、资源）
├── vite-frontend/          前端（src 39 个文件，TS/TSX/CSS 11,097 行，不含 tac.min.js）
├── go-gost/                节点端（顶层 5 个 go 文件 575 行 + x/ 497 个 go 文件 63,809 行）
├── android-app/            Android WebView 壳（Kotlin，MainActivity.kt 214 行）+ 预编译 flux.apk
├── ios-app/                iOS WKWebView 壳（Swift，ContentView.swift 216 行）
├── flux.ipa                预编译 iOS 包（约 3.2 MB）
├── gost.sql                数据库初始化脚本（8 张表 + 默认管理员）
├── install.sh              节点端安装/更新/卸载脚本（372 行）
├── panel_install.sh        面板端安装/更新/迁移/备份/卸载脚本（1,118 行）
├── docker-compose-v4.yml   IPv4 版编排（83 行）
├── docker-compose-v6.yml   IPv6 版编排（85 行）
├── .github/workflows/docker-build.yml  构建发布流水线（345 行）
├── doc/                    两张说明图片（as211392.png、vpstown.png）
└── README.md / LICENSE
```

后端各层数量：Controller 11、Service 接口 8、Service 实现 8、DTO 26、Entity 9、Mapper 8、AOP/注解/任务/工具/配置若干。

---

## 二、总体架构与核心数据流

### 2.1 架构图

```
                    ┌──────────────────────────────┐
   浏览器 / H5  ───▶│  vite-frontend (Nginx :80)    │
   Android/iOS 壳 ─▶│  /api/v1/*  /system-info(WS)  │
                    │  /flow/upload /flow/config    │
                    └──────────────┬───────────────┘
                                   │ 反向代理
                    ┌──────────────▼───────────────┐
                    │  springboot-backend :6365     │
                    │  ├─ REST /api/v1/** (JWT)     │
                    │  ├─ WS /system-info           │
                    │  │   type=0 管理员监控         │
                    │  │   type=1 节点控制/监控       │
                    │  ├─ HTTP /flow/upload|config  │
                    │  ├─ 定时任务(重置/统计/清理)     │
                    │  └─ MyBatis-Plus → MySQL      │
                    └──────────────┬───────────────┘
                                   │ WebSocket 命令 / HTTP 上报（AES-256-GCM）
             ┌─────────────────────┼─────────────────────┐
             ▼                     ▼                     ▼
      ┌─────────────┐       ┌─────────────┐       ┌─────────────┐
      │ 节点 A(gost) │       │ 节点 B(gost) │  ...  │ 节点 N(gost) │
      │ /etc/gost   │       │             │       │             │
      └─────────────┘       └─────────────┘       └─────────────┘
```

### 2.2 三条核心链路

1. **控制面（WebSocket `/system-info`）**
   - 节点以 `?type=1&secret=<节点密钥>&version=&http=&tls=&socks=` 握手，后端校验 `node.secret`，建立 `nodeId → session` 映射，更新节点在线状态并广播给所有管理员。
   - 后端通过 `WebSocketServer.send_msg(nodeId, data, type)` 下发命令（AddService/UpdateService/DeleteService/PauseService/ResumeService/AddChains/UpdateChains/DeleteChains/AddLimiters/UpdateLimiters/DeleteLimiters/TcpPing/SetProtocol），每条命令带 `requestId`，同步等待节点响应（10 秒超时）。
   - 管理员前端以 `?type=0&secret=<JWT>` 握手，接收节点在线状态（`type=status`）与节点系统信息广播（`type=info`）。
   - 节点每 2 秒上报系统信息（uptime、网卡收发字节、CPU、内存），后端收到含 `memory_usage` 的消息会回 `{"type":"call"}` 作为应答。

2. **流量上报面（HTTP `POST /flow/upload?secret=...`）**
   - 节点 `defaultService.observeStats` 按观察周期（默认 5 秒，最小 1 秒）统计每个服务的输入/输出字节，HTTP 上报 `{n:服务名, u:输出字节, d:输入字节}`（可 AES-GCM 加密）。
   - 后端 `FlowController` 校验 secret → 解析 `n = forwardId_userId_userTunnelId` → 按隧道流量类型与倍率折算 → 原子累加 `forward` / `user` / `user_tunnel` 的 `in_flow/out_flow` → 检查用户/用户隧道流量、到期、状态，超限则暂停对应 Gost 服务并把转发状态置 0。

3. **配置对账面（HTTP `POST /flow/config?secret=...`）**
   - 节点启动 10 秒后开始，每 10 分钟上报一次当前 `gost.json` 全量配置（含服务状态/统计/事件）。
   - 后端 `CheckGostConfigAsync.cleanNodeConfigs` 异步扫描：数据库中已不存在的 forward 对应的服务/链/限流器，主动下发删除命令清理孤儿配置。

### 2.3 核心领域概念

| 概念 | 表 | 说明 |
|---|---|---|
| 节点 | `node` | 运行 gost 的服务器；`secret` 为节点身份与加密密钥；`ip` 可多 IP（逗号分隔，作为入口对外展示地址）；`server_ip` 为节点间通信/出口地址；`port_sta/port_end` 端口池；`http/tls/socks` 为协议阻断开关；`status` 1 在线 / 0 离线 |
| 隧道 | `tunnel` | `type` 1=端口转发（出口=入口）、2=隧道转发（入口节点↔出口节点）；`flow` 1=单向计费 / 2=双向计费；`traffic_ratio` 流量倍率；`protocol` 隧道转发协议；`tcp_listen_addr/udp_listen_addr` 监听地址；`interface_name` 出口网卡/源 IP |
| 转发 | `forward` | 属于某用户+某隧道；`in_port` 入口端口、`out_port` 出口端口（隧道转发）、`remote_addr` 目标地址（可多个逗号分隔）、`strategy` 负载均衡策略（fifo/round/rand）、`status` 1 正常 / 0 暂停 / -1 异常、`inx` 排序 |
| 用户 | `user` | `role_id` 0 管理员 / 1 普通用户；`flow`（GB）总流量配额；`in_flow/out_flow` 字节；`num` 总转发数；`exp_time` 到期毫秒时间戳；`flow_reset_time` 每月重置日（0 不重置，1-31） |
| 用户隧道权限 | `user_tunnel` | 用户与隧道的授权关系；独立 `flow/num/exp_time/flow_reset_time`；`speed_id` 绑定限速规则；`status` 1 启用 |
| 限速规则 | `speed_limit` | 绑定某隧道；`speed`（前端单位 Mbps，后端换算为 MB/s 写入 Gost limiter） |
| 流量统计 | `statistics_flow` | 每小时每用户一条：`flow` 本小时增量、`total_flow` 累计、`time` "HH:00"、`created_time` 毫秒时间戳；保留 48 小时 |
| 网站配置 | `vite_config` | key/value：`app_name`、`ip`（面板后端地址 host:port）、`captcha_enabled`、`captcha_type` |

### 2.4 Gost 配置命名与映射规则

- 服务/链基础名：`{forwardId}_{userId}_{userTunnelId}`
- 端口转发：入口节点创建 `_tcp`、`_udp` 两个服务（handler=协议自身，listener=协议，forwarder 指向 remote_addr，selector 策略 + `maxFails=1` + `failTimeout=600s`）。
- 隧道转发：
  - 入口节点创建 chain `{base}_chains`（hop 内 node connector=relay、dialer=protocol，目标为出口 `outIp:outPort`，可带 `interface`）；
  - 出口节点创建服务 `{base}_tls`（addr=`:outPort`，handler=relay，listener=protocol，forwarder 指向 remote_addr）；
  - 入口节点创建主服务 `{base}_tcp` / `{base}_udp`，handler 指定 `chain={base}_chains`。
- 限速器名 = `speed_limit.id`；limits 为 `"$ {speed/8}MB {speed/8}MB"`（上下行同速，单位 MB/s）。
- 孤儿清理依据：服务/链名按 `_` 切分为 4 段，前 3 段为 `forwardId_userId_userTunnelId`，第 4 段为 `tcp/udp/tls/chains`。

---

## 三、后端 springboot-backend 详解

### 3.1 启动、配置与基础设施

- 入口：`AdminApplication`（`@EnableAsync`、`@EnableScheduling`）。
- `application.yml`：数据源来自环境变量 `DB_HOST/DB_NAME/DB_USER/DB_PASSWORD`；端口 6365；`jwt-secret`、`log-dir` 来自环境变量；验证码 `secondary.enabled=true, expire=120000`；multipart 50MB；Tomcat `max-thread: 800`（注意非标准属性名）、`max-connections: 2000`；Hikari `max-pool-size: 20`（非标准属性名，实际 Hikari 属性为 `maximum-pool-size`）。
- `WebMvcConfig`：
  - CORS 全开放（`allowedOrigin("*")`、全部方法/头）；
  - JWT 拦截器作用于 `/api/**`，放行 `/flow/**`、`/api/v1/open_api/**`、`/api/v1/config/get`、`/api/v1/user/login`、`/api/v1/captcha/**`。
- `MybatisPlusConfig`：分页插件 + `BlockAttackInnerInterceptor`（防全表更新/删除）。
- `RestTemplateConfig`：10 秒超时；提供忽略 SSL 校验的工厂与代理 POST 工厂（业务代码未实际使用）。
- `CaptchaResourceConfiguration`：注册 10 套滑块模板图（`slide/1..10`）、26 张背景图、宋体字体，支持 SLIDER / WORD_IMAGE_CLICK / ROTATE / CONCAT 四种验证码。
- `CustomErrorController`：仅处理 404，返回一段静态 HTML 文案。
- 日志：`logback-spring.xml` 按天滚动，保留 30 天，同时输出控制台与文件。

### 3.2 认证、权限与安全机制

- **JWT**（`JwtUtil`，手写 HMAC-SHA256，无第三方库）：
  - payload：`sub`(用户ID)、`iat`、`exp`、`user`、`name`、`role_id`；
  - `EXPIRE_TIME = 90 天`（第 30 行），注释写“7天”，实际 90 天；
  - `JwtInterceptor` 仅校验签名与过期时间；`RoleAspect` 对 `@RequireRole` 方法读取 token 中 `role_id`，非 0 返回 403。
  - 无刷新令牌、无吊销/黑名单；修改用户名/密码后旧 token 仍有效。
- **密码**：`Md5Util.md5(password)` 无盐 MD5（`Md5Util` 中带盐方法未被业务使用）；`gost.sql` 内置默认管理员 `admin_user`，密码哈希 `3c85cdebade1c51cf64ca9f3c09d182d` 即 `md5("admin_user")`。
- **首次登录改密提示**：登录时若用户名或密码等于 `admin_user`，响应 `requirePasswordChange=true`，前端跳转 `/change-password`；服务端未强制拦截其它接口。
- **验证码**：`vite_config.captcha_enabled=true` 时登录需 `captchaId`（tianai secondary verification 校验）；`/captcha/generate` 按 `captcha_type`（RANDOM 或指定类型）生成；`/captcha/verify` 校验并返回 `validToken`。
- **开放接口**：
  - `/api/v1/open_api/sub_store`（GET，免 JWT）：`user`+`pwd` 校验，返回 `subscription-userinfo` 响应头与文本（upload/download/total/expire），支持按 `user_tunnel.id` 查询单隧道用量；
  - `/flow/test`：公开健康检查；
  - `/flow/upload`、`/flow/config`：以 query `secret` 匹配 `node.secret` 鉴权。
- **报文加密**（`AESCrypto`，Java 与 Go 实现一致）：
  - 密钥 = `SHA-256(secret)`，AES-256-GCM，12 字节随机 nonce，密文格式 `Base64(nonce || ciphertext || tag)`；
  - 消息包装 `{"encrypted":true,"data":"...","timestamp":...}`；
  - WS 节点通道、HTTP 流量/配置上报均“有加密器则加密，失败/未加密则回退明文”；`timestamp` 未做时效校验（无防重放）。
- **WebSocket 握手鉴权**（`WebSocketInterceptor`）：
  - `type=1`：按 `secret` 查 `node` 表，写入 `id/nodeSecret/nodeVersion/http/tls/socks`；
  - 其他（含 `type=0`）：把 `secret` 当作 JWT 校验，写入用户 ID（**未校验角色**，普通用户 token 也能接入并接收全节点监控广播）。
- **审计日志**（`LogAspect`）：对标注 `@LogAnnotation` 的控制器方法，在返回后/异常时以 `log.info` 打印用户 ID、IP、方法、**完整请求参数与返回参数**（登录密码、token、节点密钥、上报数据等都会落日志）。

### 3.3 数据模型与表结构（`gost.sql`）

| 表 | 关键字段 | 备注 |
|---|---|---|
| `user` | id, user, pwd, role_id, exp_time, flow(GB), in_flow, out_flow, flow_reset_time(0-31), num, created_time, updated_time, status | 默认管理员行；`status` 1 正常 0 停用 |
| `node` | id, name, secret, ip(longtext 多IP), server_ip, port_sta, port_end, version, http, tls, socks, status | `status` 1 在线 0 离线 |
| `tunnel` | id, name, traffic_ratio(decimal 10,1), in_node_id, in_ip, out_node_id, out_ip, type, protocol, flow, tcp_listen_addr, udp_listen_addr, interface_name, status | `in_ip/out_ip` 为节点 IP 冗余快照，节点更新时同步 |
| `forward` | id, user_id, user_name, name, tunnel_id, in_port, out_port, remote_addr(longtext), strategy, interface_name, in_flow, out_flow, status, inx | 无外键、无二级索引 |
| `user_tunnel` | id, user_id, tunnel_id, speed_id, num, flow, in_flow, out_flow, flow_reset_time, exp_time, status | `speed_id` 可空（不限速）；无 created/updated 时间 |
| `speed_limit` | id, name, speed, tunnel_id, tunnel_name, status, created_time, updated_time | `speed` 为 Mbps |
| `statistics_flow` | id, user_id, flow, total_flow, time, created_time | 初始化脚本 id 为 int，迁移脚本为 bigint |
| `vite_config` | id, name(unique), value, time | 配置键值 |

> 说明：`BaseEntity` 注释写“status 0 正常 1 删除”，与各业务实际语义（1 启用/在线、0 停用/离线）不一致，属注释漂移。
> 所有表均无外键约束，删除一致性完全依赖业务代码。

### 3.4 REST API 清单

统一响应结构 `R{code, msg, ts, data}`，`code=0` 成功；业务错误多为 `-1`，未授权 `401`，无权限 `403`，参数校验 `500`，未捕获异常 `-2`。

| 模块 | 接口（均为 POST，除标注外） | 权限 | 说明 |
|---|---|---|---|
| 用户 | `/api/v1/user/login` | 公开 | 登录（可选验证码） |
| 用户 | `/api/v1/user/create`、`/list`、`/update`、`/delete`、`/reset` | 管理员 | 用户 CRUD、清零用户/隧道流量（type=1/2） |
| 用户 | `/api/v1/user/package` | 登录 | 当前用户套餐（基本信息、隧道权限、转发、近 24 小时流量统计） |
| 用户 | `/api/v1/user/updatePassword` | 登录 | 修改当前账号的用户名与密码 |
| 节点 | `/api/v1/node/create`、`/list`、`/update`、`/delete`、`/install` | 管理员 | 节点 CRUD、生成安装命令 |
| 隧道 | `/api/v1/tunnel/create`、`/list`、`/update`、`/delete`、`/diagnose` | 管理员 | 隧道 CRUD、诊断 |
| 隧道 | `/api/v1/tunnel/user/assign`、`/user/list`、`/user/remove`、`/user/update` | 管理员 | 用户隧道权限管理 |
| 隧道 | `/api/v1/tunnel/user/tunnel` | 登录 | 当前用户可用隧道列表 |
| 转发 | `/api/v1/forward/create`、`/list`、`/update`、`/delete`、`/force-delete`、`/pause`、`/resume`、`/diagnose`、`/update-order` | 登录（按归属校验） | 转发管理与诊断、排序 |
| 限速 | `/api/v1/speed-limit/create`、`/list`、`/update`、`/delete`、`/tunnels` | 管理员 | 限速规则 CRUD |
| 配置 | `/api/v1/config/list`、`/update`、`/update-single` | 登录/管理员 | `list` 实际受 JWT 保护（与注释不符）；更新需管理员 |
| 配置 | `/api/v1/config/get` | 公开 | 按 name 取配置（前端启动读取 `app_name`） |
| 验证码 | `/api/v1/captcha/check`、`/generate`、`/verify` | 公开 | 验证码开关/生成/校验 |
| 开放 | `/api/v1/open_api/sub_store`（GET） | user+pwd | 订阅用量查询 |
| 流量 | `/flow/upload`、`/flow/config`、`/flow/test` | secret/公开 | 节点流量上报、配置上报、健康检查 |

### 3.5 核心业务逻辑

#### 3.5.1 用户（`UserServiceImpl`）

- 登录：验证码开关校验 → 用户名查库 → `md5(pwd)` 比对 → 状态检查（0 拒绝）→ 生成 JWT → 返回 `{token,name,role_id,requirePasswordChange}`。
- 创建：用户名校验唯一 → 密码 MD5 → `roleId=1`、默认状态 1 → 保存。
- 更新：校验存在、非管理员、用户名唯一 → 密码非空才更新 → 更新。
- 删除：非管理员；级联删除该用户所有转发对应的 Gost 服务（主服务、隧道转发时的链与远端服务）、转发记录、隧道权限记录、`statistics_flow` 记录，再删用户。
- 套餐信息：用户信息 + `getUserTunnelDetails`（连表隧道、限速）+ `getUserForwardDetails` + 最近 24 条 `statistics_flow`（不足 24 条补 0 并向前推小时）。
- 改密：校验确认密码、当前密码 MD5、新用户名唯一 → 同时更新用户名与密码。
- 重置：type=1 清零用户 `in_flow/out_flow`；type=2 清零 `user_tunnel` 流量。

#### 3.5.2 节点（`NodeServiceImpl`）

- 创建：校验端口范围（1-65535 且 sta≤end）→ 生成 32 位 UUID secret → 默认 `status=0` → 保存。
- 列表：返回全部节点并置空 `secret`。
- 更新：若节点在线且 `http/tls/socks` 任一变化，先下发 WS `SetProtocol`，返回非 OK 则中止；更新 DB；同步 `tunnel.in_ip`（按 in_node_id）与 `tunnel.out_ip`（按 out_node_id 取 `server_ip`）。
- 删除：检查是否被任何隧道作为入口/出口引用，否则拒绝。
- 安装命令：读取 `vite_config.ip`（缺失报错），生成 `curl -L https://github.com/bqlpfy/flux-panel/releases/download/1.4.3/install.sh -o ./install.sh && chmod +x ./install.sh && ./install.sh -a <addr> -s <secret>`，IPv6 地址自动加方括号。

#### 3.5.3 隧道与用户隧道（`TunnelServiceImpl` / `UserTunnelServiceImpl`）

- 创建隧道：名称唯一；隧道转发要求出口节点非空、与入口不同、协议非空、出口节点在线；入口节点必须在线；端口转发时 `outNodeId=inNodeId`、`outIp=inNode.serverIp`；隧道转发时 `outIp=outNode.serverIp`；`traffic_ratio` 默认 1.0；端口转发 `protocol=null`；监听地址默认 `0.0.0.0`；状态 1。
- 更新隧道：仅名称、flow、trafficRatio、protocol、监听地址、interfaceName；若监听地址/协议/网卡变化，遍历该隧道下所有转发调用 `forwardService.updateForward` 重新下发 Gost 配置（无事务，部分失败返回提示但仍已更新隧道）。
- 删除隧道：有转发或有用户隧道权限时拒绝。
- 可用隧道：管理员看到全部启用隧道；普通用户看到其 `user_tunnel` 关联且隧道启用的列表（不校验 `user_tunnel.status/exp_time`）。
- 隧道诊断：端口转发 → 入口节点 TCP Ping `www.google.com:443`；隧道转发 → 入口 Ping 出口 `serverIp:首个转发 outPort`（无转发用 22），出口 Ping `www.google.com:443`；结果含平均延迟、丢包率。
- 用户隧道权限：
  - 分配：同用户同隧道不可重复，默认 status=1；
  - 列表：连表隧道、限速规则；
  - 更新：flow/num/flowResetTime/expTime/status/speedId；限速 ID 变化时批量更新该用户在该隧道下所有入口主服务的 limiter；
  - 删除：先删除该用户在该隧道下所有转发（逐个删 Gost 服务并删 DB 记录，异常被吞），再删权限记录。

#### 3.5.4 转发（`ForwardServiceImpl`，核心 1,511 行）

- **创建**：
  1. 取当前用户（从 JWT）；
  2. 校验隧道存在且启用；
  3. 权限检查（管理员免检；普通用户检查账号到期、用户隧道权限存在且启用且未到期、用户总流量>0、隧道流量>0、用户总转发数<`user.num`、该隧道转发数<`user_tunnel.num`）；
  4. 端口分配：指定端口需在入口节点 `port_sta..port_end` 范围内且未被占用；未指定则从范围顺序找空闲；隧道转发还需在出口节点分配 `out_port`；占用集合 = 该节点作为入口的所有转发 `in_port` + 作为出口的所有转发 `out_port`；
  5. 保存 Forward（status=1）；
  6. 调 Gost 创建：隧道转发先建 chain → 建出口 relay 服务 → 建入口主服务；任一步失败回滚删除已建配置并删除 DB 记录。
- **列表**：管理员查全部（连表隧道名/入口 IP），普通用户仅查自己的。
- **更新**：
  - 普通用户校验账号状态、转发归属、隧道权限；
  - 管理员可操作他人转发；若切换隧道需校验原用户对新隧道的权限与配额；
  - 隧道变化时：删除旧隧道配置（主服务、旧链、旧远端服务）→ 按新隧道重建；
  - 隧道未变化时：直接 `UpdateService` / `UpdateChains` / `UpdateRemoteService`，若返回 `not found` 自动回退为 Add；
  - 最终将 `status` 置 1 并保存（**会把暂停/异常状态改回正常**）。
- **删除**：先删 Gost 主服务，隧道转发再删链与远端服务；任一失败则拒绝删除 DB 记录。另有 `force-delete` 仅删 DB（跳过 Gost 校验）。
- **暂停/恢复**：改状态并下发 PauseService/ResumeService（隧道转发同时操作出口远端服务）；恢复时普通用户额外校验隧道启用、流量、到期、状态。
- **诊断**：端口转发：入口节点依次 TCP Ping 每个 `remote_addr`（解析 IPv4/IPv6/域名，2 次、3 秒超时）；隧道转发：入口 Ping 出口 `outPort`，出口 Ping 每个目标；返回每项节点名、目标、成功、平均延迟、丢包率。
- **排序**：接收 `{forwards:[{id,inx}]}`；普通用户只能更新自己的转发；批量 `updateBatchById`。
- **状态常量**：1 正常、0 暂停、-1 异常（更新 Gost 失败时写入 -1）。

#### 3.5.5 限速（`SpeedLimitServiceImpl`）

- 创建/更新前校验隧道存在且 `tunnelName` 匹配；创建先存 DB 再下发 `AddLimiters`，失败则置 status=0 并删除记录；
- 更新先下发 `UpdateLimiters`（返回 `not found` 时自动 `AddLimiters`）成功后再保存 DB；
- 删除前检查 `user_tunnel.speed_id` 引用；存在引用拒绝；删除时调用 `DeleteLimiters`（返回值被忽略）后删记录；
- 速度换算：`speed / 8` 保留 1 位小数，作为 MB/s 传入 Gost（如 100 Mbps → 12.5MB）。

#### 3.5.6 流量上报（`FlowController`）

- `/flow/upload`：校验 secret 存在 → 可选解密 → 解析单个 `FlowDto{n,u,d}`（`n=web_api` 忽略）→ 处理：
  1. 解析 `n` 为 `forwardId_userId_userTunnelId`；
  2. 取隧道计费类型 `flow`（默认 2）与 `traffic_ratio`，`D'=D*ratio*flowType`、`U'=U*ratio*flowType`；
  3. 分别对 forward、user、user_tunnel（userTunnelId≠0 时）用 `UpdateWrapper.setSql("in_flow = in_flow + D'")` 原子累加，并用按 ID 的 `ConcurrentHashMap` 锁串行化；
  4. 非管理员隧道（userTunnelId≠0）时检查：用户总流量是否超 `flow*1GB`、账号到期、账号状态≠1 → 调用 `pauseAllUserServices`；用户隧道流量是否超、到期、状态≠1 → `pauseSpecificForward`；暂停动作：调用 Gost PauseService（隧道转发再 PauseRemoteService）并把转发 `status=0`。
- `/flow/config`：校验 secret → 解密 → 解析 `GostConfigDto{limiters,chains,services}` → 异步清理孤儿配置。

#### 3.5.7 网站配置与验证码（`ViteConfigServiceImpl` / `CaptchaController`）

- 配置读写：`list` 返回 Map；`get` 按 name 返回实体；`update` 批量 upsert；`update-single` 单项 upsert（value 非空校验）。
- 验证码：`check` 返回 0/1；`generate` 随机或指定类型；`verify` 调 tianai matching，成功返回 `validToken=id`。

### 3.6 节点通信协议细节

**WebSocket 消息格式**

```json
// 后端 → 节点（send_msg）
{"type":"AddService","data":[{...serviceConfig}],"requestId":"uuid"}
// 节点 → 后端（CommandResponse）
{"type":"AddServiceResponse","success":true,"message":"OK","data":...,"requestId":"uuid"}
// 节点 → 后端（系统信息，2 秒一次，可加密）
{"uptime":123,"bytes_received":0,"bytes_transmitted":0,"cpu_usage":1.2,"memory_usage":30.5}
// 后端 → 管理员前端广播
{"id":"节点ID","type":"status","data":1}
{"id":"节点ID","type":"info","data":"<原始系统信息JSON字符串>"}
```

- 节点命令响应统一以 `message=="OK"` 判定成功；`WebSocketServer.send_msg` 同步等待 `future.get(10, SECONDS)`。
- 节点连接建立时覆盖旧 session 并主动关闭旧连接；旧连接关闭回调会校验是否当前活跃 session，避免误置离线。
- 消息体大于 1MB 时节点写超时放宽到 30 秒；`handleReceivedMessage` 还支持 gzip 压缩消息（`{"compressed":true,"data":<gzip bytes>}`），后端当前未使用压缩。

**HTTP 上报格式**

```json
// 流量上报 /flow/upload?secret=xxx
{"n":"12_3_45","u":1024,"d":2048}          // 或 {"encrypted":true,"data":"...","timestamp":...}
// 配置上报 /flow/config?secret=xxx
{"config":{...gost 配置...}}               // 后端实际按 GostConfigDto 解析（services/chains/limiters）
```

### 3.7 定时任务

| 任务 | 触发 | 行为 |
|---|---|---|
| `ResetFlowAsync.reset_flow` | 每天 00:00:05 | 1) 重置用户流量：`flow_reset_time != 0` 且等于今天，或月末时 `> 当月天数`，原子置 `in_flow=out_flow=0`；2) 重置用户隧道流量（同规则）；3) 过期用户（role≠0、status=1、exp_time<now）：暂停其所有 status=1 的转发服务，置转发与用户 status=0；4) 过期用户隧道（status=1、exp_time<now）：暂停对应转发，置转发与权限 status=0 |
| `StatisticsFlowAsync.statistics_flow` | 每小时整点 | 删除 48 小时前的统计；遍历所有用户，计算 `in_flow+out_flow` 相对上一条的增量（负值回退为当前累计），写入 `time="HH:00"` 的记录 |

### 3.8 异步清理任务（`CheckGostConfigAsync`）

由 `/flow/config` 触发，`@Async` 执行：
- 清理孤儿服务：解析 4 段名，仅处理 `tcp`（调 DeleteService 同时删 `_tcp/_udp`）与 `tls`（调 DeleteRemoteService 删 `_tls`），若 `forward` 已不存在则删除；跳过 `web_api`。
- 清理孤儿链：4 段名且末段 `chains`，forward 不存在则 DeleteChains。
- 清理孤儿限流器：limiter 名按 `speed_limit.id` 查询，不存在则 DeleteLimiters。
- `syncLimiters` 方法已实现但**未被调用**（死代码）。

---

## 四、节点端 go-gost 详解

### 4.1 入口与运行（`go-gost/main.go`、`program.go`、`config.go`、`register.go`、`version.go`）

- `main.go`：
  - 解析命令行（`-C/-L/-F/-V/-O/-D/-DD/-api/-metrics`，并保留多进程 `--` 拆分逻辑）；
  - 从当前目录读取 `config.json`（`addr/secret/http/tls/socks`），缺文件/缺 addr 直接退出；
  - 启动 `socket.StartWebSocketReporterWithConfig(addr, secret, http, tls, socks, "1.2.4")`；
  - 设置 HTTP 上报地址 `service.SetHTTPReportURL(addr, secret)`（生成 `/flow/upload` 与 `/flow/config` URL 与 AES 加密器）；
  - 通过 `go-svc` 运行 `program`。
- `program.go`：沿用上游 gost 的配置解析与加载流程，额外在启动 10 秒后调用 `xservice.StartConfigReporter(ctx)`（每 10 分钟上报配置），支持 SIGHUP 重载。
- `register.go`：注册 gost 全套 connector/dialer/handler/listener（供配置动态下发使用）。
- `config.go`：`Config{Addr,Secret,Http,Tls,Socks}`；`version.go` 为 gost 版本 `3.1.0`（`-V` 输出）。
- `go.mod`：`replace github.com/go-gost/x => ./x`，即 `x/` 是本地定制版（基于 go-gost/x v0.5.3，约 497 个 Go 文件，其中定制集中在 `x/socket`、`x/service`、`x/internal/util/crypto`、`x/internal/util/port`、`x/api/config_service.go`）。

### 4.2 定制包清单

| 文件 | 作用 |
|---|---|
| `x/socket/websocket_reporter.go`（1,257 行） | WS 连接管理、系统信息采集上报、命令路由与处理、TCP Ping、SetProtocol、AES 加解密、gzip 解压、duration 字段预处理 |
| `x/socket/service.go`（525 行） | 批量服务创建/更新/删除/暂停/恢复（带校验、回滚、paused 标记） |
| `x/socket/chain.go`（111 行） | 链创建/更新/删除 |
| `x/socket/limiter.go`（102 行） | 限流器创建/更新/删除 |
| `x/socket/config.go`（25 行） | 每条命令处理后将 `config.Global()` 写入 `gost.json` |
| `x/service/service.go`（595 行） | gost 默认服务实现 + 定制：协议阻断开关与首包检测、流量统计上报、按周期发送 |
| `x/service/traffic_reporter.go`（287 行） | HTTP 流量上报、配置上报（含服务状态/统计/事件）、10 分钟定时器 |
| `x/service/status.go`（79 行） | 服务状态/事件/统计封装 |
| `x/internal/util/crypto/aes.go`（123 行） | AES-256-GCM 加解密（与 Java `AESCrypto` 完全兼容） |
| `x/internal/util/port/port.go`（58 行） | 调用 `tcpkill -i any port <port>` 强制断开端口连接（2 秒后终止进程） |
| `x/api/config_service.go`（1,097 行） | 上游 API 的批量服务/暂停恢复扩展（面板实际走 WS 通道，未使用该 HTTP API） |

### 4.3 WS 命令协议（`websocket_reporter.go`）

- 连接 URL：`ws://{addr}/system-info?type=1&secret={secret}&version={version}&http={h}&tls={t}&socks={s}`（`connect()` 每次重连会重新读取 `config.json` 以更新协议开关参数）。
- 断线重连 5 秒；每 2 秒发送系统信息（加密后为 `{encrypted:true,data,timestamp}`）；接收循环 30 秒读超时（依赖服务端每 2 秒回 `{"type":"call"}` 维持连接）。
- 命令路由：
  - Service：`AddService` / `UpdateService` / `DeleteService` / `PauseService` / `ResumeService`
  - Chain：`AddChains` / `UpdateChains` / `DeleteChains`
  - Limiter：`AddLimiters` / `UpdateLimiters` / `DeleteLimiters`
  - 诊断：`TcpPing`（校验 IP/域名与端口，默认 4 次、5 秒超时；域名先解析一次 DNS；返回平均连接时间 ms 与失败率 %）
  - 协议阻断：`SetProtocol`（http/tls/socks 取值 0/1；调用 `service.SetProtocolBlock` 并写回 `config.json`）
- 每条命令处理完都会执行 `saveConfig()` 写 `gost.json`，再发送 `{type:<Type>Response, success, message:"OK"|错误, data?, requestId}`。
- `preprocessDurationFields` 会把 `selector.failTimeout` 的字符串（如 `"600s"`）转换为纳秒整数，以匹配 Go `time.Duration` 反序列化。

### 4.4 流量统计与上报（`x/service/service.go` + `traffic_reporter.go`）

- `Serve()` 为每个服务启动 `observeStats` 协程（周期取 observerPeriod，默认 5 秒，最小 1 秒）。
- 当统计有更新时读取 `KindInputBytes`、`KindOutputBytes`，组装 `{n: 服务名, u: outputBytes, d: inputBytes}`，POST 到 `http://{addr}/flow/upload?secret=...`（可选加密）。
- 上报成功（HTTP 200 且响应体为 `ok`）后调用 `ResetTraffic(remainingInput, remainingOutput)`，将计数重置为“总量减去已上报量”，避免重复计费；失败则保留计数下次重试。
- 配置上报：`StartConfigReporter` 立即执行一次，之后每 10 分钟一次；内容为 `config.Global()` 序列化后的 JSON，其中每个服务补充 `Status{CreateTime,State,Stats,Events}`；POST 到 `/flow/config?secret=...`。

### 4.5 协议阻断（`x/service/service.go`）

- 全局变量 `isHttp/isTls/isSocks/needWrap`；启动时 `init()` 读取 `config.json`，`needWrap = 三者之和 > 0`。
- `Serve()` 接受连接后，若 `needWrap` 为真，用 `detectConn` 包装连接；首次 `Read` 时检测首包：
  - HTTP：`GET/POST/PUT/DELETE/HEAD/OPTIONS/PATCH/CONNECT` 前缀；
  - TLS：`0x16 0x03 0x01..0x04`；
  - SOCKS4：首字节 0x04 且 cmd 为 1/2；SOCKS5：首字节 0x05 且方法列表含 0x00/0x02；
  - UDP 不检测。
- 命中则关闭连接并返回 `connection blocked` 错误。
- 注意：该检测对所有 TCP 服务生效（包括转发真实 HTTP/TLS/SOCKS 业务），开启后可能误伤正常业务。

### 4.6 暂停/恢复机制（`x/socket/service.go`）

- Pause：校验服务存在 → `service.Close()` → `tcpkill` 强制断开该端口已有连接 → 在配置 metadata 中写 `paused=true`（配置持久化到 `gost.json`）。
- Resume：仅恢复处于 `paused=true` 的服务；关闭旧实例、注销、等待 100ms 端口释放、重新解析配置、注册并 `Serve`；移除 `paused` 标记。
- 批量操作均有失败回滚逻辑（`rollbackPausedServices` / `rollbackResumedServices`）。
- `x/api/config_service.go` 中的 HTTP 版本 pause 未调用 `svc.Close()`（仅 kill 连接并标 paused），与 WS 版本行为不一致；面板实际未调用该 HTTP API。

---

## 五、前端 vite-frontend 详解

### 5.1 技术栈与工程配置

- React 18.3、TypeScript 5.6、Vite 5.4（端口 3000，`@` 别名指向 `src`）、HeroUI 2.x（基于 NextUI）、Tailwind CSS 4、framer-motion、react-router-dom 6.23、recharts 3、@dnd-kit、react-hot-toast、sonner。
- 构建配置：`build.minify=false`、`treeshake=false`、`sourcemap=false`、`base:'/'`（为移动端打包体积较大埋下伏笔，ipa 中可见 legacy/polyfill 多份 chunk）。
- 环境变量：开发 `VITE_API_BASE=http://127.0.0.1:6365`，生产为空（走同源 `/api/v1/`）。
- `index.html`：内联脚本提前应用系统暗色主题并标记 `h5-mode`/`pc-mode` 防闪屏；`viewport-fit=cover, user-scalable=no`。
- `src/utils/tac.min.js` + `tac.css`：tianai-captcha 前端 SDK（压缩产物）。

### 5.2 路由、布局与响应式

- 入口 `main.tsx`：`BrowserRouter > Provider > App`；`Provider` 组合 I18n(zh-CN)、HeroUIProvider、ThemeProvider（跟随系统主题）、Toaster。
- `App.tsx`：
  - H5 模式判定：宽度 ≤768、移动 UA、或 `?h5=true`；
  - `ProtectedRoute`：未登录跳 `/`；按 H5/PC 与 `useSimpleLayout` 选择 `H5Layout` / `H5SimpleLayout` / `AdminLayout`；`skipLayout` 用于改密页；
  - 路由：`/`（登录）、`/change-password`、`/dashboard`、`/forward`、`/tunnel`、`/node`、`/user`（simple）、`/profile`、`/limit`（simple）、`/config`（simple）、`/settings`（无保护）。
- 布局：
  - `AdminLayout`：左侧菜单（仪表板/转发管理/隧道管理/节点监控/限速管理/用户管理/网站配置，后 5 项 `adminOnly`）、顶部用户下拉（修改密码弹窗、退出登录）、移动端抽屉菜单、版权信息；`siteConfig.name/version` 展示；
  - `H5Layout`：顶部 Logo、底部固定 Tab（首页/转发/隧道/节点/我的，管理员才显示隧道/节点）；
  - `H5SimpleLayout`：返回 `/profile` 的顶栏（用于 user/limit/config 页）；
  - `DefaultLayout`：登录/改密页使用，带 `Navbar`（WebView 环境下显示设置齿轮，跳 `/settings`）。
- 权限判断：前端仅解析 JWT payload（`utils/jwt.ts`）与 localStorage 的 `admin/role_id` 做菜单/跳转控制；后端才是真正的权限边界。`/tunnel`、`/node`、`/user`、`/limit` 路由本身未做前端管理员拦截（`/config` 有 `isAdmin()` 检查）。

### 5.3 网络层与鉴权（`src/api/network.ts`、`src/api/index.ts`）

- `baseURL`：普通环境取 `VITE_API_BASE` 或 `/api/v1/`；WebView 环境通过 `window.setAddresses` 回调从原生获取当前面板地址后拼接 `/api/v1/`；未设置时请求直接返回 `{code:-1,msg:" - 请先设置面板地址"}`。
- 请求头携带 `Authorization: localStorage.token`；超时 30 秒；响应 `code===401` 且消息匹配 token 过期文案（或 HTTP 401）时清除本地 token/role_id/name 并跳转 `/`。
- API 封装（`api/index.ts`）覆盖：登录、用户、节点、隧道、用户隧道权限、转发、暂停/恢复、诊断、排序、限速、改密、重置流量、网站配置、验证码。
- 注：`checkNodeStatus`、`getTunnelById` 两个前端封装在后端并无对应接口（死接口）。

### 5.4 WebView 桥接（`src/utils/panel.ts` + 原生端）

- 前端检测 `window.JsInterface`（Android）或 `window.webkit.messageHandlers`（iOS），通过回调名 `setAddresses` / `setPanelAddresses` 获取面板地址列表（`[{name,address,inx}]`），并提供 `savePanelAddress` / `setCurrentPanelAddress` / `deletePanelAddress`。
- `validatePanelAddress` 校验 http/https、IPv4、IPv6（方括号形式）、域名、localhost。
- `/settings` 页面用于 WebView 内增删/切换面板地址，切换后调用 `reinitializeBaseURL()`。
- Android `MainActivity.kt`：WebView 加载 `file:///android_asset/index.html`；JS 接口 `JsInterface` 用 SharedPreferences(`panel_config`) 存 `panel_addresses` JSON；开启 `setWebContentsDebuggingEnabled(true)`、`mixedContentMode=ALWAYS_ALLOW`、`usesCleartextTraffic=true`；状态栏/导航栏跟随系统深浅色；返回键优先 `webView.goBack()`。
- iOS `ContentView.swift`：`WKWebView` 加载 Bundle 内 `index.html`；4 个 `WKScriptMessageHandler` 通道对应同名方法，数据存 `UserDefaults("panel_addresses")`；注入 CSS 隐藏滚动条、关闭弹性滚动。

### 5.5 页面逐页说明

| 页面 | 文件/行数 | 功能要点 |
|---|---|---|
| 登录 `/` | `index.tsx`(351) | 表单校验；先调 `/captcha/check`，需要验证码时动态初始化 TAC 滑块/点选弹层，`validSuccess` 拿到 `validToken` 作为 `captchaId` 再登录；`requirePasswordChange` 时跳 `/change-password`；展示 WebView/浏览器不同版本号 |
| 改密 `/change-password` | `change-password.tsx`(199) | 强制改密页：新用户名、当前密码、新密码、确认密码校验，成功后 2 秒退出登录 |
| 仪表盘 `/dashboard` | `dashboard.tsx`(957) | 调 `/user/package`：总流量/已用流量进度、转发配额/已用、24 小时流量折线图（recharts，按 `HH:00` 映射补 0）、隧道权限卡片（普通用户）、按隧道分组的转发卡片（入口地址/目标地址、上传/下载/计费、多地址弹窗复制）；到期前 7 天提示（localStorage 去重） |
| 转发 `/forward` | `forward.tsx`(2160) | 分组/平铺两种视图（localStorage 记忆）；平铺模式 @dnd-kit 拖拽排序（持久化 `inx` 到后端 + localStorage）；新增/编辑（名称、隧道、入口端口、多行 remoteAddr 校验 IPv4/IPv6/域名、网卡、fifo/round/rand 策略）；暂停/恢复（乐观更新）；诊断（TCP Ping 结果质量评级）；删除失败时询问强制删除；导出（按隧道，格式 `remoteAddr|name|inPort`）；导入（按行解析并逐条调创建接口，展示逐行结果）；多地址弹窗复制 |
| 隧道 `/tunnel` | `tunnel.tsx`(1054) | 隧道卡片（入口/出口节点、类型、计费方式、倍率、状态）；新增（类型 1/2、flow、trafficRatio、入口节点、监听地址、interface、协议 tls/wss/tcp/mtls/mwss/mtcp、出口节点）；编辑时类型/节点禁用；诊断弹窗（延迟/丢包/质量评级）；删除 |
| 节点 `/node` | `node.tsx`(1096) | 节点列表 + WebSocket 实时监控（`/system-info?type=0&secret=token`，断线最多 5 次退避重连）；按 `bytes_transmitted/received` 差值计算实时速率；CPU/内存进度条、开机时长、流量；新增/编辑（多行入口 IP、serverIp、端口范围、http/tls/socks 开关，离线时禁用协议开关）；复制安装命令（失败弹窗展示）；删除；版本展示 |
| 用户 `/user` | `user.tsx`(1452) | 用户卡片（状态、到期状态、流量进度、转发数）；搜索（传参后端但后端忽略分页/搜索，见风险）；新增/编辑（用户名、密码、流量 GB、转发数、到期日期、重置日 1-31/0）；删除；隧道权限管理弹窗（分配/编辑/删除，选择隧道、流量、数量、到期、重置日、限速规则）；清零用户流量与隧道流量 |
| 限速 `/limit` | `limit.tsx`(474) | 限速规则卡片（名称、速度 Mbps、绑定隧道、状态）；新增/编辑（名称、速度、隧道下拉）；删除 |
| 网站配置 `/config` | `config.tsx`(428) | 配置项：`ip`（面板后端地址）、`app_name`、`captcha_enabled` 开关、`captcha_type` 下拉（RANDOM/SLIDER/WORD_IMAGE_CLICK/ROTATE/CONCAT，依赖开关显示）；优先读 localStorage 缓存避免闪烁；保存后清缓存、更新标题、派发 `configUpdated` 事件 |
| 个人中心 `/profile` | `profile.tsx`(333) | 用户信息卡、管理员功能网格（限速/用户/配置）、修改密码弹窗、退出登录、版本号 |
| 面板设置 `/settings` | `settings.tsx`(182) | WebView 专用：面板地址列表、添加（格式校验）、设为当前、删除 |

### 5.6 前端缓存与配置

- `src/config/site.ts`：`siteConfig.name` 从 localStorage `vite_config_app_name` 初始化；`getCachedConfig` 优先缓存、未命中请求 `/config/get` 并写入；`getCachedConfigs` 请求 `/config/list` 并全量缓存；`clearConfigCache` 清理 `vite_config_*`；页面加载 200ms 后异步刷新标题。
- 退出登录 `safeLogout` = `localStorage.clear()`（会清掉主题外的所有缓存）。

---

## 六、移动端与预构建产物

- **Android**：`android-app` 为 Gradle 8.2.2 + Kotlin 1.8 工程，`compileSdk/targetSdk 34, minSdk 24`，依赖仅 AndroidX + Material + WebKit。`app/release/flux.apk`（约 8.27 MB）与 `output-metadata.json` 已提交。
  - 注意：源码中**缺少 `app/src/main/assets/index.html` 及前端产物**，但 `MainActivity` 固定加载 `file:///android_asset/index.html`；仓库内直接构建 APK 将白屏，需先注入前端构建产物（且需使用相对路径 base 构建）。
- **iOS**：`ios-app` 为 SwiftUI 工程，`ContentView` 加载 Bundle 内 `index.html`；仓库源码目录中同样**没有 `index.html` 资源文件**，但 `flux.ipa` 内已包含打包好的前端产物（`index.html`、多份 JS/CSS、`bg-*.jpg`、`favicon` 等，扁平放置，无 `assets/` 目录，说明移动端产物是用 `base: './'` 另行构建的，与仓库 `vite.config.ts` 的 `base: '/'` 不一致）。
- `flux.ipa`（3.2 MB）为已签名预编译产物（含 embedded.mobileprovision、PkgInfo 等）。

---

## 七、部署与 CI/CD

### 7.1 Docker Compose

- `docker-compose-v4.yml` / `docker-compose-v6.yml` 结构一致，仅网络配置差异（v6 增加 `enable_ipv6` 与 `fd00:dead:beef::/48` 子网）。
- 服务：`mysql`（mysql:5.7，挂载 `gost.sql` 初始化，utf8mb4，healthcheck）、`backend`（`bqlpfy/springboot-backend:1.4.3`，端口 `${BACKEND_PORT}:6365`，健康检查 `/flow/test`，依赖 mysql healthy）、`frontend`（`bqlpfy/vite-frontend:1.4.3`，端口 `${FRONTEND_PORT}:80`，依赖 backend healthy）。
- 卷：`mysql_data`、`backend_logs`；网络 `gost-network`（172.20.0.0/16）。

### 7.2 节点安装脚本 `install.sh`

- 架构检测（amd64/arm64），下载 `https://github.com/bqlpfy/flux-panel/releases/download/1.4.3/gost-${ARCH}`，CN 地区走 `ghfast.top` 代理。
- 菜单：1 安装 / 2 更新 / 3 卸载 / 4 退出（**实际 case 4 调用未定义的 `block_protocol`**，case 5 才是退出，菜单与逻辑不一致）/ 5 退出；支持 `-a addr -s secret` 非交互安装后自删脚本。
- 安装流程：安装 `tcpkill`（各发行版包管理器装 `dsniff`）→ 停旧服务 → 下载 gost → 写 `/etc/gost/config.json{addr,secret}` 与 `gost.json{}` → `chmod 600 *.json` → 写 systemd unit（`WorkingDirectory=/etc/gost`，`ExecStart=/etc/gost/gost`，`Restart=on-failure`）→ 启动。
- 更新：下载 `gost.new` → 停服务 → 替换 → 启动（不更新脚本/配置）。
- 卸载：停用服务、删 unit 与 `/etc/gost`。

### 7.3 面板安装脚本 `panel_install.sh`

- 检测 docker/docker compose；检测 IPv6 支持（自动选择 v4/v6 compose，并尝试修改 `/etc/docker/daemon.json` 开启 ipv6 后重启 Docker）。
- 安装：交互输入前后端端口（默认 6366/6365），随机生成 DB_NAME/DB_USER/DB_PASSWORD/JWT_SECRET（16 位字母数字），下载 compose 与 `gost.sql`，写 `.env`，`docker compose up -d`。
- 更新：下载新 compose → 停服务 → pull → up → 等待后端/数据库健康（最多 90s/60s）→ 从容器环境变量或 `.env` 取 DB 信息 → 生成并执行 `temp_migration.sql`（幂等字段迁移：删旧列、加 `server_ip/version/port_sta/port_end/http/tls/socks/tcp_listen_addr/udp_listen_addr/protocol/traffic_ratio/strategy/inx/interface_name`，建 `vite_config`/`statistics_flow`，补 `created_time` 等）→ 清理临时文件。
- 备份：`mysqldump --single-transaction --routines --triggers` 导出 `database_backup_YYYYmmdd_HHMMSS.sql`。
- 卸载：`docker compose down --rmi all --volumes --remove-orphans` 并删除 `docker-compose.yml gost.sql .env`。

### 7.4 镜像与 Nginx

- 后端 Dockerfile：多阶段（maven:3.9.6-temurin-21 构建 → temurin-21-jre 运行），安装 fontconfig/dejavu 字体，暴露 6365，`JAVA_OPTS` 默认 `-Xms256m -Xmx512m`。
- 前端 Dockerfile：node:20.19 构建 → nginx:stable-alpine 运行。
- `nginx.conf`：静态资源 1 年强缓存（immutable）；SPA history fallback；代理 `/api/v1/`、`/flow/upload`、`/flow/config`、`/system-info`（含 WebSocket Upgrade 头）。

### 7.5 CI/CD（`.github/workflows/docker-build.yml`）

- 统一版本变量 `VERSION: "1.4.3"`；push 到 main/beta 触发。
- `check-version`：判断 git tag 是否存在；若已存在则比较 tag 至今 `go-gost/` 是否有内容变化（决定是否重编节点二进制），否则全量构建。
- `build-gost`：Go 1.21 交叉编译 linux amd64/arm64（CGO 关闭、`-s -w`）、UPX 压缩、上传 artifact。
- `build-vite` / `build-java`：多架构 buildx 推送 `bqlpfy/vite-frontend:latest|1.4.3`、`bqlpfy/springboot-backend:latest|1.4.3`。
- `create-release`：打 tag、`gh release create`，上传 gost 二进制、`install.sh`、`panel_install.sh`、两个 compose、`gost.sql`。
- 另有增量分支：仅更新 gost 二进制 / 仅更新脚本配置（`--clobber` 覆盖）。

---

## 八、代码质量与风险清单

> 分级：🔴 高（安全或功能明显受损）/ 🟠 中（特定场景出错或性能隐患）/ 🟡 低（可维护性/体验/风格）。

### 8.1 安全类

| 编号 | 级别 | 位置 | 问题与影响 | 建议 |
|---|---|---|---|---|
| S1 | 🔴 | `UserServiceImpl.java:379,434,472`；`Md5Util.java` | 用户密码使用**无盐 MD5**；`Md5Util` 的加盐方法未被使用；默认 `admin_user/admin_user` 且 hash 内置在 `gost.sql` | 改用 BCrypt/Argon2 + 随机盐；首次登录强制改密在服务端拦截 |
| S2 | 🔴 | `LogAspect.java:45-86,98-144`；各 Controller `@LogAnnotation` | 审计日志以 info 级别输出**完整请求参数和返回参数**，登录密码、JWT、节点 secret、流量/配置上报原文都会落盘 | 对敏感字段脱敏/排除；关闭 `/flow/**` 的注解日志 |
| S3 | 🔴 | `WebSocketInterceptor.java:59-63`；`WebSocketServer.java:122-135,430-434` | 管理员 WS 通道只校验 JWT 有效、**不校验角色**；节点广播（系统信息、节点消息）发送给所有 `activeSessions`，普通用户可连接 `/system-info?type=0&secret=<自身token>` 获取所有节点的 IP/CPU/内存/流量数据 | 握手时校验 `role_id==0` 才加入管理员会话集合；节点广播仅发给管理员 |
| S4 | 🔴 | `JwtUtil.java:30` | Token 有效期实际为 **90 天**（注释写 7 天），无刷新/吊销；改密、改用户名、降权后旧 token 仍有效 | 缩短有效期 + 刷新令牌/版本号校验；改密后失效旧 token |
| S5 | 🟠 | `WebMvcConfig.java:19-41`；`WebSocketConfig.java:30` | CORS 全开放 `*`；WS 允许所有 Origin；节点 secret/JWT 走 URL query，会被 Nginx `access_log`（`$request`）记录 | 限制 Origin；凭据改走 Header 或 Sec-WebSocket-Protocol；Nginx 日志脱敏 |
| S6 | 🟠 | `FlowController.java:176-203`；`WebSocketServer.java:145-172`；`traffic_reporter.go:54-74` | 加密是“尽力而为”：加密器创建失败、解密失败、未加密均回退明文；`timestamp` 未校验，无防重放 | 强制加密模式；校验时间窗与 nonce 缓存 |
| S7 | 🟠 | `OpenApiController.java:23-76` | 订阅查询接口用 GET + query 传 `user/pwd`（明文密码），易被日志/代理记录 | 改为 POST + 认证头/签名 |
| S8 | 🟠 | `GlobalExceptionHandler.java:35-39` | 任意异常把 `e.getMessage()` 直接返回前端，可能泄露 SQL/路径/内部状态 | 对外返回通用错误，详细信息只写日志 |
| S9 | 🟡 | `CaptchaController` / `UserServiceImpl.java:134-139` | 验证码默认关闭；`/captcha/check` 公开；无登录失败次数限制/锁定 | 增加登录限流、失败锁定；可选强制验证码 |
| S10 | 🟡 | `install.sh:179`；`panel_install.sh:15-21` | 二进制/脚本下载无校验和；CN 走第三方 `ghfast.top` 代理 | 发布 SHA256 并校验；使用官方镜像 |
| S11 | 🟡 | `android-app/.../MainActivity.kt:25,52` | Release 也开启 WebView 调试、允许明文混合内容 | 按 BuildConfig 关闭调试 |
| S12 | 🟡 | `websocket_reporter.go:873` | `SetProtocol` 重写 `config.json` 使用 `0644`，覆盖安装脚本设置的 `0600`（secret 可被本机其他用户读取） | 写文件后 `chmod 0600` |

### 8.2 正确性 / 逻辑缺陷

| 编号 | 级别 | 位置 | 问题与影响 | 建议 |
|---|---|---|---|---|
| C1 | 🔴 | `UserTunnelServiceImpl.java:315,324` | `stopForwardService` 用 `tunnel.getType() == 1` 判断“隧道转发”去删远端服务和链，但常量定义 **1=端口转发、2=隧道转发**；导致删除用户隧道权限时：隧道转发不会删出口 `_tls` 服务与 `_chains`（残留），端口转发反而会调用 DeleteRemoteService/DeleteChains（忽略失败） | 改为 `tunnel.getType() == 2` |
| C2 | 🔴 | `ForwardServiceImpl.java:156-202,228-234` | 仅当“隧道发生变化”时才计算 `permissionResult`；隧道未变时 `permissionResult` 为 null，`updateGostServices` 收到 `limiter=null`，`UpdateService` 生成的配置不再带 `limiter` → **编辑转发（不改隧道）会丢掉限速**；同时 `updateTunnel` 同步刷新转发也走此路径 | 无论隧道是否变化都取 `userTunnel.speedId` 作为 limiter |
| C3 | 🔴 | `FlowController.java:244-314` | 用户总流量超限/到期/停用时 `pauseAllUserServices(userId, name)` 遍历该用户所有转发，但传入的 `name` 始终是**当前上报转发**的服务名，Gost 只暂停了当前服务，其余转发服务仍在运行，但数据库 `status` 全被置 0（状态与实际不一致） | 为每个转发重新构造 `{forwardId}_{userId}_{userTunnelId}` 再暂停 |
| C4 | 🟠 | `ForwardServiceImpl.java:239`；`TunnelServiceImpl.java:198-215` | 编辑转发后无条件 `setStatus(1)`；更新隧道时对全部转发调用 `updateForward` 也会把暂停(0)/异常(-1)状态改回正常，且不会真正恢复 Gost 服务 | 保持原状态；仅在恢复动作时置 1 |
| C5 | 🟠 | `FlowController.java:316-333` | `filterFlowData` 把 `flowType`（1 单向 / 2 双向）直接乘到 D 与 U：单向仍统计双向（×1），双向双向各 ×2；与“单向只算上传”的说明不符，实际是 1x/2x 计费倍率 | 明确语义：单向只计 upload，或改名“计费倍率”并同步 UI |
| C6 | 🟠 | `StatisticsFlowAsync.java:68-75` + `ResetFlowAsync.java:51` | 统计任务在整点 `00:00` 执行，流量重置在 `00:00:05`；重置后下一次统计 `currentTotal - lastTotal` 为负 → 回退为 `currentTotal`，把重置后的累计当作单小时增量，导致 00:00 数据虚高 | 负增量按 `currentTotal` 处理时改为 `max(0, ...)` 或调整任务顺序/记录基准 |
| C7 | 🟠 | `FlowController.java:221-233` | 上报的 forward 不存在时仍按 service 名中的 userId/userTunnelId 继续累加用户流量，且 `flowType` 默认 2、倍率缺失不折算；节点残留服务可能继续计费 | forward 为空直接忽略上报 |
| C8 | 🟠 | `UserServiceImpl.java:302-344` | 修改用户名/密码后旧 JWT 仍有效（90 天），且 token 中 `name` 为旧名，日志/展示可能不一致 | 引入 token 版本或短有效期 |
| C9 | 🟠 | `UserTunnelServiceImpl.java:123-141` | `removeUserTunnel` 捕获删除转发的异常后仍继续删除权限，若 Gost 删除失败会留下无法从面板管理的孤儿服务（虽有 `/flow/config` 对账，但仅按 forward 存在性判断，权限删除后 forward 已删可清） | 记录并返回部分失败；依赖对账任务兜底 |
| C10 | 🟡 | `TunnelServiceImpl.java:194-220` | 更新隧道先更新 DB 再同步转发，无事务；部分转发同步失败仅返回提示，已更新状态不回滚 | 使用 `@Transactional` 或先校验后更新 |
| C11 | 🟡 | `ForwardServiceImpl.java:945-976` | 端口分配失败抛 `RuntimeException`（由全局处理器返回 code=-2），与其它方法 `R.err` 风格不一致 | 返回错误对象 |
| C12 | 🟡 | `OpenApiController.java:56-71,80-82` | 参数命名 `buildSubscriptionHeader(upload, download, ...)` 调用时实参顺序为 `outFlow, inFlow` 且内部格式化又互换，最终输出正确但极易误改；`expTime` 若为 null 会 NPE | 重命名参数并加空值保护 |
| C13 | 🟡 | `UserServiceImpl.java:197-200`；`user.tsx:185-189` | 前端传 `current/size/keyword` 做分页搜索，后端 `getAllUsers` 忽略全部参数直接返回全量用户 | 后端实现分页/搜索或前端改为本地过滤 |
| C14 | 🟡 | `JwtUtil.java:104-107` | 签名比较使用 `String.equals`（非恒定时间） | 使用 `MessageDigest.isEqual` |
| C15 | 🟡 | `FlowController.java:316-333` | `trafficRatio` 若为 null（历史数据/异常）会 NPE，被全局异常捕获返回 -2 | 空值兜底 |
| C16 | 🟡 | `ViteConfigController.java:24-32` vs `WebMvcConfig.java:57-63` | `/config/list` 注释称“无需权限”，实际不在放行列表，需登录；`/config/get` 无需登录即可按 name 读取任意配置 | 统一设计并加配置键白名单 |
| C17 | 🟡 | `WebSocketServer.java:122-135` | 节点上报消息（含系统信息）会被广播给所有其它会话（含其它节点与普通用户），消息量随在线会话数放大 | 仅向管理员广播并过滤节点类型 |
| C18 | 🟡 | `CheckGostConfigAsync.java:68-92` | 孤儿服务判断只看 forward 是否存在；服务名按 `_` 切分，若用户/隧道命名规则变化会失效；`tls` 只删远端服务，若 `forward` 被删除但入口 `_chains` 已清、出口 `_tls` 清，逻辑正确 | 保持命名约束并加注释/校验 |

### 8.3 健壮性 / 并发 / 性能

| 编号 | 级别 | 位置 | 问题与影响 | 建议 |
|---|---|---|---|---|
| P1 | 🟠 | `WebSocketServer.java:438-492` | `send_msg` 同步阻塞最多 10 秒；删除/清理一次转发或隧道要串行发 2-3 条命令（最坏 30 秒），`/flow/config` 的异步清理还会逐个下发；并发请求同一节点无排队，可能交错 | 改为异步事件/批量命令；缩短超时或按节点串行队列 |
| P2 | 🟠 | `FlowController.java:343-381`；`StatisticsFlowAsync.java:58-63`；`TunnelServiceImpl.java:617-623` | 流量锁 Map 永不清理（键为业务 ID，量级可控但长期运行仍增长）；统计任务每用户一次 `getOne`（N+1）；隧道列表每个隧道查一次节点（N+1） | 用有界缓存/过期清理；批量查询 |
| P3 | 🟠 | `ForwardServiceImpl.java:118-129,1329-1373` | 管理员转发列表全量返回无分页；端口分配每次加载节点下全部隧道与转发（O(T+F)），创建并发时存在端口竞态（无数据库唯一约束/事务锁） | 加索引/唯一约束与分布式锁或事务串行化 |
| P4 | 🟠 | `FlowController.java:138-159` + `LogAspect` | 每个服务每 5 秒一次流量上报，`@LogAnnotation` + 手工 `log.info` 双份日志，日志量巨大 | 降级为 debug/采样；关闭该接口的注解日志 |
| P5 | 🟡 | `StatisticsFlowAsync.java:33-88` | 每小时删除 48h 前数据并逐用户写入，未分批；用户量大时内存与 DB 压力高 | 分批处理 |
| P6 | 🟡 | `go-gost/x/socket/websocket_reporter.go:1020` | 每 2 秒采集系统信息调用 `cpu.Percent(time.Second,false)` 阻塞 1 秒，导致 2 秒周期实际被拉长/抖动 | 改为后台持续采样或缩短采样间隔 |
| P7 | 🟡 | `go-gost/x/socket/websocket_reporter.go:216-249` | 节点仅支持 `ws://`（无 wss），面板地址要求不要套 CDN/不支持 https；凭据在 URL | 支持 wss 与 Token 头 |
| P8 | 🟡 | `go-gost/x/socket/service.go:278-291` | Pause 后未从 registry 注销（只 Close），若期间有 UpdateService 会对已关闭服务操作；HTTP 版 pause 甚至未 Close | 统一为“注销+关闭+标记”状态机 |
| P9 | 🟡 | `vite-frontend/src/api/network.ts:46-64` | token 失效判断依赖后端 msg 精确文案，后端改文案即失效；`handleTokenExpired` 硬跳 `/` 丢失当前路由 | 以 code 为准；记录返回地址 |
| P10 | 🟡 | `vite-frontend/vite.config.ts:19-25` | 关闭压缩与 treeshake，产物巨大（IPA 中可见 ~17MB 资源）；移动端需另行构建且仓库未提供脚本 | 恢复压缩；补充移动端构建脚本/文档 |

### 8.4 可维护性

- **大文件/职责集中**：`ForwardServiceImpl`(1,511)、`TunnelServiceImpl`(866)、`UserServiceImpl`(843)、`forward.tsx`(2,160)、`user.tsx`(1,452) 等；建议拆分领域服务与 UI 组件。
- **重复实现**：AES 加密器缓存存在 3 份（`WebSocketServer.cryptoCache`、`FlowController.CRYPTO_CACHE`、`EncryptionConfig.CRYPTO_CACHE`，后者整体未使用）；服务名构造逻辑分散在 5 个类；诊断结果内部类在 Forward/Tunnel 各写一份。
- **死代码/调试残留**：
  - `HttpUtils` 空类；`EncryptionConfig` 未被引用；`Md5Util` 加盐方法未用；
  - `CheckGostConfigAsync.syncLimiters`、`SpeedLimitServiceImpl.validateTunnel`、`UserTunnelServiceImpl.isEnabledAndHasExpTime` 未调用；
  - `TunnelServiceImpl.java:197` `System.out.println("123123")`、`CheckGostConfigAsync.java:46,178` 调试打印、`WebSocketInterceptor.java:45` `System.out.println`；
  - 前端 `checkNodeStatus`、`getTunnelById` 指向不存在的后端接口。
- **版本号硬编码**：`1.4.3` 出现在脚本/Compose/Workflow/`NodeServiceImpl.buildInstallCommand`/`site.ts`；`1.2.4` 在 `go-gost/main.go`；`3.1.0` 在 `version.go`；`1.0.3` 在 `site.ts`；升级时容易遗漏。
- **注释与实现漂移**：`BaseEntity.status`、`JwtUtil` 有效期注释、`FlowDto` 字段注释（u/d 实际语义相反）、`SpeedLimitServiceImpl.convertBitsToMBps`（实际是 Mbps→MB/s）、`UserPackageDto.UserInfoDto.name` 未赋值、`ViteConfigController` 注释与拦截器不一致。
- **测试**：后端仅空测试 `AdminApplicationTests`；Android/iOS 为模板测试；无前端单测/E2E；无数据库迁移框架（迁移 SQL 内嵌在 `panel_install.sh`），存在 schema 漂移（`statistics_flow.id` int vs bigint、`tunnel.traffic_ratio` decimal(10,1) vs (5,1)）。
- **Go 依赖形态**：`x/` 直接内嵌 497 个文件并 `replace`，上游升级/同步成本高；定制点缺少单独标记，后续对比上游困难。

---

## 九、总结

### 9.1 亮点

1. **架构清晰**：控制面（WebSocket 命令）、数据面（HTTP 流量/配置上报）、管理面（REST + JWT）分离明确，节点端对每条命令有统一响应与 `requestId` 关联。
2. **端到端加密互通**：Java `AESCrypto` 与 Go `crypto.AESCrypto` 均为 `SHA-256(secret) + AES-256-GCM + Base64(nonce||ciphertext)`，实现一致。
3. **流量计费并发处理较扎实**：数据库层 `in_flow = in_flow + ?` 原子更新 + 按 ID 分段锁，避免读改写竞态；节点上报成功后重置已报计数，避免重复计费。
4. **节点侧可靠性设计**：服务批量操作两阶段校验与失败回滚；暂停/恢复带 `paused` 标记与 `tcpkill` 强制断流；配置上报对账清理孤儿配置。
5. **前端体验完善**：PC/H5 自适应、WebView 壳与面板地址管理、拖拽排序、导入导出、实时节点监控、验证码、暗色模式防闪屏、到期提醒。
6. **工程化完整**：多架构镜像与二进制发布流水线、一键安装/更新/迁移/备份脚本、IPv4/IPv6 双 Compose。

### 9.2 优先修复建议（按影响排序）

1. **修复 C1**（`UserTunnelServiceImpl.stopForwardService` 的 `type==1` 应为 `2`）——否则删除隧道权限会残留出口服务/链。
2. **修复 C2**（编辑转发丢限速）——每次更新都携带 `userTunnel.speedId` 作为 limiter。
3. **修复 C3**（流量超限只暂停当前服务、却把其它转发状态置 0）——按转发逐一构造服务名暂停。
4. **修复 S3**（普通用户可接入管理员 WS 通道获取全节点信息）——握手强制 `role_id==0`，广播只发管理员。
5. **修复 S2/S4/S1**（日志明文敏感信息、90 天不可吊销 token、无盐 MD5 密码）——脱敏日志、缩短 token 并加版本、升级密码哈希。
6. **修复 C4**（编辑/更新隧道把暂停状态改回正常）。
7. **修复 C6**（统计与重置任务时序导致的流量图表虚高）与 **C5**（单/双向计费语义）。
8. **补全移动端可复现构建**（assets/index.html 与移动端 base 配置），并在 `vite.config.ts` 恢复压缩。
9. **整理死代码与版本号常量**，为 Go 定制点加注释，逐步补充关键路径测试（端口分配、计费、暂停/恢复、权限校验）。

---

*报告完。遍历过程中未对仓库做任何修改；所有行号以当前工作区文件为准。*
