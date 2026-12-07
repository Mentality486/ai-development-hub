#!/usr/bin/env bash
# 查看 AI 研发中枢运行状态
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
RUN_DIR="${HUB_RUN_DIR:-$HOME/ai-hub/runtime}"
export DOCKER_CONFIG="${DOCKER_CONFIG:-$HOME/ai-hub/config/docker}"

ok()   { printf "  \033[32m✓\033[0m %s\n" "$1"; }
bad()  { printf "  \033[31m✗\033[0m %s\n" "$1"; }
warn() { printf "  \033[33m!\033[0m %s\n" "$1"; }

have_systemd() {
  command -v systemctl >/dev/null 2>&1 && [ "$(ps -p 1 -o comm= 2>/dev/null)" = "systemd" ]
}

unit_exists() {
  have_systemd && systemctl --user cat "$1" >/dev/null 2>&1
}

# 报一个服务的管辖状态。
#
# 这一段是这次体检最需要的输出：以前 status.sh 只问"进程在不在"，
# 于是野进程（不受 systemd 管、占着端口）会被报成一切正常 ——
# 而实际上 systemd 那边是 failed，重启机器就全没了。
# 现在把三种情况分开说：在 unit 里 / 有 unit 但进程不在里面（野的）/ 没装 unit。
report_ownership() {
  local unit="$1" name="$2" pattern="$3" target="$4"
  local pids pid cg inside=0 outside=0 outside_pids=""
  pids="$(pgrep -f "$pattern" 2>/dev/null || true)"
  if [ -z "$pids" ]; then
    bad "$name 未运行"
    return 1
  fi
  for pid in $pids; do
    cg="$(cat /proc/"$pid"/cgroup 2>/dev/null | grep -o 'name=systemd:[^ ]*' | head -1 | sed 's/^name=systemd://')"
    case "$cg" in
      *"$unit"*) inside=$((inside + 1)) ;;
      *) outside=$((outside + 1)); outside_pids="$outside_pids $pid" ;;
    esac
  done
  if ! unit_exists "$unit"; then
    warn "$name 在运行（pid=$(echo $pids | tr ' ' ',' | sed 's/,$//')），但本机没装 $unit"
    warn "  → 重启机器不会自愈。装服务： bash deploy/install-service.sh $target"
    return 0
  fi
  if [ "$outside" -gt 0 ]; then
    bad "$name 有 $outside 个进程不受 systemd 管理（pid:$outside_pids）"
    bad "  → 这是「systemctl 说挂了、网站却好用」的成因，必须清掉重起："
    bad "     bash deploy/start.sh $target    # 它会先清野进程再交给 systemd"
  fi
  if [ "$inside" -gt 0 ]; then
    ok "$name 由 systemd 管辖（pid=$(echo $pids | tr ' ' ',' | sed 's/,$//')，$unit）"
  fi
  return 0
}

echo "━━━ 数据存储（Docker Desktop）━━━"
# 必须带 timeout：Docker Desktop 没起来时 docker info 会一直等命名管道，
# 不加超时的话这个脚本会永久挂住，用户以为"状态查不了"。
if timeout 8 docker info >/dev/null 2>&1; then
  timeout 8 docker ps -a --filter name=aihub- --format '  {{.Names}}\t{{.Status}}\t{{.Ports}}'
else
  # docker CLI 连不上守护进程，不代表数据库没了 —— 容器可能仍在跑，
  # 只是 Docker Desktop 的 socket 暂时不可用（Windows 侧在更新、休眠唤醒等）。
  # 所以再探一次端口，让结论与后端的实际可用性一致。
  if timeout 3 bash -c '</dev/tcp/127.0.0.1/13306' 2>/dev/null; then
    warn "Docker CLI 连不上守护进程，但 13306 端口仍可连接（容器在跑）"
    warn "要管理容器请在 Windows 重启 Docker Desktop"
  else
    bad "Docker 守护进程未响应，且 13306 连不上（数据库不可用）"
    warn "在 Windows 启动 Docker Desktop，然后 cd deploy && docker compose --env-file .env up -d"
  fi
fi

echo
echo "━━━ 后端 Hub ━━━"
report_ownership aihub-hub.service 后端 'hub-server-0.1.0-SNAPSHOT.jar' backend
if pgrep -f 'hub-server-0.1.0-SNAPSHOT.jar' >/dev/null 2>&1; then
  h=$(curl -s -m 3 http://127.0.0.1:${HUB_PORT:-18080}/api/health 2>/dev/null)
  if echo "$h" | grep -q '"database":"UP"'; then
    ok "HTTP ${HUB_PORT:-18080} 可访问，数据库 UP"
  elif [ -n "$h" ]; then
    warn "HTTP ${HUB_PORT:-18080} 可访问，但数据库 DOWN：$h"
  else
    bad "HTTP ${HUB_PORT:-18080} 无响应"
  fi
fi

echo
echo "━━━ 前端管理后台 ━━━"
report_ownership aihub-frontend.service 前端 'vite.*15173' frontend
if pgrep -f 'vite.*15173' >/dev/null 2>&1; then
  # 区分 dev 与 preview：两者都叫 vite、都听 15173，行为却差很远。
  # preview 跑的是 frontend/dist 里的构建产物，dev 是现编译的源码 ——
  # "我 build 过了"和"用户看到的是 build 结果"只有 preview 才等价。
  if pgrep -af 'vite.*15173' | grep -q 'preview'; then
    ok "模式：preview（构建产物）"
    if [ -f frontend/dist/index.html ]; then
      ok "构建产物存在（$(date -r frontend/dist/index.html '+%m-%d %H:%M')）"
    else
      bad "声称 preview 但找不到 frontend/dist/index.html"
    fi
  else
    warn "模式：dev server（源码现编译，不是构建产物）"
    warn "  → 生产形态应为 preview；bash deploy/start.sh frontend 会切过去"
  fi
  code=$(curl -s -o /dev/null -w '%{http_code}' -m 3 http://127.0.0.1:15173/ 2>/dev/null)
  [ "$code" = "200" ] && ok "HTTP 15173 可访问" || bad "HTTP 15173 异常 (status=$code)"
fi

echo
echo "━━━ 端口 ━━━"
ss -ltn 2>/dev/null | grep -E ':(18080|15173|13306|16379)\b' | sed 's/^/  /' || warn "无相关端口监听"
# 18080 绑在 0.0.0.0 还是 127.0.0.1 值得单独说：绑 0.0.0.0 时，
# 同一局域网（以及 Windows 侧任何进程）都能直接访问这个能派活、能合并代码的接口。
listener=$(ss -ltn 2>/dev/null | grep -E ':(18080)\b' | awk '{print $4}')
case "$listener" in
  *0.0.0.0:18080|*\*:18080) warn "后端监听在 $listener（对外可达，不限于本机）" ;;
  127.0.0.1:18080)          ok "后端只监听 127.0.0.1:18080（本机可达）" ;;
esac

echo
echo "━━━ 原生 Agent ━━━"
for a in claude codex opencode; do
  p="$HOME/.npm-global/bin/$a"
  if [ -x "$p" ]; then ok "$a ($p)"; else bad "$a 未安装"; fi
done

echo
echo "日志： $RUN_DIR/{hub,frontend}.log"
