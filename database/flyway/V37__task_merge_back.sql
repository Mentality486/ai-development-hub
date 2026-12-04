-- S9：把任务改动合并回项目配置的默认分支。
--
-- 修复前的问题：全仓<b>没有任何</b>把 worktree 改动合并回主仓库的代码
-- （grep mergeBack|cherry-pick|合并回|applyToMain 零命中）。WorktreeService
-- 只有 create / remove / list / managed。于是"任务成功"这件事的实际含义是：
-- 改动躺在 ~/ai-hub/worktrees/<slug> 里一个叫 task/<slug> 的分支上，
-- 而那个分支还会被 remove 里的 `git branch -D` 无条件删掉 ——
-- 成果和分支一起消失，用户手里只剩一句「改动文件 3 个」。
--
-- 实测证据：TASK-10115 的 diff_stat 写着「已本地提交 017d3ac5」，
-- 而在主仓库 `git log` 里找不到这个 commit。
--
-- ---------------------------------------------------------------------
-- 为什么合并目标要存成"项目配置的默认分支"而不是写死 master
-- ---------------------------------------------------------------------
-- 需求原文是「合并回项目管理里填写的本地分支」。实际项目里填的并不一样
-- （master / main / v2.x 都见过），写死任何一个都会在别的项目上合错地方，
-- 而且错得很难看：界面上写着"已合并"，合进的却是用户根本不在用的那条分支。
-- 所以这里不新增"目标分支"列 —— 目标是 hub_project.default_branch，
-- 只有一份真相，改项目配置就跟着改，不会两边分叉。
--
-- ---------------------------------------------------------------------
-- 为什么失败也要留痕
-- ---------------------------------------------------------------------
-- 合并失败最常见的原因是"目标分支上已经有别人的新提交，快进不了"。
-- 这不是错误，是需要人看一眼的正常情况 —— 但如果不记下来，
-- 用户只会看到一个成功任务，以为代码已经进主分支了。
-- merge_status 三种取值：MERGED / SKIPPED / FAILED。
--   MERGED  —— 真合进去了，merge_sha 是合并后目标分支的 HEAD
--   SKIPPED —— 按配置不合并（默认）、或没有改动可合
--   FAILED  —— 试过但没成，原因在 merge_note 里
ALTER TABLE hub_task
  ADD COLUMN merge_status VARCHAR(16) NULL
      COMMENT 'MERGED/SKIPPED/FAILED，NULL=这个任务跑的时候还没有这个能力' AFTER commit_sha,
  ADD COLUMN merge_sha VARCHAR(40) NULL
      COMMENT '合并后目标分支的 HEAD；只有 MERGED 时非空' AFTER merge_status,
  ADD COLUMN merge_note VARCHAR(500) NULL
      COMMENT '一句话说明：合到了哪个分支 / 为什么没合' AFTER merge_sha,
  ADD COLUMN merged_at DATETIME(3) NULL
      COMMENT '合并时间，NULL=没合并过' AFTER merge_note;
