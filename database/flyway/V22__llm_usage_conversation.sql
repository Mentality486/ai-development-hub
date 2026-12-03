-- ============================================================================
-- V22 用量归属到对话
--
-- 为什么加这一列：V20 的 hub_llm_usage 只记了 session_key，而 session_key 是
-- "会话键"，不是"这段对话"。一个会话键下可以有多段对话（每次「重新开始」
-- 关掉旧的、开新的），于是出现一个具体的错：
--
--   点「重新开始」后，界面显示"已重新开始"，右栏的上下文占用却还是 1295 tokens。
--   原因不是缓存没清 —— 是 sessionContext 回落到 SQL 时按 session_key 查
--   ORDER BY id DESC，查到的正是上一段已关闭对话的最后一次调用。
--   用户看到数字没变，合理判断是"根本没清干净"，而它其实清干净了。
--
-- 只有把每条用量挂到它真正属于的那段对话上，才能回答"当前这段用了多少"。
-- 顺带也让"按对话看成本"成为一次普通查询（就是用量页底部那种会话卡片）。
--
-- 为什么允许 NULL：V20 与 V22 之间的存量行没有对话可归（那时还没有落库），
-- 自检（self_test）这类调用也不属于任何对话。
--
-- 为什么不给 session_key 加索引之外的东西：session_key 仍然保留，
-- 因为它能做 conversation_id 做不到的事 —— 跨对话统计"这个会话总共花了多少"。
-- ============================================================================

ALTER TABLE `hub_llm_usage`
    ADD COLUMN `conversation_id` BIGINT DEFAULT NULL
        COMMENT '归属的对话（hub_conversation.id）。NULL=自检或 V22 之前的存量行' AFTER `session_key`;

-- 取"当前这段对话最近一次调用"是唯一的读法，按需覆盖即可
CREATE INDEX `idx_llm_usage_conversation` ON `hub_llm_usage` (`conversation_id`, `id`);
