-- 接入点的密钥来源多了一条：页面上直接填。
--
-- 建 V8 那张表时只有一条路 —— 密钥放在 deploy/.env，表里只存"变量叫什么名字"。
-- 所以 api_key_env 是 NOT NULL：留空意味着这个接入点永远取不到密钥，
-- 与其让人建出一个必然坏的配置，不如直接不给建。
--
-- 现在允许页面直接填（密文存在 api_key_cipher），于是"变量名"这件事变成可选的：
-- 只用页面 key 的人不该被逼着去 .env 里随手编一个变量名塞进去 ——
-- 那个变量根本不存在，页面上还会显示成"密钥来自环境变量 X"，更难懂。
--
-- 改成可空之后，NULL 的含义是明确的：这个接入点没有环境变量兜底，
-- 密钥只可能来自 api_key_cipher。两列都为空 = 没有可用密钥，页面显示"未配置"。
ALTER TABLE `hub_llm_provider`
    MODIFY COLUMN `api_key_env` VARCHAR(64) NULL DEFAULT NULL
        COMMENT '密钥所在的环境变量名。NULL=不靠环境变量，只看 api_key_cipher';
