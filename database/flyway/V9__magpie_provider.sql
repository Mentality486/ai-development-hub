-- =====================================================================
-- V9：把 magpie 网关登记为正式的供应商接入点
--
-- 背景（这是个真实踩过的坑，不是假想）：
--
-- 之前把 Agent 的模型中转切成 magpie 之后，Agent 侧全通了，但"小明"自己
-- 用的大模型链路是另一套（hub_identity.llm_provider + hub_llm_provider）。
-- 有人把 identity 的 llm_provider 改成了 magpie，却没在 hub_llm_provider 里
-- 登记这个供应商，于是 LlmClient 回落到了兜底的 DeepSeek 地址、
-- 却仍带着 magpie 的模型名 group/never-stuck，被上游以
--   400 The supported API model names are deepseek-flash, deepseek-v4-pro,
--       but you passed group/never-stuck
-- 拒掉。页面上看到的是"400 参数错误"，实际原因只是少了一行配置。
--
-- 本迁移做两件事：
--   1) 幂等插入 magpie 这个接入点（地址指向本机网关，密钥变量名随中转配置）；
--   2) 顺带把 magpie 的四个模型登记进 hub_model_option，供下拉框直接选。
--
-- 注意：model_prefix 留空。magpie 的模型名本身已经是 provider/model 形式，
-- 再套一层前缀会变成 magpie/workbuddy/deepseek-v4.1-flash —— 那是另一回事。
-- =====================================================================

INSERT INTO hub_llm_provider
  (provider_key, display_name, base_url, api_key_env, model_prefix, enabled, sort_no)
VALUES
  ('magpie', 'magpie 本地网关', 'http://127.0.0.1:3425/v1', 'RELAY_API_KEY', NULL, 1, 20)
ON DUPLICATE KEY UPDATE
  display_name = VALUES(display_name),
  base_url     = VALUES(base_url),
  api_key_env  = VALUES(api_key_env),
  enabled      = VALUES(enabled),
  sort_no     = VALUES(sort_no);

-- magpie 可用的模型。ID 是 provider/model 形式，与直连 DeepSeek 的裸名不通用。
-- enabled 交给应用启动时的 ModelOptionSync 按当前配置统一收敛，
-- 这里只在"该行还不存在"时补一条基线记录，不覆盖已有状态。
INSERT INTO hub_model_option (provider, model_id, display_name, note, enabled, sort_no)
SELECT 'magpie', 'workbuddy/deepseek-v4.1-flash', 'DeepSeek V4.1 Flash (WorkBuddy)',
       '经 magpie 中转 workbuddy 额度，带工具调用，日常默认', 1, 10
WHERE NOT EXISTS (
  SELECT 1 FROM hub_model_option WHERE provider = 'magpie' AND model_id = 'workbuddy/deepseek-v4.1-flash');

INSERT INTO hub_model_option (provider, model_id, display_name, note, enabled, sort_no)
SELECT 'magpie', 'workbuddy/hy4flash-free', 'Hy4 Flash (WorkBuddy)',
       '经 magpie 中转的免费档，速度优先', 1, 20
WHERE NOT EXISTS (
  SELECT 1 FROM hub_model_option WHERE provider = 'magpie' AND model_id = 'workbuddy/hy4flash-free');

INSERT INTO hub_model_option (provider, model_id, display_name, note, enabled, sort_no)
SELECT 'magpie', 'deepseek/deepseek-flash', 'DeepSeek V4.1 Flash (直连)',
       '经 magpie 转发的 DeepSeek 官方接口', 1, 30
WHERE NOT EXISTS (
  SELECT 1 FROM hub_model_option WHERE provider = 'magpie' AND model_id = 'deepseek/deepseek-flash');

INSERT INTO hub_model_option (provider, model_id, display_name, note, enabled, sort_no)
SELECT 'magpie', 'group/never-stuck', '永不卡住（路由组）',
       'magpie 路由组：额度耗尽时自动换账号/模型，长任务首选', 1, 40
WHERE NOT EXISTS (
  SELECT 1 FROM hub_model_option WHERE provider = 'magpie' AND model_id = 'group/never-stuck');
