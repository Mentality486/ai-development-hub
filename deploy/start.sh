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

# ---------- 2. 后端 ----------
start_backend() {
  if pgrep -f 'hub-server-0.1.0-SNAPSHOT.jar' >/dev/null 2>&1; then
    echo "▶ 后端已在运行 (pid=$(pgrep -f 'hub-server-0.1.0-SNAPSHOT.jar' | head -1))"
    return 0
  fi
  if [ ! -f hub-server/target/hub-server-0.1.0-SNAPSHOT.jar ]; then
    echo "✗ 后端 jar 不存在，请先执行: mvn -DskipTests package"
    return 1
  fi
  echo "▶ 启动后端 (${PORT})..."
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

  echo -n "  等待后端就绪"
  for _ in $(seq 1 60); do
    if curl -s -o /dev/null -m 2 "http://127.0.0.1:${PORT}/api/auth/login"; then
      echo " ✓ (pid=$(cat "$HUB_PID_FILE"))"; return 0
    fi
    echo -n "."; sleep 2
  done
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
start_frontend() {
  if pgrep -f 'vite.*15173' >/dev/null 2>&1; then
    echo "▶ 前端已在运行 (pid=$(pgrep -f 'vite.*15173' | head -1))"
    return 0
  fi
  if ! command -v npm >/dev/null 2>&1; then
    echo "✗ 未找到 npm，跳过前端"
    return 1
  fi
  if [ ! -d frontend/node_modules ]; then
    echo "▶ 首次运行，安装前端依赖（可能较慢）..."
    ( cd frontend && npm install --no-audit --no-fund ) || return 1
  fi
  echo "▶ 启动前端 dev (15173)..."
  ( cd frontend && setsid nohup npm run dev > "$FE_LOG" 2>&1 < /dev/null & echo $! > "$FE_PID_FILE" )

  echo -n "  等待前端就绪"
  for _ in $(seq 1 30); do
    if curl -s -o /dev/null -m 2 http://127.0.0.1:15173/; then
      echo " ✓"; return 0
    fi
    echo -n "."; sleep 1
  done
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
  if [ ! -d frontend/node_modules ]; then
    echo "▶ 首次运行，安装前端依赖（可能较慢）..."
    ( cd frontend && npm install --no-audit --no-fund ) || return 1
  fi
  echo "▶ 启动前端 (15173, 前台)..."
  cd frontend || return 1
  # exec 让 node 接管 pid。npm 会再 fork 一层 vite，KillMode=control-group
  # 会在停止时把整棵进程树带走，不会留孤儿。
  exec npm run dev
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
