# 部署说明

本目录放的是「怎么把它跑起来」的脚本。设计取舍、网络拓扑、备份策略这些在
[`../docs/部署架构设计.md`](../docs/部署架构设计.md)，这里只讲操作。

## 目录里有什么

| 文件 | 用途 |
| --- | --- |
| **`install.sh`** | **一键安装 / 体检。新环境从这里开始** |
| `start.sh` | 启动后端（可选带前端 dev server） |
| `stop.sh` | 停止。`backend` 只停后端；`--all` 连 MySQL/Redis 容器一起停 |
| `status.sh` | 一眼看全：容器、后端、前端、原生 Agent 装没装 |
| `install-service.sh` | 注册/卸载 systemd 用户服务（开机自启） |
| `autopull.sh` | 定时拉代码并重启（配合 systemd timer） |
| `docker-compose.yml` | MySQL 8.0 + Redis 7 |
| `.env.example` | 环境变量模板，复制成 `.env` 后填 |
| `identity/` | 小明的人格模板（`profile/personality/rules.md`），`install.sh` 首次部署时复制到 `~/ai-hub/identity/` |

## 新环境一键部署

```bash
bash deploy/install.sh --check    # 先体检，什么都不改，只看缺什么
bash deploy/install.sh            # 真装（会 sudo 装依赖、生成 .env、建库、构建、启动）
```

它会自动分辨两种环境：

| | WSL2 + Docker Desktop | 纯 Linux 服务器 / 云主机 |
| --- | --- | --- |
| MySQL / Redis | `docker compose` 起容器 | 有 Docker 就用容器，没有就用本机已装的 |
| 模型出口 | 可走本机 magpie（`127.0.0.1:3425`） | 必须直连 `api.deepseek.com`，检测到指向本机 magpie 会直接拦下 |

常用参数：`--skip-agents`（不装三个编码 Agent）、`--skip-frontend`（不构建前端）、
`--native-db`（强制用本机 MySQL/Redis）、`-y`（不确认）。脚本是**幂等**的，
重复跑不会覆盖你填过的 `.env` 和改过的人格文件。

## 首次部署（手工分步）

想自己控制每一步的话：

```bash
# 1. 依赖（一次性）
sudo apt install -y openjdk-21-jdk maven nodejs npm git
npm config set prefix ~/.npm-global
echo 'export PATH="$HOME/.npm-global/bin:$PATH"' >> ~/.bashrc && source ~/.bashrc

# 2. 三个代码 Agent
npm i -g @anthropic-ai/claude-code @openai/codex opencode-ai

# 3. 配置
cp deploy/.env.example deploy/.env
chmod 600 deploy/.env          # 里面有数据库密码
vi deploy/.env                 # 至少填 MYSQL_ROOT_PASSWORD、JWT_SECRET、DEEPSEEK_API_KEY

# 4. 人格文件（不建的话小明能说话但没有性格和规则，界面上看不出来）
mkdir -p ~/ai-hub/identity
cp deploy/identity/*.md ~/ai-hub/identity/

# 5. 起数据库（需要 Windows 上的 Docker Desktop 在跑）
cd deploy && docker compose --env-file .env up -d && cd ..

# 6. 构建 + 启动
mvn -DskipTests package
bash deploy/start.sh

# 7. 验证
bash deploy/status.sh
curl -s http://127.0.0.1:18080/api/health
```

`/api/health` 返回 `"database":"UP"` 才算起来了。返回 UP 但页面登不进去，
说明表结构没建好 —— 看 `~/ai-hub/runtime/hub.log` 里 Flyway 有没有报错。

## 开机自启

WSL 默认不跑 systemd。先确认 `/etc/wsl.conf`：

```ini
[boot]
systemd=true
```

改完在 **Windows** 里执行 `wsl --shutdown`，再进 WSL。然后：

```bash
bash deploy/install-service.sh
systemctl --user start aihub-hub
```

脚本会顺手 `loginctl enable-linger`。**这一步不能省**：用户级服务默认在你
关掉终端时被停掉，WSL 里关窗口是最常见的操作，不开 linger 等于没有自启。

