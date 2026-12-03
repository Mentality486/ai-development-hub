-- 被拒消息：谁发来的、发了什么、为什么被拒。
--
-- 起因是一次真实的卡死：用户想让第二个微信号能用，但白名单要求填对方的
-- 微信标识（形如 o9cq80xxxxxx@im.wechat），而他根本不知道自己叫这个。
-- 页面当时提示"先发一条消息，然后到「会话」里看「对方标识」" —— 这条路
-- 是死的：白名单拒绝发生在建会话**之前**，被拒的消息不会产生会话行，
-- 所以「会话」页永远是空的，管理员没有任何地方能查到那个标识。
--
-- 唯一的信息来源是"让对方把手机上的拒绝提示念过来"，而那条提示只有
-- 对方本人看得到。管理后台看不到，等于没有。
--
-- 这张表就是补这个洞：拒绝时把 from_user_id 落下来，管理页面直接列出来，
-- 管理员点一下就能把人加进白名单。
--
-- 不复用 hub_message 的原因：
--   1) hub_message.session_id 非空且外键指向会话 —— 被拒的消息没有会话；
--   2) hub_message 是"进出过的消息"的账，被拒的从未进入系统，混进去
--      会让消息统计、未回复告警那些按 direction 算的地方全部失真。
--
-- 表会很短命：管理员处理完就该删。保留期由 MemoryService 之外的一条
-- 定时清理管（当前不自动清，页面上给"清空"按钮），因为它的价值
-- 只在"刚被拒的那几分钟"，长期留着就是垃圾。

CREATE TABLE IF NOT EXISTS hub_channel_reject (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    channel_id     BIGINT       NOT NULL,
    -- 发消息那人的真实标识。这是这张表存在的全部意义，绝不能为空。
    external_user_id VARCHAR(128) NOT NULL,
    -- 消息内容，截断存。用于判断"这人是不是就是我要放进来的那个"。
    content        VARCHAR(500) NULL,
    -- 拒绝原因（人话），直接展示给管理员
    reason         VARCHAR(500) NULL,
    -- 同一渠道同一人可能连发多条，只关心最近一次
    hit_count      INT          NOT NULL DEFAULT 1,
    first_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    last_at        DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    -- 同一个渠道同一个人只留一行，重复被拒就累加 hit_count。
    -- 不累加的话，一个被拒的人连发五条就是五行，管理页面被刷屏，
    -- 真正要处理的"新来的陌生人"反而看不见。
    UNIQUE KEY uk_reject_channel_user (channel_id, external_user_id),
    KEY idx_reject_last (channel_id, last_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '被白名单拒绝的微信消息（用于取回发送者标识）';
