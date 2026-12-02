-- =====================================================================
-- V11：微信接入渠道（hub-channel）
--
-- 对应需求"模块九 微信交互中心"与"安全第 2 条：必须建立微信用户白名单"。
--
-- 设计取舍（每条都是被需求或实测逼出来的）：
--
-- 1) 为什么不把渠道配置塞进一个 JSON 字段
--    需求明令"不允许将所有数据简单塞入一个 JSON 字段"。这里拆成结构化列，
--    代价是加字段要写迁移，收益是"某个渠道掉线了"能直接 WHERE 查出来，
--    而不是把 N 行 JSON 拉回来在内存里过滤。
--
-- 2) 为什么白名单单独一张表而不是给 sys_user 加个 wechat_id 列
--    微信账号与系统用户是**两件事**（需求模块一明确要求区分）。一个微信账号
--    可以绑到某个系统用户，也可以只登记不绑定；反过来一个系统用户可以没有微信。
--    用关联表才表达得清楚，加列会把两者绑死。
--
-- 3) 为什么 hub_message 要存 direction 和 external_msg_id
--    没有 direction 就分不清"用户说的"和"小明说的"，回放对话时顺序会乱。
--    external_msg_id 用于去重 —— WeClaw 的语音消息会重复推送（README 明写
--    "Duplicate voice events are de-duplicated"），服务端也要能挡住。
--
-- 4) 大文本单独存
--    需求要求"对大体积日志采用独立存储或分表策略，避免无限膨胀"。
--    hub_message.content 限长 8000 字符，超长内容会被截断并标记，
--    真正的长文（Agent 输出）在 agent_run.output 里，两边不重复存。
-- =====================================================================