## 为什么服务用用户级而不是系统级

- 装系统级要 sudo，而部署脚本不该要求 sudo；
- Agent 执行依赖当前用户的 `HOME`、npm 全局目录、`deploy/.env` 的 600 权限；
- 系统级会跑成 root，工作区里所有文件被改成 root 属主，之后人就改不动了。

## Windows 重启后要做什么

WSL 里的一切（MySQL、Redis、Hub）都依赖 Windows 侧的 Docker Desktop。
Windows 重启后如果 Docker Desktop 没有自动启动，`docker info` 会失败，
Hub 起来也连不上库，表现是 `/api/health` 返回 `"database":"DOWN"`。

处置：

1. 启动 Docker Desktop，等托盘图标变绿；
2. `bash deploy/status.sh` 确认三个容器 `Up`；
3. 容器没起来就 `cd deploy && docker compose --env-file .env up -d`；
4. Hub 是 systemd 服务的话它自己会重试（`Restart=on-failure`，间隔 15 秒，
   5 次后放弃）—— 放弃后手动 `systemctl --user start aihub-hub`。

## 常见问题

**`docker-credential-desktop.exe: exec format error`**
`~/.docker/config.json` 里的 `credsStore` 指向 Windows 程序，WSL 执行不了。
`start.sh` / `status.sh` / `stop.sh` 已经统一 `export DOCKER_CONFIG=$HOME/ai-hub/config/docker`
绕开它。手动敲 docker 命令时也要带上这个变量。

**`mvn package` 或 `mvn test` 之后后端崩了（`NoClassDefFoundError`）**
Maven reactor 会重写 `hub-server/target/*.jar`，而正在运行的 JVM 已经把这个 jar 打开着。
已经加载进内存的类不受影响，**没加载过的类**就去读这个已经被换掉的 jar，
于是报 `NoClassDefFoundError: Lifecycle$SingleUse`、
`ClassNotFoundException: DomainClassConverter$ToEntityConverter` 之类，且报错的类看起来毫不相干。

`mvn test` 也会触发：`spring-boot-maven-plugin:repackage` 没绑 phase，默认就在 `package` 阶段，
跑 reactor 里的测试同样会走到。所以**跑完测试也要重启**，不只是跑完 `mvn package`。

排查方法：比较 jar 的修改时间和进程的启动时间，前者更晚就是它。

```bash
ls -l --time-style=+%H:%M:%S hub-server/target/hub-server-0.1.0-SNAPSHOT.jar
ps -o lstart= -p "$(pgrep -f hub-server-0.1.0-SNAPSHOT.jar)"
```

恢复三步（**装了 systemd 服务时只做最后一行**——前两行是给没装服务的机器用的，
装了服务还去 `pkill` + `setsid nohup` 会造出不受 systemd 管的野进程，
之后 unit 永远 failed 而网站却是好的）：

```bash
# 只在没装 systemd 服务时：
# pkill -f "hub-server-0.1.0"
# rm -f ~/ai-hub/runtime/hub.pid
systemctl --user restart aihub-hub        # 装了服务：就这一行
# 没装服务时：
# setsid nohup bash deploy/start.sh backend > /tmp/boot.log 2>&1 < /dev/null &
```

判断自己是哪种情况：

```bash
systemctl --user cat aihub-hub.service >/dev/null 2>&1 && echo "装了服务，用 systemctl" || echo "没装，用 start.sh"
bash deploy/status.sh    # 会直接告诉你进程是不是受 systemd 管辖
```

## 前端为什么跑 preview 而不是 dev server

`deploy/start.sh frontend` 与 `aihub-frontend.service` 跑的都是 `npm run preview`
（`vite preview`，服务 `frontend/dist` 里的构建产物），不是 `npm run dev`。

三条理由，都是踩出来的：

1. **改了代码要真的生效**：dev server 现编译源码，所以"我 build 过了"和
   "用户看到的是 build 结果"不是一回事。实测 `frontend/dist` 停在 12-04 21:31，
   而线上跑的是 dev server —— 两边早就不是一份东西了。
