-- 任务的三张从表在 task_id 上都没有外键。
--
-- 起因：清测试数据时 `DELETE FROM hub_task WHERE id BETWEEN ...` 直接执行，
-- 从表留下 55 条 agent、55 条 step、181 条 log 指向已不存在的任务。
-- 这些行在页面上不可见（页面按 task_id 查），但在按 agent 统计、
-- 算成功率这些走全表的地方会混进去 —— 表现是数字对不上，且没有任何报错。
--
-- 这里补外键（ON DELETE CASCADE）而不是只清数据：
-- 只清一次，下次谁再手工删任务又会脏；外键是机制。
-- 同时也让 hub_task 之外的人知道：删任务是会连带删掉它的执行记录，
-- 想留档案就别直接删。

-- 先清历史脏数据，否则加外键会失败
DELETE ta FROM hub_task_agent ta LEFT JOIN hub_task t ON t.id = ta.task_id WHERE t.id IS NULL;
DELETE s FROM hub_task_step s LEFT JOIN hub_task t ON t.id = s.task_id WHERE t.id IS NULL;
DELETE l FROM hub_task_log l LEFT JOIN hub_task t ON t.id = l.task_id WHERE t.id IS NULL;

-- hub_task_step 与 hub_task_log 的 step_id 也指向 hub_task_step，同样无外键
UPDATE hub_task_log l LEFT JOIN hub_task_step s ON s.id = l.step_id SET l.step_id = NULL WHERE l.step_id IS NOT NULL AND s.id IS NULL;

ALTER TABLE hub_task_agent
    ADD CONSTRAINT fk_task_agent_task FOREIGN KEY (task_id) REFERENCES hub_task (id) ON DELETE CASCADE;

ALTER TABLE hub_task_step
    ADD CONSTRAINT fk_task_step_task FOREIGN KEY (task_id) REFERENCES hub_task (id) ON DELETE CASCADE;

ALTER TABLE hub_task_log
    ADD CONSTRAINT fk_task_log_task FOREIGN KEY (task_id) REFERENCES hub_task (id) ON DELETE CASCADE;

ALTER TABLE hub_task_log
    ADD CONSTRAINT fk_task_log_step FOREIGN KEY (step_id) REFERENCES hub_task_step (id) ON DELETE SET NULL;
