#!/usr/bin/env bash
# 日志轮转与清理（阶段八 8.5）
#
# 为什么需要这个脚本：hub.log / frontend.log / autopull.log 都是
# `>>` 或 `>` 直接重定向到文件，没有任何大小上限。autopull 每 60 秒
# 一轮，出问题时一轮能刷几十行，长期跑必然把磁盘写满 —— 而 WSL 的
# 虚拟磁盘只涨不缩，写满之后连删文件都不会自动还空间。
#
# 用法：
#   bash deploy/log-maintenance.sh            # 按配置清理一次
#   bash deploy/log-maintenance.sh --dry-run  # 只看会删什么
#   bash deploy/log-maintenance.sh --install  # 装成每天定时跑
#
# 清理策略（四条，缺一不可）：
#   1. 单个文件超过 MAX_SIZE → 轮转成 .1（只留一份历史，够定位"昨天还好好的"）
#   2. 所有 .1 ~ .N 超过 RETAIN_DAYS 天 → 删除
#   3. 总量超过 TOTAL_CAP → 从最老的开始删，直到降下来
#   4. journald 超过 JOURNAL_CAP → vacuum 到该值
#
# 第 4 条为什么必须有：后端一旦跑在 systemd 下（install-service.sh 装的就是
# 这种），stdout 不再进 hub.log，而是进 journald。实测 `~/ai-hub/runtime/hub.log`
# 停在 0 字节不再增长，而 `journalctl --user -u aihub-hub` 有 500 多行，
# `/var/log/journal` 783MB。只管文件的话，日志在另一个地方无限长大。
#
# 不按行数判断：一行可以是 5 个字节也可以是 5KB（堆栈），行数说明不了占用。

set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

RUN_DIR="${HUB_RUN_DIR:-$HOME/ai-hub/runtime}"
LOG_DIR="${HUB_LOG_DIR:-$HOME/ai-hub/logs}"

# 单文件上限 50MB，与 application-prod.yml 的 logback 保持一致 ——
# 两个地方用不同阈值会让"为什么 hub.log 到 50MB 就不长"变得难以解释。
MAX_SIZE_MB="${HUB_LOG_MAX_MB:-50}"
RETAIN_DAYS="${HUB_LOG_RETAIN_DAYS:-14}"
TOTAL_CAP_MB="${HUB_LOG_TOTAL_CAP_MB:-2048}"
# journald 上限 512MB。系统默认是磁盘的 10%（这台机器上约 8GB），
# 让一个应用日志吃掉 8GB 没有道理。
JOURNAL_CAP_MB="${HUB_JOURNAL_CAP_MB:-512}"

DRY_RUN=0
ACTION="run"

for arg in "$@"; do
  case "$arg" in
    --dry-run) DRY_RUN=1 ;;
    --install) ACTION="install" ;;
    -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
    *) echo "未知参数：$arg"; exit 1 ;;
  esac
done

ok()   { printf "  \033[32m✓\033[0m %s\n" "$1"; }
bad()  { printf "  \033[31m✗\033[0m %s\n" "$1"; }
note() { printf "  \033[36m·\033[0m %s\n" "$1"; }
warn() { printf "  \033[33m!\033[0m %s\n" "$1"; }

SERVICE="aihub-logrotate"
UNIT_DIR="$HOME/.config/systemd/user"

install_timer() {
  mkdir -p "$UNIT_DIR"

  cat > "$UNIT_DIR/$SERVICE.service" <<EOF
[Unit]
Description=AI Hub 日志轮转与清理

[Service]
Type=oneshot
WorkingDirectory=$ROOT
ExecStart=/bin/bash $ROOT/deploy/log-maintenance.sh
EOF

  cat > "$UNIT_DIR/$SERVICE.timer" <<EOF
[Unit]
Description=AI Hub 日志轮转与清理（每天）

[Timer]
# 凌晨 4:10：避开 3:20 的审计清理，两个都扫库/写日志，错开更清楚
OnCalendar=*-*-* 04:10:00
Persistent=true

[Install]
WantedBy=timers.target
EOF

  systemctl --user daemon-reload
  systemctl --user enable --now "$SERVICE.timer"
  ok "已安装 $SERVICE.timer（systemctl --user list-timers 查看）"
  note "立即跑一次：systemctl --user start $SERVICE.service"
}

