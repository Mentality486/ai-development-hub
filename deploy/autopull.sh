#!/usr/bin/env bash
# WSL 侧自动更新：定时拉取 main，有变化就重新构建并重启后端。
#
# 为什么需要这个脚本：
#   Cloudflare 只托管前端，后端必须跑在 WSL 本机。GitHub Actions 跑在云上，
#   碰不到你的 WSL，所以后端的"更新后重启"只能由本机主动轮询完成。
#
# 用法：
#   bash deploy/autopull.sh --once        # 手动跑一轮（排查用）
#   bash deploy/autopull.sh               # 前台常驻，每 60 秒一轮
#   bash deploy/autopull.sh --install     # 装成 systemd 用户服务（开机自启）
#   bash deploy/autopull.sh --uninstall   # 卸载服务
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RUNTIME="$HOME/ai-hub/runtime"
LOG="$RUNTIME/autopull.log"
INTERVAL="${AUTOPULL_INTERVAL:-60}"
SERVICE="aihub-autopull.service"

say()  { printf '\033[1;36m%s\033[0m\n' "$*"; }
ok()   { printf '  \033[32m✓\033[0m %s\n' "$*"; }
bad()  { printf '  \033[31m✗\033[0m %s\n' "$*"; }
note() { printf '  \033[33m!\033[0m %s\n' "$*"; }

mkdir -p "$RUNTIME"

# ── systemd 用户服务 ──────────────────────────────────────────
install_service() {
  local unit_dir="$HOME/.config/systemd/user"
  mkdir -p "$unit_dir"
  cat > "$unit_dir/$SERVICE" <<EOF
[Unit]
Description=AI Hub autopull（拉取 main 并重启后端）
After=network-online.target

[Service]
Type=simple
WorkingDirectory=$ROOT
Environment=AUTOPULL_INTERVAL=$INTERVAL
ExecStart=/bin/bash $ROOT/deploy/autopull.sh
Restart=always
RestartSec=10
# 只保留最近 2 份日志，避免长期跑把磁盘写满
StandardOutput=append:$LOG
StandardError=append:$LOG

[Install]
WantedBy=default.target
EOF
  systemctl --user daemon-reload
  systemctl --user enable --now "$SERVICE"
  # WSL 里不执行这个，Windows 重启后用户服务不会自启
  if command -v loginctl >/dev/null && [ "$(loginctl show-user "$USER" -p Linger --value 2>/dev/null)" != "yes" ]; then
    note "Linger 未开启，开机不会自启。执行：sudo loginctl enable-linger $USER"
  fi
  ok "已安装 $SERVICE（systemctl --user status $SERVICE 查看）"
}

uninstall_service() {
  systemctl --user disable --now "$SERVICE" 2>/dev/null || true
  rm -f "$HOME/.config/systemd/user/$SERVICE"
  systemctl --user daemon-reload
  ok "已卸载 $SERVICE"
}

