#!/usr/bin/env bash
# 启动 AI 研发中枢：MySQL/Redis 容器 + Hub 后端 + 前端 dev
#
# 用法：
#   bash deploy/start.sh          # 启动全部
#   bash deploy/start.sh backend  # 只启动后端
#   bash deploy/start.sh frontend # 只启动前端
#
# 带 -fg 后缀的两个是给 systemd 用的前台模式（exec 让真进程接管 pid，
# 后台化的 setsid 版本会让 systemd 以为服务崩了而无限重启）：
#   bash deploy/start.sh backend-fg
#   bash deploy/start.sh frontend-fg
#
# 说明：Agent 与构建 100% 在 WSL Native 执行；Docker 仅承载 MySQL/Redis 数据存储。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
# 后端端口。原来 18080 是散落在 echo 和 curl 里的字面量，
# 加了端口占用检查之后必须有个统一的名字，否则改了端口配置
# 而检查还在看 18080 —— 那种不一致比不检查更坏。
PORT="${HUB_PORT:-18080}"
cd "$ROOT"

RUN_DIR="${HUB_RUN_DIR:-$HOME/ai-hub/runtime}"
mkdir -p "$RUN_DIR"
HUB_LOG="${HUB_LOG:-$RUN_DIR/hub.log}"
FE_LOG="${FE_LOG:-$RUN_DIR/frontend.log}"
HUB_PID_FILE="$RUN_DIR/hub.pid"
FE_PID_FILE="$RUN_DIR/frontend.pid"

TARGET="${1:-all}"

# ---------- 读取凭据（deploy/.env 不入 Git） ----------
if [ -f deploy/.env ]; then
  set -a; source deploy/.env; set +a
else
  echo "⚠ 缺少 deploy/.env，数据库密码将为空。请先: cp deploy/.env.example deploy/.env"
fi
export DB_PASSWORD="${MYSQL_PASSWORD:-${DB_PASSWORD:-}}"
export REDIS_PASSWORD="${REDIS_PASSWORD:-}"
# Docker Desktop 的 credsStore 是 Windows helper，Linux 下不可用，使用项目级空配置
export DOCKER_CONFIG="${DOCKER_CONFIG:-$HOME/ai-hub/config/docker}"

# ---------- 1. 数据存储 ----------
start_storage() {
  echo "▶ 启动 MySQL 8 / Redis 7 容器..."
  if ! docker info >/dev/null 2>&1; then
    echo "✗ Docker 守护进程未运行。请先在 Windows 启动 Docker Desktop 后重试。"
    return 1
  fi
  ( cd deploy && docker compose --env-file .env up -d ) || return 1

  echo -n "  等待容器健康"
  for _ in $(seq 1 30); do
    local s
    s="$(docker ps --filter name=aihub-mysql --filter name=aihub-redis --format '{{.Status}}' | grep -c healthy)"
    if [ "$s" -ge 2 ]; then echo " ✓"; return 0; fi
    echo -n "."; sleep 2
  done
  echo " ✗ 超时（查看: docker logs aihub-mysql）"
  return 1
}

# ---------- 运行形态判定 ----------
# 一条硬规则：只要这台机器上有 systemd 且 unit 已经装好，进程就必须由 systemd 拉起。
# 任何别的地方（手动敲、autopull、旧脚本）都不许再用 setsid nohup 甩后台。
#
# 为什么这条必须硬：setsid 造出来的进程 cgroup 落在 init.scope，不在 unit 里。
# unit 那边启动时看到端口被占，按 RestartPreventExitStatus=78 直接进 failed；
# 而那个野进程还在对外服务 —— 于是「systemctl 说挂了、网站却好用」。
# 实测发生过一次，而且撑了 18 小时没人发现（job 列表里 unit 是 failed，
# health 却是 UP）。这种状态的坏处不是服务不可用，是**所有判断都不可信**：
# 你不知道 restart 到底会不会生效，也不知道下次重启机器之后还剩什么。
have_systemd() {
  command -v systemctl >/dev/null 2>&1 && [ "$(ps -p 1 -o comm= 2>/dev/null)" = "systemd" ]
}

unit_exists() {
  have_systemd && systemctl --user cat "$1" >/dev/null 2>&1
}

