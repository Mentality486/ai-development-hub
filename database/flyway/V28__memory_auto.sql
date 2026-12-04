-- 自动沉淀：对话结束后由模型自己挑一句值得长期记住的。
--
-- 为什么要有这两项：
-- 原来只有「记住 XXX」这条前缀会写记忆，用户说「我在做订单模块重构，库存那块别动」
-- 这种陈述句有长期价值，但因为是陈述句不是祈使句，下一轮就丢了。用户得自己
-- 发现「它怎么又忘了」，而且不知道该怪谁。
--
-- 为什么做成可关：
-- 自动沉淀每轮多一次模型调用。虽然用的是同一家模型（便宜的那个也行），
-- 但有的人就是不想多花钱、或者不想让 AI 自己往脑子里塞东西 —— 这时候
-- 关掉，只保留「记住 XXX」这条明确通道。
INSERT INTO `hub_setting` (`setting_key`, `setting_val`, `val_type`, `group_name`, `label`, `hint`, `min_val`, `max_val`, `builtin`)
VALUES
('memory.auto.enabled', '1', 'BOOLEAN', 'memory', '自动记住关键信息',
 '对话结束后由模型自己判断这轮有没有值得长期记住的事（偏好、项目事实、边界）。关掉则只认「记住 XXX」这条明确指令。每轮会多花一次模型调用。',
 NULL, NULL, 1),
('memory.auto.min-chars', '12', 'INT', 'memory', '自动提炼的最短句子',
 '用户这句话短于这个字数就不提炼。「好」「继续」「嗯」这类回应提炼不出东西，白花一次调用。',
 1, 200, 1)
ON DUPLICATE KEY UPDATE `setting_key` = `setting_key`;
