-- 审批单按「一次执行 + 一条命中规则」聚合，需要一个能直接命中这个组合的索引。
--
-- 为什么现在才加：聚合之前，查询路径只有 selectByDedupKey（唯一键已经覆盖）
-- 和 selectPending（按 status + created_at）。聚合之后每次权限请求都要先问
-- 「这次执行里有没有同规则的待审批单」—— 走 status 索引会扫出全部待审批单再过滤，
-- 待审批单一多就是每次请求一次全表扫描。
--
-- 列顺序 (run_id, status, matched_rule)：run_id 选择度最高且是等值条件，
-- 放最前；status 也是等值但取值很少；matched_rule 是 varchar(255) 等值比较，
-- 放最后可以让前两列先缩小范围。
ALTER TABLE hub_approval
    ADD INDEX idx_approval_run_rule (run_id, status, matched_rule);