# 取某个 pid 的 systemd cgroup 名（形如 aihub-hub.service）
cgroup_of() {
  cat /proc/"$1"/cgroup 2>/dev/null | grep -o 'name=systemd:[^ ]*' | head -1 | sed 's/^name=systemd://'
}

# 清掉「不是本 unit 管的同名进程」。
#
# 判据必须同时满足两条，缺一条都不能杀：
#   1) 命令行匹配这个名字 —— 保证只碰同类服务，不误伤别的程序占着端口；
#   2) cgroup 不在本 unit 里 —— 保证不碰 systemd 自己正管着的进程。
# 第 2 条是安全阀。history 上真出过事故：stop.sh 早期用 pkill -f 按命令行匹配，
# 把 autopull 手动起的那个也杀了，一个都不剩。那次是「杀多了」；
# 而如果不加第 2 条，systemd 重启本服务时会把正在退出的旧实例也掐掉，
# 于是每次重启都自我打断一次。两个方向都错，所以判据要写死成"两条都满足"。
kill_foreign() {
  local pattern="$1" unit="$2" pid cg killed=0
  for pid in $(pgrep -f "$pattern" 2>/dev/null || true); do
    cg="$(cgroup_of "$pid")"
    case "$cg" in
      *"$unit"*) continue ;;   # 本 unit 自己的，不碰
    esac
    echo "  · 发现不受 systemd 管理的同类进程 pid=$pid（cgroup=${cg:-未知}），先停掉它" >&2
    kill "$pid" 2>/dev/null && killed=$((killed + 1))
  done
  if [ "$killed" -gt 0 ]; then
    local waited=0
    while [ "$waited" -lt 15 ] && pgrep -f "$pattern" >/dev/null 2>&1; do
      sleep 1
      waited=$((waited + 1))
    done
    echo "  · 已停 $killed 个（等了 ${waited}s）" >&2
  fi
  return 0
}

# 交给 systemd 起，然后等健康。
#
# 先 reset-failed：unit 处在 failed 时 systemctl start 会被 StartLimit 直接挡回去，
# 报的是 "Start request repeated too quickly"，看着像启动失败，其实是配额用完了。
# 用户敲 start.sh 的意思就是「让它跑起来」，所以这道账要在这里清掉。
start_via_systemd() {
  local unit="$1" name="$2"
  systemctl --user reset-failed "$unit" >/dev/null 2>&1 || true
  echo "▶ 由 systemd 启动 $name（$unit）..."
  if ! systemctl --user start "$unit"; then
    echo "✗ systemctl start $unit 失败。看日志：" >&2
    echo "    journalctl --user -u $unit -n 50 --no-pager" >&2
    return 1
  fi
  if ! wait_health "$3"; then
    echo "✗ $name 起来了但健康检查没过。看日志：" >&2
    echo "    journalctl --user -u $unit -n 50 --no-pager" >&2
    return 1
  fi
  echo "  ✓ $name 已在 systemd 管辖下运行"
}

# 等后端/前端就绪。
#
# 后端探 /api/auth/login 而不是 /api/health：health 在 Boot 早期就能返回
# （控制器已注册、库还没连上也报 UP 的情况见过），而 auth 端点是完整链路。
# 前端只探根路径 —— dev server 起来就有响应，构建产物也一样。
wait_health() {
  local what="${1:-backend}" label url tries i
  if [ "$what" = "frontend" ]; then
    label="前端"; url="http://127.0.0.1:15173/"; tries=30
  else
    label="后端"; url="http://127.0.0.1:${PORT}/api/auth/login"; tries=60
  fi
  echo -n "  等待${label}就绪"
  for i in $(seq 1 "$tries"); do
    if curl -s -o /dev/null -m 2 "$url" 2>/dev/null; then
      echo " ✓"
      return 0
    fi
    echo -n "."
    sleep 2
  done
  echo " ✗"
  return 1
}

