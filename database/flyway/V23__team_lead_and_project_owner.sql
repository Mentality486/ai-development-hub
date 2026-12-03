-- =====================================================================
-- V23：团队长标记 + 项目负责人
--
-- 对应需求："admin 能看到当前环境的所有成员，默认是团队长身份"
-- 以及"每个成员负责的项目不同"。
--
-- 设计要点：
--
-- 1) 为什么用 sys_user 上的一个布尔列，而不是新增一个"团队长"角色？
--    角色管的是<b>能做什么</b>（permission: view / manage / execute），
--    团队长管的是<b>能看见谁</b>。混在一起会导致想让人看团队就得把
--    manage 权限一起给出去 —— 看得见和改得动是两件性质完全不同的事。
--    ADMIN 角色本身也不等于团队长：将来完全可以有一个"能管配置但不带团队"
--    的管理员。
--
-- 2) 为什么 hub_project.owner_user_id 允许 NULL？
--    NULL 表示"公共项目"——谁都能用。存量项目全部是 NULL，升级后行为不变：
--    所有人在项目中心里看到的还是原来那一行，不会因为升级突然看不到自己的项目。
--    这比"升级时猜一个负责人"安全得多：猜错会让真正在用的人丢掉项目。
--
-- 3) 为什么不加外键？
--    和 V19 的 hub_identity.user_id 同一个理由：项目是资产，用户是账号。
--    账号被删掉时项目不该跟着消失，只该退回"无主"状态。
-- =====================================================================

ALTER TABLE `sys_user`
    ADD COLUMN `team_lead` TINYINT(1) NOT NULL DEFAULT 0
        COMMENT '是否团队长：能看到团队全部成员与全部项目' AFTER `status`;

-- 存量管理员默认升为团队长。
-- 只标 admin 这一个：其余账号是后加的成员，它们的定位本来就不同。
-- 用 limit 1 是因为理论上可能有多个叫 admin 的历史数据，只标第一个不会报错。
UPDATE `sys_user` SET `team_lead` = 1 WHERE `username` = 'admin' LIMIT 1;

ALTER TABLE `hub_project`
    ADD COLUMN `owner_user_id` BIGINT DEFAULT NULL
        COMMENT '负责这个项目的系统用户；NULL=公共项目，所有人可见' AFTER `status`;

CREATE INDEX `idx_project_owner` ON `hub_project` (`owner_user_id`, `status`);
