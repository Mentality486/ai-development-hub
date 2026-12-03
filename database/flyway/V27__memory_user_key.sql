-- 把"按微信标识存的用户记忆"改成"按登录名存"。
--
-- 起因：同一个人换了个入口就失忆。
--
-- 网页端拼系统提示词时传的记忆键是登录名（`WhoAmI.username()`，比如 admin），
-- 微信端传的是发送者的微信标识（`o9cq80…@im.wechat`）。两边各记一份，互不可见。
-- 实测库里就躺着这样两条同属一个人的记忆：
--
--   1  USER  o9cq80zrI0cKUi-0AcpOFYiPQKic@im.wechat  沟通偏好   7 次命中
--   2  USER  admin                                    审计联调测试  80 次命中
--
-- 第 1 条是"王冲喜欢直接给结论，不要铺垫"这种最该生效的偏好，
-- 但他在网页里跟自己的 AI 说话时永远召不回来 —— 而且没有任何报错，
-- 看起来就是"模型记性不好"。这类故障靠日志查不出来，只能靠把键统一掉。
--
-- 修法：把已绑定系统账号的那些行，改成对应账号的登录名。
-- 只动 scope='USER'，并且只动 `@im.wechat` 形态的键 ——
-- PROJECT / AGENT / SYSTEM 层跟人无关，别碰。
--
-- 为什么用 JOIN 而不是写死 `'admin'`：这份迁移要在别人的库里也跑得通，
-- 而别人绑的是别的账号。绑定关系（hub_channel_user.user_id）才是唯一真源。
--
-- 为什么 JOIN 上要挂 COLLATE：hub_memory 这张表建的时候用的是
-- utf8mb4_unicode_ci（V6 那批），而 hub_channel_user / sys_user 是
-- utf8mb4_0900_ai_ci。两个排序规则直接比较会报
--   ERROR 1267 Illegal mix of collations ... for operation '='
-- 并让整个迁移失败。这里显式把两侧都转成 0900_ai_ci：
-- 微信标识和登录名都只含 ASCII，换排序规则不改变等值判断的结果。
--
-- 注意：如果同一个人的新旧两条记忆标题重复，这里不做去重合并 ——
-- 合并要判断"哪条内容更新"，机器判不准，留给人自己在记忆页删。
-- 重复最多让 prompt 里多一行，比误删一条偏好轻。

UPDATE hub_memory m
    JOIN hub_channel_user cu
        ON cu.external_user_id = m.scope_key COLLATE utf8mb4_0900_ai_ci
    JOIN sys_user u
        ON u.id = cu.user_id
SET m.scope_key = u.username
WHERE m.scope = 'USER'
  AND m.scope_key LIKE '%@im.wechat';
