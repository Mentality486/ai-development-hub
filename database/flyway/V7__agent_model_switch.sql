-- 让每个 Agent 可以单独切换模型。
--
-- 背景：此前 hub.model-relay.model 是一个全局常量，三个 Agent 共用同一个模型，
-- 页面上看到的 model 只是"探测结果"（只读），改不动也不生效。
--
-- 这里新增 model_override 作为"用户显式指定的模型"，与 model（探测得到的实际模型）
-- 分两个字段存，语义不混：
--   model_override = NULL  → 用 application.yml 里的全局默认（hub.model-relay.model）
--   model_override = 'xxx' → 该 Agent 强制用 xxx
-- 执行时以 model_override 为准，执行完再由探测把真实生效的 model 回写，二者可对照。

ALTER TABLE agent_registry
    ADD COLUMN model_override VARCHAR(64) NULL COMMENT '用户指定的模型，NULL 表示跟随全局默认' AFTER model;

-- 可用模型清单放进库而不是写死在代码里：DeepSeek 增减模型时改配置即可，不用发版。
-- 注意这里存的是**真实 API 模型 ID**，不是产品名。
-- 实测：传 deepseek-v4.1-flash（产品名）会被拒，报
-- The supported API model names are deepseek-flash, deepseek-v4-pro
CREATE TABLE IF NOT EXISTS hub_model_option (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    provider     VARCHAR(32)  NOT NULL COMMENT '供应商标识，目前只有 deepseek',
    model_id     VARCHAR(64)  NOT NULL COMMENT '真实 API 模型 ID',
    display_name VARCHAR(64)  NOT NULL COMMENT '给人看的名字',
    note         VARCHAR(255) NULL     COMMENT '能力/限制说明',
    enabled      TINYINT      NOT NULL DEFAULT 1,
    sort_no      INT          NOT NULL DEFAULT 0,
    created_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_model_provider_id (provider, model_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '可切换的大模型清单';

INSERT INTO hub_model_option (provider, model_id, display_name, note, sort_no)
VALUES ('deepseek', 'deepseek-flash', 'DeepSeek V4.1 Flash', '上下文 1M，支持工具调用与长任务，日常开发默认', 10),
       ('deepseek', 'deepseek-v4-pro', 'DeepSeek V4 Pro', '推理更强，仅文本，成本更高，适合复杂重构', 20)
ON DUPLICATE KEY UPDATE display_name = VALUES(display_name), note = VALUES(note), sort_no = VALUES(sort_no);
