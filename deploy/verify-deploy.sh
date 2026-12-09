#!/usr/bin/env bash
# 部署形态自检：把「服务必须由 systemd 管」这条规则变成可执行的检查。
#
# 为什么需要这个脚本：
#   P0-1 那个缺陷不是"代码写错了"，而是"两套启动方式并存，谁也没错"。
#   start.sh 有一条手动分支用 setsid nohup 甩后台，autopull.sh 也有一条；
#   两条都不报错、都能让网站好用，区别只在于进程的 cgroup 落在 init.scope
#   而不是 unit 里。后果要等到下次重启（或者有人发现 systemctl 说 failed）才显形，
#   实测藏了 18 小时。
#
#   这种缺陷靠 code review 是防不住的 —— 它看起来完全正常。所以要有检查：
#   静态部分查"脚本里还有没有甩后台的写法"，动态部分查"现在跑的进程在哪。
#
# 用法：
#   bash deploy/verify-deploy.sh          # 全查（静态 + 动态）
#   bash deploy/verify-deploy.sh static   # 只查脚本（CI 里跑这个，不需要服务在跑）
#
# 退出码：0 = 通过；1 = 有违规项。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

MODE="${1:-all}"
FAIL=0

ok()   { printf "  \033[32m✓\033[0m %s\n" "$1"; }
bad()  { printf "  \033[31m✗\033[0m %s\n" "$1"; FAIL=$((FAIL + 1)); }
note() { printf "  \033[36m·\033[0m %s\n" "$1"; }

have_systemd() {
  command -v systemctl >/dev/null 2>&1 && [ "$(ps -p 1 -o comm= 2>/dev/null)" = "systemd" ]
}

echo "━━━ 静态检查：脚本里不许再有「甩到后台」的启动方式 ━━━"
# 允许出现的只有两类：
#   1) start.sh / autopull.sh 里"没装 systemd 服务"的降级分支（会显式警告并告知装服务）；
#   2) 与 Hub 服务无关的东西（cloudflared 隧道是外部程序，不是我们的服务）。
#
# 检查方式是逐个文件看有没有 setsid nohup，再排除掉上面两类。
# 数真实调用，不数注释。
#
# 第一版直接 `grep -c 'setsid nohup'`，把自己写在注释里的解释文字也算成了违规
# （实测报"有 4 处"，其中 2 处是注释在讲"为什么不再这么做"）。
# 一个会把注释当违规的检查会逼着人删掉解释 —— 那是把文档当成缺陷治。
# 判据：行首（去空白后）不是 # 的才算代码。
count_calls() {
  local f="$1" pat="$2"
  grep -n "$pat" "$f" 2>/dev/null | grep -v '^\s*[0-9]*:\s*#' | wc -l
}

for f in deploy/start.sh deploy/autopull.sh deploy/stop.sh deploy/status.sh; do
  case "$f" in
    deploy/start.sh)
      # start.sh 里允许两处真实调用：后端降级分支、前端降级分支。
      # 都必须紧跟着"没装服务"的提示，否则就是又走了野进程老路。
      n=$(count_calls "$f" 'setsid nohup')
      if [ "${n:-0}" -le 2 ]; then
        ok "$f 没有多余的 setsid nohup 调用（$n 处，都在无 systemd 的降级分支里）"
      else
        bad "$f 有 $n 处 setsid nohup 调用，超出降级分支应有的数量（应为 ≤2）"
        grep -n 'setsid nohup' "$f" | grep -v '^\s*[0-9]*:\s*#' | sed 's/^/      /'
      fi
      # 关键：每一处真实调用附近都必须有"没装服务"的告警。
      # 没有告警就等于又回到静默造野进程。
      if grep -B4 'setsid nohup' "$f" | grep -q '没有装.*service'; then
        ok "$f 的降级分支带有「没装服务」的明确告警"
      else
        bad "$f 的 setsid nohup 附近没有「没装服务」告警 —— 会静默造出野进程"
      fi
      ;;
    deploy/autopull.sh)
      n=$(count_calls "$f" 'setsid nohup')
      if [ "${n:-0}" -eq 0 ]; then
        ok "$f 不用 setsid nohup（没装服务时明确报错，不偷偷起进程）"
      else
        bad "$f 仍在用 setsid nohup 起后端 —— 自动脚本绝不能做这种无人值守的判断"
        grep -n 'setsid nohup' "$f" | grep -v '^\s*[0-9]*:\s*#' | sed 's/^/      /'
      fi
      ;;
    *)
      n=$(count_calls "$f" 'setsid nohup')
      if [ "${n:-0}" -gt 0 ]; then
        bad "$f 不该出现 setsid nohup 调用"
        grep -n 'setsid nohup' "$f" | grep -v '^\s*[0-9]*:\s*#' | sed 's/^/      /'
      else
        ok "$f 无 setsid nohup 调用"
      fi
      ;;
  esac
