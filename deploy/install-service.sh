#!/usr/bin/env bash
# 把 Hub 的服务注册成 systemd 用户服务。
#
# 三个单元：
#   aihub-hub.service      后端（Spring Boot）
#   aihub-frontend.service 前端（Vite）
#   aihub-autopull.service 自动拉取更新（轮询 git，有新提交就重建重启）
#
# 为什么用用户级服务而不是系统级：
#   - WSL 的默认用户已经是我们自己，装到系统级要 sudo，而部署脚本不该要求 sudo；
#   - Agent 执行依赖当前用户的 HOME、npm 全局目录、deploy/.env 权限，
#     系统级服务跑成 root 会把工作区里所有文件改成 root 属主，之后人就改不动了。
#
# 用法：
#   bash deploy/install-service.sh                # 安装并启用全部三个
#   bash deploy/install-service.sh backend        # 只装后端
#   bash deploy/install-service.sh frontend       # 只装前端
#   bash deploy/install-service.sh autopull       # 只装自动更新
#   bash deploy/install-service.sh remove         # 卸载全部
#   bash deploy/install-service.sh remove frontend  # 只卸载前端
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

UNIT_DIR="$HOME/.config/systemd/user"
JAR="$ROOT/hub-server/target/hub-server-0.1.0-SNAPSHOT.jar"

ok()   { printf "  \033[32m✓\033[0m %s\n" "$1"; }
bad()  { printf "  \033[31m✗\033[0m %s\n" "$1"; }
info() { printf "  \033[36m·\033[0m %s\n" "$1"; }

ALL_UNITS=(backend frontend autopull)
unit_name() {
  case "$1" in
    backend)  echo "aihub-hub" ;;
    frontend) echo "aihub-frontend" ;;
    autopull) echo "aihub-autopull" ;;
  esac
}