# ---------- 2. 后端 ----------
start_backend() {
  # 装了 unit 就一律走 systemd。这条路以前是 setsid nohup 甩后台，
  # 正是野进程的来源；现在改成委托，让"手动启动"和"systemd 启动"是同一件事。
  if unit_exists aihub-hub.service; then
    # 端口被野进程占着时 systemd 会按 78 退出，所以进 systemd 之前先清场。
    # kill_foreign 只会碰"jar 名匹配且不在本 unit cgroup 里"的进程，
    # systemd 自己管的旧实例不会被误杀。
    kill_foreign 'hub-server-0.1.0-SNAPSHOT.jar' aihub-hub.service
    start_via_systemd aihub-hub.service 后端 backend
    return $?
  fi
  if pgrep -f 'hub-server-0.1.0-SNAPSHOT.jar' >/dev/null 2>&1; then
    echo "▶ 后端已在运行 (pid=$(pgrep -f 'hub-server-0.1.0-SNAPSHOT.jar' | head -1))"
    return 0
  fi
  if [ ! -f hub-server/target/hub-server-0.1.0-SNAPSHOT.jar ]; then
    echo "✗ 后端 jar 不存在，请先执行: mvn -DskipTests package"
    return 1
  fi
  echo "▶ 启动后端 (${PORT})..."
  echo "  ! 本机没有装 aihub-hub.service，只能后台启动 —— 这样起来的进程不在 systemd 管辖内，"
  echo "    重启机器不会自愈，而且一旦以后装了 unit，它会占着端口让 unit 永远 failed。"
  echo "    想要开机自启请执行： bash deploy/install-service.sh backend" >&2
  # setsid：让进程脱离当前终端会话，关闭终端/退出 SSH 不会带走服务
  setsid nohup java -jar hub-server/target/hub-server-0.1.0-SNAPSHOT.jar \
    > "$HUB_LOG" 2>&1 < /dev/null &
  # 注意：这里的 $! 是 setsid 的 pid，不是 java 的。
  # setsid 打开新会话后就自己退了，所以写进 pid 文件的会是个已死的进程。
  # 真正要用 pid 的地方（stop.sh）是按 jar 名匹配的，不依赖这个文件；
  # systemd 那条路走 backend-fg，也不依赖它。留着只是为了人工查看方便，
  # 所以这里回填一个真实 pid，免得文件里的值骗人。
  sleep 1
  REAL_PID=$(pgrep -f 'hub-server-0.1.0-SNAPSHOT.jar' | head -1)
  echo "${REAL_PID:-$!}" > "$HUB_PID_FILE"

  if wait_health backend; then
    echo "  (pid=$(cat "$HUB_PID_FILE"))"
    return 0
  fi
  echo " ✗ 启动失败，日志尾部："
  tail -30 "$HUB_LOG"
  return 1
}

