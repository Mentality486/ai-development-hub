-- S8：任务交付物。
--
-- 修复前的问题（体检报告 S8）：任务结束后 `hub_task.diff_stat` 只写一句
-- 「改动文件 3 个」，diff 全文从来没落过库，也没有任何接口能取；`branch_name`
-- 写的是 `hub/task-10106` 这种仓库里根本不存在的值；没有本地提交；
-- worktree 建完没人清理。
--
-- 结果就是：任务说「成功了」，用户点进去只能看到一句计数，
-- 既看不到改了什么，也拿不到一份能提交的东西。
--
-- ---------------------------------------------------------------------
-- 为什么 diff 单独一张表而不是加到 hub_task 上
-- ---------------------------------------------------------------------
-- diff 是体积不可控的大字段（一次重构几十万字符），而 hub_task 是列表页的主表，
-- 每翻一页都要 SELECT 这个表。把大字段放进来，会让「列任务列表」这件事跟着读
-- 几百 KB 的文本 —— 这是最典型的"一个字段拖慢整张表"。
-- 拆出来之后：列表页只读 hub_task（不带大字段），详情页需要时才 JOIN 一次。
-- 需求原文也明确要求「对大体积日志采用独立存储或分表策略，避免无限膨胀」。
--
-- 一个任务一行（uk_delivery_task）：交付物的语义是"最终结果"，不是流水账。
-- 重试会覆盖这一行而不是追加 —— 用户要看的是这一次的结果，不是历史上试了几次。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS hub_task_delivery (
  id             BIGINT       NOT NULL AUTO_INCREMENT,
  task_id        BIGINT       NOT NULL COMMENT 'hub_task.id',
  task_no        VARCHAR(32)  NOT NULL COMMENT '冗余存一份，按号查时不用回连主表',
  changed_files  MEDIUMTEXT       NULL COMMENT '改动清单，每行一个：状态字母 + 路径',
  diff_content   MEDIUMTEXT       NULL COMMENT 'git diff 全文（超长时截断，见 diff_truncated）',
  diff_truncated TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '1=diff 被截断，只看得到前一部分',
  added_lines    INT          NOT NULL DEFAULT 0,
  deleted_lines  INT          NOT NULL DEFAULT 0,
  commit_sha     VARCHAR(40)      NULL COMMENT '本地提交的 sha，NULL=没有提交',
  commit_message VARCHAR(500)     NULL COMMENT '本地提交的提交说明',
  committed_at   DATETIME(3)      NULL,
  created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_delivery_task (task_id),
  KEY idx_delivery_task_no (task_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='任务交付物：改动清单、diff 全文、本地提交';

-- 分支名要能对得上仓库里真实存在的那个。
--
-- 修复前写的是 `hub/task-10106`（而且生成它的那行 `.replace("task-", "task-")`
-- 是个空操作，作者显然想改前缀却没改）。而 worktree 实际建出来的分支是
-- `task/<slug>`，于是库里记的分支名在仓库里根本不存在，
-- 页面上显示给用户的分支名也是假的。这一列以后只存真实值，不知道就存 NULL。
ALTER TABLE hub_task
  ADD COLUMN commit_sha VARCHAR(40) NULL COMMENT '本地提交 sha，NULL=没有提交' AFTER diff_stat,
  ADD COLUMN worktree_cleaned_at DATETIME(3) NULL COMMENT '工作区被回收的时间，NULL=还在磁盘上' AFTER worktree_path;
