-- V15: 操作审计日志（需求"模块七 安全与权限"第 14 条：任务操作必须记录审计日志）
--
-- 设计要点：
--   1. 只追加，不修改、不删除。审计日志能被改写就失去意义。
--   2. 记录"做了什么 + 对象是谁 + 结果如何 + 从哪来"，四要素缺一不可。
--   3. 请求体与响应体只存**摘要**（截断到 2000 字），不存原始报文 ——
--      否则里面夹带的 token、密码会跟着日志一起泄露。
--   4. detail 单独 TEXT，业务字段全部独立列，便于按人/按对象/按时间检索。

CREATE TABLE IF NOT EXISTS hub_audit_log (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  -- 操作人：登录用户名。未登录场景（微信白名单外、网关）记来源标识。
  operator VARCHAR(64) NOT NULL COMMENT '操作人登录名或来源标识',
  operator_id BIGINT UNSIGNED DEFAULT NULL COMMENT 'sys_user.id，未登录为 NULL',
  -- 动作分类：CREATE/UPDATE/DELETE/EXECUTE/APPROVE/REJECT/CANCEL/RETRY/LOGIN/LOGOUT
  action VARCHAR(32) NOT NULL COMMENT '动作类型',
  -- 资源分类：TASK/AGENT/PROJECT/CHANNEL/MEMORY/APPROVAL/PROVIDER/IDENTITY/USER/RUNTIME
  target_type VARCHAR(32) NOT NULL COMMENT '资源类型',
  target_id VARCHAR(64) DEFAULT NULL COMMENT '资源标识，任务用 taskNo、Agent 用 agentKey',
  -- 一句话摘要，列表直接展示，不必展开 detail
  summary VARCHAR(500) NOT NULL COMMENT '人类可读的一句话',
  detail TEXT DEFAULT NULL COMMENT '补充明细（截断，不含凭据）',
  -- 结果：SUCCESS/FAILED/DENIED。DENIED 是"权限不足被拒"，与"执行了但失败了"分开
  result VARCHAR(16) NOT NULL DEFAULT 'SUCCESS' COMMENT 'SUCCESS/FAILED/DENIED',
  fail_reason VARCHAR(500) DEFAULT NULL COMMENT '失败或拒绝的原因',
  -- 来源：WEB/API/WECHAT/SYSTEM/SCHEDULER
  source VARCHAR(16) NOT NULL DEFAULT 'WEB' COMMENT '调用来源',
  ip VARCHAR(64) DEFAULT NULL,
  user_agent VARCHAR(255) DEFAULT NULL,
  -- 链路追踪：一次请求内多个审计条目可共用同一个 request_id
  request_id VARCHAR(64) DEFAULT NULL COMMENT '请求追踪 ID',
  duration_ms BIGINT DEFAULT NULL COMMENT '耗时，仅 EXECUTE 类有意义',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_audit_created (created_at),
  KEY idx_audit_operator (operator, created_at),
  KEY idx_audit_target (target_type, target_id, created_at),
  KEY idx_audit_action (action, created_at),
  KEY idx_audit_result (result, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='操作审计日志';