-- ---------------------------------------------------------------------
-- 渠道
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS hub_channel (
  id              BIGINT       NOT NULL AUTO_INCREMENT,
  channel_key     VARCHAR(32)  NOT NULL COMMENT '渠道标识，如 wechat',
  display_name    VARCHAR(64)  NOT NULL COMMENT '显示名，如 微信（小明）',
  channel_type    VARCHAR(24)  NOT NULL DEFAULT 'WECHAT' COMMENT 'WECHAT / WECOM / FEISHU / HTTP',
  -- 渠道网关的地址。微信走 WeClaw，值是它的本地 HTTP API 根地址。
  gateway_url     VARCHAR(255)     NULL COMMENT '网关地址，如 http://127.0.0.1:18011',
  -- 网关鉴权：只存环境变量名，不存密钥（同 hub_llm_provider 的做法）
  token_env       VARCHAR(64)      NULL COMMENT '存放网关令牌的环境变量名',
  -- CONNECTED / DISCONNECTED / ERROR / DISABLED
  status          VARCHAR(16)  NOT NULL DEFAULT 'DISCONNECTED' COMMENT '连接状态',
  -- 是否是"所有消息都归到这里"的默认渠道。单账号模式下就是它。
  is_default      TINYINT      NOT NULL DEFAULT 0,
  -- 未识别的发送者是否放行。默认 0（拒绝）——安全默认必须是拒绝而不是放行。
  allow_unknown   TINYINT      NOT NULL DEFAULT 0 COMMENT '白名单外是否放行，默认否',
  last_heartbeat_at DATETIME(3)    NULL COMMENT '最近一次连通性检查时间',
  last_error      VARCHAR(512)     NULL COMMENT '最近一次错误，连通后必须清空',
  enabled         TINYINT      NOT NULL DEFAULT 1,
  created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_channel_key (channel_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='通信渠道';

-- ---------------------------------------------------------------------
-- 渠道用户白名单
--
-- 需求安全第 1、2 条：不允许任意用户通过微信控制本地 Shell，必须建立白名单。
-- 这张表就是那道门。external_user_id 是微信侧的标识（如 xxx@im.wechat）。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS hub_channel_user (
  id               BIGINT       NOT NULL AUTO_INCREMENT,
  channel_id       BIGINT       NOT NULL COMMENT 'hub_channel.id',
  external_user_id VARCHAR(128) NOT NULL COMMENT '微信侧用户标识',
  display_name     VARCHAR(64)      NULL COMMENT '备注名，便于识别是谁',
  -- 绑定的系统用户。为空表示"只是白名单成员，还没有系统账号"。
  user_id          BIGINT           NULL COMMENT 'sys_user.id，可为空',
  -- 单独开关：白名单里的人也可能被临时停用，不必删行
  allowed          TINYINT      NOT NULL DEFAULT 1,
  note             VARCHAR(255)     NULL COMMENT '备注',
  created_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_channel_user (channel_id, external_user_id),
  KEY idx_channel_user_allowed (channel_id, allowed)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='渠道用户白名单';

-- ---------------------------------------------------------------------
-- 渠道会话
--
-- 一个微信用户对应一个会话。需求要求"不能把所有微信用户的对话放在同一个上下文中"，
-- 这张表就是隔离的落点：session_key 由渠道 + 外部用户 ID 派生，稳定且可复现。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS hub_channel_session (
  id               BIGINT       NOT NULL AUTO_INCREMENT,
  channel_id       BIGINT       NOT NULL COMMENT 'hub_channel.id',
  -- 会话键：sha1(channel_key + ':' + external_user_id) 之类，用于幂等 upsert
  session_key      VARCHAR(64)  NOT NULL COMMENT '会话唯一键',
  external_user_id VARCHAR(128) NOT NULL COMMENT '微信侧用户标识',
  user_id          BIGINT           NULL COMMENT '绑定的系统用户',
  -- ACTIVE / IDLE / CLOSED
  status           VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
  title            VARCHAR(128)     NULL COMMENT '便于人识别的标题',
  message_count    INT          NOT NULL DEFAULT 0,
  last_message_at  DATETIME(3)      NULL,
  -- 未识别的发送者来源标记：IDENTIFIED（真拿到 ID）/ INFERRED（按默认用户推断）
  identity_source  VARCHAR(16)  NOT NULL DEFAULT 'IDENTIFIED' COMMENT '身份来源',
  created_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_channel_session_key (session_key),
  KEY idx_channel_session_channel (channel_id, last_message_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='渠道会话';

-- ---------------------------------------------------------------------
-- 消息
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS hub_message (
  id               BIGINT       NOT NULL AUTO_INCREMENT,
  session_id       BIGINT       NOT NULL COMMENT 'hub_channel_session.id',
  -- IN = 用户发来的，OUT = 小明回出去的
  direction        VARCHAR(8)   NOT NULL COMMENT 'IN / OUT',
  -- 微信侧消息 ID，用于去重。语音消息会重复推送，必须挡住。
  external_msg_id  VARCHAR(128)     NULL COMMENT '外部消息 ID，可空',
  content_type     VARCHAR(16)  NOT NULL DEFAULT 'TEXT' COMMENT 'TEXT / IMAGE / FILE / VOICE / SYSTEM',
  content          TEXT             NULL COMMENT '正文，超长截断',
  truncated        TINYINT      NOT NULL DEFAULT 0 COMMENT '正文是否被截断',
  -- SENT / FAILED / QUEUED —— WeClaw 的 /api/send 会返回 queued 表示进了待发箱
  send_status      VARCHAR(16)  NOT NULL DEFAULT 'SENT' COMMENT '发送状态',
  send_error       VARCHAR(512)     NULL,
  created_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  -- 同一会话内外部消息 ID 唯一：重复推送直接被数据库挡掉
  UNIQUE KEY uk_message_external (session_id, external_msg_id),
  KEY idx_message_session (session_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='渠道消息';

-- ---------------------------------------------------------------------
-- 默认渠道：微信（走 WeClaw）
--
-- 幂等：ON DUPLICATE KEY UPDATE 不覆盖 status / last_error，
-- 因为那两个字段反映的是运行时实况，重跑迁移不该把它们重置。
-- ---------------------------------------------------------------------
INSERT INTO hub_channel (channel_key, display_name, channel_type, gateway_url, token_env, is_default, enabled)
VALUES ('wechat', '微信（小明）', 'WECHAT', 'http://127.0.0.1:18011', 'WECLAW_TOKEN', 1, 1)
ON DUPLICATE KEY UPDATE
  display_name = VALUES(display_name),
  channel_type = VALUES(channel_type),
  gateway_url  = VALUES(gateway_url),
  token_env    = VALUES(token_env),
  is_default   = VALUES(is_default),
  enabled      = VALUES(enabled);
