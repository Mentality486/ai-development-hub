-- ============================================================================
-- V40 统一排序规则：把 hub_conversation / hub_conversation_message / hub_memory
-- 从 utf8mb4_unicode_ci 改成库默认的 utf8mb4_0900_ai_ci
--
-- 起因：V14 和 V21 建表时显式写了 COLLATE=utf8mb4_unicode_ci（那时候可能是顺手
-- 抄的，也可能只是想"用个通用的"），而 V6 之后那批表、以及库本身的默认值都是
-- utf8mb4_0900_ai_ci。MySQL 里字符串比较要求两侧排序规则一致，否则直接报
--
--   ERROR 1267 (HY000): Illegal mix of collations
--   (utf8mb4_0900_ai_ci,IMPLICIT) and (utf8mb4_unicode_ci,IMPLICIT) for operation '='
--
-- 这不是理论风险。V27 那条迁移（把微信标识存的用户记忆改成按登录名存）就撞上了，
-- 当时的处理是在 JOIN 条件上逐个挂 COLLATE：
--
--   ON cu.external_user_id = m.scope_key COLLATE utf8mb4_0900_ai_ci
--
-- 那种写法能用，但每多一个跨表查询就要多挂一次，而且**忘挂不会在编译期或测试里
-- 报错** —— 只有那一条 SQL 在真跑到的时候才炸，通常还是在生产里。修表结构比修
-- 每一条 SQL 便宜，而且一次修完，后来人不需要知道这个坑存在。
--
-- 为什么是 0900 而不是反过来把全库改成 unicode_ci：
--   1. 库默认已经是 0900，33 张表是 0900，只有 3 张是 unicode_ci —— 改 3 张
--      比改 33 张风险小；
--   2. utf8mb4_0900_ai_ci 是 MySQL 8 的默认，新加的表、新加的列不写 COLLATE
--      就自动一致，不会再漂；
--   3. 0900_ai_ci 基于 UCA 9.0，比 unicode_ci（UCA 4.0）新。
--
-- 行为会变的地方（如实记录，别当没有）：
--   两者的"大小写不敏感 + 重音不敏感"语义一致，ASCII 与常用 CJK 的等值判断
--   完全相同。差异只在极少数边缘字符上（例如某些兼容表意文字、以及 0900 里
--   新增的等价类）。本项目用到字符串等值比较的只有：
--     - hub_memory 的 (scope, scope_key, title) 三列 —— 对应 upsertByTitle，
--       标题都由系统生成、内容确定，不受影响；
--     - hub_conversation 的 session_key / active_key —— 全是 ASCII
--       （web:{id}:{key} / 微信哈希键 / openai:{user}），不受影响；
--     - 唯一索引 uk_conversation_active 建在 active_key 上，ASCII 不受影响。
--   所以这次改动在现有数据上不改变任何查询结果，只是让它们不再需要挂 COLLATE。
--
-- 为什么用 CONVERT TO 而不是逐列 MODIFY：
--   CONVERT TO 会同时转换所有字符列、重建索引、并更新表的默认排序规则；
--   逐列 MODIFY 要写 15 个列定义，漏一列就还是一半一半，而且索引上的排序规则
--   要单独处理。这三张表都不大（hub_memory 几十行、hub_conversation 几十行），
--   重建的代价可以忽略。
-- ============================================================================

ALTER TABLE `hub_conversation`
    CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

ALTER TABLE `hub_conversation_message`
    CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

ALTER TABLE `hub_memory`
    CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

-- 校验用：这条查询跑完应该返回 0 行。留在这里是因为「迁移跑成功」不等于
-- 「排序规则真的统一了」—— ALTER TABLE 对已经是目标排序规则的列会静默成功，
-- 漏写一张表也不会报错。真正的守卫是 deploy/check-collation.sh，那条会在
-- 部署自检（deploy/verify-deploy.sh）里自动跑，两边查的是同一件事。
SELECT TABLE_NAME, TABLE_COLLATION
FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_COLLATION <> (SELECT DEFAULT_COLLATION_NAME
                          FROM information_schema.SCHEMATA
                          WHERE SCHEMA_NAME = DATABASE());
