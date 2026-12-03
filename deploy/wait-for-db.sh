#!/usr/bin/env bash
# 等待 MySQL / Redis 真正可用（阶段八验收第 1 条的产物）
#
# 为什么需要这个脚本 —— 这是 WSL 重启后实测踩出来的：
#
#   WSL 关闭再打开时，systemd 用户服务（aihub-hub）几乎立刻启动，
#   而 MySQL 容器由 Windows 侧的 Docker Desktop 拉起，要晚十几秒。
#   于是后端连库失败直接退出 → systemd 按 Restart=on-failure 重试 →
#   每次都在 5 秒内又失败 → StartLimitBurst=5 很快用尽 →
#   服务进入 failed 并**不再自动恢复**。
#
#   实测日志：
#     HikariPool-1 - Starting...（连了 10 次，每次 1 秒）
#     Communications link failure / SQL State 08S01
#     Scheduled restart job, restart counter is at 5.
#     Start request repeated too quickly.
#
#   结果就是：前端起来了、autopull 起来了、后端 failed，
#   用户打开页面一片报错，而系统没给出任何"数据库还没就绪"的提示。
#
# 还有一个更隐蔽的坑：WSL 重启后 Docker Desktop 的端口代理 socket 会假活 ——
#   `docker ps` 显示容器 Up (healthy)，`nc -z 127.0.0.1 13306` 也能连上，
#   但 recv 拿到 0 字节（对端直接关闭），MySQL 驱动报的是
#   "The driver has not received any packets from the server"。
#   所以**不能用"端口能连上"当作就绪判据**，必须收到真实响应字节。
#   MySQL 在连接建立后立刻发握手包，收到任意字节才算通。
#
# 用法：
#   bash deploy/wait-for-db.sh              # 等 MySQL 与 Redis
#   bash deploy/wait-for-db.sh --mysql      # 只等 MySQL
#   HUB_DB_WAIT_SECONDS=300 bash deploy/wait-for-db.sh
#
# 退出码：0 = 都就绪；1 = 超时（已打印排查建议）

set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

ENV_FILE="$ROOT/deploy/.env"
if [ -f "$ENV_FILE" ]; then
  # shellcheck disable=SC1090
  set -a; . "$ENV_FILE"; set +a
fi

DB_HOST="${DB_HOST:-127.0.0.1}"
DB_PORT="${DB_PORT:-13306}"
REDIS_HOST="${REDIS_HOST:-127.0.0.1}"
REDIS_PORT="${REDIS_PORT:-16379}"
WAIT_SECONDS="${HUB_DB_WAIT_SECONDS:-180}"

WANT_MYSQL=1
WANT_REDIS=1
case "${1:-}" in
  --mysql) WANT_REDIS=0 ;;
  --redis) WANT_MYSQL=0 ;;
  "") ;;
  *) echo "用法: bash deploy/wait-for-db.sh [--mysql|--redis]" >&2; exit 1 ;;
esac

# 读一个字节。用来区分"端口能连但对面是死的"与"真的有人在应答"。
# 只做 TCP 连通性检查是不够的 —— WSL 重启后实测出现过 0 字节的情况，
# 那时 nc/docker ps 全部显示正常，只有真读一下就露馅。
mysql_ready() {
  local hex
  hex="$(timeout 5 bash -c "exec 3<>/dev/tcp/$DB_HOST/$DB_PORT && head -c 1 <&3" 2>/dev/null \
         | od -An -tx1 | tr -d ' \n')"
  [ -n "$hex" ]
}

# Redis 不会主动说话，得先发一句。不带密码发 PING：
# 有密码时回 `-NOAUTH ...`，没密码时回 `+PONG`，两种都证明链路是通的。
# 这里只验链路，不验密码 —— 密码对不对由后端启动时自己报错，那更准确。
redis_ready() {
  local reply
  reply="$(timeout 5 bash -c "exec 3<>/dev/tcp/$REDIS_HOST/$REDIS_PORT && printf 'PING\r\n' >&3 && head -c 3 <&3" 2>/dev/null)"
  [ -n "$reply" ]
}

elapsed=0
mysql_ok=$((1 - WANT_MYSQL))
redis_ok=$((1 - WANT_REDIS))

# 每行都必须带换行。
#
# 踩过的坑：一开始把提示写成 `printf "▶ 等待数据库就绪"` 再逐秒打点，
# 本地跑得好好的，但通过 systemd 启动时 journal 里**一个字都看不到** ——
# systemd 按行收集 stdout，没有换行就不产生日志条目。
# 于是停库三分钟期间，用户看日志就像服务卡死了，而其实它在正常等待。
# 现在首行与进度都各自成行。
echo "▶ 等待数据库就绪（最多 ${WAIT_SECONDS}s，按 Ctrl-C 放弃）"
last_report=0

while [ "$elapsed" -lt "$WAIT_SECONDS" ]; do
  [ "$WANT_MYSQL" = "1" ] && [ "$mysql_ok" = "0" ] && mysql_ready && mysql_ok=1
  [ "$WANT_REDIS" = "1" ] && [ "$redis_ok" = "0" ] && redis_ready && redis_ok=1

  if [ "$mysql_ok" = "1" ] && [ "$redis_ok" = "1" ]; then
    echo "✓ 数据库就绪（等了 ${elapsed}s）"
    exit 0
  fi

  # 每 10 秒报一次进度，且只报还没就绪的那个 ——
  # 让人能从日志判断"是连不上"还是"连上了但对面不说话"。
  if [ $((elapsed - last_report)) -ge 10 ]; then
    pending=""
    [ "$mysql_ok" = "0" ] && pending="MySQL ${DB_HOST}:${DB_PORT}"
    if [ "$redis_ok" = "0" ]; then
      pending="${pending:+$pending, }Redis ${REDIS_HOST}:${REDIS_PORT}"
    fi
    echo "  … 已等 ${elapsed}s，仍在等：$pending"
    last_report=$elapsed
  fi

  sleep 2
  elapsed=$((elapsed + 2))
done

echo "✗ 超时（已等 ${elapsed}s）"
[ "$mysql_ok" = "0" ] && echo "  MySQL  $DB_HOST:$DB_PORT 未就绪"
[ "$redis_ok" = "0" ] && echo "  Redis  $REDIS_HOST:$REDIS_PORT 未就绪"
cat <<EOF

  常见原因与处理：
  1. Docker Desktop 还没起来 —— 在 Windows 任务栏确认它已运行，然后：
       export DOCKER_CONFIG=\$HOME/ai-hub/config/docker
       docker start aihub-mysql aihub-redis
  2. 容器显示 healthy 但端口连不上（WSL 重启后端口代理 socket 假活）：
       docker restart aihub-mysql aihub-redis
     实测这条最常有效，重启容器会重建端口代理。
  3. 端口被别人占用：
       ss -ltnp | grep -E '$DB_PORT|$REDIS_PORT'
  4. 想看容器日志：
       docker logs --tail 50 aihub-mysql
EOF
exit 1
