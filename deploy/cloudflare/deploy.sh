#!/usr/bin/env bash
# 把管理后台前端部署到 Cloudflare Workers，并把 /api、/v1 反代回 WSL 里的 Hub。
#
# 前置：WSL 里 Hub 已启动（bash deploy/start.sh backend），cloudflared 已安装。
# 用法：
#   bash deploy/cloudflare/deploy.sh                  # 全自动：建隧道 → 部署
#   HUB_ORIGIN=https://xxx.trycloudflare.com \
#     bash deploy/cloudflare/deploy.sh                # 手工指定隧道地址
#   TUNNEL=0 bash deploy/cloudflare/deploy.sh         # 隧道已在跑，别重复起
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CF_DIR="$ROOT/deploy/cloudflare"
DIST="$CF_DIR/dist"
RUNTIME="$HOME/ai-hub/runtime"
TUNNEL_LOG="$RUNTIME/cloudflare-tunnel.log"
TUNNEL_URL_FILE="$RUNTIME/cloudflare-tunnel.url"
export PATH="$HOME/.npm-global/bin:$HOME/.local/bin:$PATH"

say() { printf '\n\033[1;36m%s\033[0m\n' "$*"; }
ok()  { printf '  \033[32m✓\033[0m %s\n' "$*"; }
bad() { printf '  \033[31m✗\033[0m %s\n' "$*"; }

mkdir -p "$RUNTIME"

# ── 1. 前置检查 ────────────────────────────────────────────────
say "1/5 前置检查"
curl -s --noproxy '*' --max-time 5 -o /dev/null -w '%{http_code}' http://127.0.0.1:18080/api/health \
  | grep -q 200 || { bad "Hub 没有响应（127.0.0.1:18080）。先执行 bash deploy/start.sh backend"; exit 1; }
ok "Hub 在 127.0.0.1:18080 正常响应"
command -v cloudflared >/dev/null || { bad "cloudflared 未安装，见 deploy/cloudflare/README.md"; exit 1; }
ok "cloudflared $(cloudflared --version 2>&1 | awk '{print $3}')"
command -v wrangler >/dev/null || { bad "wrangler 未安装：npm install -g wrangler"; exit 1; }
ok "wrangler $(wrangler --version 2>&1 | tr -dc '0-9.' | head -c 12)"

# ── 2. 构建前端 ────────────────────────────────────────────────
say "2/5 构建前端"
cd "$ROOT/frontend"
# 构建走本地 npm，不走 Windows 的 http_proxy（7897 会把 npm 请求转坏）
http_proxy= https_proxy= HTTP_PROXY= HTTPS_PROXY= npm run build >/tmp/cf-build.log 2>&1 \
  || { bad "前端构建失败，日志 /tmp/cf-build.log"; tail -20 /tmp/cf-build.log; exit 1; }
ok "构建完成：$(ls dist/assets | wc -l) 个产物文件"

rm -rf "$DIST"
mkdir -p "$DIST"
cp -r dist/. "$DIST/"
# 截图用的临时页面绝不能发布出去（它会把 token 塞进 localStorage）
rm -f "$DIST/_shot.html"
[ -f "$DIST/_shot.html" ] && { bad "临时截图页未能删除，中止部署"; exit 1; }
ok "产物已复制到 deploy/cloudflare/dist"

# ── 3. 隧道 ────────────────────────────────────────────────────
say "3/5 Cloudflare 隧道"
HUB_ORIGIN="${HUB_ORIGIN:-}"

if [ -z "$HUB_ORIGIN" ] && [ "${TUNNEL:-1}" = "1" ]; then
  if [ -f "$TUNNEL_URL_FILE" ] && curl -s --noproxy '*' --max-time 8 \
       -o /dev/null -w '%{http_code}' "$(cat "$TUNNEL_URL_FILE")/api/health" 2>/dev/null | grep -q 200; then
    HUB_ORIGIN="$(cat "$TUNNEL_URL_FILE")"
    ok "复用已在运行的隧道：$HUB_ORIGIN"
  else
    pkill -f "cloudflared tunnel --url http://127.0.0.1:18080" 2>/dev/null || true
    sleep 1
    setsid nohup cloudflared tunnel --url http://127.0.0.1:18080 --no-autoupdate \
      > "$TUNNEL_LOG" 2>&1 < /dev/null &
    printf '  等待隧道建立'
    for _ in $(seq 1 30); do
      HUB_ORIGIN="$(grep -oE 'https://[a-z0-9-]+\.trycloudflare\.com' "$TUNNEL_LOG" 2>/dev/null | head -1 || true)"
      [ -n "$HUB_ORIGIN" ] && break
      printf '.'; sleep 2
    done
    printf '\n'
    [ -n "$HUB_ORIGIN" ] || { bad "隧道没起来，看 $TUNNEL_LOG"; exit 1; }
    echo "$HUB_ORIGIN" > "$TUNNEL_URL_FILE"
    ok "新隧道：$HUB_ORIGIN"
  fi
fi

if [ -z "$HUB_ORIGIN" ]; then
  bad "没有可用的 HUB_ORIGIN。请传 HUB_ORIGIN=https://<你的隧道或域名>"; exit 1
fi

# 隧道地址必须自己先能打通，否则部署上线也是 502
CODE=$(curl -4 -s --max-time 20 -o /dev/null -w '%{http_code}' "$HUB_ORIGIN/api/health" || true)
[ "$CODE" = "200" ] || { bad "隧道地址 $HUB_ORIGIN 返回 $CODE，先修隧道再部署"; exit 1; }
ok "隧道地址可达（/api/health 200）"

# ── 4. 部署 ────────────────────────────────────────────────────
say "4/5 部署到 Cloudflare Workers"
cd "$CF_DIR"
if ! wrangler whoami 2>&1 | grep -qi "not authenticated"; then
  http_proxy= https_proxy= HTTP_PROXY= HTTPS_PROXY= \
    wrangler deploy --var HUB_ORIGIN:"$HUB_ORIGIN"
else
  bad "wrangler 未登录，改用临时预览账号（地址有有效期，仅用于验证）"
  echo "    正式部署请先执行：wrangler login"
  http_proxy= https_proxy= HTTP_PROXY= HTTPS_PROXY= \
    wrangler deploy --temporary --var HUB_ORIGIN:"$HUB_ORIGIN"
fi

# ── 5. 收尾 ────────────────────────────────────────────────────
say "5/5 完成"
cat <<EOF
  前端地址    : 见上面 wrangler 输出的 URL
  后端来源    : $HUB_ORIGIN  （WSL 里的 Hub，经隧道）
  隧道地址簿  : $TUNNEL_URL_FILE
  隧道日志    : $TUNNEL_LOG

  ⚠ 免费 quick tunnel 的地址每次重启都变。变了要重新跑本脚本，
    否则线上前端会 502（Worker 会把原因写进响应，不会静默失败）。
EOF