done

echo
echo "━━━ 静态检查：unit 的 RestartPreventExitStatus 与 start.sh 的退出码要一致 ━━━"
# start.sh 在"端口被占"时 return 78，unit 靠 RestartPreventExitStatus=78 才不空烧重试额度。
# 两边任何一侧改了而另一侧没改，都会退回"5 次重试烧光 → 永久 failed"。
if grep -q 'RestartPreventExitStatus=78' deploy/install-service.sh 2>/dev/null; then
  ok "install-service.sh 里 unit 写了 RestartPreventExitStatus=78"
else
  bad "install-service.sh 的 unit 缺 RestartPreventExitStatus=78"
fi
if grep -q 'return 78' deploy/start.sh 2>/dev/null; then
  ok "start.sh 在端口被占时返回 78（与 unit 约定一致）"
else
  bad "start.sh 不再返回 78，而 unit 还在等这个码 —— 两边约定断了"
fi

echo
echo "━━━ 静态检查：前端交付形态必须是构建产物 ━━━"
if grep -q 'npm run preview' deploy/start.sh 2>/dev/null; then
  ok "start.sh 用 npm run preview（服务构建产物）"
else
  bad "start.sh 不在用 preview —— 前端可能又退回 dev server"
fi
if grep -q 'npm run dev' deploy/start.sh 2>/dev/null; then
  # dev 只允许出现在注释里（解释为什么不这么做）
  if grep 'npm run dev' deploy/start.sh | grep -qv '^\s*#'; then
    bad "start.sh 仍在启动 dev server（注释之外还有实际调用）"
    grep -n 'npm run dev' deploy/start.sh | sed 's/^/      /'
  else
    ok "start.sh 里的 npm run dev 只出现在注释里"
  fi
else
  ok "start.sh 里没有 npm run dev"
fi
if grep -q 'strictPort' frontend/package.json 2>/dev/null; then
  ok "frontend/package.json 的 dev/preview 都带 --strictPort（端口不漂）"
else
  bad "frontend/package.json 缺 --strictPort —— vite 会静默换端口"
fi
# preview 不会继承 server.proxy。缺 preview.proxy 时页面能开、接口全 404，
# 而 dev 模式下完全正常 —— 只在按生产方式跑时才现形。
if grep -q 'preview:' frontend/vite.config.ts 2>/dev/null; then
  ok "vite.config.ts 有 preview.proxy（否则 preview 模式下 /api 全 404）"
else
  bad "vite.config.ts 缺 preview.proxy —— 换成 preview 后接口会全挂"
fi

if [ "$MODE" = "static" ]; then
  echo
  [ "$FAIL" -eq 0 ] && { echo "静态检查通过。"; exit 0; } || { echo "静态检查发现 $FAIL 个问题。"; exit 1; }
fi

echo
echo "━━━ 动态检查：现在跑的进程到底归谁管 ━━━"
if ! have_systemd; then
  note "本机没有 systemd（PID 1 不是 systemd），跳过动态检查"
  echo
  [ "$FAIL" -eq 0 ] && { echo "静态检查通过。"; exit 0; } || { echo "发现 $FAIL 个问题。"; exit 1; }
