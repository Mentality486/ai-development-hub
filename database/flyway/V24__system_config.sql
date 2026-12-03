-- 系统配置：把散落在代码里的常量搬进 hub_setting。
--
-- 只搬"改了有意义、且不需要重启就该生效"的那些。搬进来之前每一个都确认过
-- 读取方会在用到时现读，而不是在构造器里读一次存成字段 —— 后者要重启，
-- 页面上写着"立即生效"就是假话。
--
-- 不搬的：端口、数据库地址、密钥环境变量名。那些改了意味着换个部署形态，
-- 不是运行期调参，塞进"系统配置"页只会让人以为点一下就能换库。
INSERT INTO hub_setting (setting_key, setting_val, val_type, group_name, label, hint, min_val, max_val, builtin)
VALUES ('system.audit.retention-days', '180', 'INT', 'system', '审计日志保留天数',
        '超过这个天数的操作日志会被定时任务清理。复议和追责一般按半年算，短于 90 天多半不够用', 30, 3650, 1),
       ('system.approval.expire-minutes', '30', 'INT', 'system', '审批单有效期（分钟）',
        '建单后这么久没人处理就自动作废。太短来不及看，太长会把挂起的执行堵在队列里', 5, 1440, 1),
       ('system.agent.run-timeout-minutes', '30', 'INT', 'system', '单次执行硬超时（分钟）',
        'Agent 一次跑这么久还没结束就发 cancel，仍不返回则判超时。与「调度规则」里的单步超时是两层，这个是兜底', 1, 480, 1),
       ('memory.recall.per-scope', '8', 'INT', 'memory', '每层召回条数',
        '用户/项目/Agent 每一层最多取几条记忆拼进提示词。调大会挤占对话本身的上下文', 1, 50, 1),
       ('memory.recall.item-chars', '500', 'INT', 'memory', '单条记忆截断长度',
        '一条记忆超过这么多字就截断。有人会把整篇文档贴进来，不截断会一次性吃满上下文', 50, 5000, 1),
       ('memory.recall.total-chars', '3000', 'INT', 'memory', '记忆段落总长度上限',
        '所有层加起来的字数上限，超出部分不注入并在提示词里注明还有几条没列出', 200, 20000, 1)
ON DUPLICATE KEY UPDATE setting_key = setting_key;
