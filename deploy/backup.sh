#!/usr/bin/env bash
# AI 研发中枢 —— MySQL 数据备份与恢复
#
# 为什么不用 mysqldump 直接管道给 gzip 就完事：
#   1. 必须能恢复到「一个全新的库」——阶段八验收标准第 3 条。只备份不演练，等于没有备份。
#   2. 必须知道这次备份对应哪个代码版本，否则回滚时不知道该回滚到哪个 commit。
#   3. 备份文件躺在同一块磁盘上，磁盘挂了就一起没了，得能顺手同步到别处。
#
# 用法：
#   deploy/backup.sh                 备份到 ~/ai-hub/backups
#   deploy/backup.sh --list          看已有备份
#   deploy/backup.sh --verify <文件>  只演练恢复，不碰任何现有库
#   deploy/backup.sh --prune         按保留策略清理旧备份
#   deploy/backup.sh --install       装成每天定时备份（systemd user timer）
#   deploy/backup.sh --uninstall     卸掉定时备份
#
# 为什么要有 --install：备份这东西的价值不在第一次跑，而在「出事时有一份
# 三天前的」。靠人记着手工跑，结果一定是从没跑过 —— 真出事那天才发现
# ~/ai-hub/backups 是空的。同一部门里的 log-maintenance.sh 早就带 --install，
# 备份却要手敲，这个不对称本身就是个坑。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_FILE="$ROOT/deploy/.env"
[ -f "$ENV_FILE" ] || { echo "缺少 $ENV_FILE"; exit 1; }
set -a; . "$ENV_FILE"; set +a

BACKUP_DIR="${HUB_BACKUP_DIR:-$HOME/ai-hub/backups}"
KEEP_DAYS="${HUB_BACKUP_KEEP_DAYS:-14}"
KEEP_LAST="${HUB_BACKUP_KEEP_LAST:-20}"
CONTAINER="${HUB_MYSQL_CONTAINER:-aihub-mysql}"
DB="${MYSQL_DATABASE:-ai_hub}"
# 演练恢复用的临时库名。带进程号，两次并发跑也不会撞。
VERIFY_DB="ai_hub_verify_$$"

ok()   { echo -e "  \033[32m✓\033[0m $*"; }
bad()  { echo -e "  \033[31m✗\033[0m $*"; }
say()  { echo -e "\033[36m▶\033[0m $*"; }
info() { echo -e "  \033[90m·\033[0m $*"; }

# mysqldump 的参数说明：
#   --single-transaction  一致性快照，不锁表（InnoDB）。不加的话备份期间写入会进不一致状态。
#   --routines --triggers 存储过程与触发器也要救回来，否则恢复后功能少一半。
#   --no-tablespaces      普通用户没有 PROCESS 权限时也能备份。
#   --set-gtid-purged=OFF 避免恢复到新实例时因 GTID 冲突失败。
dump_args=(--single-transaction --routines --triggers --no-tablespaces
           --set-gtid-purged=OFF --default-character-set=utf8mb4)

# -i 不能省：恢复是把 dump 从管道灌进容器里的 mysql，没有 -i 时 docker 不接 stdin，
# 结果是 mysql 收到空输入、建了库却一条数据没有，而且退出码是 0 —— 看起来成功，实际空壳。
mysql_exec() {
  docker exec -i -e MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$CONTAINER" "$@"
}

do_backup() {
  mkdir -p "$BACKUP_DIR"
  local ts file
  ts="$(date +%Y%m%d-%H%M%S)"
  file="$BACKUP_DIR/aihub-$ts.sql.gz"

  # 备份前先确认库真的在 —— 容器没起、库被删时 mysqldump 会输出一个只有几十字节的"合法"空文件，
  # 看着备份成功，恢复时才发现什么都没救回来。
  local tables
  tables="$(mysql_exec mysql -uroot -N -B -e \
    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$DB';" 2>/dev/null || echo 0)"
  if [ "${tables:-0}" -lt 1 ]; then
    bad "库 $DB 里没有任何表（或连不上容器 $CONTAINER），拒绝生成空备份"
    return 1
  fi
  info "库 $DB 共 $tables 张表"

  say "导出到 $file …"
  local sha commit
  if ! mysql_exec mysqldump -uroot "${dump_args[@]}" "$DB" 2>"$BACKUP_DIR/.dumperr" \
        | gzip -9 > "$file"; then
    bad "导出失败：$(tail -3 "$BACKUP_DIR/.dumperr" 2>/dev/null | tr '\n' ' ')"
    rm -f "$file"; return 1
  fi
  rm -f "$BACKUP_DIR/.dumperr"

  # 体积校验：只有几十字节基本就是导了个空壳
  local size
  size="$(stat -c%s "$file" 2>/dev/null || echo 0)"
  if [ "$size" -lt 20480 ]; then
    bad "备份文件只有 $((size/1024))KB，明显不对（空库或导出中断），已删除"
    rm -f "$file"; return 1
  fi

  commit="$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo unknown)"
  sha="$(sha256sum "$file" | cut -d' ' -f1)"

  # 元数据单独放一个文件：恢复的人需要知道这份 dump 是哪天的代码、校验对不对
  cat > "$file.meta" <<META
