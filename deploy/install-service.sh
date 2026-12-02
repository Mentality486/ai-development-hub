#!/usr/bin/env bash
# 把 Hub 后端注册成 systemd 用户服务。
#
# 为什么用用户级服务而不是系统级：
#   - WSL 的默认用户已经是我们自己，装到系统级要 sudo，而部署脚本不该要求 sudo；
#   - Agent 执行依赖当前用户的 HOME、npm 全局目录、deploy/.env 权限，
#     系统级服务跑成 root 会把工作区里所有文件改成 root 属主，之后人就改不动了。
#
# 用法：
#   bash deploy/install-service.sh          # 安装并启用（开机自启）
#   bash deploy/install-service.sh remove   # 卸载
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

SERVICE="aihub-hub"
UNIT_DIR="$HOME/.config/systemd/user"
UNIT_FILE="$UNIT_DIR/$SERVICE.service"
JAR="$ROOT/hub-server/target/hub-server-0.1.0-SNAPSHOT.jar"

ok()   { printf "  \033[32m✓\033[0m %s\n" "$1"; }
bad()  { printf "  \033[31m✗\033[0m %s\n" "$1"; }
info() { printf "  \033[36m·\033[0m %s\n" "$1"; }

if [ "${1:-}" = "remove" ]; then
  systemctl --user disable --now "$SERVICE" 2>/dev/null
  rm -f "$UNIT_FILE"
  systemctl --user daemon-reload 2>/dev/null
  ok "已卸载 $SERVICE"
  exit 0
fi

# ---------- 前置检查 ----------
if ! command -v systemctl >/dev/null 2>&1; then
  bad "没有 systemctl。WSL 需要在 /etc/wsl.conf 里开 [boot] systemd=true 后 wsl --shutdown 重启。"
  exit 1
fi

if [ "$(ps -p 1 -o comm= 2>/dev/null)" != "systemd" ]; then
  bad "PID 1 不是 systemd，用户服务起不来。"
  info "确认 /etc/wsl.conf 里有："
  info "  [boot]"
  info "  systemd=true"
  info "然后回 Windows 执行 wsl --shutdown，再重新进 WSL。"
  exit 1
fi

if [ ! -f "$JAR" ]; then
  bad "找不到 $JAR"
  info "先构建：mvn -DskipTests package"
  exit 1
fi

if [ ! -f deploy/.env ]; then
  bad "缺少 deploy/.env（服务靠它拿数据库密码等凭据）"
  info "cp deploy/.env.example deploy/.env 然后填好"
  exit 1
fi

if ! command -v java >/dev/null 2>&1; then
  bad "PATH 里找不到 java。"
  exit 1
fi

# ---------- 生成 unit ----------
mkdir -p "$UNIT_DIR"

# Type=simple + exec：java 直接作为服务主进程。
#
# 试过 Type=forking + PIDFile，不行：start_backend 用 `setsid ... &` 后台化，
# 而 setsid 会 fork，父 shell 里的 $! 是 setsid 的 pid 不是 java 的。
# PIDFile 里写下的是一个马上退出的进程，systemd 报 "Result: protocol"
# 然后无限重启 —— 而服务其实好好跑着，health 一直是 UP 的，非常难判断。
# 所以这里走 backend-fg：start.sh 里的那个分支用 exec 让 java 接管 shell 的 pid。
cat > "$UNIT_FILE" <<EOF
[Unit]
Description=AI Development Hub (backend)
Documentation=$ROOT/docs/部署架构设计.md
# 数据库是 Docker 容器，由 Windows 的 Docker Desktop 拉起。
# 先等网络就绪再起，避免启动早期连不上 MySQL 直接退出。
After=network-online.target
Wants=network-online.target
# 失败后重启，但要限速：配置写错时会无限重启刷满日志，
# 有个上限才能让人从 journalctl 里看出"它一直在崩"。
StartLimitIntervalSec=300
StartLimitBurst=5

[Service]
Type=simple
WorkingDirectory=$ROOT
# 用 bash -lc 包一层：deploy/.env 里有几十个环境变量，
# systemd 的 EnvironmentFile 不支持 export 语法，而 Application 依赖这些变量
# （RELAY_*、DEEPSEEK_API_KEY 等）。与其在这里再维护一份变量清单，
# 不如复用 start.sh —— 单一事实来源。
ExecStart=/bin/bash -lc 'exec bash $ROOT/deploy/start.sh backend-fg'
# 刻意不写 ExecStop。
#
# 踩过的坑：一开始写了 ExecStop='bash deploy/stop.sh backend'，
# 而 stop.sh 用的是 pkill -f 'hub-server-0.1.0-SNAPSHOT.jar' ——
# 它按命令行匹配，会把**任何**同名进程都杀掉，包括不属于本服务的。
# 实际发生过的连环事故：
#   autopull 手动起了一个后端 → systemd 重启本服务 → backend-fg 检测到
#   "已有后端在运行" 于是启动失败 → systemd 执行 ExecStop →
#   stop.sh 把 autopull 那个也杀了 → 一个都不剩，服务彻底停摆。
# systemd 自己就会用 SIGTERM 通知主进程，KillMode=control-group 还会
# 把 Agent 子进程一起带走，根本不需要外部脚本插手。
Restart=on-failure
RestartSec=15s
TimeoutStartSec=180
TimeoutStopSec=60
# 停止时把整个 cgroup 一起带走，不然 Agent 子进程会成为孤儿继续占内存
KillMode=control-group
Environment=HUB_PROFILE=${HUB_PROFILE:-dev}

[Install]
WantedBy=default.target
EOF

ok "已写入 $UNIT_FILE"

systemctl --user daemon-reload || { bad "daemon-reload 失败"; exit 1; }
systemctl --user enable "$SERVICE"   || { bad "enable 失败"; exit 1; }
ok "已设为开机自启"

# Linger：用户级服务默认在"用户没有任何登录会话"时会被停掉。
# WSL 里这个场景很常见（关掉终端窗口），不开 linger 就等于没有自启。
if command -v loginctl >/dev/null 2>&1; then
  if loginctl enable-linger "$USER" 2>/dev/null; then
    ok "已开启 linger（关掉终端后服务继续跑）"
  else
    info "开启 linger 需要权限，可手动执行：sudo loginctl enable-linger $USER"
  fi
fi

echo
info "启动：  systemctl --user start $SERVICE"
info "状态：  systemctl --user status $SERVICE"
info "日志：  journalctl --user -u $SERVICE -f"
info "卸载：  bash deploy/install-service.sh remove"