# 轮转一个文件：mv 成 .1，原来那个 .1 若已存在先删掉
rotate_one() {
  local f="$1"
  local size_mb
  size_mb=$(( $(stat -c%s "$f" 2>/dev/null || echo 0) / 1024 / 1024 ))

  if [ "$size_mb" -lt "$MAX_SIZE_MB" ]; then
    return 0
  fi

  if [ "$DRY_RUN" = "1" ]; then
    note "（演练）会轮转 $(basename "$f")：${size_mb}MB ≥ ${MAX_SIZE_MB}MB"
    return 0
  fi

  # 这里必须用 copytruncate 风格（先复制、再清空原文件），不能只 mv。
  #
  # 原因：java / node 进程持有的是原文件的句柄，mv 之后它们继续往那个
  # inode 里写，而 `>` 新建的文件永远是空的 —— 表现是"轮转了，但新日志
  # 一个字都不出现"，下次再查还以为服务挂了。清空原文件则句柄仍然有效，
  # 进程接着写同一个 inode，只是内容从零开始。
  #
  # 代价：复制与清空之间的零点几秒可能丢几行。对于"排查昨天的问题"这个
  # 用途完全可以接受，而重启服务去换日志文件则会打断正在跑的任务。
  rm -f "$f.1"
  if cp -f "$f" "$f.1" 2>/dev/null; then
    : > "$f"
  else
    warn "复制失败，跳过轮转 $(basename "$f")"
    return 1
  fi
  ok "已轮转 $(basename "$f")（${size_mb}MB → $(basename "$f").1，原文件已清空）"
}

cleanup_old() {
  local count=0
  while IFS= read -r f; do
    [ -z "$f" ] && continue
    if [ "$DRY_RUN" = "1" ]; then
      note "（演练）会删除过期日志 $(basename "$f")"
    else
      rm -f "$f"
      count=$((count + 1))
    fi
  done < <(find "$RUN_DIR" "$LOG_DIR" -maxdepth 1 -type f \
             \( -name '*.log.*' -o -name '*.gz' \) \
             -mtime "+$RETAIN_DAYS" 2>/dev/null)
  [ "$count" -gt 0 ] && ok "已删除 $count 个超过 ${RETAIN_DAYS} 天的历史日志"
}

cap_total() {
  local cap_kb=$(( TOTAL_CAP_MB * 1024 ))
  local total_kb
  total_kb=$(du -sk "$RUN_DIR" "$LOG_DIR" 2>/dev/null | awk '{s+=$1} END {print s+0}')

  if [ "${total_kb:-0}" -le "$cap_kb" ]; then
    return 0
  fi

  warn "日志总量 ${total_kb}KB 超过上限 ${cap_kb}KB，从最老的开始删"
  # 按修改时间升序删，删到降下来为止。只删 .1 及更老的，
  # 当前正在写的文件不能删 —— 删了进程会继续往不存在的 inode 写。
  while IFS= read -r f; do
    [ -z "$f" ] && continue
    total_kb=$(du -sk "$RUN_DIR" "$LOG_DIR" 2>/dev/null | awk '{s+=$1} END {print s+0}')
    [ "${total_kb:-0}" -le "$cap_kb" ] && break
    if [ "$DRY_RUN" = "1" ]; then
      note "（演练）会删除 $(basename "$f")"
    else
      rm -f "$f"
      note "已删除 $(basename "$f")"
    fi
  done < <(find "$RUN_DIR" "$LOG_DIR" -maxdepth 1 -type f -name '*.log.*' 2>/dev/null | sort)
}

