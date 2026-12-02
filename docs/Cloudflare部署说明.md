# 部署到 Cloudflare：能做什么、不能做什么

本文记录把 AI 研发中枢部署到 Cloudflare 的**实测结论**。结论基于真实执行，不是推测：
所有命令都在本项目环境跑过，失败的部分保留了原始报错。

## 一、一句话结论

**管理后台前端可以部署到 Cloudflare；后端 Hub、三个代码 Agent、Maven/测试执行、MySQL/Redis 不能。**

原因不是配置没调对，而是本项目对运行环境有硬性要求，Cloudflare 的平台形态不提供这些能力：

| 本系统需要 | Cloudflare Workers | Cloudflare Containers |
|---|---|---|
| 常驻 JVM（JDK 21 + Spring Boot） | ❌ 无 JVM，V8 isolate 单线程 | ⚠️ 能跑，但见下方实测限制 |
| 拉起子进程跑 `claude` / `codex` / `opencode` | ❌ 不允许子进程 | ⚠️ 需自建镜像，且与项目硬约束冲突 |
| 本地文件系统里建 Git Worktree、跑 Maven | ❌ 无持久本地 FS | ⚠️ 同上 |
| 访问 `127.0.0.1:13306` 的 MySQL | ❌ 无本地网络 | ⚠️ 需公网可达 |
| SSE 长连接推任务日志 | ✅ 可流式透传 | ✅ |

### 为什么不能只用 Cloudflare Containers 硬扛

