-- 系统级设置：键值表。
--
-- 为什么单独建一张表，而不是塞进 hub_project_config：
-- 那里是"某个项目的规矩"（构建命令、JDK 版本），这里是"整个中枢的规矩"
-- （调度权重、超时阈值）。混在一起后，改项目配置的人会误改到全局策略，
-- 而且查"这个项目的构建命令"要过滤掉一堆无关的全局键。
--
-- 为什么不用配置文件：
-- 调度权重需要人在后台调完立刻生效，改 yml 还要重启。而重启意味着
-- 正在跑的任务全部中断（runner 进程被杀），代价太大。

CREATE TABLE IF NOT EXISTS hub_setting (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    setting_key VARCHAR(128) NOT NULL COMMENT '设置键，如 dispatch.weight.capability',
    setting_val VARCHAR(1024) NOT NULL DEFAULT '' COMMENT '值，统一按字符串存，取用时按类型解析',
    val_type    VARCHAR(16)  NOT NULL DEFAULT 'STRING' COMMENT 'INT/DECIMAL/BOOLEAN/STRING',
    group_name  VARCHAR(64)  NOT NULL DEFAULT 'default' COMMENT '分组，前端按组渲染',
    label       VARCHAR(128) NOT NULL DEFAULT '' COMMENT '中文名，页面上显示',
    hint        VARCHAR(500) NOT NULL DEFAULT '' COMMENT '说明，写清楚这个值影响什么',
    min_val     DECIMAL(18, 4) DEFAULT NULL COMMENT '允许的最小值，NULL 表示不限',
    max_val     DECIMAL(18, 4) DEFAULT NULL COMMENT '允许的最大值，NULL 表示不限',
    builtin     TINYINT      NOT NULL DEFAULT 0 COMMENT '1=内置项，不许删除，只能改值',
    updated_by  VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '最后修改人',
    created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_setting_key (setting_key),
    KEY idx_setting_group (group_name)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '系统设置';

-- 调度权重：五项合计必须为 100。
-- 这些值原本硬编码在 DispatchScorer 里，改一次要改代码、重新编译、重启后端。
INSERT INTO hub_setting (setting_key, setting_val, val_type, group_name, label, hint, min_val, max_val, builtin)
VALUES ('dispatch.weight.capability', '40', 'INT', 'dispatch', '能力匹配',
        '任务类型对应的能力权重在候选人之间差异最大，占比高才能把活派给真正会干的人', 0, 100, 1),
       ('dispatch.weight.success', '25', 'INT', 'dispatch', '历史成功率',
        '跑得多且成功的 Agent 优先。新 Agent 没有历史时按 60% 计，不会一上来就被判死', 0, 100, 1),
       ('dispatch.weight.load', '15', 'INT', 'dispatch', '当前负载',
        '按"已用并发/最大并发"扣分，把活摊开，避免一个 Agent 堵住全部任务', 0, 100, 1),
       ('dispatch.weight.preference', '12', 'INT', 'dispatch', '用户偏好',
        '用户在任务里点名某个 Agent 时给它加的分', 0, 100, 1),
       ('dispatch.weight.cost', '8', 'INT', 'dispatch', '执行成本',
        '各 Agent 单次执行相对成本的倒数。目前三个 Agent 成本相同，这项暂不区分', 0, 100, 1),
       ('dispatch.retry.max', '2', 'INT', 'dispatch', '失败自动重试次数',
        '任务失败后自动换一个 Agent 重试的次数。设太大会让坏任务反复烧时间', 0, 10, 1),
       ('dispatch.timeout.minutes', '30', 'INT', 'dispatch', '单次执行超时（分钟）',
        '超过这个时间还没结束的执行会被判超时并终止，避免僵尸进程一直占着并发位', 1, 480, 1),
       ('dispatch.queue.max', '50', 'INT', 'dispatch', '队列上限',
        '排队中的任务超过这个数就不再接收新任务，防止堆积到无法收拾', 1, 1000, 1)
ON DUPLICATE KEY UPDATE setting_key = setting_key;