2. **端口不能漂**：vite 默认"端口被占就自动 +1"，实测漂到过 15174。
   而 `status.sh`、用户书签、隧道全写死 15173，一漂就全都在看空气。
   所以 `package.json` 里的 preview 脚本带 `--strictPort`：宁可起不来也不换端口。
3. **dev server 带只该在开发时存在的中间件**：`vite.config.ts` 里的 `/__seed.html`
   会自动登录并把令牌写进 localStorage，那是截图验证用的，不该出现在门户上。

代价：**改前端源码后必须重新 build**。`start.sh frontend` 发现
`frontend/dist/index.html` 不存在时会自动 build，但改了源码它不会自动重建
（判断"源码变了没有"需要另一套逻辑，而构建要 30 秒，不适合每次启动都跑）。
所以改完前端请显式执行：

```bash
cd frontend && npm run build        # 或
bash deploy/start.sh frontend       # 只有在 dist 不存在时才会自动 build
```

想让 `aihub-frontend.service` 重启后拿到新产物，跑完 build 再
`systemctl --user restart aihub-frontend`。

**内存越用越少**
早期版本 `AcpClient.close()` 只杀 `bash`，node 子进程被 init 领养后永久泄漏
（实测积到 68 个、5.6 GB）。已修（`process.descendants()` 抓快照后逐个杀）。
判断有没有历史残留：

```bash
ps -eo pid,ppid,cmd | grep "[c]odex-acp" | awk '$2 == 1 {print $1}'
```

`ppid == 1` 的才是孤儿，可以杀；`ppid` 是活着的 `hub-server` 的是正常工作进程。

**改完 Java 代码没生效**
`start.sh` 里的 jar 是构建产物，改源码必须 `mvn -DskipTests package` 再重启。

## 换机器 / 换用户名后为什么能直接用

库里有几处**绝对路径**（`agent_registry.executable_path` / `acp_command` /
`acp_adapter_path` / `work_dir`，`hub_identity` 的三条 `*_path`），
Flyway 种子里写的是当初那台机器的 `$HOME`。换台机器直接还原数据库，
这些路径全是死的，表现是两个：

- 三个 Agent 全部 `NOT_INSTALLED`，点"重新发现"也没用；
- 小明能说话，但没有性格、不守规则（人格 md 读不到只打一行 warn）。

所以后端启动时跑一个 `PathSelfHealRunner`（`hub-monitor`，`@Order(-2)`，
排在清理孤儿进程和 Agent 探测之前），把这些路径按当前机器重算一遍。

规则是**保守**的：只有「旧路径确实不可用」**且**「按当前 home 推出的新路径确实可用」
才改写，两边都不行就只打一条 warn、不动数据 —— 你手工配过的路径不会被冲掉。
`ai-hub` 数据目录跟 `AI_HUB_HOME` 走，`.npm-global` 永远跟 `$HOME` 走，
这两个根是分开算的。启动日志里搜「路径自愈」能看到它改了什么。

已经有的身份**不会**因为人格文件丢失而自动重建（`createForUser` 只在身份行
不存在时执行），所以 `install.sh` 会在首次部署时把 `deploy/identity/*.md`
复制过去；手工部署记得自己也复制一份。

## 登录账号

`admin / admin123`。首次进去到「用户管理」里改掉，并给每个成员建账号、
绑定各自的微信号（一人一个 AI 总管）。

## 端口

| 端口 | 谁 |
| --- | --- |
| 18080 | Hub 后端 |
| 15173 | 前端 dev server |
| 13306 | MySQL（容器内 3306，宿主映射到 13306） |
| 16379 | Redis（容器内 6379，宿主映射到 16379） |
| 3425 | magpie 本地网关（**跑在 Windows 侧**，WSL 靠 localhost 转发访问） |

MySQL / Redis 映射到非默认端口是因为 Windows 上常有现成的 MySQL 和
redis-server 占着 3306/6379。
