-- 供应商密钥改为「页面可填」
--
-- 起因：hub_llm_provider 原来的设计是「只存怎么连、不存密钥」，密钥全在 deploy/.env
-- 由运维注入进程环境。单人自用时这是对的，也守住了「数据库被导出也拿不到凭据」。
-- 但团队形态下每个人要用自己的账号：让成员进 WSL 改 .env 再重启后端，
-- 等于把「换个模型」变成一次运维操作，实际没人会去用。
--
-- 取舍：允许页面填，但存的是 AES-GCM 密文（前缀 v1:），主密钥在
-- ~/ai-hub/runtime/master.key，不在库里。所以「数据库被 dump」这条威胁仍然守得住，
-- 只是「能登录这台机器的人」这条本来就防不住（他能读 .env）。
--
-- api_key_env 一列保留不动：它是运维通道，也是老部署继续能用的保证。
-- 取值顺序在代码里固定为「页面填的优先、环境变量兜底」（见 ProviderKeys）。
--
-- preset_key 只用于页面回显「这个接入点套的是哪个预设」，不参与调用逻辑 ——
-- 用户随时可以把预设改掉，所以真相永远是 base_url 而不是 preset。
ALTER TABLE `hub_llm_provider`
    ADD COLUMN `api_key_cipher` VARCHAR(512) NULL
        COMMENT '页面填的 API Key，AES-GCM 密文（v1: 前缀）。NULL=没在页面填过' AFTER `api_key_env`,
    ADD COLUMN `preset_key` VARCHAR(32) NULL
        COMMENT '套用的预设，如 deepseek / zhipu / openrouter / custom，仅回显用' AFTER `api_key_cipher`;
