-- 日志保留期：三张日志表一直没有清理，只有 hub_audit_log 有定时任务。
--
-- 实测 agent_run_log 四天涨了 3527 行（约 1175 行/天），按这个速率一年四十几万行。
-- 它不会立刻出事，但会在某一天让「打开任务详情」变慢，而那时已经没人记得
-- 是谁在什么时候往这张表里写了什么。
--
-- 三张表的重要程度不一样，所以分成三个设置项而不是共用一个：
--   agent_run_log          —— Agent 的原始输出，最不值钱，默认 30 天
--   hub_task_log           —— 任务推进过程，任务详情页在读，默认 180 天
--   hub_conversation_message —— 对话消息，只清已结束的对话，默认 365 天
INSERT INTO hub_setting (setting_key, setting_val, val_type, group_name, label, hint, min_val, max_val, builtin)
VALUES ('system.run-log.retention-days', '30', 'INT', 'system', '执行日志保留天数',
        'Agent 每次执行的逐条输出，三张日志表里增长最快的一个。它是排查「那一次到底发生了什么」的唯一依据，但结论已经落在任务表和交付物表里，这里留的是过程', 1, 3650, 1),
       ('system.task-log.retention-days', '180', 'INT', 'system', '任务日志保留天数',
        '派了谁、卡在哪一步、为什么失败 —— 任务详情页直接读这张表。比执行日志重要一层，所以默认留得更久', 1, 3650, 1),
       ('system.conversation.retention-days', '365', 'INT', 'system', '对话消息保留天数',
        '只清理已经结束的对话。进行中的对话不管多久以前开的都保留，否则翻聊天记录时会突然少一段', 1, 3650, 1)
ON DUPLICATE KEY UPDATE setting_key = setting_key;

-- 按时间删数据需要 created_at 上的索引。
--
-- agent_run_log 现有索引是 (run_id, seq) 与 (run_id, id)，hub_task_log 是 (task_id, created_at) ——
-- 都是「按 run/任务查」的形状，按时间扫只能全表走一遍。表还小的时候这无所谓，
-- 而清理任务恰恰是在表大的时候才真正开始干活。
CREATE INDEX idx_run_log_created ON agent_run_log (created_at);
CREATE INDEX idx_task_log_created ON hub_task_log (created_at);
CREATE INDEX idx_message_created ON hub_conversation_message (created_at);