# 前台模式，给 systemd 用（Type=simple）。
#
# 为什么不能复用 start_backend：
#   start_backend 用 setsid 把 java 甩到后台再自己退出，这是"手动敲命令"的形态。
#   systemd 下的等价写法是 Type=forking + PIDFile，但 setsid 会 fork，
#   父进程里拿到的 $! 是 setsid 的 pid 而非 java 的 —— PIDFile 写进去的就是
#   一个马上退出的进程，systemd 报 "Result: protocol" 并无限重启，
#   而服务其实好好跑着（health 是 UP 的），非常难判断。
#   与其跟 setsid 的 pid 语义搏斗，不如让 java 直接当前台主进程。
start_backend_fg() {
  if [ ! -f hub-server/target/hub-server-0.1.0-SNAPSHOT.jar ]; then
    echo "✗ 后端 jar 不存在，请先执行: mvn -DskipTests package" >&2
    return 1
  fi
  # 先等数据库就绪。
  #
  # 这是 WSL 重启后实测暴露的问题：systemd 用户服务几乎立刻启动，
  # 而 MySQL 容器由 Windows 侧的 Docker Desktop 拉起，要晚十几秒。
  # 后端连库失败直接退出 → systemd 每 5 秒重试一次 → StartLimitBurst=5
  # 很快用尽 → 服务进入 failed 且**不再自动恢复**，只能人工 reset-failed。
  # 实测日志：HikariPool-1 - Starting... 连了 10 次，然后
  # "Communications link failure"，5 次重启后 "Start request repeated too quickly"。
  #
  # 与其让 systemd 去撞这个限速，不如在启动前就等着 —— 等不到就明确报错，
  # 好过在 systemd 日志里看一串 JVM 堆栈。
  if ! bash "$ROOT/deploy/wait-for-db.sh"; then
    echo "✗ 数据库未就绪，放弃本次启动（等 Docker 起来后 systemctl --user restart aihub-hub）" >&2
    return 1
  fi
  # 端口先看一眼：有没有别的程序（不一定是 java）占着。
  #
  # 这一条是补上一次的盲区。上一版只 pgrep 找 java 进程，实测时用一个
  # python 监听 18080 模拟"端口被别的程序占着"，结果 pgrep 找不到任何
  # java、一路放行，JVM 自己启动时才发现端口被占：
  #   Web server failed to start. Port 18080 was already in use.
  # 于是退出 1（而不是约定的 78），systemd 照样按 on-failure 重试 5 次，
  # 照样把额度烧光进 failed —— 修了半天等于没修。
  #
  # 判据必须是"端口有没有人听"，不是"有没有同名进程"。
  local port_holder=""
  port_holder="$(ss -ltnp 2>/dev/null | grep -F ":$PORT " | head -1 || true)"
  if [ -n "$port_holder" ]; then
    local holder_pid
    holder_pid="$(printf '%s' "$port_holder" | grep -o 'pid=[0-9]*' | head -1 | cut -d= -f2 || true)"
    echo "✗ 端口 $PORT 已被占用，无法启动。" >&2
    echo "  $port_holder" >&2
    if [ -n "$holder_pid" ]; then
      echo "  先停掉它：kill $holder_pid" >&2
    else
      echo "  查是谁占的：sudo ss -ltnp | grep ':$PORT '" >&2
    fi
    # 78 = EX_CONFIG，配合 unit 里的 RestartPreventExitStatus=78：
    # 端口被占这种情况重试多少次都不会好，别烧光 StartLimitBurst。
    return 78
  fi

  # pid 只查一次。
  #
  # 原来是在 if 里 pgrep 判断、在 echo 里再 pgrep 取 pid，两次之间进程消失了
  # 就会出现日志 "✗ 已有后端在运行（pid=）" —— 报了个空 pid，看日志的人无从下手。
  # 查一次存变量，判断和输出用同一个值。
  #
  # 第二版加了"等一下再说"：systemd 重启本服务时，上一次的 java 子进程
  # 常常还没退干净（KillMode=control-group 先杀主进程，bash 那层要再过一会儿，
  # 而 JVM 自己也在关 Hikari 连接池）。实测 13:26 那轮重启里，后三次失败全是
  # "✗ 已有后端在运行（pid=979）" —— 那个 979 是上一次正在退出的自己。
  # 直接报错退出 → systemd 认为启动失败 → 又重启 → 又一次撞上 → 白白烧掉
  # StartLimitBurst 的额度，最后服务停在 failed。
  # 所以这里给它 20 秒退出时间，还赖着不走才是真有别的实例。
  local exist_pid
  exist_pid="$(pgrep -f 'hub-server-0.1.0-SNAPSHOT.jar' 2>/dev/null | head -1 || true)"
  if [ -n "$exist_pid" ]; then
    echo "· 检测到已有后端进程（pid=$exist_pid），等它退出（最多 20 秒）..." >&2
    local waited=0
    while [ "$waited" -lt 20 ] && kill -0 "$exist_pid" 2>/dev/null; do
      sleep 1
      waited=$((waited + 1))
    done
    exist_pid="$(pgrep -f 'hub-server-0.1.0-SNAPSHOT.jar' 2>/dev/null | head -1 || true)"
    if [ -n "$exist_pid" ]; then
      echo "✗ 仍有后端在运行（pid=$exist_pid，已等 ${waited}s）。" >&2
      # 分清两种情况，处理方式完全不同：
      #
      # 1) 它在本 unit 的 cgroup 里 —— 是同一个服务的旧实例还没退，等久一点就行；
      # 2) 它不在（cgroup 是 /init.scope 之类）—— 是脱离 systemd 管的野进程。
      #    这种等一辈子也不会自己消失，而它又占着 18080 对外服务，
      #    于是出现最难判断的状态：systemctl, is-active 说 failed，网站却是好的。
      #    实测踩过一次：野进程服务了 6 分钟，systemd 这边 5 次重启额度烧光后
      #    永久 failed。谁看 is-active 都会以为服务挂了。
      local exist_cg=""
      exist_cg="$(cat /proc/"$exist_pid"/cgroup 2>/dev/null | grep -o 'name=systemd:[^ ]*' | head -1 || true)"
      if printf '%s' "$exist_cg" | grep -q "aihub-hub"; then
        echo "  它属于本服务，只是还没退干净。稍等再试：" >&2
        echo "    systemctl --user restart aihub-hub" >&2
      else
        echo "  它不属于本服务（cgroup 是 ${exist_cg:-未知}），是个脱离 systemd 的进程。" >&2
        echo "  它占着 18080，所以现在是「systemd 说 failed、网站却能用」的假象。" >&2
        echo "  先清掉它，再交给 systemd 管：" >&2
        echo "    kill $exist_pid && systemctl --user start aihub-hub" >&2
      fi
      # 退出码 78（EX_CONFIG）在 unit 里配了 RestartPreventExitStatus：
      # 这种「端口被别的进程占着」重试多少次都不会好，别把 StartLimitBurst 烧光。
      return 78
    fi
    echo "· 旧进程已退出，继续启动" >&2
  fi
  echo "▶ 启动后端 (前台模式, ${PORT})..."
  # exec：让 java 接管当前 shell 的 pid，systemd 的 KillMode=control-group 才能
  # 在停止时把 Agent 子进程一起带走，不留孤儿。
  exec java -jar hub-server/target/hub-server-0.1.0-SNAPSHOT.jar
}

