-- V3: ACP 会话与单 Agent 执行
-- agent_session  Agent 会话（一个长驻 ACP 子进程 + 一个 sessionId）
-- agent_run      一次执行（一条 prompt 一次 run，可追溯、可取消、可统计）
-- agent_run_log  执行日志（独立表，避免主表被大文本撑爆；按 run_id 归档删除）
-- 全部 IF NOT EXISTS，保证脚本可重复执行

CREATE TABLE IF NOT EXISTS agent_session (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  session_key VARCHAR(64) NOT NULL COMMENT '对外稳定标识，UUID',
  agent_id BIGINT UNSIGNED NOT NULL,
  agent_key VARCHAR(64) NOT NULL COMMENT '冗余，便于按 Agent 统计而不必 join',
  acp_session_id VARCHAR(128) DEFAULT NULL COMMENT 'ACP session/new 返回的 sessionId',
  protocol_version INT DEFAULT NULL,
  model VARCHAR(128) DEFAULT NULL COMMENT '会话协商出的模型，来自 configOptions',
  mode VARCHAR(64) DEFAULT NULL COMMENT 'build / plan 等会话模式',
  cwd VARCHAR(512) NOT NULL COMMENT '会话工作目录，必须为 WSL Linux 路径',
  status VARCHAR(32) NOT NULL DEFAULT 'CREATED'
    COMMENT 'CREATED/ACTIVE/BUSY/CLOSED/ERROR',
  run_count INT NOT NULL DEFAULT 0,
  title VARCHAR(255) DEFAULT NULL,
  last_error TEXT,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  last_active_at DATETIME(3) DEFAULT NULL,
  closed_at DATETIME(3) DEFAULT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_agent_session_key (session_key),
  KEY idx_agent_session_agent (agent_id, status),
  KEY idx_agent_session_active (last_active_at),
  CONSTRAINT fk_agent_session_agent FOREIGN KEY (agent_id) REFERENCES agent_registry (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='ACP 会话';

CREATE TABLE IF NOT EXISTS agent_run (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  run_no VARCHAR(32) NOT NULL COMMENT '对外编号 RUN-10001',
  session_id BIGINT UNSIGNED NOT NULL,
  agent_id BIGINT UNSIGNED NOT NULL,
  agent_key VARCHAR(64) NOT NULL,
  prompt MEDIUMTEXT NOT NULL COMMENT '用户原始指令，不裁剪',
  status VARCHAR(32) NOT NULL DEFAULT 'QUEUED'
    COMMENT 'QUEUED/RUNNING/SUCCESS/FAILED/CANCELLED/TIMEOUT',
  stop_reason VARCHAR(64) DEFAULT NULL COMMENT 'end_turn / cancelled / max_tokens ...',
  output MEDIUMTEXT COMMENT 'Agent 汇总后的最终文本',
  error TEXT,
  input_tokens INT DEFAULT NULL,
  output_tokens INT DEFAULT NULL,
  total_tokens INT DEFAULT NULL,
  cost_amount DECIMAL(12,6) DEFAULT NULL,
  files_changed INT DEFAULT NULL COMMENT '由工作区守卫实测，不取 Agent 自述',
  added_lines INT DEFAULT NULL,
  deleted_lines INT DEFAULT NULL,
  out_of_bound_files TEXT COMMENT '越界改动清单（正常情况下为空）',
  started_at DATETIME(3) DEFAULT NULL,
  finished_at DATETIME(3) DEFAULT NULL,
  duration_ms BIGINT DEFAULT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_agent_run_no (run_no),
  KEY idx_agent_run_session (session_id, id),
  KEY idx_agent_run_status (status, created_at),
  KEY idx_agent_run_agent (agent_id, created_at),
  CONSTRAINT fk_agent_run_session FOREIGN KEY (session_id) REFERENCES agent_session (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='单次 Agent 执行';

CREATE TABLE IF NOT EXISTS agent_run_log (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  run_id BIGINT UNSIGNED NOT NULL,
  seq INT NOT NULL COMMENT '同一 run 内自增序号，保证前端回放有序',
  kind VARCHAR(32) NOT NULL COMMENT 'LIFECYCLE/MESSAGE/THOUGHT/TOOL/PERMISSION/USAGE/ERROR/FS',
  content TEXT,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_agent_run_log_seq (run_id, seq),
  KEY idx_agent_run_log_run (run_id, id),
  CONSTRAINT fk_agent_run_log_run FOREIGN KEY (run_id) REFERENCES agent_run (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='执行日志（大文本独立存储）';