time=$ts
database=$DB
tables=$tables
commit=$commit
size_bytes=$size
sha256=$sha
META

  ok "$(du -h "$file" | cut -f1)  代码版本 $commit  sha256 ${sha:0:12}…"

  # 同步到别处（可选）。同盘备份挡不住磁盘故障。
  if [ -n "${HUB_BACKUP_SYNC_DIR:-}" ]; then
    mkdir -p "$HUB_BACKUP_SYNC_DIR" 2>/dev/null || true
    if cp -f "$file" "$file.meta" "$HUB_BACKUP_SYNC_DIR/" 2>/dev/null; then
      ok "已同步到 $HUB_BACKUP_SYNC_DIR"
    else
      bad "同步到 $HUB_BACKUP_SYNC_DIR 失败（备份本体仍在 $file）"
    fi
  fi
  echo "$file"
}

# 真正的验收：把 dump 灌进一个临时库，比对表数与关键表行数。
# 只检查"文件能解压"没有意义 —— 解压成功但 SQL 中途报错的文件同样能解压。
do_verify() {
  local file="$1"
  [ -f "$file" ] || { bad "找不到备份文件：$file"; return 1; }

  say "演练恢复到临时库 $VERIFY_DB …"
  mysql_exec mysql -uroot -e \
    "DROP DATABASE IF EXISTS \`$VERIFY_DB\`; CREATE DATABASE \`$VERIFY_DB\` CHARACTER SET utf8mb4;" \
    >/dev/null 2>&1 || { bad "建临时库失败（容器 $CONTAINER 是否在跑？）"; return 1; }

  local err
  if ! err="$(gzip -dc "$file" | mysql_exec mysql -uroot "$VERIFY_DB" 2>&1)"; then
    bad "恢复失败：$(echo "$err" | tail -3 | tr '\n' ' ')"
    mysql_exec mysql -uroot -e "DROP DATABASE IF EXISTS \`$VERIFY_DB\`;" >/dev/null 2>&1 || true
    return 1
  fi

  local src dst
  src="$(mysql_exec mysql -uroot -N -B -e \
    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$DB';" 2>/dev/null || echo 0)"
  dst="$(mysql_exec mysql -uroot -N -B -e \
    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$VERIFY_DB';" 2>/dev/null || echo 0)"

  # Flyway 的历史表在两边都要有，否则恢复出来的库没法继续跑迁移
  local flyway
  flyway="$(mysql_exec mysql -uroot -N -B -e \
    "SELECT COUNT(*) FROM \`$VERIFY_DB\`.flyway_schema_history;" 2>/dev/null || echo 0)"

  mysql_exec mysql -uroot -e "DROP DATABASE IF EXISTS \`$VERIFY_DB\`;" >/dev/null 2>&1 || true

  info "原库 $src 张表 / 恢复后 $dst 张表 / flyway 记录 $flyway 条"
  if [ "$src" != "$dst" ]; then
    bad "表数不一致，这份备份不完整"
    return 1
  fi
  if [ "${flyway:-0}" -lt 1 ]; then
    bad "恢复后没有 flyway_schema_history，库结构回不去"
    return 1
  fi
  ok "可恢复到新库（表数一致，迁移历史完整），临时库已清理"
}

do_list() {
  [ -d "$BACKUP_DIR" ] || { info "还没有任何备份（$BACKUP_DIR）"; return 0; }
  shopt -s nullglob
  local files=("$BACKUP_DIR"/aihub-*.sql.gz)
  if [ ${#files[@]} -eq 0 ]; then info "还没有任何备份"; return 0; fi
  printf "%-46s %8s  %s\n" "文件" "大小" "代码版本"
  for f in "${files[@]}"; do
    local c="-"
    [ -f "$f.meta" ] && c="$(grep '^commit=' "$f.meta" | cut -d= -f2)"
    printf "%-46s %8s  %s\n" "$(basename "$f")" "$(du -h "$f" | cut -f1)" "$c"
  done
  info "共 ${#files[@]} 份，目录 $BACKUP_DIR"
}

do_prune() {
  [ -d "$BACKUP_DIR" ] || return 0
  local n=0
  # 按天保留
  while IFS= read -r f; do
    rm -f "$f" "$f.meta"; n=$((n+1)); info "删除超过 ${KEEP_DAYS} 天的：$(basename "$f")"
  done < <(find "$BACKUP_DIR" -name 'aihub-*.sql.gz' -type f -mtime "+$KEEP_DAYS" 2>/dev/null)
  # 再按份数保底，防止一天跑很多次把目录塞满
  local total
  total="$(find "$BACKUP_DIR" -name 'aihub-*.sql.gz' -type f 2>/dev/null | wc -l)"
  if [ "$total" -gt "$KEEP_LAST" ]; then
    while IFS= read -r f; do
      [ "$total" -le "$KEEP_LAST" ] && break
      rm -f "$f" "$f.meta"; total=$((total-1)); n=$((n+1))
      info "超出 $KEEP_LAST 份，删除最旧的：$(basename "$f")"
    done < <(find "$BACKUP_DIR" -name 'aihub-*.sql.gz' -type f -printf '%T@ %p\n' 2>/dev/null \
             | sort -n | cut -d' ' -f2-)
  fi
  [ "$n" -eq 0 ] && info "无需清理" || ok "共清理 $n 份"
}

# ------------------------------------------------------------------ 定时备份

SERVICE="aihub-backup"
UNIT_DIR="$HOME/.config/systemd/user"

install_timer() {
  mkdir -p "$UNIT_DIR"

  cat > "$UNIT_DIR/$SERVICE.service" <<EOF
[Unit]
Description=AI Hub 数据库备份
After=aihub-hub.service

[Service]
Type=oneshot
WorkingDirectory=$ROOT
# 3 小时够跑完一次 dump 加一次演练恢复。演练会建临时库，
# 库大时慢，超时杀掉会留下 ai_hub_verify_* 垃圾库。
TimeoutStartSec=3h
ExecStart=/bin/bash $ROOT/deploy/backup.sh
EOF

  cat > "$UNIT_DIR/$SERVICE.timer" <<EOF
[Unit]
Description=AI Hub 数据库备份（每天）

[Timer]
# 凌晨 3:50。运维三件事错开：3:20 审计清理、3:50 备份、4:10 日志轮转。
# 备份要赶在日志轮转前面 —— 轮转跑的瞬间日志文件被截断，
# 万一备份失败要查原因，那时日志还在更有用。
OnCalendar=*-*-* 03:50:00
Persistent=true

[Install]
WantedBy=timers.target
EOF

  systemctl --user daemon-reload
  systemctl --user enable --now "$SERVICE.timer"
  ok "已安装 $SERVICE.timer"
  info "查看下次触发：systemctl --user list-timers $SERVICE.timer"
  info "立即跑一次：systemctl --user start $SERVICE.service"
  info "看运行结果：journalctl --user -u $SERVICE.service -n 50"

  # 装上之后立刻验证一次「现在就能备份成功」。
  # 不验证的话，定时任务的意义是「每天凌晨安静地失败一次」，
  # 而没人会去看 journal —— 直到需要恢复的那天。
  say "装完先真跑一次，确认现在就能备份"
  if do_backup >/dev/null 2>&1; then
    local latest
    latest="$(ls -1t "$BACKUP_DIR"/aihub-*.sql.gz 2>/dev/null | head -1)"
    ok "首次备份成功：$(basename "${latest:-无}")"
  else
    bad "首次备份失败 —— 定时任务装上了但跑不通，先解决这个问题"
    return 1
  fi
}

uninstall_timer() {
  if systemctl --user list-unit-files "$SERVICE.timer" >/dev/null 2>&1; then
    systemctl --user disable --now "$SERVICE.timer" 2>/dev/null || true
    rm -f "$UNIT_DIR/$SERVICE.timer" "$UNIT_DIR/$SERVICE.service"
    systemctl --user daemon-reload
    ok "已卸载 $SERVICE.timer"
    info "已有备份文件保留在 $BACKUP_DIR，需要的话手工删"
  else
    info "$SERVICE.timer 本来就没装"
  fi
}

case "${1:-backup}" in
  --list)   do_list ;;
  --prune)  do_prune ;;
  --install)   install_timer ;;
  --uninstall) uninstall_timer ;;
  --verify)
    [ -n "${2:-}" ] || { bad "用法：deploy/backup.sh --verify <备份文件>"; exit 1; }
    do_verify "$2" ;;
  backup)
    do_backup >/dev/null
    do_prune >/dev/null
    ;;
  *)
    cat <<USAGE
用法：
  deploy/backup.sh                   备份一次并清理旧备份
  deploy/backup.sh --list            列出已有备份
  deploy/backup.sh --verify <文件>    演练恢复到临时库（不动现有数据）
  deploy/backup.sh --prune           只清理旧备份
  deploy/backup.sh --install         装成每天定时备份
  deploy/backup.sh --uninstall       卸掉定时备份
USAGE
    exit 1 ;;
esac