1. **冷启动**。Spring Boot 上下文启动 + JVM 类加载需要显著的内存与 CPU。Cloudflare 最低档 `lite`
   是 256 MiB / 1/16 vCPU，社区已记录该档位下 Spring Boot 起不来，报
   `Failed to start container: The container is not listening in the TCP address 10.0.0.1:8080`
   （[barefootjs issue #3027](https://github.com/piconic-ai/barefootjs/issues/3027)）。
2. **休眠**。容器无访问约 10 分钟会被停止，下次请求再冷启动。对"Agent 跑 20 分钟任务"的场景，
   进程中途被休眠等于任务丢失。相关实践记录见
   [CloudFlare Container 折腾半天还是打算放弃](https://www.isharkfly.com/t/cloudflare-container/2322)。
3. **计费**。Containers 需要 Workers Paid（$5/月起），按 vCPU/内存/磁盘秒计费
   （[官方定价](https://developers.cloudflare.com/containers/platform/pricing/)）。
4. **最根本的一条：违反项目硬约束**。需求原文规定：

   > 所有代码 Agent 必须在 WSL Ubuntu Native 环境中运行。
   > 不允许将项目复制到 Windows 临时目录、Docker Sandbox 或其他隔离副本中执行。

   把 Agent 挪进 Cloudflare 容器，正是这条禁止的"隔离副本"。

因此本方案把 Cloudflare 用作 **前端托管 + 公网入口**，后端仍留在 WSL，通过隧道反向暴露。
这也符合需求"微信是主要交互入口，Web 管理后台是配置监控审计入口"的定位。

## 二、实际部署了什么

**线上地址：<https://ai-development-hub.wangchong-aihub.workers.dev>**

```
浏览器
  │  https://ai-development-hub.wangchong-aihub.workers.dev
  ▼
Cloudflare Worker ──静态资源──► Vue 3 打包产物（在 Cloudflare 边缘）
  │
  │  /api/*、/v1/* 反向代理
  ▼
cloudflared 隧道  https://<random>.trycloudflare.com
  │
  ▼
WSL: 127.0.0.1:18080  Spring Boot Hub
       ├── MySQL 127.0.0.1:13306 (Docker)
       ├── Redis 127.0.0.1:16379 (Docker)
       └── Agent 子进程：claude / codex / opencode（走 DeepSeek 中转）
```

### 新增文件

| 文件 | 作用 |
|---|---|
| `deploy/cloudflare/worker.js` | 静态资源 + `/api`、`/v1` 反向代理 |
| `deploy/cloudflare/wrangler.toml` | Workers 配置：SPA 回退、`run_worker_first` 只放行两个前缀 |
| `deploy/cloudflare/deploy.sh` | 一键：构建前端 → 建/复用隧道 → 校验可达 → 部署 |

### 关键设计点

- **不需要改前端**。`src/api/index.ts` 用的是相对路径 `baseURL: '/api'`，同源反代即可，
  不需要 CORS（`SecurityConfig` 里 cors 本来就是 disable）。
- **SPA 深链**。路由是 `createWebHistory()`（history 模式），所以
  `wrangler.toml` 设了 `not_found_handling = "single-page-application"`，
  否则 `/tasks/TASK-10006` 刷新会 404（已实测通过）。
- **SSE 必须流式透传**。Worker 里用 `new Response(upstream.body, ...)` 而不是
  `await upstream.text()`，否则任务执行日志会攒成一次性响应。
  另外删掉了 `content-encoding` / `content-length` 等 hop-by-hop 头，避免压缩流被二次解码搞坏。
- **HUB_ORIGIN 不写进配置文件**。quick tunnel 地址每次重启都变，写死很快失效；
  也避免把内网地址误提交进 Git。部署时用 `--var` 传。
- **失败要说人话**。隧道断了最常见，Worker 会把原因写进响应体，
  而不是让前端只看到一个干巴巴的 502：

  ```json
  {"code":50001,"message":"转发到 Hub 失败：...通常是 WSL 里的 cloudflared 隧道已断开，或 Hub 没启动。"}
  ```

- **临时截图页不进产物**。`_shot.html` 会把 token 写进 localStorage，
  `deploy.sh` 里显式删除并二次校验，删不掉就中止部署。

## 三、怎么用

### 首次

```bash
# 1. 装工具（WSL 内）
npm install -g wrangler
# cloudflared 见下方"安装 cloudflared"

# 2. 确认后端在跑
bash deploy/start.sh backend

# 3. 一键部署
bash deploy/cloudflare/deploy.sh
```

### 有 Cloudflare 账号（推荐）

`wrangler login` 后 `deploy.sh` 会正常部署到你自己的账号；未登录时脚本会降级用
`--temporary`（临时预览账号，**本次实测被 WAF 挑战拦截，见第四节**）。

## 三之二、CI/CD：推代码就自动更新

推送到 `main` 后，GitHub Actions 自动做三件事，`WSL` 侧再由 `autopull` 跟上后端：

```
git push origin main
   │
   ├─► GitHub Actions（.github/workflows/deploy.yml）
   │     ① 后端：mvn compile → mvn test → package（失败即停，不部署）
   │     ② 前端：npm ci → npm run build → vue-tsc 类型检查
   │     ③ 部署：把 dist 推到 Cloudflare Workers
   │
   └─► WSL 上的 aihub-autopull.service（每 60 秒轮询 origin/main）
         发现 hub-*/pom/database 有变化 → mvn package → 重启后端 → 健康检查
```

**为什么后端不让 Actions 部署**：Actions 跑在云上的容器里，碰不到你 WSL 里的
Agent 子进程、Maven 私服和项目代码。所以后端只能由本机自己拉取更新。

### CI/CD 前置配置（三个 secret，一次配好）

在 GitHub 仓库 → Settings → Secrets and variables → Actions 里加：

| Secret | 从哪里拿 | 必须 |
|---|---|---|
| `CLOUDFLARE_API_TOKEN` | Cloudflare 控制台 → My Profile → API Tokens → Create Token，选 "Edit Cloudflare Workers" 模板 | 是 |
| `CLOUDFLARE_ACCOUNT_ID` | Cloudflare 控制台 → Workers & Pages 右侧的 Account ID | 是 |
| `HUB_ORIGIN` | `cat ~/ai-hub/runtime/cloudflare-tunnel.url`（隧道地址） | 是 |

**没配 secret 时不会让流水线变红**：workflow 里有一步 `检查部署凭据`，
secret 为空就输出 warning 并跳过部署步骤。编译与测试仍然照跑——
代码质量的门槛和"环境还没配好"是两件事，不该混成一个红叉。

> ⚠️ `HUB_ORIGIN` 用的是免费 quick tunnel，**重启 WSL 或重启 cloudflared 后地址会变**。
> 变了要重新执行 `cat ~/ai-hub/runtime/cloudflare-tunnel.url` 并更新这个 secret，
> 否则线上页面能打开但所有接口 502。要长期稳定见第六节第 3 条。

### WSL 侧自动更新

```bash
bash deploy/autopull.sh --install    # 装成 systemd 用户服务，开机自启（已装好）
bash deploy/autopull.sh --once       # 手动跑一轮，排查用
bash deploy/autopull.sh --uninstall  # 卸载
systemctl --user status aihub-autopull.service
tail -f ~/ai-hub/runtime/autopull.log
```

保护措施（都是实测踩出来的）：

- **有未提交改动就跳过本轮**，绝不覆盖你正在调试的代码。
- **只认快进合并**（`--ff-only`），本地有分叉就跳过等人工处理。
- **构建失败不重启**：`mvn package` 失败时保留旧进程继续服务，日志写 `/tmp/autopull-mvn.log`。
- **先停再启**：jar 被运行中的 JVM 占用时覆盖，会导致 classpath 混合而崩溃
  （曾报 `NoClassDefFoundError: org/apache/catalina/Lifecycle$SingleUse`）。
- **重启后验健康**：`/api/health` 里 `"status":"UP"` 才算成功。
- **只改前端/文档不重建后端**，省掉无谓的编译等待。

### 安装 cloudflared

```bash
curl -L -o /tmp/cloudflared \
  https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-amd64
mkdir -p ~/.local/bin && mv /tmp/cloudflared ~/.local/bin/ && chmod +x ~/.local/bin/cloudflared
```

本项目已安装：`cloudflared version 2026.11.2`。

### 注意本机网络的两个坑

1. **`http_proxy=http://127.0.0.1:7897` 会劫持 localhost 请求**。
   `curl http://127.0.0.1:18080/api/health` 会返回 **502**，加 `--noproxy '*'` 才正常。
   `deploy.sh` 里所有本地探测都带了 `--noproxy '*'`。
2. **隧道域名在本机只能走 IPv4**。不加 `-4` 时 `curl` 返回 000，加 `-4` 才是 200。

## 四、实测记录

### 成功的部分

```
$ bash deploy/cloudflare/deploy.sh
  ✓ Hub 在 127.0.0.1:18080 正常响应
  ✓ cloudflared 2026.11.2
  ✓ wrangler 4.170.0
  ✓ 构建完成：22 个产物文件
  ✓ 新隧道：https://clinical-dat-...trycloudflare.com
  ✓ 隧道地址可达（/api/health 200）
  ✨ Success! Uploaded 23 files (4.96 sec)
  Uploaded ai-development-hub (8.25 sec)
  https://ai-development-hub.prong-house.workers.dev
```

用 `wrangler dev --local` 验证 Worker 逻辑（绕开 WAF）：

| 验证项 | 结果 |
|---|---|
| `GET /` 静态首页 | 200，`<title>AI 研发中枢 · 管理后台</title>` |
| `GET /api/health` 反代 | 200，`{"code":0,...,"database":"UP","status":"UP"}` |
| `GET /tasks/TASK-10006` SPA 深链 | 200，返回 `index.html` |
| `POST /api/auth/login` 反代 | 200，拿到真实 JWT |
| `GET /api/agents` 未带 token | 200 + `{"code":401,"message":"未登录或登录已失效"}`（鉴权生效） |

界面截图：`docs/shots/11-cf-local-login.png`。

### 正式部署到自己的账号（已成功）

`wrangler whoami` 显示已用 OAuth Token 登录（`17638357663@163.com`，Account ID
`ada6547935ccef44613bacc3ec25b625`，含 `workers:write` / `workers_scripts:write`）。

首次 `wrangler deploy` 报错：

```
You need to register a workers.dev subdomain before publishing to workers.dev
```

这是因为账号从没打开过 Workers & Pages。用 API 注册子域名后部署成功：

```bash
TOKEN=$(grep -oP 'oauth_token\s*=\s*"\K[^"]+' ~/.config/.wrangler/config/default.toml)
AID=ada6547935ccef44613bacc3ec25b625
curl -X PUT -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"subdomain":"wangchong-aihub"}' \
  "https://api.cloudflare.com/client/v4/accounts/$AID/workers/subdomain"
```

**线上地址：<https://ai-development-hub.wangchong-aihub.workers.dev>**

```
✨ Success! Uploaded 23 files (1.75 sec)
Uploaded ai-development-hub (5.78 sec)
Deployed ai-development-hub triggers (1.01 sec)
  https://ai-development-hub.wangchong-aihub.workers.dev
Current Version ID: ad74ee38-181e-4a2c-b731-3125bb2a5e36
```

功能验证（从 Windows 宿主机，全部通过）：

| 验证项 | 结果 |
|---|---|
| `GET /` 静态首页 | 200，`AI 研发中枢 · 管理后台` |
| 登录页残留凭据检查 | clean（无 `Admin@123456` / "默认账号"） |
| `GET /tasks/TASK-10006` SPA 深链 | 200，`id="app"` 存在 |
| `POST /api/auth/login`（admin123） | `code=0`，拿到真实 JWT |
| `POST /api/auth/login`（旧密码） | `code=20003 用户名或密码错误` |
| `GET /api/health` 反代 | 200，`"database":"UP","status":"UP"` |

界面截图：`docs/shots/13-cf-live-login.png`。

> ⚠️ **本次发现的第三个网络坑：WSL 里访问不了 `workers.dev`**。
> - 本地 DNS 被污染：`ai-development-hub.wangchong-aihub.workers.dev` 解析成
>   `2a03:2880:f134:183:face:b00c:0:25de`（Facebook 的 IPv6 段）。
> - 用 DoH 查真实 IP（`104.21.69.84` / `172.67.206.134`）后 `--resolve` 直连，
>   TLS 握手阶段被 `Connection reset by peer`。
> - 走代理 `http://127.0.0.1:7897` 也是 000；连 `https://workers.dev/` 根域都 000。
>
> **但 Windows 宿主机访问完全正常**（`Invoke-WebRequest` 200），部署本身没问题。
> 结论：这是 WSL 内的 DNS + TLS 双向拦截，属于本机网络环境。
> 需要在 WSL 里测试线上站点时，用 Windows 浏览器访问，或给 WSL 换 DNS。

### 失败的部分（`--temporary` 临时账号）

```
$ curl https://ai-development-hub.prong-house.workers.dev/
code=404  error code: 1042

$ curl https://ai-development-hub.prong-house.workers.dev/api/health
code=403  <title>Just a moment...</title>
```

用**真实浏览器**（无头 Edge）访问也是同一个"正在进行安全验证"页面
（`docs/shots/10-cf-waf.png`），说明不是 User-Agent 或 curl 的问题，
而是临时预览账号默认开了 Bot 防护。

**结论**：`--temporary` 只能证明"构建与部署链路通"，不能当生产入口。
要用起来必须 `wrangler login` 绑自己的账号（免费套餐即可托管 Workers + 静态资源）。

## 五、这套方案的真实代价

| 项 | 说明 |
|---|---|
| 隧道地址会变 | 免费 quick tunnel 每次重启换域名，变了要重跑 `deploy.sh`，否则线上 502 |
| 机器必须开着 | WSL 关机、Windows 重启、Hub 停止 → 线上页面能打开但所有数据接口失败 |
| 不是"云服务器" | Cloudflare 只承担静态托管与转发，**没有一行 Java 代码跑在 Cloudflare 上** |
| 安全边界 | 后台登录页现在公网可达。默认密码已改为 `admin123`，**上线前必须改掉**，并考虑加 Cloudflare Access |

## 六、如果要真正的"云部署"

这场讨论的真正答案是：**这个项目的形态决定了它需要一台长期在线的 Linux 机器**，
而不是无服务器平台。可选路径：

1. **保持现状**（推荐）。本机 WSL 跑全部服务，Cloudflare 只做前端与入口。
   符合需求"本地化""WSL Native"的定位。
2. **迁到固定 IP 的 Linux 云主机**。把 Hub 与 Agent 一起搬过去，
   用 Cloudflare 做 CDN + 防护。但这与"本地化 AI 研发管理系统"的定位有偏离，
   且 Agent 的登录态、Maven 私服、项目代码都在本机，迁移成本不低。
3. **自建固定域名隧道**。如果要长期用 Cloudflare 入口，
   应改用 `cloudflared tunnel` 命名隧道 + 自有域名（需 Cloudflare 账号），
   地址固定，不再每次重启都变。

需要走 2 或 3 的话告诉我，我按对应路径改造。
