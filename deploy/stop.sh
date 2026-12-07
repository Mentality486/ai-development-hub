#!/usr/bin/env bash
# 停止 AI 研发中枢：后端 + 前端
# 用法：
#   bash deploy/stop.sh           # 停止后端与前端（容器保留）
#   bash deploy/stop.sh --all     # 连 MySQL/Redis 容器一起停
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

RUN_DIR="${HUB_RUN_DIR:-$HOME/ai-hub/runtime}"
export DOCKER_CONFIG="${DOCKER_CONFIG:-$HOME/ai-hub/config/docker}"

have_systemd() {
  command -v systemctl >/dev/null 2>&1 && [ "$(ps -p 1 -o comm= 2>/dev/null)" = "systemd" ]
}

unit_exists() {
  have_systemd && systemctl --user cat "$1" >/dev/null 2>&1
}

# 停一个服务。
#
# 装了 unit 就一定走 systemctl stop，**不再用 pkill -f**。
#
# 为什么改：pkill -f 是按命令行子串匹配的，它分不清"本服务的进程"和
# "同样是这个 jar 名、但被别人起的进程"。历史上出过连环事故 ——
# autopull 手动起了一个后端，systemd 重启本服务时 backend-fg 检测到
# "已有后端在运行"于是启动失败，systemd 接着跑 ExecStop，
# 而 ExecStop 里就是这句 pkill，把 autopull 那个也杀了 —— 一个都不剩。
#
# systemctl stop 只会停本 unit cgroup 里的进程，这是它该有的边界。
# 代价是：**野进程不会被 stop.sh 清掉**。这是故意的 —— 清除野进程是
# start.sh 里 kill_foreign 的职责（它有 cgroup 判据，知道自己在删什么），
# 而"停止"这个动作不该替用户做这种带判断的决定。真要清就明说：
#   bash deploy/start.sh backend   # 它会先清野进程再交给 systemd
stop_unit() {
  local unit="$1" name="$2" pattern="$3"
  if unit_exists "$unit"; then
    if systemctl --user is-active --quiet "$unit"; then
      systemctl --user stop "$unit" && echo "  ✓ 已停止（$unit）" || echo "  ✗ 停止失败（$unit）"
    else
      echo "  （$unit 未在运行）"
    fi
    # unit 停了但端口上还有野进程时，必须说出来。否则用户会以为停了，
    # 下次 start 又撞端口，又是一轮 failed。
    local pid cg
    for pid in $(pgrep -f "$pattern" 2>/dev/null || true); do
      cg="$(cat /proc/"$pid"/cgroup 2>/dev/null | grep -o 'name=systemd:[^ ]*' | head -1 | sed 's/^name=systemd://')"
      case "$cg" in
        *"$unit"*) : ;;
        *) echo "  ! 还有一个不受 systemd 管理的${name}进程 pid=$pid（cgroup=${cg:-未知}）仍在运行"
           echo "    它不在本服务管辖内，stop.sh 不动它。要清： kill $pid" ;;
      esac
    done
    return 0
  fi
  # 没装 unit：退回按名字停（这是唯一能做的，且此时不存在"两套机制并存"的问题）
  if pgrep -f "$pattern" >/dev/null 2>&1; then
    local pids
    pids="$(pgrep -f "$pattern" | tr '\n' ' ')"
    echo "  · 本机没有装 $unit，按进程名停止：$pids"
    pkill -f "$pattern" && echo "  ✓ 已停止" || echo "  ✗ 停止失败"
  else
    echo "  （未在运行）"
  fi
  return 0
}

echo "▶ 停止后端..."
stop_unit aihub-hub.service 后端 'hub-server-0.1.0-SNAPSHOT.jar'
rm -f "$RUN_DIR/hub.pid"

# backend 模式只停后端：停一个后端服务不该顺手把前端也带走。
if [ "${1:-}" = "backend" ]; then
  echo "完成。"
  exit 0
fi

echo "▶ 停止前端..."
stop_unit aihub-frontend.service 前端 'vite.*15173'
rm -f "$RUN_DIR/frontend.pid"

if [ "${1:-}" = "--all" ]; then
  echo "▶ 停止 MySQL/Redis 容器..."
  ( cd deploy && docker compose --env-file .env down ) && echo "  ✓ 已停止（数据卷保留）"
fi

echo "完成。数据不会丢失。"