fi

check_proc() {
  local unit="$1" name="$2" pattern="$3"
  local pids pid cg inside=0 outside=0 outside_list=""
  pids="$(pgrep -f "$pattern" 2>/dev/null || true)"
  if [ -z "$pids" ]; then
    note "$name 当前没在跑（这不算问题，只是没数据可查）"
    return 0
  fi
  for pid in $pids; do
    cg="$(cat /proc/"$pid"/cgroup 2>/dev/null | grep -o 'name=systemd:[^ ]*' | head -1 | sed 's/^name=systemd://')"
    case "$cg" in
      *"$unit"*) inside=$((inside + 1)) ;;
      *) outside=$((outside + 1)); outside_list="$outside_list $pid($cg)" ;;
    esac
  done
  if [ "$outside" -gt 0 ]; then
    bad "$name 有 $outside 个进程不在 $unit 里：$outside_list"
    note "  这是野进程，清掉重起： bash deploy/start.sh ${4:-backend}"
  else
    ok "$name 的 $inside 个进程全部在 $unit 里"
  fi
}

if systemctl --user cat aihub-hub.service >/dev/null 2>&1; then
  check_proc aihub-hub.service 后端 'hub-server-0.1.0-SNAPSHOT.jar' backend
  if systemctl --user is-enabled --quiet aihub-hub.service; then
    ok "aihub-hub 已 enabled（重启机器会自启）"
  else
    bad "aihub-hub 未 enabled —— 重启机器后不会自启"
  fi
else
  note "本机没装 aihub-hub.service（手动/脚本启动模式下跳过）"
fi

if systemctl --user cat aihub-frontend.service >/dev/null 2>&1; then
  check_proc aihub-frontend.service 前端 'vite.*15173' frontend
  if systemctl --user is-enabled --quiet aihub-frontend.service; then
    ok "aihub-frontend 已 enabled"
  else
    bad "aihub-frontend 未 enabled"
  fi
else
  note "本机没装 aihub-frontend.service"
fi

echo
echo "━━━ 动态检查：unit 自身状态 ━━━"
for u in aihub-hub aihub-frontend aihub-autopull; do
  systemctl --user cat "$u.service" >/dev/null 2>&1 || continue
  st="$(systemctl --user is-active "$u" 2>/dev/null || true)"
  case "$st" in
    active)   ok "$u 是 active" ;;
    failed)   bad "$u 是 failed —— 看： journalctl --user -u $u -n 40 --no-pager" ;;
    inactive) note "$u 是 inactive（没在跑，可能是故意的）" ;;
    *)        note "$u 状态：$st" ;;
  esac
done

echo
echo "━━━ 数据层检查：排序规则必须全库一致 ━━━"
# 为什么这条要放进部署自检：M5（先删表建表时写了 COLLATE=utf8mb4_unicode_ci）
# 不会在编译、单元测试、或它自己那张表的增删改查里报错，只有当两张不同排序规则
# 的表出现在同一个 WHERE 里时才报 ERROR 1267。那种错要么在开发时被撞到、要么
# 在用户面前才第一次出现。搬到部署自检里，最迟装完就能知道。
# 脚本自身的问题（没凭据、容器没起）一律算"跳过"，不算失败 —— 自检不该因为
# 一个可选依赖缺失就报警。
if [ "$MODE" = "all" ]; then
  if bash deploy/check-collation.sh --quiet; then
    ok "排序规则全库一致"
  else
    bad "排序规则不一致 —— 跨表 JOIN 会报 ERROR 1267，跑 bash deploy/check-collation.sh 看明细"
  fi
else
  note "静态模式下跳过排序规则检查（这是运行时状态）"
fi

echo
[ "$FAIL" -eq 0 ] && { echo "全部通过。"; exit 0; } || { echo "发现 $FAIL 个问题。"; exit 1; }
