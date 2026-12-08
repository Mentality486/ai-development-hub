package com.aihub.task.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 失败任务的改动必须落地，不能凭空消失。
 *
 * <p>钉的是用户实测的那一幕（TASK-10135）：那个任务真的改了 9 个文件、提交在
 * {@code 20aab8f} 上，详情页却写着「改动文件 0 个」，改动本体孤零零躺在
 * {@code task/wx-2-1796705567883} 上 —— 没合并、页面上也没有任何地方能看到它。
 *
 * <p>根因不是抓取逻辑写错了，而是<b>它压根没在失败路径上跑</b>：
 * {@code captureDelivery} 只在成功分支被调用，失败时 {@code diff_stat} 停在三处来源里
 * 最粗的那一处 —— 验收阶段的 {@code git status --porcelain} 计数，
 * 而 Agent 已经自己 commit 过，工作区是干净的，数出来就是 0。
 *
 * <p>这些用例守的是"补出来的那句话"：它得说清三件事 —— 有多少改动、提交号是多少、
 * 为什么没有自动进你的分支。少任何一件，用户还是得去命令行自己找。
 * 特别是<b>不能光说"任务失败"就完事</b>，那等于告诉他东西丢了。
 */
class TaskLandedWorkTest {

    private static TaskDispatcher.Capture capt(String diffStat, String sha) {
        return new TaskDispatcher.Capture(null, diffStat, sha, null);
    }

    @Test
    @DisplayName("没有提交 → 不拼任何话（不拿废话污染失败原因）")
    void noCommitSaysNothing() {
        assertNull(TaskDispatcher.landedText(capt("改动文件 0 个", null), null));
        assertNull(TaskDispatcher.landedText(capt("改动文件 0 个", "  "), null));
        assertNull(TaskDispatcher.landedText(null, null), "抓取本身失败时也不该编一句出来");
    }

    @Test
    @DisplayName("有提交 → 说清改动量、提交号、为什么不进你的分支")
    void commitExplainsEverything() {
        TaskDispatcher.MergeOutcome merged = new TaskDispatcher.MergeOutcome("SKIPPED",
                "未经人工确认，不自动合并");
        String text = TaskDispatcher.landedText(capt("改动文件 9 个（+232/-29）", "20aab8f1c2d3"), merged);

        assertNotNull(text);
        assertTrue(text.contains("改动没有丢"), "第一句就得让用户知道东西还在：" + text);
        assertTrue(text.contains("9 个"), "要说清改了多少：" + text);
        assertTrue(text.contains("20aab8f"), "提交号是重新找到这份改动的唯一线索：" + text);
        assertTrue(text.contains("未经人工确认"), "不合并的理由必须带上，否则像甩锅：" + text);
    }

    @Test
    @DisplayName("diffStat 里已经带了提交号 → 不重复写一遍")
    void noDuplicateSha() {
        String stat = "改动文件 9 个（+232/-29），已本地提交 20aab8f1";
        String text = TaskDispatcher.landedText(capt(stat, "20aab8f1c2d3"), null);
        assertNotNull(text);
        assertFalse(text.contains("改动没有丢：改动文件 9 个（+232/-29），已本地提交 20aab8f1，提交 20aab8f"),
                "提交号写两遍读起来像是两个不同的东西：" + text);
    }

    @Test
    @DisplayName("没有 diffStat 也要说得出提交号，不能只剩一句「改动没有丢：」")
    void blankStatStillNamesCommit() {
        String text = TaskDispatcher.landedText(capt(null, "20aab8f1c2d3"), null);
        assertNotNull(text);
        assertTrue(text.contains("20aab8f"), text);
        assertFalse(text.contains("改动没有丢：，"), "空改动量不该留下悬空的逗号：" + text);
    }

    @Test
    @DisplayName("没有 merge 结论时只说到提交号为止，不留半句话")
    void noMergeOutcomeStopsCleanly() {
        String text = TaskDispatcher.landedText(capt("改动文件 3 个（+10/-2）", "abcdef12"), null);
        assertNotNull(text);
        assertFalse(text.trim().endsWith("。") && text.contains("null"), text);
        assertTrue(text.contains("abcdef12"), text);
    }
}
