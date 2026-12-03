-- 大模型用量与上下文占用
--
-- 为什么要单独一张表而不是往 hub_message 上加列：
--   1. 一次用户消息可能触发多次模型调用（意图判断、任务拆解、正文生成），
--      挂在消息上只有一行，等于给多次调用记了同一笔账。
--   2. 自检（self-test）根本不产生消息，但实实在在花了 token。
--   3. 用量要看的是"按模型/按场景/按人"的聚合，那需要行级明细。
--
-- 为什么不落"余额""剩余额度"这类字段：供应商的额度由供应商说了算，
-- 本地记的余额一旦和真实值漂移，比不显示更糟。这里只记客观发生过的调用。

CREATE TABLE IF NOT EXISTS hub_llm_usage
(
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    provider          VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '供应商 key，如 magpie',
    model             VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '实际调用的模型 ID',
    scene             VARCHAR(32)  NOT NULL DEFAULT 'chat' COMMENT 'stream/oneshot/vision/self_test',
    user_id           BIGINT       NULL COMMENT '谁触发的；NULL=系统级（自检、巡检）',
    project_id        BIGINT       NULL COMMENT '当时锚定的项目，用于按项目统计',
    session_key       VARCHAR(128) NULL COMMENT '会话键，用于算"这段对话用了多少上下文"',
    prompt_tokens     INT          NOT NULL DEFAULT 0,
    completion_tokens INT          NOT NULL DEFAULT 0,
    total_tokens      INT          NOT NULL DEFAULT 0,
    cached_tokens     INT          NOT NULL DEFAULT 0 COMMENT '命中提示缓存的 token，直接省钱的那部分',
    context_window    INT          NULL COMMENT '调用时该模型的上下文上限，NULL=未知',
    duration_ms       BIGINT       NULL,
    ok                TINYINT      NOT NULL DEFAULT 1,
    error             VARCHAR(512) NULL,
    created_at        DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_llm_usage_time (created_at),
    KEY idx_llm_usage_user (user_id, created_at),
    KEY idx_llm_usage_session (session_key, created_at),
    KEY idx_llm_usage_model (model, created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='大模型调用用量明细，只增不改';

-- 上下文窗口：没有它就没法把"这次用了 12 万 token"换算成"占了多少"。
-- 数字来自供应商 /v1/models 的 context_length（magpie 与 DeepSeek 都返回）。
ALTER TABLE hub_model_option
    ADD COLUMN context_window INT NULL COMMENT '上下文窗口（token）；NULL=未知，前端不画占比' AFTER note;

UPDATE hub_model_option SET context_window = 1000000 WHERE provider = 'magpie' AND model_id = 'group/never-stuck';
UPDATE hub_model_option SET context_window = 960000 WHERE provider = 'magpie' AND model_id = 'workbuddy/hy4flash-free';
UPDATE hub_model_option SET context_window = 1000000 WHERE provider = 'magpie' AND model_id = 'workbuddy/deepseek-v4.1-flash';
UPDATE hub_model_option SET context_window = 1000000 WHERE provider = 'magpie' AND model_id = 'deepseek/deepseek-flash';
-- DeepSeek 直连的 v4 系列是 128K，和 magpie 路由到的不一样，别抄上面的数字
UPDATE hub_model_option SET context_window = 128000 WHERE provider = 'deepseek' AND model_id = 'deepseek-flash';
UPDATE hub_model_option SET context_window = 128000 WHERE provider = 'deepseek' AND model_id = 'deepseek-v4-pro';