# journald 清理。
#
# **这里不能只看退出码**：`journalctl --vacuum-size` 在删不掉归档文件时
# 仍然返回 0，只在 stderr 里写 `Permission denied`。实测（普通用户）
#
#     $ journalctl --user --vacuum-size=200M
#     Vacuuming done, freed 0B of archived journals from /var/log/journal.
#     Failed to delete archived journal ...journal~: Permission denied
#     $ echo $?
#     0
#
# 用法要 root（`/var/log/journal` 属 root:systemd-journal），所以这个脚本
# 以普通用户跑时**注定删不掉**。第一版照着退出码打了"已清理：378.8M → 378.8M"，
# 那比不清理更糟 —— 看日志的人以为已经处理过了。
#
# 现在的做法：真跑一次，然后**重新读占用并比较**。没降下来就如实报失败，
# 并给出可行的下一步（用 sudo 跑，或改 journald.conf 限死上限）。
vacuum_journal() {
  if ! command -v journalctl >/dev/null 2>&1; then
    note "没有 journalctl，跳过"
    return 0
  fi

  local before before_mb
  before=$(journal_usage_human)
  before_mb=$(journal_usage_mb)

  if [ "${before_mb:-0}" -le "$JOURNAL_CAP_MB" ]; then
    note "journald 占用 ${before}，未超 ${JOURNAL_CAP_MB}MB"
    return 0
  fi

  if [ "$DRY_RUN" = "1" ]; then
    note "（演练）会 vacuum journald：${before} → ${JOURNAL_CAP_MB}MB"
    note "（普通用户删不掉 /var/log/journal 下 root 拥有的归档，真跑多半需要 sudo）"
    return 0
  fi

  # --user 与 --system 分开：应用日志在 user journal 里，系统 journal 里
  # 还有内核/sudo 记录，那是排查"机器为什么重启"的依据，不该优先清。
  local err
  err=$(journalctl --user --vacuum-size="${JOURNAL_CAP_MB}M" 2>&1 | grep -c "Permission denied" || true)
  journalctl --system --vacuum-size="${JOURNAL_CAP_MB}M" >/dev/null 2>&1 || true

  local after after_mb
  after=$(journal_usage_human)
  after_mb=$(journal_usage_mb)

  if [ "${after_mb:-0}" -lt "${before_mb:-0}" ]; then
    ok "journald 已清理：${before} → ${after}（上限 ${JOURNAL_CAP_MB}MB）"
    return 0
  fi

  # 一点没降 = 没清成功。必须报失败，不能报成功。
  bad "journald 清理未生效：${before} → ${after}（仍是 ${after_mb}MB，上限 ${JOURNAL_CAP_MB}MB）"
  if [ "${err:-0}" -gt 0 ]; then
    note "原因：${err} 个归档文件 Permission denied —— /var/log/journal 属于 root"
    note "手动清理：sudo journalctl --vacuum-size=${JOURNAL_CAP_MB}M"
    note "或者限死上限（一次配好，长期有效）："
    note "  sudo sed -i 's/^#\\?SystemMaxUse=.*/SystemMaxUse=${JOURNAL_CAP_MB}M/' /etc/systemd/journald.conf"
    note "  sudo systemctl restart systemd-journald"
  else
    note "原因未知，手动排查：journalctl --user --vacuum-size=${JOURNAL_CAP_MB}M"
  fi
  return 1
}

journal_usage_human() {
  journalctl --user --disk-usage 2>/dev/null | grep -oE '[0-9.]+[KMG]' | head -1
}

journal_usage_mb() {
  journal_usage_human | awk '{n=$0; if (n=="") {print 0; exit}
                              v=substr(n,1,length(n)-1); u=substr(n,length(n),1);
                              if (u=="G") v*=1024; else if (u=="K") v/=1024;
                              printf "%d", v}'
}

if [ "$ACTION" = "install" ]; then
  install_timer
  exit 0
fi

echo "━━━ 日志维护（文件 ${MAX_SIZE_MB}MB/个，保留 ${RETAIN_DAYS} 天，文件总量 ${TOTAL_CAP_MB}MB，journald ${JOURNAL_CAP_MB}MB）━━━"
[ "$DRY_RUN" = "1" ] && warn "演练模式：不会真的改动任何文件"

echo "▶ 当前占用"
du -sh "$RUN_DIR"/*.log "$LOG_DIR"/*.log 2>/dev/null | sort -rh | head -10 || echo "  （没有日志文件）"

echo "▶ 轮转过大的文件"
for f in "$RUN_DIR"/*.log "$LOG_DIR"/*.log; do
  [ -f "$f" ] && rotate_one "$f"
done

echo "▶ 清理过期日志"
cleanup_old

echo "▶ 检查总量上限"
cap_total

echo "▶ journald"
vacuum_journal

echo "▶ 完成后占用"
du -sh "$RUN_DIR"/*.log "$LOG_DIR"/*.log 2>/dev/null | sort -rh | head -10 || echo "  （没有日志文件）"

echo "完成。"
