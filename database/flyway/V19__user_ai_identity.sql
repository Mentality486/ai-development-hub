-- ============================================================
-- V19：一人一个 AI 总管
--
-- 背景：此前 hub_identity 是全局单例（selectActive 取第一条 ACTIVE），
-- 所有登录用户共用一个「小明」。需求要的是「在平台上注册账号，
-- 然后设定自己的微信 Clawbot 的职责、性格和规则」—— 这要求身份能挂到人。
--
-- 三处改动，都只加列、不改既有语义：
--   1. hub_identity.user_id      身份属于谁；NULL 表示系统级兜底身份。
--   2. hub_channel.owner_user_id 这个微信号归谁用（多微信号时用于区分）。
--   3. hub_channel_user.user_id  唯一索引 —— 一个系统账号只能绑一个微信。
--
-- 为什么 user_id 允许 NULL 而不是 NOT NULL：
-- 存量数据里小明没有归属人，而它是「没绑微信的人发消息进来」时的兜底身份。
-- 强制 NOT NULL 会让升级必须先编一个用户，然后既有部署的行为会变。
-- ============================================================

ALTER TABLE hub_identity
    ADD COLUMN user_id BIGINT NULL COMMENT '归属的系统用户；NULL=系统级兜底身份' AFTER employee_no;

-- 一个用户只能有一个 AI 总管。MySQL 的唯一索引允许多个 NULL，
-- 正好表达「多个系统级兜底身份可以共存」这件事。
CREATE UNIQUE INDEX uk_identity_user ON hub_identity (user_id);

ALTER TABLE hub_channel
    ADD COLUMN owner_user_id BIGINT NULL COMMENT '这个微信号归哪个系统用户使用' AFTER channel_key;

CREATE INDEX idx_channel_owner ON hub_channel (owner_user_id);

-- 一个系统账号只能绑一个微信。同理允许多个 NULL（没绑微信的账号不受限制）。
CREATE UNIQUE INDEX uk_channel_user_sys_user ON hub_channel_user (user_id);

-- 存量：把现有的「小明」判给 admin。
-- 理由：admin 是在这个系统里唯一确定存在的账号，把小明的所有权给它，
-- 升级后 admin 打开「AI 身份」页看到的还是原来那个小明，
-- 人格文件路径不变，不需要迁移文件内容。
UPDATE hub_identity i
    JOIN sys_user u ON u.username = 'admin'
SET i.user_id = u.id
WHERE i.employee_no = 'AI-0001'
  AND i.user_id IS NULL;

-- 存量：把现有微信渠道判给它现在服务的那个人。
-- 取该渠道白名单里第一个绑定过系统账号的成员；都没绑就保持 NULL（= 全局默认）。
UPDATE hub_channel c
    JOIN (
        SELECT channel_id, MIN(user_id) AS uid
        FROM hub_channel_user
        WHERE user_id IS NOT NULL
        GROUP BY channel_id
    ) m ON m.channel_id = c.id
SET c.owner_user_id = m.uid
WHERE c.owner_user_id IS NULL;
