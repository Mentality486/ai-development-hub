-- ============================================================================
-- V21 会话落库
--
-- 为什么现在才做：原先对话历史只放在 CommandService 的内存 LRU 里，注释写着
-- 「真正的会话持久化属于第六阶段一起做」。实际跑下来它有四个后果：
--   1. 后端重启 = 全部忘掉，用户会以为小明"变笨了"；
--   2. 前端「重新开始」只清了界面，后端历史还在，用户以为从头开始了其实没有；
--   3. 微信侧和网页侧各自一份内存，谁也看不到对方说过什么；
--   4. 这两个问题都没法靠"改内存结构"解决 —— 内存里本来就没有地方存。
--
-- 为什么不复用 hub_message：那张表记的是「渠道上收发了什么」（带 send_status、
-- external_msg_id、微信侧的推送状态），是通信层的事实；这里记的是「送进模型里
-- 的是什么」，是推理层的事实。两件事会分叉 —— 一条微信消息可能触发两次模型调用
-- （先看图、再答问题），而一次模型调用也可能没有任何渠道消息（网页端）。
-- 而且 hub_message.content 限长 8000 字符，装不下完整历史。
--
-- 为什么 hub_conversation 可以有多个 status=CLOSED 但只有一条 ACTIVE：
-- 「重新开始」不该删除历史 —— 上周说过什么是有价值的记录，删掉就查不到了。
-- 用 active_key 实现"同一会话键下只能有一条活跃对话"：
--   ACTIVE 时 active_key = session_key；CLOSED 时置 NULL。
-- MySQL 的唯一索引允许多个 NULL，正好表达"历史可以有很多条，活跃的只能有一条"。
-- （和 V19 给 hub_identity.user_id 用同一个手法）
-- ============================================================================

CREATE TABLE IF NOT EXISTS `hub_conversation`
(
    `id`              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `session_key`     VARCHAR(128) NOT NULL COMMENT '会话键：web:{userId}:{key} / 微信哈希键 / openai:{user}',
    `active_key`      VARCHAR(128) DEFAULT NULL COMMENT 'ACTIVE 时等于 session_key，CLOSED 时置 NULL。唯一索引靠它保证只有一个活跃对话',
    `user_id`         BIGINT       DEFAULT NULL COMMENT '这段对话属于哪个系统账号；NULL=未登录（/v1 共享口令）',
    `project_id`      BIGINT       DEFAULT NULL COMMENT '对话锚定的项目，随消息更新',
    `channel`         VARCHAR(32)  NOT NULL DEFAULT 'web' COMMENT 'web / wechat / openai，用于区分来源',
    `title`           VARCHAR(200) DEFAULT NULL COMMENT '首条用户消息截断，给未来的对话列表用',
    `message_count`   INT          NOT NULL DEFAULT 0 COMMENT '已存消息条数（只计 user/assistant）',
    `status`          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / CLOSED',
    `last_message_at` DATETIME(3)  DEFAULT NULL,
    `created_at`      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    -- 活跃对话的唯一性：这段对话是不是"当前这段"的唯一判据
    UNIQUE KEY `uk_conversation_active` (`active_key`),
    -- 取某会话键的历史对话、以及"最近聊过什么"
    KEY `idx_conversation_session` (`session_key`, `status`, `id`),
    KEY `idx_conversation_user` (`user_id`, `last_message_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT ='对话（一次会话键下的一个连续上下文）。重新开始=关闭旧的、开新的';

CREATE TABLE IF NOT EXISTS `hub_conversation_message`
(
    `id`              BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键，同时是对话内的顺序（自增单调，天然有序）',
    `conversation_id` BIGINT      NOT NULL COMMENT '所属对话',
    `role`            VARCHAR(16) NOT NULL COMMENT 'user / assistant（system 提示词每次现拼，不落库）',
    `content`         MEDIUMTEXT  NOT NULL COMMENT '消息正文。MEDIUMTEXT 而不是 TEXT：长回答确实会超过 64KB',
    `image_count`     INT         NOT NULL DEFAULT 0 COMMENT '这条消息带了几张图。只记数量不存图 —— 图片 base64 几十万字符，存进历史会让每轮都重发一遍',
    `prompt_tokens`   INT         DEFAULT NULL COMMENT '仅 assistant 行：这轮实际用了多少输入 token',
    `completion_tokens` INT       DEFAULT NULL COMMENT '仅 assistant 行：这轮实际输出多少 token',
    `created_at`      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    -- 按对话取最近 N 条（ORDER BY id DESC LIMIT n），这是唯一的读法
    KEY `idx_message_conversation` (`conversation_id`, `id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT ='对话消息。system 提示词不落库 —— 它每次由身份+项目+记忆现拼，存下来只会立刻过期';

-- 存量数据的处理：V21 之前的历史都在内存里，重启即失，没有可迁移的内容。
-- 这里刻意不做任何 INSERT ... SELECT。
