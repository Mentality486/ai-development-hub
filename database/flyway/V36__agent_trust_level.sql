-- Agent 信任级别：决定"哪些动作还需要人点一下"
--
-- 起因：审批中心的噪声到了让人不再看的地步。实测 27 张单里有 26 张是
-- `find .../docker -type f`、`grep -nE '^  [a-z-]+:' docker-compose.yml`、
-- `docker ps --format` 这类**一个字节都改不了**的命令，真该拦的只有 1 张
-- `git merge --ff-only origin/v2.x`。人被假阳性淹没之后，那一张真危险的
-- 也会被顺手点掉 —— 这不是"审批更严"，是审批失效。
--
-- 所以不再对"所有命中规则的动作"一律建单，而是按两件事分级：
--   1) 这个动作的性质（只读 / 只改本项目工作区 / 破坏性 / 出仓库）
--   2) 是哪个 Agent 在跑（同一个 `rm -rf`，可信 Agent 与陌生 Agent 不该同等待遇）
--
-- 三档语义（默认 STANDARD）：
--   STRICT    —— 工作区内的破坏性动作也要审批。给刚接入、还没建立信任的 Agent。
--   STANDARD  —— 只读与"只改本项目工作区"直接放行；本地 docker/compose 起停、
--                装依赖这类"动这台机器但失败能重来"的，也放行并记审计；
--                破坏性动作（递归删除、改历史、改权限）进审批；
--                push / merge 主分支 / deploy / 生产库一律进审批。
--   TRUSTED   —— 在 STANDARD 基础上，工作区内的破坏性动作也放行（记审计不建单）。
--                出仓库的动作仍然要批 —— 那一类失败的代价不是"多花几分钟"，
--                而是"别人的分支被覆盖"，而这个系统里没有第二个人能为这次点击作保。
--
-- 为什么做成列而不是塞进 hub_project_config：信任级别描述的是"这个 Agent 这个程序"，
-- 与具体项目无关 —— 同一个 Agent 换项目也该保持同样的待遇。
-- 也不放进 hub_setting（全局）：那样只能全站一个档，而 OPENCODE 这种会自动改文件的
-- 与只读分析型 Agent 需要的监管强度本来就不同。
ALTER TABLE `agent_registry`
    ADD COLUMN `trust_level` VARCHAR(16) NOT NULL DEFAULT 'STANDARD'
        COMMENT 'STRICT/STANDARD/TRUSTED，决定哪些动作还需要人工审批' AFTER `enabled`;
