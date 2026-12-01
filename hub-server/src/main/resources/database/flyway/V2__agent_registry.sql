-- V2: Agent 注册中心
-- agent_registry      Agent 注册信息（每台机器上的每个 Agent 一行）
-- agent_capability    能力画像（可配置权重，不是写死的真实能力）
-- agent_status_history 状态变更历史（用于解释"为什么现在不可用"）
-- 全部 IF NOT EXISTS + 幂等插入，保证脚本可重复执行

CREATE TABLE IF NOT EXISTS agent_registry (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  agent_key VARCHAR(64) NOT NULL COMMENT '稳定标识: claude-code / codex / opencode',
  display_name VARCHAR(64) NOT NULL,
  agent_type VARCHAR(32) NOT NULL COMMENT 'CLAUDE_CODE/CODEX/OPENCODE/ACP/HTTP/CLI',
  executable_path VARCHAR(512) DEFAULT NULL COMMENT 'WSL 绝对路径，绝不依赖 PATH',
  version VARCHAR(64) DEFAULT NULL,
  model VARCHAR(128) DEFAULT NULL,
  protocol VARCHAR(32) NOT NULL DEFAULT 'ACP' COMMENT 'ACP/CLI/HTTP',
  acp_command VARCHAR(512) DEFAULT NULL COMMENT '拉起 ACP 服务的完整命令',
  acp_adapter_path VARCHAR(512) DEFAULT NULL COMMENT 'ACP 适配器可执行文件（Claude/Codex 需要）',
  status VARCHAR(32) NOT NULL DEFAULT 'NOT_INSTALLED'
    COMMENT 'NOT_INSTALLED/INSTALLED/UNAUTHENTICATED/CONNECTABLE/ONLINE/BUSY/OFFLINE/ERROR/UNSUPPORTED',
  auth_status VARCHAR(32) NOT NULL DEFAULT 'UNKNOWN' COMMENT 'UNKNOWN/AUTHENTICATED/UNAUTHENTICATED',
  auth_method VARCHAR(64) DEFAULT NULL,
  max_concurrency INT NOT NULL DEFAULT 1,
  current_sessions INT NOT NULL DEFAULT 0,
  success_count INT NOT NULL DEFAULT 0,
  fail_count INT NOT NULL DEFAULT 0,
  work_dir VARCHAR(512) DEFAULT NULL,
  last_heartbeat_at DATETIME(3) DEFAULT NULL,
  last_checked_at DATETIME(3) DEFAULT NULL,
  last_error TEXT,
  enabled TINYINT(1) NOT NULL DEFAULT 1,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_agent_registry_key (agent_key),
  KEY idx_agent_registry_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Agent 注册信息';

CREATE TABLE IF NOT EXISTS agent_capability (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  agent_id BIGINT UNSIGNED NOT NULL,
  capability_code VARCHAR(64) NOT NULL COMMENT 'JAVA_DEV/SPRING_BOOT/REFACTOR/CODE_READ/BUGFIX/ARCH_ANALYSIS/CODE_REVIEW/TESTING/MULTI_MODEL/AUX_DEV',
  capability_name VARCHAR(64) NOT NULL,
  weight INT NOT NULL DEFAULT 50 COMMENT '0-100，人工初始画像，非真实能力',
  supported TINYINT(1) NOT NULL DEFAULT 1,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_agent_capability (agent_id, capability_code),
  KEY idx_agent_capability_code (capability_code),
  CONSTRAINT fk_agent_capability_agent FOREIGN KEY (agent_id) REFERENCES agent_registry (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Agent 能力画像';

CREATE TABLE IF NOT EXISTS agent_status_history (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  agent_id BIGINT UNSIGNED NOT NULL,
  from_status VARCHAR(32) DEFAULT NULL,
  to_status VARCHAR(32) NOT NULL,
  reason VARCHAR(512) DEFAULT NULL,
  detail TEXT,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_agent_status_history_agent (agent_id, created_at),
  CONSTRAINT fk_agent_status_history_agent FOREIGN KEY (agent_id) REFERENCES agent_registry (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Agent 状态变更历史';

-- ---------------------------------------------------------------------------
-- 内置三个 Agent（状态初始为 NOT_INSTALLED，真实状态由启动时发现流程写入）
-- 可执行路径必须是 WSL 绝对路径，禁止依赖 PATH —— 实测不设 PATH 时 claude 会命中
-- /mnt/d/ProgramFiles/nvm/nodejs/claude 这个 Windows shim 并报 Exec format error。
-- ---------------------------------------------------------------------------
INSERT INTO agent_registry
  (agent_key, display_name, agent_type, executable_path, protocol, acp_command, acp_adapter_path, status, max_concurrency, work_dir)
VALUES
  ('claude-code', 'Claude Code', 'CLAUDE_CODE',
   '/home/wangchong/.npm-global/bin/claude', 'ACP',
   '/home/wangchong/.npm-global/bin/claude-agent-acp', '/home/wangchong/.npm-global/bin/claude-agent-acp',
   'NOT_INSTALLED', 1, '/home/wangchong/ai-hub/worktrees'),
  ('codex', 'Codex CLI', 'CODEX',
   '/home/wangchong/.npm-global/bin/codex', 'ACP',
   '/home/wangchong/.npm-global/bin/codex-acp', '/home/wangchong/.npm-global/bin/codex-acp',
   'NOT_INSTALLED', 1, '/home/wangchong/ai-hub/worktrees'),
  ('opencode', 'OpenCode', 'OPENCODE',
   '/home/wangchong/.npm-global/bin/opencode', 'ACP',
   '/home/wangchong/.npm-global/bin/opencode acp', NULL,
   'NOT_INSTALLED', 2, '/home/wangchong/ai-hub/worktrees')
ON DUPLICATE KEY UPDATE display_name = VALUES(display_name), agent_type = VALUES(agent_type);

-- 能力画像初始值（人工设定，仅用于同档位排序，不代表实测能力）
-- CLAUDE_CODE: Java/Spring Boot、复杂重构、代码阅读、Bug 修复、架构分析
-- CODEX:       代码实现、Bug 修复、代码审查、自动化测试、复杂逻辑验证
-- OPENCODE:    辅助开发、多模型代码任务、代码分析、补充执行
INSERT INTO agent_capability (agent_id, capability_code, capability_name, weight, supported)
SELECT a.id, c.code, c.name, c.weight, 1
FROM agent_registry a
JOIN (
  SELECT 'claude-code' AS k, 'JAVA_DEV' AS code, 'Java 开发' AS name, 95 AS weight
  UNION ALL SELECT 'claude-code', 'SPRING_BOOT', 'Spring Boot 开发', 95
  UNION ALL SELECT 'claude-code', 'REFACTOR', '复杂代码重构', 92
  UNION ALL SELECT 'claude-code', 'CODE_READ', '代码阅读理解', 94
  UNION ALL SELECT 'claude-code', 'BUGFIX', 'Bug 修复', 88
  UNION ALL SELECT 'claude-code', 'ARCH_ANALYSIS', '项目架构分析', 90
  UNION ALL SELECT 'claude-code', 'CODE_REVIEW', '代码审查', 85
  UNION ALL SELECT 'claude-code', 'TESTING', '自动化测试', 80
  UNION ALL SELECT 'claude-code', 'MULTI_MODEL', '多模型任务', 20
  UNION ALL SELECT 'claude-code', 'AUX_DEV', '辅助开发', 70
  UNION ALL SELECT 'codex', 'JAVA_DEV', 'Java 开发', 86
  UNION ALL SELECT 'codex', 'SPRING_BOOT', 'Spring Boot 开发', 84
  UNION ALL SELECT 'codex', 'REFACTOR', '复杂代码重构', 78
  UNION ALL SELECT 'codex', 'CODE_READ', '代码阅读理解', 82
  UNION ALL SELECT 'codex', 'BUGFIX', 'Bug 修复', 88
  UNION ALL SELECT 'codex', 'ARCH_ANALYSIS', '项目架构分析', 75
  UNION ALL SELECT 'codex', 'CODE_REVIEW', '代码审查', 90
  UNION ALL SELECT 'codex', 'TESTING', '自动化测试', 92
  UNION ALL SELECT 'codex', 'MULTI_MODEL', '多模型任务', 20
  UNION ALL SELECT 'codex', 'AUX_DEV', '辅助开发', 72
  UNION ALL SELECT 'opencode', 'JAVA_DEV', 'Java 开发', 68
  UNION ALL SELECT 'opencode', 'SPRING_BOOT', 'Spring Boot 开发', 62
  UNION ALL SELECT 'opencode', 'REFACTOR', '复杂代码重构', 55
  UNION ALL SELECT 'opencode', 'CODE_READ', '代码阅读理解', 70
  UNION ALL SELECT 'opencode', 'BUGFIX', 'Bug 修复', 60
  UNION ALL SELECT 'opencode', 'ARCH_ANALYSIS', '项目架构分析', 58
  UNION ALL SELECT 'opencode', 'CODE_REVIEW', '代码审查', 65
  UNION ALL SELECT 'opencode', 'TESTING', '自动化测试', 66
  UNION ALL SELECT 'opencode', 'MULTI_MODEL', '多模型任务', 88
  UNION ALL SELECT 'opencode', 'AUX_DEV', '辅助开发', 85
) c ON c.k = a.agent_key
ON DUPLICATE KEY UPDATE capability_name = VALUES(capability_name);
