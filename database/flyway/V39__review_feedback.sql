-- 把复核者的否决意见回灌给下一轮执行者。
--
-- 修复前：复核判定「有问题」→ failTask → 自动换将 → retry() 把步骤重置成 PENDING
-- → 新 Agent 拿到的 prompt 还是原来那一句需求，**完全不知道上一轮为什么没过**。
-- 于是它大概率做出同样的改动，复核者看到同样的代码，给出同样的否决，
-- 三轮之后任务 FAILED，改动停在任务分支上谁也不管。
--
-- 实测 TASK-10135：三次复核全部指向同一个真 bug
-- （「判合格时 recordNote 置 null，MyBatis-Plus 默认 NOT_NULL 策略导致
--   updateById 跳过该字段，上一轮写的记录事项清不掉」），
-- 而三次执行者都没有改那一处 —— 不是它不肯改，是它从没被告知过。
--
-- 这条列存的就是"上一轮复核到底说了什么"，执行前拼进 prompt。
-- 只在复核否决时写入，任务成功时清空（见 TaskDispatcher）。
-- 只保留最新一轮：复核者看的是当前代码，它最新的判断覆盖之前的；
-- 更早几轮的原话在 hub_task_log 里，需要复盘时能翻到。
ALTER TABLE hub_task
  ADD COLUMN review_feedback MEDIUMTEXT NULL
      COMMENT '上一轮复核否决的原文，执行前回灌给下一轮执行者；成功时清空'
      AFTER error_message;

-- 防重复建单的窗口。
--
-- 用户原话：「描述+图片不是一个问题吗 他怎么分派两个工单」「开工单的太频繁了」。
-- 同一个需求在半小时内被建成两个任务，代价是两个 worktree、两轮编译、
-- 两条重复的回报，以及用户对"它到底在干什么"的怀疑。
--
-- 这里只拦"同一个项目 + 同一句话 + 已经成功或还在跑"的情形；
-- 失败了再派一次是合理的（那是重试），不拦。
INSERT INTO hub_setting (setting_key, setting_val, val_type, group_name, label, hint, min_val, max_val, builtin)
VALUES ('dispatch.duplicate.window-minutes', '30', 'INT', 'dispatch', '重复建单拦截窗口（分钟）',
        '同一个项目里，同一句话在这么多分钟内已经派过（还在跑或已经成功），就不再开第二个任务。填 0 关闭这个检查', 0, 1440, 1)
ON DUPLICATE KEY UPDATE setting_key = setting_key;
