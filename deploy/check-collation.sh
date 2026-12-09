#!/usr/bin/env bash
# 排序规则一致性检查：全库所有表的 collation 必须等于库默认 collation。
#
# 为什么需要这个脚本（而不是"写迁移的时候注意点"）：
#   M5 这个缺陷的形态是"三张表建表时多写了一句 COLLATE，两年后某个跨表 JOIN
#   才炸"。它不会在编译期报错、不会在单元测试里报错、也不会在那张表自己的
#   增删改查里报错 —— 只有"两张不同排序规则的表放在同一个 WHERE 里"那一条
#   SQL 真正跑到的时候才报 ERROR 1267。等它炸的时候，写那句 COLLATE 的人
#   早就忘了，排查的人要先去 information_schema 里翻，才知道问题在表结构。
#
#   所以判据不能是"迁移脚本里写了 ALTER TABLE"，而必须是"现在的库里是不是
#   真的一致"。迁移跑成功 ≠ 修好了：ALTER TABLE 对已经是目标值的列静默成功，
#   漏写一张表也不会报错。
#
# 用法：
#   bash deploy/check-collation.sh           # 查，有不一致则退出码 1
#   bash deploy/check-collation.sh --quiet   # 只在有问题时输出
#
# 依赖 deploy/.env 里的 MYSQL_ROOT_PASSWORD 与容器名（和 verify-deploy.sh 一致）。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT" || exit 9

QUIET=0
[ "${1:-}" = "--quiet" ] && QUIET=1

ENV_FILE="${ENV_FILE:-deploy/.env}"
if [ ! -f "$ENV_FILE" ]; then
  [ "$QUIET" = 0 ] && echo "跳过：找不到 $ENV_FILE（没有凭据就不猜）"
  exit 0
fi

# shellcheck disable=SC1090
set -a; . "$ENV_FILE"; set +a

DB="${MYSQL_DATABASE:-ai_hub}"
CONTAINER="${MYSQL_CONTAINER:-aihub-mysql}"

if ! docker ps --format '{{.Names}}' 2>/dev/null | grep -qx "$CONTAINER"; then
  [ "$QUIET" = 0 ] && echo "跳过：容器 $CONTAINER 没在跑"
  exit 0
fi

run_sql() {
  docker exec -i "$CONTAINER" mysql -uroot -p"$MYSQL_ROOT_PASSWORD" \
    --default-character-set=utf8mb4 "$DB" -N -B -e "$1" 2>&1 | grep -v "Using a password"
}

DEFAULT_COLL=$(run_sql "SELECT DEFAULT_COLLATION_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME='$DB';" | tr -d '\r')
if [ -z "$DEFAULT_COLL" ]; then
  [ "$QUIET" = 0 ] && echo "跳过：读不到库 $DB 的默认排序规则"
  exit 0
fi

# 表级：表的默认 collation 和库不一样
BAD_TABLES=$(run_sql "SELECT CONCAT(TABLE_NAME, ':', TABLE_COLLATION) FROM information_schema.TABLES WHERE TABLE_SCHEMA='$DB' AND TABLE_COLLATION <> '$DEFAULT_COLL' ORDER BY TABLE_NAME;" | tr -d '\r')

# 列级：列上显式写了别的 collation（表级一致、个别列不一致也会报 1267）
BAD_COLUMNS=$(run_sql "SELECT CONCAT(TABLE_NAME, '.', COLUMN_NAME, ':', COLLATION_NAME) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='$DB' AND COLLATION_NAME IS NOT NULL AND COLLATION_NAME <> '$DEFAULT_COLL' ORDER BY TABLE_NAME, ORDINAL_POSITION;" | tr -d '\r')

if [ -z "$BAD_TABLES" ] && [ -z "$BAD_COLUMNS" ]; then
  [ "$QUIET" = 0 ] && echo "排序规则一致：全库都是 $DEFAULT_COLL"
  exit 0
fi

echo "排序规则不一致 —— 库默认是 $DEFAULT_COLL，以下不是（跨表 JOIN 会报 ERROR 1267）："
if [ -n "$BAD_TABLES" ]; then
  echo "  表："
  echo "$BAD_TABLES" | while read -r line; do [ -n "$line" ] && echo "    - $line"; done
fi
if [ -n "$BAD_COLUMNS" ]; then
  echo "  列："
  echo "$BAD_COLUMNS" | while read -r line; do [ -n "$line" ] && echo "    - $line"; done
fi
echo
echo "修法：加一条 Flyway 迁移，对每张表"
echo "  ALTER TABLE \`<表>\` CONVERT TO CHARACTER SET utf8mb4 COLLATE $DEFAULT_COLL;"
echo "不要在各个 SQL 上挂 COLLATE 了事 —— 那修的是那一条查询，下一个写查询的人还会踩。"
exit 1
