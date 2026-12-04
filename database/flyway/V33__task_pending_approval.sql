-- 任务在等哪一张审批单。
--
-- 为什么要有这一列：审批挂起后，任务必须能被"唤回"。原来 hub_approval 里
-- 存了 task_id，但反过来问"这个任务在等哪张单"只能扫全表，而且任务一旦重启
-- 就丢失了挂起点。把单号记在任务行上，唤回逻辑就是一个等值查询。
--
-- 判空语义：NULL = 当前没有在等审批。所有清理路径（通过/驳回/过期/取消）
-- 都必须把它置回 NULL，否则任务会被反复唤回。
ALTER TABLE hub_task
    ADD COLUMN pending_approval_no VARCHAR(32) NULL COMMENT '正在等待的审批单号，NULL=没在等' AFTER diff_stat;

CREATE INDEX idx_task_pending_approval ON hub_task (status, pending_approval_no);

-- run 也要记。
--
-- 为什么不能只靠内存：Agent 收到 cancelled 之后通常几秒内就结束本轮，
-- run 立刻变成终态、RunContext 被移出 active。调度器两秒轮询一次，
-- 有相当概率在"已经挂起"和"run 已结束"之间错过内存里的标记，
-- 结果是任务明明在等审批却被判成"执行未成功"。
-- 先落库再回话，就没有这个窗口。
ALTER TABLE agent_run
    ADD COLUMN pending_approval_no VARCHAR(32) NULL COMMENT '本轮在等哪张审批单，NULL=没在等' AFTER out_of_bound_files;
