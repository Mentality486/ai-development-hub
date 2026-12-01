SET NAMES utf8mb4;
-- 第四阶段：任务中心（调度与状态机）
-- 设计要点：
--   1. 一个用户需求 = 一条 hub_task，拆解结果落在 hub_task_step（带 depends_on 依赖）
--   2. 调度决策必须留痕：dispatch_reason 记录"为什么选了它"，需求强制要求
--   3. 十态状态机，状态值集中在 TaskStatus 常量里，SQL 注释与代码保持一致
--   4. 大日志不进 hub_task，落 hub_task_log（按 task_id 索引，可后续按月归档）

CREATE TABLE IF NOT EXISTS hub_task (
  id BIGINT NOT NULL AUTO_INCREMENT,
  task_no VARCHAR(32) NOT NULL COMMENT '任务编号 TASK-10001',
  title VARCHAR(255) NOT NULL COMMENT '任务名称',
  raw_requirement MEDIUMTEXT NOT NULL COMMENT '用户原始需求，一字不改',
  task_type VARCHAR(32) NOT NULL DEFAULT 'OTHER' COMMENT 'CODE_CHANGE/BUG_FIX/CODE_REVIEW/TESTING/ANALYSIS/DOCUMENT/OTHER',
  complexity VARCHAR(16) NOT NULL DEFAULT 'SIMPLE' COMMENT 'SIMPLE/MEDIUM/COMPLEX',
  project_id BIGINT DEFAULT NULL,
  conversation_id BIGINT DEFAULT NULL,
  user_id BIGINT DEFAULT NULL COMMENT '发起人，用于权限与审计',
  parent_task_id BIGINT DEFAULT NULL COMMENT '父任务（子任务拆解）',
  primary_agent_id BIGINT DEFAULT NULL COMMENT '主执行 Agent',
  collaborator_agent_ids VARCHAR(255) DEFAULT NULL COMMENT '协作 Agent，逗号分隔',
  status VARCHAR(24) NOT NULL DEFAULT 'CREATED' COMMENT 'CREATED/ANALYZING/WAITING_APPROVAL/QUEUED/RUNNING/VERIFYING/SUCCESS/FAILED/CANCELLED/PAUSED',
  priority INT NOT NULL DEFAULT 50 COMMENT '越小越先，用户可调',
  analysis_summary TEXT COMMENT 'AI 分析过程摘要',
  dispatch_reason TEXT COMMENT '调度决策原因（为什么选这个 Agent）',
  worktree_path VARCHAR(512) DEFAULT NULL,
  branch_name VARCHAR(128) DEFAULT NULL,
  result_summary MEDIUMTEXT COMMENT '最终执行报告',
  error_message TEXT,
  build_result VARCHAR(16) DEFAULT NULL COMMENT 'SUCCESS/FAILED/SKIPPED',
  test_result VARCHAR(16) DEFAULT NULL COMMENT 'SUCCESS/FAILED/SKIPPED',
  diff_stat VARCHAR(255) DEFAULT NULL,
  started_at DATETIME(3) DEFAULT NULL,
  finished_at DATETIME(3) DEFAULT NULL,
  timeout_seconds INT NOT NULL DEFAULT 1800,
  retry_count INT NOT NULL DEFAULT 0,
  max_retry INT NOT NULL DEFAULT 2,
  request_id VARCHAR(128) DEFAULT NULL COMMENT '幂等键，微信重复投递时去重',
  version INT NOT NULL DEFAULT 0 COMMENT '乐观锁',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_task_no (task_no),
  UNIQUE KEY uk_task_request_id (request_id),
  KEY idx_task_status_time (status, created_at),
  KEY idx_task_project (project_id),
  KEY idx_task_user (user_id),
  KEY idx_task_agent (primary_agent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='任务';

CREATE TABLE IF NOT EXISTS hub_task_step (
  id BIGINT NOT NULL AUTO_INCREMENT,
  task_id BIGINT NOT NULL,
  seq INT NOT NULL COMMENT '步骤序号，从 1 开始',
  title VARCHAR(255) NOT NULL,
  description TEXT,
  agent_id BIGINT DEFAULT NULL COMMENT '该步由谁执行',
  status VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/RUNNING/SUCCESS/FAILED/SKIPPED',
  depends_on VARCHAR(255) DEFAULT NULL COMMENT '前置 seq，逗号分隔，空表示可立即执行',
  output_summary TEXT,
  error_message TEXT,
  run_id BIGINT DEFAULT NULL COMMENT '关联 agent_run.id，便于查执行日志',
  started_at DATETIME(3) DEFAULT NULL,
  finished_at DATETIME(3) DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_step_seq (task_id, seq),
  KEY idx_step_task_status (task_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='任务步骤';

CREATE TABLE IF NOT EXISTS hub_task_agent (
  id BIGINT NOT NULL AUTO_INCREMENT,
  task_id BIGINT NOT NULL,
  agent_id BIGINT NOT NULL,
  role VARCHAR(16) NOT NULL COMMENT 'PRIMARY/REVIEWER/ASSIST',
  score INT DEFAULT NULL COMMENT '匹配得分',
  score_detail VARCHAR(1000) DEFAULT NULL COMMENT '打分明细，可解释',
  session_id BIGINT DEFAULT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'ASSIGNED' COMMENT 'ASSIGNED/RUNNING/DONE/FAILED',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_ta_task (task_id),
  KEY idx_ta_agent (agent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='任务与 Agent 的关系';

CREATE TABLE IF NOT EXISTS hub_task_log (
  id BIGINT NOT NULL AUTO_INCREMENT,
  task_id BIGINT NOT NULL,
  step_id BIGINT DEFAULT NULL,
  log_type VARCHAR(16) NOT NULL DEFAULT 'SYSTEM' COMMENT 'STATE/AGENT/TOOL/BUILD/TEST/SYSTEM/DECISION',
  `level` VARCHAR(8) NOT NULL DEFAULT 'INFO' COMMENT 'INFO/WARN/ERROR',
  content TEXT NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_log_task_time (task_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='任务日志（大表，后续按月归档）';