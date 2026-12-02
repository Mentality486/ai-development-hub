-- =====================================================================
-- V8：AI 虚拟员工身份中心 + 总指挥大模型接入
--
-- 背景（必须先讲清楚，否则后面几条设计看不懂）：
--
-- 1) 之前系统里"小明"只是个名字，没有任何 LLM 调用代码。总指挥实际不存在。
--    本迁移把身份与大模型接进来。
--
-- 2) 小明的大模型必须和"执行 Agent 的模型"分开管。两者是不同的东西：
--    - 小明（总指挥）用 OpenAI 兼容的 /v1/chat/completions 直接对话，
--      负责理解需求、拆解、选 Agent、汇报。
--    - Claude Code / Codex / OpenCode 是被拉起的子进程，模型通过环境变量
--      注入（见 AgentModelRelay），跟这里无关。
--    混在一起会导致"改小明的模型把 Agent 弄坏"，所以用独立的表 + 独立字段。
--
-- 3) 模型清单复用 V7 已建的 hub_model_option，不新建重复表。
--    模型是"数据"不是"代码常量"——加一个新模型不该改代码。
-- =====================================================================

-- ---------------------------------------------------------------------
-- AI 虚拟员工身份
--
-- 为什么要在表里存 Markdown 路径而不是只存文本：
--   需求要求人格/规则用 Markdown 文件管理，人能直接改、能进 Git 版本对比。
--   但文件内容也要能通过后台编辑，所以两边都要：字段存"内容快照"便于查询与
--   列表展示，文件是权威来源，启动时以文件为准回填。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS hub_identity (
  id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  employee_no     VARCHAR(32)  NOT NULL COMMENT '工号，如 AI-0001',
  name            VARCHAR(64)  NOT NULL COMMENT '员工名称，如 小明',
  position        VARCHAR(64)  NOT NULL COMMENT '职位，如 AI 研发总监',
  avatar          VARCHAR(255)     NULL COMMENT '头像地址或图标名',
  intro           TEXT             NULL COMMENT '自我介绍',
  -- 身份边界：微信真实账号与 AI 虚拟员工是两个东西，绝不可混同。
  -- 这里只记"用哪个微信号对外说话"，不记微信号本身是员工。
  channel_identity VARCHAR(128)    NULL COMMENT '对外的微信标识（仅通信出口）',
  -- 人格与规则文件在 WSL 里的绝对路径。用绝对路径是因为进程 cwd 不可靠。
  profile_path    VARCHAR(255)     NULL COMMENT 'identity/profile.md',
  personality_path VARCHAR(255)    NULL COMMENT 'identity/personality.md',
  rules_path      VARCHAR(255)     NULL COMMENT 'identity/rules.md',
  -- 总指挥当前使用的大模型。provider 与 model 分开存，
  -- 因为同一个 provider 下有多个 model，切模型不该动 provider。
  llm_provider    VARCHAR(32)  NOT NULL DEFAULT 'deepseek' COMMENT '大模型供应商',
  llm_model       VARCHAR(64)  NOT NULL DEFAULT 'deepseek-flash' COMMENT '大模型 ID',
  status          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE/INACTIVE',
  created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_identity_employee_no (employee_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI 虚拟员工身份';

-- ---------------------------------------------------------------------
-- 大模型供应商接入点
--
-- 只存"怎么连"，不存密钥。密钥一律走环境变量（api_key_env 记变量名），
-- 理由：需求明令 Token/API Key/密码不得写入日志，也不该躺在数据库里被
-- 任何人 SELECT 出来。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS hub_llm_provider (
  id           BIGINT       NOT NULL AUTO_INCREMENT,
  provider_key VARCHAR(32)  NOT NULL COMMENT '标识，如 deepseek',
  display_name VARCHAR(64)  NOT NULL COMMENT '显示名',
  base_url     VARCHAR(255) NOT NULL COMMENT 'OpenAI 兼容根地址，不带 /chat/completions',
  api_key_env  VARCHAR(64)  NOT NULL COMMENT '存放密钥的环境变量名，不存密钥本身',
  -- 有的供应商模型名要带前缀（OpenCode 里是 deepseek/xxx），总指挥这条链路
  -- 是直连 OpenAI 兼容接口，不需要前缀，所以显式声明避免踩坑。
  model_prefix VARCHAR(32)      NULL COMMENT '模型名前缀，为空表示不加',
  enabled      TINYINT      NOT NULL DEFAULT 1,
  sort_no      INT          NOT NULL DEFAULT 100,
  created_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_llm_provider_key (provider_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='大模型供应商接入点';

-- ---------------------------------------------------------------------
-- 默认身份：小明
-- employee_no 用固定值，重复执行时走 ON DUPLICATE KEY UPDATE 保持幂等。
-- 注意这里刻意不覆盖 name/position/llm_model —— 用户改过的值不能被重跑脚本冲掉。
-- ---------------------------------------------------------------------
INSERT INTO hub_identity
  (employee_no, name, position, intro, profile_path, personality_path, rules_path,
   llm_provider, llm_model, status)
VALUES
  ('AI-0001', '小明', 'AI 研发总监',
   '我是小明，你的 AI 研发总监。你说需求，我负责想清楚怎么做、派给合适的 Agent 去做、做完验收，再把结果告诉你。',
   '/home/wangchong/ai-hub/identity/profile.md',
   '/home/wangchong/ai-hub/identity/personality.md',
   '/home/wangchong/ai-hub/identity/rules.md',
   'deepseek', 'deepseek-flash', 'ACTIVE')
ON DUPLICATE KEY UPDATE updated_at = NOW(3);

-- ---------------------------------------------------------------------
-- 供应商：DeepSeek（当前唯一实测可用的）
-- 密钥来自 deploy/.env 的 DEEPSEEK_API_KEY，由 start.sh 注入进程环境。
-- ---------------------------------------------------------------------
INSERT INTO hub_llm_provider
  (provider_key, display_name, base_url, api_key_env, model_prefix, enabled, sort_no)
VALUES
  ('deepseek', 'DeepSeek', 'https://api.deepseek.com/v1', 'DEEPSEEK_API_KEY', NULL, 1, 10)
ON DUPLICATE KEY UPDATE
  display_name = VALUES(display_name),
  base_url     = VALUES(base_url),
  api_key_env  = VALUES(api_key_env),
  enabled      = VALUES(enabled);
