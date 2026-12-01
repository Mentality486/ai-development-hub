-- V4: 补齐 agent_session.updated_at
--
-- 背景（真实缺陷）：V3 建 agent_session 时给了 created_at / last_active_at / closed_at，
-- 漏了 updated_at，而 AgentSessionMapper 的 closeSession / bumpRunCount / updateStatus
-- 三条 UPDATE 都写了 "updated_at = NOW(3)"，导致建会话时直接报
-- `Unknown column 'updated_at' in 'field list'`。
--
-- 为什么不直接改 V3：V3 已经在数据库里执行过，改了会触发 Flyway 校验和不一致
-- （validate-on-migrate=true），对已经跑过 V3 的环境就是启动失败。
-- 因此按"已发布的迁移不再改写"的规矩，用 V4 增量补。

ALTER TABLE agent_session
  ADD COLUMN updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
    ON UPDATE CURRENT_TIMESTAMP(3) AFTER closed_at;