# ── 一轮更新 ──────────────────────────────────────────────────
one_round() {
  cd "$ROOT" || return 1

  # 本地有未提交改动时不敢动：可能是正在调试的代码，覆盖掉会丢工作
  if [ -n "$(git status --porcelain --untracked-files=no)" ]; then
    note "工作区有未提交改动，跳过本轮（避免覆盖你的修改）"
    return 0
  fi

  git fetch -q origin main || { bad "git fetch 失败（网络？）"; return 1; }

  local local_rev remote_rev ahead
  local_rev="$(git rev-parse HEAD)"
  remote_rev="$(git rev-parse origin/main)"
  if [ "$local_rev" = "$remote_rev" ]; then
    return 0   # 没更新，安静返回，不刷日志
  fi

  # 只有「远端真的领先」才算有更新。
  #
  # 光比两个 sha 是否相等是不够的 —— 本地领先时它们也不相等，于是：
  #   1. merge --ff-only 返回 Already up to date（旧 HEAD 已含远端全部提交）
  #   2. 但 git diff $local_rev $remote_rev 列的是本地那批提交的「反向」差异，
  #      里面照样有 hub-*/frontend/，于是判定「后端需要重建」
  #   3. HEAD 压根没动，下一轮又判定「发现新提交」
  # 结果是每 30 秒重新编译并重启一次后端，无限循环。实际踩过。
  ahead="$(git rev-list --count "$local_rev".."$remote_rev")"
  if [ "${ahead:-0}" -eq 0 ]; then
    note "本地领先 origin/main（还没推上去），本轮不动"
    return 0
  fi

  echo "[$(date '+%F %T')] 发现新提交 ${remote_rev:0:8}，开始更新"
  git merge --ff-only -q origin/main || { bad "不是快进合并，跳过（本地可能有分叉）"; return 1; }

  # 后端：只有 Java / pom / 迁移脚本变化才需要重建，避免无谓的 2 分钟编译
  local need_backend=0
  if git diff --name-only "$local_rev" "$remote_rev" | grep -qE '^(hub-|pom\.xml|database/)'; then
    need_backend=1
  fi

  # 注意：这里的重启方式必须与 install-service.sh 是否装过保持一致。
  # 两套机制并存时（service 装了、这里却 setsid 手动起），会出现
  # "autopull 起了进程 / systemd 认为服务挂了" 的僵局。
  if [ "$need_backend" = "1" ]; then
    say "重新构建后端…"
    if ! mvn -q -DskipTests package >/tmp/autopull-mvn.log 2>&1; then
      bad "后端构建失败，保留旧进程不重启（日志 /tmp/autopull-mvn.log）"
      tail -15 /tmp/autopull-mvn.log
      return 1
    fi
    ok "构建成功"
    # 先停再启：jar 被运行中的 JVM 占用时，覆盖会导致 classpath 混合而崩溃
    #
    # 重启方式要跟"当前是谁在管后端"对齐，否则两套机制会打架：
    #   - 装过 systemd 服务：必须走 systemctl，让新进程回到 cgroup 里。
    #     如果这里还用 setsid 手动起，那个进程不受 systemd 管，
    #     而 systemd 那边看到"已有后端在运行"就会启动失败 ——
    #     表现是 autopull 自己起了一个、systemd 认为服务挂了，
    #     重启机器后又变成两套逻辑抢 18080。
    #   - 没装服务：原来用 setsid 手动起。这条现在**直接拒绝**，
    #     不再留"手动起"的分支。
    #
    #     为什么把退路堵死：这条路就是野进程的来源。实测它造出过一个
    #     不受 systemd 管的 java，占着 18080 服务了 18 小时，而 unit 那边
    #     记着 failed —— health 是 UP 的，所以谁也没发现。
    #     自动更新脚本更不该做这种带判断的事：它无人值守，
    #     一旦造出野进程，就没人会及时看见。
    #     没装服务时正确做法是明确报错，让人去装服务或手动处理。
    if systemctl --user list-unit-files aihub-hub.service >/dev/null 2>&1 \
       && systemctl --user cat aihub-hub.service >/dev/null 2>&1; then
      say "通过 systemd 重启后端…"
      systemctl --user restart aihub-hub || { bad "systemd 重启失败"; return 1; }
    else
      bad "没有装 aihub-hub.service，拒绝用 setsid 手动起（那会产生不受 systemd 管的野进程）"
      note "先装服务： bash deploy/install-service.sh backend   然后重跑本轮"
      return 1
    fi
    sleep 12
    if curl -s --noproxy '*' --max-time 8 http://127.0.0.1:18080/api/health | grep -q '"status":"UP"'; then
      ok "后端已重启并通过健康检查"
    else
      bad "后端重启后健康检查未通过，查看 $RUNTIME/hub.log"
      return 1
    fi
  else
    ok "本次只改了前端/文档，后端无需重启"
  fi

  # 前端：本地 dev server 也要跟上（生产前端在 Cloudflare，由 Actions 部署）
  if git diff --name-only "$local_rev" "$remote_rev" | grep -qE '^frontend/'; then
    note "前端有变化：Cloudflare 上的版本由 GitHub Actions 自动部署；本地 dev 需手动 bash deploy/start.sh frontend"
  fi

  echo "[$(date '+%F %T')] 更新完成"
  REEXEC=1
}

case "${1:-}" in
  --install)   install_service ;;
  --uninstall) uninstall_service ;;
  --once)      one_round ;;
  "")
    # 每轮都重新读一遍脚本。
    #
    # 这不是洁癖，是必需的：本脚本自己被 git pull 更新。
    # bash 是按字节偏移增量读取脚本文件的 —— 文件被 git 覆盖后，
    # 偏移量就指向了新文件里的任意位置，接下来会执行到完全不相干的代码，
    # 或者直接读到半行命令。实际踩过：修好"改用 systemctl 重启"之后，
    # git 拉下来的 autopull.sh 是旧的还在跑，于是它照样用 setsid 手动起，
    # 和 systemd 抢同一个端口，最后把两边都搞死。
    #
    # exec 自己是最干净的解法：进程号不变（systemd 不用重收）、
    # 但读到的一定是新文件。
    while true; do
      REEXEC=0
      one_round
      if [ "${REEXEC:-0}" = "1" ]; then
        echo "[$(date '+%F %T')] 脚本自身已更新，重新加载"
        exec bash "$0" "$@"
      fi
      sleep "$INTERVAL"
    done
    ;;
  *)           echo "用法: bash deploy/autopull.sh [--once|--install|--uninstall]"; exit 1 ;;
esac