# ---------- 3. 前端 ----------
# 交付形态是「构建产物 + vite preview」，不是 dev server。
#
# 为什么改掉 dev server：原来 `npm run dev` 起的是一个开发服务器 ——
# 它每次请求现编译、按需加载、还带 /__seed.html 这种只该在开发时存在的中间件。
# 长期拿它当门户有两个后果：一是慢（首屏要等模块图构建），
# 二是它和 `frontend/dist` 是两套东西 —— 实测 dist 停在 12-04 21:31，
# 而线上跑的是 dev server，于是"我改完了也 build 了"和"用户看到什么"根本不是一回事。
# 更要紧的是 dev server 会自己换端口：15173 被占时 vite 自动漂到 15174，
# 而 deploy/status.sh 和用户的书签都写死 15173 —— 之后所有检查都在看空气。
ensure_frontend_build() {
  local force="${1:-0}"
  if [ ! -d frontend/node_modules ]; then
    echo "▶ 首次运行，安装前端依赖（可能较慢）..." >&2
    ( cd frontend && npm install --no-audit --no-fund ) || return 1
  fi
  if [ "$force" = "1" ] || [ ! -f frontend/dist/index.html ]; then
    echo "▶ 构建前端产物（frontend/dist）..." >&2
    ( cd frontend && npm run build ) || {
      echo "✗ 前端构建失败。看上面的 vue-tsc / vite 报错。" >&2
      return 1
    }
  fi
  return 0
}

start_frontend() {
  if [ ! -f frontend/package.json ]; then
    echo "（没有 frontend/，跳过）"
    return 0
  fi
  # 与后端同一条硬规则：装了 unit 就必须让 systemd 拉起。
  if unit_exists aihub-frontend.service; then
    kill_foreign 'vite.*15173' aihub-frontend.service
    ensure_frontend_build || return 1
    start_via_systemd aihub-frontend.service 前端 frontend
    return $?
  fi
  if pgrep -f 'vite.*15173' >/dev/null 2>&1; then
    echo "▶ 前端已在运行 (pid=$(pgrep -f 'vite.*15173' | head -1))"
    return 0
  fi
  if ! command -v npm >/dev/null 2>&1; then
    echo "✗ 未找到 npm，跳过前端"
    return 1
  fi
  ensure_frontend_build || return 1
  echo "▶ 启动前端 (15173)..."
  echo "  ! 本机没有装 aihub-frontend.service，只能后台启动（重启机器不自愈）。"
  echo "    想要开机自启请执行： bash deploy/install-service.sh frontend" >&2
  ( cd frontend && setsid nohup npm run preview > "$FE_LOG" 2>&1 < /dev/null & echo $! > "$FE_PID_FILE" )

  if wait_health frontend; then
    echo "  (pid=$(cat "$FE_PID_FILE"))"
    return 0
  fi
  echo " ✗ 启动失败，日志尾部："
  tail -20 "$FE_LOG"
  return 1
}

