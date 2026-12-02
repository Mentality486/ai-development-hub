-- =====================================================================
-- V12：自研微信接入（iLink 协议直连，不再依赖 WeClaw）
--
-- 背景：原方案要装 Go + 编译 WeClaw + 手写配置，部署门槛太高。
-- 核实 WeClaw 源码后发现 iLink 协议是**标准 HTTP/JSON**（见
-- docs/自研微信接入说明.md），完全可以自己实现，部署成本降为"什么都不用装"。
--
-- 额外收获：getupdates 的响应里带 from_user_id，所以自研之后能拿到
-- **真正的发送者标识** —— 之前 WeClaw 的 HTTP 模式拿不到，只能按默认用户
-- 推断（INFERRED）。现在会话会标记为 IDENTIFIED。
--
-- 补列的写法说明：MySQL 8.0 **不支持** `ADD COLUMN IF NOT EXISTS`
-- （那是 MariaDB 语法，实测报 ERROR 1064），而存储过程需要 DELIMITER
-- 切换，Flyway 对此支持不稳。所以用 `SET @ddl = IF(条件, 'ALTER...', 'DO 0')`
-- + PREPARE/EXECUTE —— 单条语句完成条件 DDL，既幂等又不需要 DELIMITER。
-- =====================================================================

-- ---------------------------------------------------------------------
-- 登录凭据
--
-- 一个渠道对应一个微信号。目前只支持一个（表结构留了扩展位：
-- channel_id 上不加唯一约束，将来一个渠道挂多个号只需插多行）。
--
-- 安全：bot_token 等价于账号凭据，绝不写日志、不在接口里明文返回。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS hub_channel_credential (
  id            BIGINT       NOT NULL AUTO_INCREMENT,
  channel_id    BIGINT       NOT NULL COMMENT 'hub_channel.id',
  bot_token     VARCHAR(512) NOT NULL COMMENT 'iLink bot token，等价于账号凭据',
  bot_id        VARCHAR(128) NOT NULL COMMENT '机器人 ID（ilink_bot_id）',
  base_url      VARCHAR(255)     NULL COMMENT '登录响应里返回的 baseurl，为空用默认',
  ilink_user_id VARCHAR(128)     NULL COMMENT '登录用户 ID',

  -- 长轮询游标。**必须持久化** —— 它相当于"我读到哪了"，
  -- 进程重启后丢了会重放一批历史消息，污染会话计数。
  updates_buf   VARCHAR(4096)    NULL COMMENT 'getupdates 游标',
  -- 已处理到的最大 message_id，作为游标的第二道保险
  last_msg_id   BIGINT           NULL COMMENT '已处理的最大 message_id',

  -- ACTIVE / EXPIRED / DISABLED
  status        VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
  last_poll_at  DATETIME(3)      NULL COMMENT '最近一次成功拉取时间',
  last_error    VARCHAR(512)     NULL COMMENT '最近一次错误，成功后清空',
  enabled       TINYINT      NOT NULL DEFAULT 1,
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_credential_bot (bot_id),
  KEY idx_credential_channel (channel_id, enabled)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='微信 iLink 登录凭据';

-- ---------------------------------------------------------------------
-- 给已有表补列（幂等）
-- ---------------------------------------------------------------------

-- 会话补 context_token：微信判定"能不能给你发"的依据，发消息时必须原样带回
SET @ddl = IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'hub_channel_session'
     AND COLUMN_NAME = 'context_token') = 0,
  'ALTER TABLE hub_channel_session ADD COLUMN context_token VARCHAR(512) NULL COMMENT ''最近一条消息的 context_token，回消息必须带回''',
  'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

-- 会话补 reply_to：回消息的 to_user_id（与 external_user_id 可能不同：
-- 前者是"发给谁"，后者是"谁发来的"）
SET @ddl = IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'hub_channel_session'
     AND COLUMN_NAME = 'reply_to') = 0,
  'ALTER TABLE hub_channel_session ADD COLUMN reply_to VARCHAR(128) NULL COMMENT ''回消息时的 to_user_id''',
  'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

-- 消息补 transport：记录走的是哪条通道，排障时能区分自研与 WeClaw
SET @ddl = IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'hub_message'
     AND COLUMN_NAME = 'transport') = 0,
  'ALTER TABLE hub_message ADD COLUMN transport VARCHAR(16) NOT NULL DEFAULT ''WECLAW'' COMMENT ''WECLAW / NATIVE''',
  'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

-- 渠道补 transport：有了自研实现后 gateway_url 只在 WECLAW 模式下有意义
SET @ddl = IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'hub_channel'
     AND COLUMN_NAME = 'transport') = 0,
  'ALTER TABLE hub_channel ADD COLUMN transport VARCHAR(16) NOT NULL DEFAULT ''NATIVE'' COMMENT ''NATIVE / WECLAW''',
  'DO 0');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

-- 默认渠道切到自研实现
UPDATE hub_channel SET transport = 'NATIVE' WHERE channel_key = 'wechat';