# ---------- 卸载 ----------
if [ "${1:-}" = "remove" ]; then
  targets=("${@:2}")
  [ ${#targets[@]} -eq 0 ] && targets=("${ALL_UNITS[@]}")
  for t in "${targets[@]}"; do
    svc="$(unit_name "$t")"
    [ -z "$svc" ] && { bad "未知单元：$t"; continue; }
    systemctl --user disable --now "$svc" 2>/dev/null
    rm -f "$UNIT_DIR/$svc.service"
    ok "已卸载 $svc"
  done
  systemctl --user daemon-reload 2>/dev/null
  exit 0
fi

# ---------- 前置检查（只查一次，和具体装哪个单元无关） ----------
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

if [ ! -f deploy/.env ]; then
  bad "缺少 deploy/.env（服务靠它拿数据库密码等凭据）"
  info "cp deploy/.env.example deploy/.env 然后填好"
  exit 1
fi

mkdir -p "$UNIT_DIR"
WRITTEN=()

# ---------- 后端 ----------
install_backend() {
  if [ ! -f "$JAR" ]; then
    bad "找不到 $JAR"
    info "先构建：mvn -DskipTests package"
    return 1
  fi
  if ! command -v java >/dev/null 2>&1; then
    bad "PATH 里找不到 java。"
    return 1
  fi

  # Type=simple + exec：java 直接作为服务主进程。
  #
  # 试过 Type=forking + PIDFile，不行：start_backend 用 `setsid ... &` 后台化，
  # 而 setsid 会 fork，父 shell 里的 $! 是 setsid 的 pid 不是 java 的。
  # PIDFile 里写下的是一个马上退出的进程，systemd 报 "Result: protocol"
  # 然后无限重启 —— 而服务其实好好跑着，health 一直是 UP 的，非常难判断。
  # 所以这里走 backend-fg：start.sh 里的那个分支用 exec 让 java 接管 shell 的 pid。
  cat > "$UNIT_DIR/aihub-hub.service" <<EOF
[Unit]
Description=AI Development Hub (backend)
# 本地文档路径写进 Documentation= 会被 systemd 判为 Invalid URL 而在每次
# daemon-reload 时刷一行告警（"Invalid URL, ignoring: ...md"）。
# 这个字段只接受 URL，所以指引放在 Description 里，别再填本地路径。
# Documentation=file://$ROOT/docs/部署架构设计.md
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
# systemd 自己就会用 SIGTERM 通知主进程，
# KillMode=control-group 还会
# 把 Agent 子进程一起带走，根本不需要外部脚本插手。
Restart=on-failure
RestartSec=5s
# 端口被别的进程占着时 start.sh 返回 78：这种情况重试多少次都不会变好。
# 不加这条，5 次额度会在一分钟内烧光，服务进永久 failed ——
# 而那个占着端口的野进程还在对外服务，
# 于是 is-active 说挂了、网站却是好的（实测踩过一次，很难判断）。
RestartPreventExitStatus=78
TimeoutStartSec=180
TimeoutStopSec=60
# 停止时把整个 cgroup 一起带走，不然 Agent 子进程会成为孤儿继续占内存
KillMode=control-group
Environment=HUB_PROFILE=${HUB_PROFILE:-dev}

[Install]
WantedBy=default.target
EOF
  WRITTEN+=("aihub-hub")
  ok "已写入 aihub-hub.service"
}

# ---------- 前端 ----------
install_frontend() {
  if ! command -v npm >/dev/null 2>&1; then
    bad "PATH 里找不到 npm，前端服务起不来。"
    return 1
  fi
  if [ ! -d frontend/node_modules ]; then
    info "前端依赖未安装，服务首次启动时会自动 npm install（会比较慢）"
  fi

  # 和后端同样的道理：必须 Type=simple + exec。
  # start.sh 的 start_frontend 用 setsid 后台化，那个版本给 systemd 用会
  # 导致"启动即退出"的假崩溃。
  cat > "$UNIT_DIR/aihub-frontend.service" <<EOF
[Unit]
Description=AI Development Hub (frontend dev server)
# 本地文档路径写进 Documentation= 会被 systemd 判为 Invalid URL 而在每次
# daemon-reload 时刷一行告警（"Invalid URL, ignoring: ...md"）。
# 这个字段只接受 URL，所以指引放在 Description 里，别再填本地路径。
# Documentation=file://$ROOT/docs/部署架构设计.md
After=network-online.target
Wants=network-online.target
# 前端依赖后端才能用，但反过来不成立：
# 不等后端起来，前端先起来也能访问，只是接口会报错。
# 这里刻意不加 Requires=aihub-hub.service —— 加了之后后端重启
# 会连带把前端一起重启，用户页面刷新一下就被打断，体验更差。
StartLimitIntervalSec=300
StartLimitBurst=5

[Service]
Type=simple
WorkingDirectory=$ROOT
ExecStart=/bin/bash -lc 'exec bash $ROOT/deploy/start.sh frontend-fg'
Restart=on-failure
RestartSec=5s
TimeoutStartSec=180
TimeoutStopSec=30
KillMode=control-group

[Install]
WantedBy=default.target
EOF
  WRITTEN+=("aihub-frontend")
  ok "已写入 aihub-frontend.service"
}

# ---------- 自动更新 ----------
install_autopull() {
  if [ ! -f deploy/autopull.sh ]; then
    bad "找不到 deploy/autopull.sh"
    return 1
  fi

  # autopull 自己是长驻轮询脚本（while true + sleep），天然适配 Type=simple。
  # 它的 journal 可能很长（每轮都写一行），交给 journald 的
  # SystemMaxUse 管；文件日志侧由 deploy/log-maintenance.sh 负责。
  cat > "$UNIT_DIR/aihub-autopull.service" <<EOF
[Unit]
Description=AI Development Hub (auto pull & redeploy)
# 本地文档路径写进 Documentation= 会被 systemd 判为 Invalid URL 而在每次
# daemon-reload 时刷一行告警（"Invalid URL, ignoring: ...md"）。
# 这个字段只接受 URL，所以指引放在 Description 里，别再填本地路径。
# Documentation=file://$ROOT/docs/部署架构设计.md
# 它要在后端装好之后再起：第一轮就可能触发重建重启，
# 后端服务还不存在时那一步会走"手动启动"的旧路径，反而制造混乱。
After=aihub-hub.service
Wants=network-online.target

[Service]
Type=simple
WorkingDirectory=$ROOT
# --no-restart 之类的参数由 autopull.sh 自己处理
ExecStart=/bin/bash -lc 'exec bash $ROOT/deploy/autopull.sh'
Restart=always
RestartSec=30s
TimeoutStartSec=60
KillMode=control-group

[Install]
WantedBy=default.target
EOF
  WRITTEN+=("aihub-autopull")
  ok "已写入 aihub-autopull.service"
}

# ---------- 主流程 ----------
targets=("${@}")
# 敲 all 是很自然的想法（remove 那条已经支持不传参），这里等价处理。
if [ ${#targets[@]} -eq 0 ] || [ "${targets[0]}" = "all" ]; then
  targets=("${ALL_UNITS[@]}")
fi

for t in "${targets[@]}"; do
  case "$t" in
    backend)  install_backend ;;
    frontend) install_frontend ;;
    autopull) install_autopull ;;
    *)        bad "未知单元：$t（可选：backend / frontend / autopull / remove）" ;;
  esac
done

if [ ${#WRITTEN[@]} -eq 0 ]; then
  bad "没有单元被写入，什么都没改。"
  exit 1
fi

systemctl --user daemon-reload || { bad "daemon-reload 失败"; exit 1; }
for svc in "${WRITTEN[@]}"; do
  if systemctl --user enable "$svc" 2>/dev/null; then
    ok "已设为开机自启：$svc"
  else
    bad "enable 失败：$svc"
  fi
done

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
info "启动全部：  systemctl --user start aihub-hub aihub-frontend aihub-autopull"
for svc in "${WRITTEN[@]}"; do
  info "查看 $svc：systemctl --user status $svc"
done
info "日志：      journalctl --user -u aihub-hub -f"
info "卸载：      bash deploy/install-service.sh remove"