# ---------- 3b. 前端（前台，给 systemd 用） ----------
# 为什么不用 start_frontend 的 setsid 后台化：
# systemd 的 Type=simple 要求"主进程就是被监管的那个进程"。
# 用 setsid 后台化之后，start.sh 里那个 shell 立刻退出，systemd 会以为
# 服务崩了，然后不停重启 —— 而前端其实好好跑着。这和后端踩的是同一个坑，
# 所以两者都用 exec 让真正的进程接管 shell 的 pid。
start_frontend_fg() {
  if ! command -v npm >/dev/null 2>&1; then
    echo "✗ 未找到 npm，无法启动前端"
    return 1
  fi
  # systemd 这条路也要先保证有构建产物：跑的是 preview 不是 dev，
  # 没有 dist 起来就是个 404 页面，比起不来更难判断（进程活着、端口通、页面空）。
  if [ ! -f frontend/dist/index.html ]; then
    echo "▶ 没有构建产物，先构建（frontend/dist）..." >&2
    if [ ! -d frontend/node_modules ]; then
      ( cd frontend && npm install --no-audit --no-fund ) || return 1
    fi
    ( cd frontend && npm run build ) || {
      echo "✗ 前端构建失败，服务不启动（避免起一个空白的 404 页面）" >&2
      return 1
    }
  fi
  echo "▶ 启动前端 (15173, 前台, 构建产物)..."
  cd frontend || return 1
  # 端口与 --strictPort 写在 package.json 的 preview 脚本里（单一事实来源）。
  #
  # --strictPort 是必需的：vite 默认"端口被占就自动 +1"，实测漂到过 15174，
  # 而 status.sh、用户书签、隧道全写死 15173 —— 一漂就全都在看空气。
  # 宁可起不来（明确报错）也不要静默换端口。
  #
  # 这里不再用 `-- --port 15173 --strictPort` 追加：两边都写时命令行会出现
  # 两份一模一样的参数（"--port 15173 --strictPort --port 15173 --strictPort"），
  # 虽然能跑，但看不出以哪份为准。
  #
  # exec 让 node 接管 pid。npm 会再 fork 一层 vite，KillMode=control-group
  # 会在停止时把整棵进程树带走，不会留孤儿。
  exec npm run preview
}

# ---------- 主流程 ----------
case "$TARGET" in
  backend)  start_backend ;;
  backend-fg) start_backend_fg
              # 显式 exit：start_backend_fg 失败时返回 1，但脚本最后一条命令是
              # `if [ "$TARGET" = "all" ]; then ... fi`，而 bash 的 if 在条件为假时
              # 返回 0 —— 于是启动失败被上报成 status=0/SUCCESS，systemd 认为
              # "正常结束"而不会重启（Restart=on-failure 不触发）。
              # 实际后果：后端没起来、服务 inactive、日志里只有一行 pid 为空的报错。
              exit $? ;;
  frontend) start_frontend ;;
  frontend-fg) start_frontend_fg; exit $? ;;
  storage)  start_storage ;;
  all)
    start_storage
    start_backend || exit 1
    start_frontend || echo "  （前端未启动，可稍后单独执行: bash deploy/start.sh frontend）"
    ;;
  *) echo "用法: bash deploy/start.sh [all|backend|backend-fg|frontend|frontend-fg|storage]"; exit 1 ;;
esac

if [ "$TARGET" = "all" ]; then
  cat <<EOF

━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
  AI 研发中枢已启动
  管理后台   http://127.0.0.1:15173
  后端 API   http://127.0.0.1:${PORT}
  默认账号   admin / admin123   ← 首次登录后请立即修改
  查看状态   bash deploy/status.sh
  停止服务   bash deploy/stop.sh
━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
EOF
fi
